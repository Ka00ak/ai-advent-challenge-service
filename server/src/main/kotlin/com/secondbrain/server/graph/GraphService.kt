package com.secondbrain.server.graph

import com.secondbrain.server.domain.DEFAULT_USER_ID
import com.secondbrain.server.domain.Note
import com.secondbrain.server.domain.NoteFilter
import com.secondbrain.server.domain.NoteService
import com.secondbrain.server.storage.SqliteDatabase
import com.secondbrain.shared.GraphEdge
import com.secondbrain.shared.GraphNode
import com.secondbrain.shared.GraphResponse
import com.secondbrain.shared.NoteLink
import com.secondbrain.shared.NoteLinksResponse
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Instant
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * «Карта мозга»: граф связей заметок по общим тегам, пересечению слов (TF-IDF)
 * и, если настроены эмбеддинги, семантической близости чанков из RAG-хранилища.
 * Ничего не пишет в БД — граф строится по актуальным заметкам и note_chunks.
 */
class GraphService(
    private val notes: NoteService,
    private val db: SqliteDatabase,
    private val ragMode: String = "lexical",
    private val clock: () -> Instant = { Instant.now() },
) {
    suspend fun graph(
        userId: String = DEFAULT_USER_ID,
        tag: String? = null,
        includeArchived: Boolean = false,
    ): GraphResponse {
        val index = buildIndex(userId, tag, includeArchived)
        val selectedEdges = selectEdges(index)
        val degree = mutableMapOf<String, Int>()
        selectedEdges.forEach { edge ->
            val sourceId = index.notes[edge.i].id
            val targetId = index.notes[edge.j].id
            degree[sourceId] = (degree[sourceId] ?: 0) + 1
            degree[targetId] = (degree[targetId] ?: 0) + 1
        }
        val orphanIds = index.notes.filter { (degree[it.id] ?: 0) == 0 }.map { it.id }
        val clusterTags = index.notes.associate { it.id to clusterTag(it, index.tagFrequency) }

        val nodes = index.notes.map { note ->
            GraphNode(
                id = note.id,
                title = note.title,
                tags = note.tags,
                degree = degree[note.id] ?: 0,
                clusterTag = clusterTags[note.id],
                orphan = (degree[note.id] ?: 0) == 0,
                updatedAt = note.updatedAt.toString(),
            )
        }
        val edges = selectedEdges.map { pair ->
            val source = index.notes[pair.i]
            val target = index.notes[pair.j]
            GraphEdge(
                sourceId = source.id,
                targetId = target.id,
                weight = round3(pair.weight),
                reason = pair.reason,
                sharedTags = pair.sharedTags,
                sharedKeywords = pair.sharedKeywords,
                similarity = round3(pair.similarity),
            )
        }
        return GraphResponse(
            nodes = nodes,
            edges = edges,
            orphanIds = orphanIds,
            tags = notes.tags(userId),
            tag = tag?.trim()?.trimStart('#')?.lowercase()?.takeIf { it.isNotEmpty() },
            ragMode = ragMode,
            generatedAt = clock().toString(),
        )
    }

    suspend fun links(
        noteId: String,
        userId: String = DEFAULT_USER_ID,
        limit: Int = 8,
    ): NoteLinksResponse {
        val note = notes.get(noteId, userId)
        val index = buildIndex(userId, tag = null, includeArchived = false)
        val noteIndex = index.notes.indexOfFirst { it.id == note.id }
        if (noteIndex < 0) return NoteLinksResponse(noteId = noteId, links = emptyList())
        val related = index.candidates
            .filter { it.i == noteIndex || it.j == noteIndex }
            .sortedByDescending { it.weight }
            .take(limit.coerceIn(1, 20))
            .map { pair ->
                val otherIndex = if (pair.i == noteIndex) pair.j else pair.i
                val other = index.notes[otherIndex]
                NoteLink(
                    noteId = other.id,
                    title = other.title,
                    weight = round3(pair.weight),
                    reason = pair.reason,
                    sharedTags = pair.sharedTags,
                    sharedKeywords = pair.sharedKeywords,
                    similarity = round3(pair.similarity),
                    snippet = bestSnippet(other, pair.sharedKeywords),
                )
            }
        return NoteLinksResponse(noteId = noteId, links = related)
    }

    private suspend fun buildIndex(
        userId: String,
        tag: String?,
        includeArchived: Boolean,
    ): GraphIndex {
        val filter = NoteFilter(
            tag = tag?.trim()?.trimStart('#')?.takeIf { it.isNotEmpty() },
            includeArchived = includeArchived,
            userId = userId,
        )
        val all = notes.list(filter, userId).take(MAX_NOTES)
        if (all.isEmpty()) {
            return GraphIndex(
                notes = emptyList(),
                candidates = emptyList(),
                chunks = emptyMap(),
                vectors = emptyMap(),
                tagFrequency = emptyMap(),
            )
        }

        val noteIds = all.map { it.id }.toSet()
        val chunksByNote = loadChunks(userId, noteIds)
        val vectors = chunksByNote.mapNotNull { (noteId, chunks) ->
            averageVector(chunks.mapNotNull { it.embedding })?.let { noteId to it }
        }.toMap()
        val hasEmbeddings = vectors.isNotEmpty()

        val rawTokens = all.associate { note ->
            note.id to tokenize(note.title + "\n" + note.body + "\n" + note.tags.joinToString(" "))
        }
        val stemDisplay = mutableMapOf<String, String>()
        rawTokens.values.flatten().forEach { token ->
            val current = stemDisplay[token.stem]
            if (current == null || token.original.length < current.length) {
                stemDisplay[token.stem] = token.original
            }
        }

        val documentFrequency = mutableMapOf<String, Int>()
        rawTokens.values.forEach { tokens ->
            tokens.map { it.stem }.distinct().forEach { stem ->
                documentFrequency[stem] = (documentFrequency[stem] ?: 0) + 1
            }
        }
        val corpusSize = all.size
        val vectorsById = all.associate { note ->
            val counts = rawTokens.getValue(note.id).groupingBy { it.stem }.eachCount()
            val weights = counts.mapValues { (stem, count) ->
                val tf = 1.0 + ln(count.toDouble())
                val idf = ln((corpusSize + 1.0) / ((documentFrequency[stem] ?: 0) + 1.0)) + 1.0
                tf * idf
            }
            val norm = sqrt(weights.values.sumOf { it * it }).takeIf { it > 0.0 } ?: 1.0
            note.id to weights.mapValues { (_, value) -> value / norm }
        }

        val tagFrequency = mutableMapOf<String, Int>()
        all.forEach { note -> note.tags.distinct().forEach { tagFrequency[it] = (tagFrequency[it] ?: 0) + 1 } }

        val candidates = mutableListOf<Candidate>()
        for (i in all.indices) {
            for (j in i + 1 until all.size) {
                val a = all[i]
                val b = all[j]
                val lexical = cosineSparse(vectorsById.getValue(a.id), vectorsById.getValue(b.id))
                val semantic = if (hasEmbeddings) {
                    val va = vectors[a.id]
                    val vb = vectors[b.id]
                    if (va != null && vb != null && va.size == vb.size) {
                        cosineDense(va, vb).coerceAtLeast(0.0)
                    } else {
                        null
                    }
                } else {
                    null
                }
                val sharedTags = a.tags.filter { tag -> b.tags.any { it.equals(tag, ignoreCase = true) } }
                    .map { it.lowercase() }
                    .distinct()
                    .sorted()
                val tagScore = tagScore(sharedTags, a.tags, b.tags)
                val keywordStems = sharedKeywords(
                    vectorsById.getValue(a.id),
                    vectorsById.getValue(b.id),
                )

                val hasSignal = sharedTags.isNotEmpty() ||
                    lexical >= LEXICAL_EDGE_THRESHOLD ||
                    (semantic != null && semantic >= SEMANTIC_EDGE_THRESHOLD)
                if (!hasSignal) continue

                val similarity = if (semantic != null) {
                    0.6 * semantic + 0.4 * lexical
                } else {
                    lexical
                }
                val weight = if (semantic != null) {
                    (0.55 * similarity + 0.45 * tagScore).coerceIn(0.0, 1.0)
                } else if (sharedTags.isNotEmpty()) {
                    (0.55 * lexical + 0.45 * tagScore).coerceIn(0.0, 1.0)
                } else {
                    (0.85 * lexical).coerceIn(0.0, 1.0)
                }
                if (weight < MIN_EDGE_WEIGHT && sharedTags.isEmpty()) continue

                val keywords = keywordStems.map { stemDisplay[it] ?: it }.take(4)
                val reason = buildReason(sharedTags, keywords, lexical, semantic, hasEmbeddings)
                candidates += Candidate(
                    i = i,
                    j = j,
                    weight = weight,
                    lexical = lexical,
                    semantic = semantic,
                    sharedTags = sharedTags,
                    sharedKeywords = keywords,
                    reason = reason,
                    similarity = similarity,
                )
            }
        }
        return GraphIndex(all, candidates, chunksByNote, vectors, tagFrequency)
    }

    private fun selectEdges(index: GraphIndex): List<Candidate> {
        if (index.candidates.isEmpty()) return emptyList()
        val sorted = index.candidates.sortedWith(
            compareByDescending<Candidate> { it.weight }
                .thenByDescending { it.sharedTags.size }
                .thenBy { it.i },
        )
        // Каждый узел выбирает до MAX_SUGGESTIONS сильнейших связей, затем общий лимит
        // и максимум связей на узел не дают графу превратиться в «волосяной шар».
        val selected = LinkedHashMap<Pair<Int, Int>, Candidate>()
        for (i in index.notes.indices) {
            var taken = 0
            for (candidate in sorted) {
                if (candidate.i != i && candidate.j != i) continue
                val key = candidate.i to candidate.j
                if (key !in selected) {
                    selected[key] = candidate
                    taken++
                }
                if (taken >= MAX_SUGGESTIONS) break
            }
        }
        val result = mutableListOf<Candidate>()
        val degree = mutableMapOf<Int, Int>()
        for (candidate in selected.values.sortedByDescending { it.weight }) {
            if (result.size >= MAX_EDGES) break
            if ((degree[candidate.i] ?: 0) >= MAX_DEGREE || (degree[candidate.j] ?: 0) >= MAX_DEGREE) continue
            result += candidate
            degree[candidate.i] = (degree[candidate.i] ?: 0) + 1
            degree[candidate.j] = (degree[candidate.j] ?: 0) + 1
        }
        return result
    }

    private fun buildReason(
        sharedTags: List<String>,
        keywords: List<String>,
        lexical: Double,
        semantic: Double?,
        hasEmbeddings: Boolean,
    ): String {
        val parts = mutableListOf<String>()
        if (sharedTags.isNotEmpty()) {
            parts += "Общие теги: ${sharedTags.joinToString(", ") { "#$it" }}"
        }
        if (hasEmbeddings && semantic != null && semantic > 0.01) {
            parts += "смысловая близость ${(semantic * 100).roundToInt()}%"
        }
        if (lexical > 0.01) {
            parts += "похожесть текста ${(lexical * 100).roundToInt()}%"
        }
        if (keywords.isNotEmpty()) {
            parts += "общие слова: ${keywords.joinToString(", ")}"
        }
        return parts.joinToString(" · ").ifBlank { "Связанные заметки" }
    }

    private fun tagScore(shared: List<String>, tagsA: List<String>, tagsB: List<String>): Double {
        if (shared.isEmpty()) return 0.0
        val minTags = min(tagsA.size, tagsB.size).coerceAtLeast(1)
        val overlap = shared.size.toDouble() / minTags
        return (0.55 + 0.15 * shared.size + 0.30 * overlap).coerceAtMost(1.0)
    }

    private fun sharedKeywords(a: Map<String, Double>, b: Map<String, Double>): List<String> {
        val smaller = if (a.size <= b.size) a else b
        val larger = if (a.size <= b.size) b else a
        return smaller.entries
            .mapNotNull { (stem, weight) ->
                val other = larger[stem] ?: return@mapNotNull null
                stem to weight * other
            }
            .sortedByDescending { it.second }
            .take(4)
            .map { it.first }
    }

    private fun bestSnippet(note: Note, keywords: List<String>): String {
        val source = note.body.ifBlank { note.title }.trim()
        if (source.isEmpty()) return note.title
        val keywordStems = keywords.map { stem(it.lowercase()) }.toSet()
        val sentences = source.split(Regex("(?<=[.!?])\\s+|\\n+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        val best = if (keywordStems.isEmpty()) {
            sentences.firstOrNull()
        } else {
            sentences.maxByOrNull { sentence ->
                tokenize(sentence).count { it.stem in keywordStems }
            }
        } ?: source
        val cleaned = best.replace(Regex("\\s+"), " ").trim()
        return if (cleaned.length <= 190) cleaned else cleaned.take(187).trimEnd() + "…"
    }

    private fun clusterTag(note: Note, frequency: Map<String, Int>): String? =
        note.tags.minWithOrNull(
            compareByDescending<String> { frequency[it] ?: 0 }.thenBy { it },
        )

    private suspend fun loadChunks(userId: String, noteIds: Set<String>): Map<String, List<ChunkDoc>> {
        if (noteIds.isEmpty()) return emptyMap()
        val rows = db.withConnection { conn ->
            conn.prepareStatement(
                """
                SELECT note_id, content, embedding
                FROM note_chunks
                WHERE user_id = ?
                ORDER BY note_id, chunk_index
                """.trimIndent(),
            ).use { st ->
                st.setString(1, userId)
                st.executeQuery().use { rs ->
                    val result = mutableListOf<Triple<String, String, ByteArray?>>()
                    while (rs.next()) {
                        val noteId = rs.getString("note_id")
                        if (noteId in noteIds) {
                            result += Triple(noteId, rs.getString("content"), rs.getBytes("embedding"))
                        }
                    }
                    result
                }
            }
        }
        return rows.groupBy({ it.first }, { ChunkDoc(it.second, it.third) })
    }

    private fun averageVector(vectors: List<ByteArray>): FloatArray? {
        val decoded = vectors.map { bytesToFloatArray(it) }.filter { it.isNotEmpty() }
        if (decoded.isEmpty()) return null
        val size = decoded.first().size
        val sameSize = decoded.filter { it.size == size }
        if (sameSize.isEmpty()) return null
        val sum = FloatArray(size)
        sameSize.forEach { vector ->
            for (i in 0 until size) sum[i] += vector[i]
        }
        val norm = sqrt(sum.sumOf { it.toDouble() * it }).toFloat()
        if (norm <= 0f) return null
        for (i in sum.indices) sum[i] /= norm
        return sum
    }

    private fun cosineDense(a: FloatArray, b: FloatArray): Double {
        var dot = 0.0
        var na = 0.0
        var nb = 0.0
        for (i in a.indices) {
            dot += a[i] * b[i]
            na += a[i] * a[i]
            nb += b[i] * b[i]
        }
        if (na == 0.0 || nb == 0.0) return 0.0
        return dot / (sqrt(na) * sqrt(nb))
    }

    private fun cosineSparse(a: Map<String, Double>, b: Map<String, Double>): Double {
        val smaller = if (a.size <= b.size) a else b
        val larger = if (a.size <= b.size) b else a
        var dot = 0.0
        for ((key, value) in smaller) {
            val other = larger[key] ?: continue
            dot += value * other
        }
        return dot.coerceIn(0.0, 1.0)
    }

    private fun bytesToFloatArray(bytes: ByteArray): FloatArray {
        if (bytes.isEmpty() || bytes.size % 4 != 0) return FloatArray(0)
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val result = FloatArray(bytes.size / 4)
        for (i in result.indices) result[i] = buffer.getFloat()
        return result
    }

    private fun round3(value: Double): Double = (value * 1000.0).roundToInt() / 1000.0

    internal data class Token(val original: String, val stem: String)

    private data class ChunkDoc(val content: String, val embedding: ByteArray?)

    private data class Candidate(
        val i: Int,
        val j: Int,
        val weight: Double,
        val lexical: Double,
        val semantic: Double?,
        val sharedTags: List<String>,
        val sharedKeywords: List<String>,
        val reason: String,
        val similarity: Double,
    )

    private data class GraphIndex(
        val notes: List<Note>,
        val candidates: List<Candidate>,
        val chunks: Map<String, List<ChunkDoc>>,
        val vectors: Map<String, FloatArray>,
        val tagFrequency: Map<String, Int>,
    )

    companion object {
        private const val MAX_NOTES = 200
        private const val MAX_SUGGESTIONS = 5
        private const val MAX_DEGREE = 6
        private const val MAX_EDGES = 160
        private const val MIN_EDGE_WEIGHT = 0.16
        private const val LEXICAL_EDGE_THRESHOLD = 0.16
        private const val SEMANTIC_EDGE_THRESHOLD = 0.48

        private val TOKEN_REGEX = Regex("[\\p{L}\\p{N}]+")

        private val STOP_WORDS = setOf(
            "и", "в", "во", "на", "что", "как", "для", "это", "по", "с", "со", "к", "ко", "у", "о", "об",
            "от", "до", "из", "за", "не", "но", "а", "же", "ли", "бы", "то", "все", "этот", "эта", "эти",
            "мой", "моя", "мои", "мы", "вы", "они", "он", "она", "оно", "я", "ты", "или", "если", "когда",
            "чтобы", "уже", "еще", "ещё", "так", "там", "тут", "есть", "был", "была", "были", "будет",
            "можно", "нужно", "надо", "очень", "просто", "над", "под", "при", "без", "через", "после",
            "перед", "между", "также", "только", "свой", "своя", "свои", "наш", "наша", "их", "его", "ее",
            "её", "the", "and", "for", "with", "that", "this", "from", "into", "your", "you", "are", "not",
            "для", "или", "чем", "тем", "себя", "себе", "себя", "быть", "мне", "меня", "нас", "вас", "ним",
            "ней", "нее", "неё", "них", "том", "той", "тот", "тех", "всех", "всем", "всей", "этом", "этой",
            "этих", "один", "одна", "одно", "одни", "два", "две", "три", "много", "больше", "меньше",
            "каждый", "каждая", "каждое", "каждые", "который", "которая", "которое", "которые", "где",
            "куда", "откуда", "зачем", "почему", "пока", "уже", "даже", "ведь", "вот", "вон", "нет", "да",
            "полу", "том", "сам", "сама", "сами", "самое", "самый", "про", "без", "ради", "сквозь", "вдоль",
        )

        private val SUFFIXES = listOf(
            "иями", "ями", "ами", "ого", "его", "ому", "ему", "ыми", "ими", "ией", "иях", "ию", "ия", "ии",
            "ий", "ый", "ой", "ей", "ая", "яя", "ое", "ее", "ые", "ие", "ую", "юю", "ом", "ем", "ам", "ям",
            "ах", "ях", "ов", "ев", "ть", "ти", "шь", "ет", "ют", "ут", "ат", "ят", "ит", "ал", "ял", "ил",
            "ел", "ла", "ло", "ли", "на", "но", "ны", "ен", "ан", "ян", "ин", "ка", "ки", "ке", "ку", "ок",
            "ек", "ик", "а", "я", "о", "е", "и", "ы", "у", "ю", "ь", "й",
        )

        internal fun tokenize(text: String): List<Token> =
            TOKEN_REGEX.findAll(text.lowercase())
                .map { it.value }
                .filter { it.length >= 3 && it !in STOP_WORDS && !it.all { ch -> ch.isDigit() } }
                .map { value -> Token(value, stem(value)) }
                .filter { it.stem.length >= 3 }
                .toList()

        internal fun stem(word: String): String {
            if (word.length <= 4) return word
            for (suffix in SUFFIXES) {
                if (word.endsWith(suffix) && word.length - suffix.length >= 3) {
                    return word.dropLast(suffix.length)
                }
            }
            return word
        }

        internal fun cosineSparseForTest(a: Map<String, Double>, b: Map<String, Double>): Double {
            var dot = 0.0
            for ((key, value) in a) dot += value * (b[key] ?: 0.0)
            return dot
        }

    }
}
