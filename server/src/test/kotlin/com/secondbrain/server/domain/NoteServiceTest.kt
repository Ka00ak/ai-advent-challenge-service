package com.secondbrain.server.domain

import kotlinx.coroutines.runBlocking
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NoteServiceTest {
    private var tick = 0
    private val clock = object : Clock() {
        override fun getZone(): ZoneOffset = ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId): Clock = this
        override fun instant(): Instant = Instant.parse("2026-01-01T10:00:00Z").plusSeconds(tick++.toLong())
    }

    private fun newService(): NoteService {
        var nextId = 0
        return NoteService(
            repository = InMemoryNoteRepository(),
            clock = clock,
            idGenerator = { "note-${++nextId}" },
        )
    }

    @Test
    fun createsNormalizedNote(): Unit = runBlocking {
        val service = newService()
        val created = service.create(
            NoteDraft(
                title = "  Идея  ",
                body = "  Текст заметки  ",
                tags = listOf("#Работа", " работа ", "Идеи", ""),
            ),
        )

        assertEquals("note-1", created.id)
        assertEquals("Идея", created.title)
        assertEquals("Текст заметки", created.body)
        assertEquals(listOf("работа", "идеи"), created.tags)
        assertFalse(created.archived)
        assertEquals(created.createdAt, created.updatedAt)
        assertEquals(1, service.countActive())
    }

    @Test
    fun rejectsEmptyTitle(): Unit = runBlocking {
        val service = newService()
        assertFailsWith<ValidationException> {
            service.create(NoteDraft(title = "   "))
        }
    }

    @Test
    fun updatesExistingNote(): Unit = runBlocking {
        val service = newService()
        val created = service.create(NoteDraft(title = "Старое", body = "A"))
        val updated = service.update(created.id, NoteDraft(title = "Новое", body = "B", tags = listOf("x")))

        assertEquals(created.id, updated.id)
        assertEquals(created.createdAt, updated.createdAt)
        assertEquals("Новое", updated.title)
        assertEquals(listOf("x"), updated.tags)
        assertTrue(updated.updatedAt.isAfter(created.updatedAt))
    }

    @Test
    fun archivesAndFiltersNotes(): Unit = runBlocking {
        val service = newService()
        val first = service.create(NoteDraft(title = "Первая", body = "про Kotlin", tags = listOf("kotlin")))
        service.create(NoteDraft(title = "Вторая", body = "про отпуск", tags = listOf("планы")))
        service.archive(first.id)

        assertEquals(listOf("Вторая"), service.list().map { it.title })
        assertEquals(2, service.list(NoteFilter(includeArchived = true)).size)
        assertEquals(listOf("Вторая"), service.list(NoteFilter(query = "отпуск")).map { it.title })
        assertEquals(listOf("планы"), service.tags())
        assertTrue(service.get(first.id).archived)
    }

    @Test
    fun deletesAndThrowsNotFound(): Unit = runBlocking {
        val service = newService()
        val created = service.create(NoteDraft(title = "Удалить"))
        service.delete(created.id)

        assertFailsWith<NoteNotFoundException> { service.get(created.id) }
        assertFailsWith<NoteNotFoundException> { service.delete(created.id) }
    }
}
