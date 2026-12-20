package com.secondbrain.server.rag

import com.secondbrain.server.domain.Note
import com.secondbrain.server.storage.SqliteDatabase
import com.secondbrain.shared.SourceRef
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Duration
import java.time.Instant
import kotlin.math.sqrt

interface EmbeddingProvider {
    suspend fun embed(texts: List<String>): List<FloatArray>
}

@Serializable
private data class EmbeddingRequest(
    val model: String,
    val input: List<String>,
)

@Serializable
private data class EmbeddingDatum(
    val embedding: List<Float> = emptyList(),
    val index: Int = 0,
)

@Serializable
private data class EmbeddingResponse(
    val data: List<EmbeddingDatum> = emptyList(),
)

class OpenAiEmbeddingProvider(
    private val apiKey: String,
    private val baseUrl: String,
    private val model: String,
) : EmbeddingProvider {
    private val json = Json { ignoreUnknownKeys = true }
    private val http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .build()

    override suspend fun embed(texts: List<String>): List<FloatArray> = withContext(Dispatchers.IO) {
        if (texts.isEmpty()) return@withContext emptyList()
        val url = baseUrl.trimEnd('/') + "/embeddings"
        val body = json.encodeToString(EmbeddingRequest(model = model, input = texts))
        val request = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(30))
            .header("Authorization", "Bearer $apiKey")
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        if (response.statusCode() !in 200..299) {
            throw IllegalStateException("Embedding HTTP ${response.statusCode()}: ${response.body().take(200)}")
        }
        val parsed = json.decodeFromString(EmbeddingResponse.serializer(), response.body())
        parsed.data
            .sortedBy { it.index }
            .map { datum -> datum.embedding.toFloatArray() }
    }
}

data class RagHit(
    val noteId: String,
    val title: String,
    val content: String,
    val score: Double,
) {
    fun toSourceRef(): SourceRef = SourceRef(
        noteId = noteId,
        title = title,
        snippet = content.replace(Regex("\\s+"), " ").take(220),
        score = score,
    )
}

class RagService(
    private val db: SqliteDatabase,
    private val embeddingProvider: EmbeddingProvider? = null,
) {
    private val log = LoggerFactory.getLogger(RagService::class.java)

    val mode: String get() = if (embeddingProvider != null) "embeddings+lexical" else "lexical"

    suspend fun indexNote(note: Note) {
        val chunks = chunkNote(note)
        val chunkTexts = chunks.map { it.second }
        val embeddings: List<FloatArray?> = if (embeddingProvider != null && chunkTexts.isNotEmpty()) {
            try {
                embeddingProvider.embed(chunkTexts).map { it as FloatArray? }
            } catch (e: Exception) {
                log.warn("Embedding provider failed, chunks stored without vectors: {}", e.message)
                emptyList()
            }
        } else {
            emptyList()
        }
        val now = Instant.now().toString()
        db.transaction { conn ->
            conn.prepareStatement("DELETE FROM note_chunks WHERE note_id = ?").use { st ->
                st.setString(1, note.id)
                st.executeUpdate()
            }
            if (chunks.isNotEmpty()) {
                conn.prepareStatement(
                    """
                    INSERT INTO note_chunks(note_id, user_id, chunk_index, content, embedding, created_at)
                    VALUES(?, ?, ?, ?, ?, ?)
                    """.trimIndent(),
                ).use { st ->
                    chunks.forEachIndexed { index, (_, content) ->
                        st.setString(1, note.id)
                        st.setString(2, note.userId)
                        st.setInt(3, index)
                        st.setString(4, content)
                        val vector = embeddings.getOrNull(index)
                        if (vector != null) st.setBytes(5, floatArrayToBytes(vector)) else st.setBytes(5, null)
                        st.setString(6, now)
                        st.addBatch()
                    }
                    st.executeBatch()
                }
            }
        }
    }

    suspend fun deleteNote(noteId: String) {
        db.withConnection { conn ->
            conn.prepareStatement("DELETE FROM note_chunks WHERE note_id = ?").use { st ->
                st.setString(1, noteId)
                st.executeUpdate()
            }
        }
    }

    suspend fun retrieve(userId: String, query: String, limit: Int = 5): List<RagHit> {
        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty()) return emptyList()

        val rows = db.withConnection { conn ->
            conn.prepareStatement(
                """
                SELECT c.note_id, n.title, c.content, c.embedding
                FROM note_chunks c
                JOIN notes n ON n.id = c.note_id
                WHERE c.user_id = ? AND n.user_id = ? AND n.archived = 0
                ORDER BY c.id
                """.trimIndent(),
            ).use { st ->
                st.setString(1, userId)
                st.setString(2, userId)
                st.executeQuery().use { rs ->
                    val result = mutableListOf<ChunkRow>()
                    while (rs.next()) {
                        result += ChunkRow(
                            noteId = rs.getString("note_id"),
                            title = rs.getString("title"),
                            content = rs.getString("content"),
                            embedding = rs.getBytes("embedding"),
                        )
                    }
                    result
                }
            }
        }
        if (rows.isEmpty()) return emptyList()

        val queryVector = if (embeddingProvider != null) {
            try {
                embeddingProvider.embed(listOf(cleanQuery)).firstOrNull()
            } catch (e: Exception) {
                log.warn("Query embedding failed, using lexical RAG: {}", e.message)
                null
            }
        } else {
            null
        }

        val scored = rows.mapNotNull { row ->
            val lexical = lexicalScore(cleanQuery, row.title, row.content)
            val semantic = if (queryVector != null && row.embedding != null) {
                val vector = bytesToFloatArray(row.embedding)
                if (vector.size == queryVector.size) cosine(queryVector, vector).coerceAtLeast(0.0) else 0.0
            } else {
                0.0
            }
            val score = if (queryVector != null && row.embedding != null) {
                semantic * 0.8 + lexical * 0.2
            } else {
                lexical
            }
            if (score <= 0.0) null else RagHit(row.noteId, row.title, row.content, score)
        }
        return scored.sortedByDescending { it.score }.take(limit)
    }

    private fun lexicalScore(query: String, title: String, content: String): Double {
        val q = query.lowercase().trim()
        val haystack = (title + "\n" + content).lowercase()
        val tokens = Regex("[\\p{L}\\p{N}]+")
            .findAll(q)
            .map { it.value }
            .filter { it.length >= 3 }
            .distinct()
            .toList()
        var score = 0.0
        if (haystack.contains(q)) score += 3.0
        for (token in tokens) {
            var index = 0
            var count = 0
            while (true) {
                val found = haystack.indexOf(token, index)
                if (found < 0) break
                count++
                index = found + token.length
                if (count >= 5) break
            }
            score += count * 0.5
        }
        return score
    }

    private fun cosine(a: FloatArray, b: FloatArray): Double {
        var dot = 0.0
        var normA = 0.0
        var normB = 0.0
        for (i in a.indices) {
            dot += a[i] * b[i]
            normA += a[i] * a[i]
            normB += b[i] * b[i]
        }
        if (normA == 0.0 || normB == 0.0) return 0.0
        return dot / (sqrt(normA) * sqrt(normB))
    }

    private data class ChunkRow(
        val noteId: String,
        val title: String,
        val content: String,
        val embedding: ByteArray?,
    )

    companion object {
        private const val CHUNK_SIZE = 700
        private const val CHUNK_OVERLAP = 120

        fun chunkNote(note: Note): List<Pair<Int, String>> {
            val rawBody = note.body.trim()
            val base = if (rawBody.isEmpty()) note.title else "${note.title}\n$rawBody"
            val text = base.trim()
            if (text.length <= CHUNK_SIZE) return listOf(0 to text)

            val chunks = mutableListOf<Pair<Int, String>>()
            var start = 0
            var index = 0
            while (start < text.length) {
                val maxEnd = (start + CHUNK_SIZE).coerceAtMost(text.length)
                var end = maxEnd
                if (maxEnd < text.length) {
                    val window = text.substring(start, maxEnd)
                    val breakAt = maxOf(
                        window.lastIndexOf('\n'),
                        window.lastIndexOf(". "),
                        window.lastIndexOf(' '),
                    )
                    if (breakAt > CHUNK_SIZE / 2) {
                        end = start + breakAt + 1
                    }
                }
                chunks += index to text.substring(start, end).trim()
                if (end >= text.length) break
                start = (end - CHUNK_OVERLAP).coerceAtLeast(start + 1)
                index++
            }
            return chunks.filter { it.second.isNotEmpty() }
        }

        private fun floatArrayToBytes(values: FloatArray): ByteArray {
            val buffer = ByteBuffer.allocate(values.size * 4).order(ByteOrder.LITTLE_ENDIAN)
            values.forEach { buffer.putFloat(it) }
            return buffer.array()
        }

        private fun bytesToFloatArray(bytes: ByteArray): FloatArray {
            val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val result = FloatArray(bytes.size / 4)
            for (i in result.indices) result[i] = buffer.getFloat()
            return result
        }
    }
}
