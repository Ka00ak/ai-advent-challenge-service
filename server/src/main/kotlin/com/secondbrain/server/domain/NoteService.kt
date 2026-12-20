package com.secondbrain.server.domain

import java.time.Clock
import java.util.UUID

class NoteService(
    private val repository: NoteRepository,
    private val clock: Clock = Clock.systemUTC(),
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
) {
    suspend fun list(filter: NoteFilter = NoteFilter()): List<Note> =
        repository.findAll(filter.normalized())

    suspend fun get(id: String): Note =
        repository.findById(id) ?: throw NoteNotFoundException(id)

    suspend fun create(draft: NoteDraft): Note {
        val normalized = validate(draft)
        val now = clock.instant()
        val note = Note(
            id = idGenerator(),
            title = normalized.title,
            body = normalized.body,
            tags = normalized.tags,
            archived = false,
            createdAt = now,
            updatedAt = now,
        )
        return repository.save(note)
    }

    suspend fun update(id: String, draft: NoteDraft): Note {
        val existing = get(id)
        val normalized = validate(draft)
        val updated = existing.copy(
            title = normalized.title,
            body = normalized.body,
            tags = normalized.tags,
            updatedAt = clock.instant(),
        )
        return repository.save(updated)
    }

    suspend fun archive(id: String): Note {
        val existing = get(id)
        if (existing.archived) return existing
        val archived = existing.copy(
            archived = true,
            updatedAt = clock.instant(),
        )
        return repository.save(archived)
    }

    suspend fun delete(id: String) {
        if (!repository.deleteById(id)) {
            throw NoteNotFoundException(id)
        }
    }

    suspend fun tags(): List<String> =
        repository.findAll(NoteFilter())
            .flatMap { it.tags }
            .distinct()
            .sorted()

    suspend fun countActive(): Int = repository.findAll(NoteFilter()).size

    private fun validate(draft: NoteDraft): NoteDraft {
        val title = draft.title.trim()
        if (title.isEmpty()) {
            throw ValidationException("Заголовок заметки не должен быть пустым")
        }
        if (title.length > MAX_TITLE_LENGTH) {
            throw ValidationException("Заголовок заметки длиннее $MAX_TITLE_LENGTH символов")
        }

        val body = draft.body.trim()
        if (body.length > MAX_BODY_LENGTH) {
            throw ValidationException("Текст заметки длиннее $MAX_BODY_LENGTH символов")
        }

        val tags = draft.tags
            .asSequence()
            .map { it.trim().trimStart('#').lowercase() }
            .filter { it.isNotEmpty() }
            .distinct()
            .toList()
        if (tags.size > MAX_TAGS) {
            throw ValidationException("У заметки может быть не больше $MAX_TAGS тегов")
        }
        if (tags.any { it.length > MAX_TAG_LENGTH }) {
            throw ValidationException("Тег длиннее $MAX_TAG_LENGTH символов")
        }

        return NoteDraft(title = title, body = body, tags = tags)
    }

    private fun NoteFilter.normalized(): NoteFilter = copy(
        query = query?.trim()?.takeIf { it.isNotEmpty() },
        tag = tag?.trim()?.trimStart('#')?.lowercase()?.takeIf { it.isNotEmpty() },
    )

    companion object {
        const val MAX_TITLE_LENGTH = 200
        const val MAX_BODY_LENGTH = 50_000
        const val MAX_TAGS = 10
        const val MAX_TAG_LENGTH = 40
    }
}
