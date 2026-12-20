package com.secondbrain.server.domain

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

interface NoteRepository {
    suspend fun findById(id: String): Note?
    suspend fun findAll(filter: NoteFilter): List<Note>
    suspend fun save(note: Note): Note
    suspend fun deleteById(id: String): Boolean
}

/**
 * Потокобезопасное in-memory хранилище для каркаса.
 * На дне 32 заменяется реализацией поверх Postgres без изменения доменного слоя.
 */
class InMemoryNoteRepository : NoteRepository {
    private val notes = ConcurrentHashMap<String, Note>()
    private val mutex = Mutex()

    override suspend fun findById(id: String): Note? = notes[id]

    override suspend fun findAll(filter: NoteFilter): List<Note> = mutex.withLock {
        val query = filter.query?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val tag = filter.tag?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }

        notes.values
            .asSequence()
            .filter { filter.userId == null || it.userId == filter.userId }
            .filter { filter.includeArchived || !it.archived }
            .filter { note ->
                tag == null || note.tags.any { it.equals(tag, ignoreCase = true) }
            }
            .filter { note ->
                query == null ||
                    note.title.contains(query, ignoreCase = true) ||
                    note.body.contains(query, ignoreCase = true) ||
                    note.tags.any { it.contains(query, ignoreCase = true) }
            }
            .sortedByDescending { it.updatedAt }
            .toList()
    }

    override suspend fun save(note: Note): Note = mutex.withLock {
        notes[note.id] = note
        note
    }

    override suspend fun deleteById(id: String): Boolean = mutex.withLock {
        notes.remove(id) != null
    }
}
