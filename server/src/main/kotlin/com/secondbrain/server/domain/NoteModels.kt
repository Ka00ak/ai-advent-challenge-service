package com.secondbrain.server.domain

import java.time.Instant

const val DEFAULT_USER_ID = "default"

data class Note(
    val id: String,
    val userId: String = DEFAULT_USER_ID,
    val title: String,
    val body: String,
    val tags: List<String>,
    val archived: Boolean,
    val createdAt: Instant,
    val updatedAt: Instant,
)

data class NoteDraft(
    val title: String,
    val body: String = "",
    val tags: List<String> = emptyList(),
)

data class NoteFilter(
    val query: String? = null,
    val tag: String? = null,
    val includeArchived: Boolean = false,
    val userId: String? = null,
)

class ValidationException(message: String) : RuntimeException(message)

class NoteNotFoundException(val noteId: String) : RuntimeException("Заметка $noteId не найдена")
