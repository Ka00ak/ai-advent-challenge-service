package com.secondbrain.server.graph

import com.secondbrain.server.agent.ToolRegistry
import com.secondbrain.server.demo.DemoNotes
import com.secondbrain.server.demo.DemoSeeder
import com.secondbrain.server.domain.DEFAULT_USER_ID
import com.secondbrain.server.domain.NoteDraft
import com.secondbrain.server.domain.NoteService
import com.secondbrain.server.rag.RagService
import com.secondbrain.server.storage.SqliteDatabase
import com.secondbrain.server.storage.SqliteNoteRepository
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class GraphServiceTest {
    private fun <T> withEnv(block: suspend (NoteService, RagService, GraphService, SqliteDatabase) -> T): T {
        val file = File.createTempFile("second-brain-graph-", ".db").also { it.delete() }
        val db = SqliteDatabase(file.absolutePath)
        val notes = NoteService(SqliteNoteRepository(db))
        val rag = RagService(db)
        val graph = GraphService(notes, db, rag.mode)
        return try {
            runBlocking { block(notes, rag, graph, db) }
        } finally {
            db.close()
            file.delete()
        }
    }

    @Test
    fun demoNotesFormClustersBridgesAndOrphans() = withEnv { notes, rag, graph, _ ->
        val seeder = DemoSeeder(notes, rag)
        val added = seeder.seedIfMissing(DEFAULT_USER_ID)
        assertEquals(DemoNotes.items.size, added)
        assertEquals(0, seeder.seedIfMissing(DEFAULT_USER_ID))

        val result = graph.graph(DEFAULT_USER_ID)
        assertEquals(DemoNotes.items.size, result.nodes.size)
        assertTrue(result.edges.size >= 20, "Ожидаем плотный граф кластеров, рёбер: ${result.edges.size}")
        assertEquals(3, result.orphanIds.size)

        val orphanTitles = result.nodes.filter { it.orphan }.map { it.title }.toSet()
        assertEquals(
            setOf("Пингвины в Антарктиде", "Кактус на подоконнике", "Стихотворение о старом фонаре"),
            orphanTitles,
        )

        val alpha = result.nodes.filter { "Проект Альфа" in it.title }
        assertTrue(alpha.all { it.degree > 0 })
        val alphaEdges = result.edges.count { edge ->
            val source = result.nodes.first { it.id == edge.sourceId }
            val target = result.nodes.first { it.id == edge.targetId }
            "Проект Альфа" in source.title && "Проект Альфа" in target.title
        }
        assertTrue(alphaEdges >= 3, "Заметки проекта Альфа должны быть связаны между собой")

        assertTrue(result.edges.all { it.reason.isNotBlank() })
        assertTrue(result.edges.any { it.sharedTags.isNotEmpty() && it.reason.contains("Общие теги") })
        assertTrue(result.edges.any { it.sharedKeywords.isNotEmpty() && it.reason.contains("общие слова") })
        assertTrue(result.tags.isNotEmpty())
        assertEquals("lexical", result.ragMode)
    }

    @Test
    fun noteLinksExplainRelationsAndFilterByTag() = withEnv { notes, rag, graph, _ ->
        DemoSeeder(notes, rag).seedIfMissing(DEFAULT_USER_ID)
        val pet = notes.list(com.secondbrain.server.domain.NoteFilter(userId = DEFAULT_USER_ID))
            .first { it.title == "Идеи для пет-проекта" }

        val links = graph.links(pet.id, DEFAULT_USER_ID, limit = 5)
        assertEquals(pet.id, links.noteId)
        assertTrue(links.links.isNotEmpty())
        val kotlinLink = links.links.firstOrNull { it.title == "Kotlin Multiplatform и общий UI" }
        assertNotNull(kotlinLink)
        assertTrue(kotlinLink.sharedTags.contains("разработка"))
        assertTrue(kotlinLink.reason.contains("#разработка"))
        assertTrue(kotlinLink.snippet.isNotBlank())
        assertTrue(links.links.all { it.noteId != pet.id })

        val filtered = graph.graph(DEFAULT_USER_ID, tag = "книги")
        assertTrue(filtered.nodes.isNotEmpty())
        assertTrue(filtered.nodes.all { "книги" in it.tags })
        assertEquals("книги", filtered.tag)
        assertTrue(filtered.edges.all { edge ->
            val ids = filtered.nodes.map { it.id }.toSet()
            edge.sourceId in ids && edge.targetId in ids
        })

        val tool = ToolRegistry(notes, rag, emptySet(), graph)
        val result = tool.execute(
            DEFAULT_USER_ID,
            "related_notes",
            """{"id":"${pet.id}","limit":3}""",
        )
        assertTrue(result.ok)
        assertTrue(result.summary.startsWith("Связанных заметок:"))
    }

    @Test
    fun archiveRemovesNoteFromGraphAndNewNoteAppears() = withEnv { notes, rag, graph, _ ->
        val first = notes.create(
            NoteDraft("Котики", "Ласковые котики любят спать на диване", listOf("животные")),
            DEFAULT_USER_ID,
        )
        rag.indexNote(first)
        val second = notes.create(
            NoteDraft("Собаки", "Верные собаки гуляют и охраняют дом", listOf("животные")),
            DEFAULT_USER_ID,
        )
        rag.indexNote(second)
        val graph1 = graph.graph(DEFAULT_USER_ID)
        assertEquals(2, graph1.nodes.size)
        assertEquals(1, graph1.edges.size)
        assertFalse(graph1.nodes.any { it.orphan })

        notes.archive(second.id, DEFAULT_USER_ID)
        val graph2 = graph.graph(DEFAULT_USER_ID)
        assertEquals(listOf(first.id), graph2.nodes.map { it.id })
        assertTrue(graph2.nodes.single().orphan)
        assertTrue(graph2.edges.isEmpty())
    }

    @Test
    fun tokenizerStemsRussianWordsAndDropsStopWords() {
        val tokens = GraphService.tokenize("Проекты и заметки: планирование отчётов")
        val stems = tokens.map { it.stem }
        assertTrue(stems.contains(GraphService.stem("проекты")))
        assertTrue(stems.contains(GraphService.stem("заметки")))
        assertTrue(stems.contains(GraphService.stem("планирование")))
        assertFalse(stems.contains("и"))
        assertEquals(GraphService.stem("проекты"), GraphService.stem("проекта"))
    }
}
