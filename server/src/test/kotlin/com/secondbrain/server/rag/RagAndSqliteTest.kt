package com.secondbrain.server.rag

import com.secondbrain.server.domain.DEFAULT_USER_ID
import com.secondbrain.server.domain.NoteDraft
import com.secondbrain.server.domain.NoteFilter
import com.secondbrain.server.domain.NoteService
import com.secondbrain.server.storage.SqliteDatabase
import com.secondbrain.server.storage.SqliteNoteRepository
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class RagAndSqliteTest {
    @Test
    fun sqlitePersistsNotesBetweenOpens() = runBlocking {
        val file = File.createTempFile("second-brain-persist-", ".db").also { it.delete() }
        try {
            val db1 = SqliteDatabase(file.absolutePath)
            val service1 = NoteService(SqliteNoteRepository(db1))
            val created = service1.create(
                NoteDraft(title = "Идея", body = "Текст", tags = listOf("#Работа", "kotlin")),
                DEFAULT_USER_ID,
            )
            db1.close()

            val db2 = SqliteDatabase(file.absolutePath)
            val service2 = NoteService(SqliteNoteRepository(db2))
            val loaded = service2.get(created.id)
            assertEquals("Идея", loaded.title)
            assertEquals(listOf("работа", "kotlin"), loaded.tags)
            assertEquals(1, service2.list(NoteFilter(userId = DEFAULT_USER_ID)).size)
            assertEquals(0, service2.list(NoteFilter(), userId = "other").size)
            db2.close()
        } finally {
            file.delete()
        }
    }

    @Test
    fun ragFindsRelevantNoteAndReindexesOnUpdate() = runBlocking {
        val file = File.createTempFile("second-brain-rag-", ".db").also { it.delete() }
        val db = SqliteDatabase(file.absolutePath)
        try {
            val notes = NoteService(SqliteNoteRepository(db))
            val rag = RagService(db)
            val vacation = notes.create(
                NoteDraft("Отпуск", "Планы на отпуск: море, горы и билеты"),
                DEFAULT_USER_ID,
            )
            val budget = notes.create(
                NoteDraft("Бюджет", "Бюджет проекта Альфа на квартал"),
                DEFAULT_USER_ID,
            )
            rag.indexNote(vacation)
            rag.indexNote(budget)

            val hits = rag.retrieve(DEFAULT_USER_ID, "бюджет Альфа", limit = 5)
            assertTrue(hits.isNotEmpty())
            assertEquals(budget.id, hits.first().noteId)
            assertTrue(hits.first().score > 0)

            val updated = notes.update(budget.id, NoteDraft("Бюджет", "Теперь про маркетинг"), DEFAULT_USER_ID)
            rag.indexNote(updated)
            val oldHits = rag.retrieve(DEFAULT_USER_ID, "Альфа", limit = 5)
            assertFalse(oldHits.any { it.noteId == budget.id && it.content.contains("Альфа") })
            val newHits = rag.retrieve(DEFAULT_USER_ID, "маркетинг", limit = 5)
            assertEquals(budget.id, newHits.first().noteId)

            notes.archive(budget.id, DEFAULT_USER_ID)
            val archivedHits = rag.retrieve(DEFAULT_USER_ID, "маркетинг", limit = 5)
            assertFalse(archivedHits.any { it.noteId == budget.id })
        } finally {
            db.close()
            file.delete()
        }
    }

    @Test
    fun chunkerSplitsLongNotes() {
        val longBody = (1..40).joinToString(" ") { "Предложение номер $it про планирование и заметки." }
        val note = com.secondbrain.server.domain.Note(
            id = "n1",
            title = "Длинная заметка",
            body = longBody,
            tags = emptyList(),
            archived = false,
            createdAt = java.time.Instant.now(),
            updatedAt = java.time.Instant.now(),
        )
        val chunks = RagService.chunkNote(note)
        assertTrue(chunks.size > 1)
        assertTrue(chunks.all { it.second.length <= 701 })
        assertNotNull(chunks.firstOrNull())
    }
}
