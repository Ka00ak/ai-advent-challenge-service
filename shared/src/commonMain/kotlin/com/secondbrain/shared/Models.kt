package com.secondbrain.shared

import kotlinx.serialization.Serializable

object ApiRoutes {
    const val HEALTH = "/api/health"
    const val AI_ASK = "/api/ai/ask"
    const val NOTES = "/api/notes"
    const val TAGS = "/api/tags"

    fun note(id: String): String = "$NOTES/$id"
    fun archiveNote(id: String): String = "$NOTES/$id/archive"
}

@Serializable
data class HealthResponse(
    val status: String,
    val service: String,
    val aiMode: String,
    val time: String,
    val notesCount: Int = 0,
)

@Serializable
data class Note(
    val id: String,
    val title: String,
    val body: String,
    val tags: List<String>,
    val archived: Boolean = false,
    val createdAt: String,
    val updatedAt: String,
)

@Serializable
data class NoteDraft(
    val title: String,
    val body: String = "",
    val tags: List<String> = emptyList(),
)

@Serializable
data class NoteListResponse(
    val notes: List<Note>,
    val total: Int,
)

@Serializable
data class TagsResponse(
    val tags: List<String>,
)

@Serializable
data class AiAskRequest(
    val question: String,
    val client: String,
)

@Serializable
data class AiAskResponse(
    val answer: String,
    val model: String,
    val mode: String,
    val promptTokens: Int,
    val completionTokens: Int,
    val latencyMs: Long,
    val contextNotes: Int = 0,
)

@Serializable
data class ApiError(
    val code: String,
    val message: String,
)
