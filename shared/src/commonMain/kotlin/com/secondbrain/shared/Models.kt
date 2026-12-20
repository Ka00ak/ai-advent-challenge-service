package com.secondbrain.shared

import kotlinx.serialization.Serializable

object ApiRoutes {
    const val HEALTH = "/api/health"
    const val AI_ASK = "/api/ai/ask"
    const val AI_CHAT = "/api/ai/chat"
    const val NOTES = "/api/notes"
    const val TAGS = "/api/tags"

    fun note(id: String): String = "$NOTES/$id"
    fun archiveNote(id: String): String = "$NOTES/$id/archive"
    fun aiAction(id: String): String = "/api/ai/actions/$id"
    fun confirmAction(id: String): String = "${aiAction(id)}/confirm"
    fun cancelAction(id: String): String = "${aiAction(id)}/cancel"
}

@Serializable
data class HealthResponse(
    val status: String,
    val service: String,
    val aiMode: String,
    val time: String,
    val notesCount: Int = 0,
    val storage: String = "sqlite",
    val ragMode: String = "lexical",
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
data class AiChatRequest(
    val message: String,
    val conversationId: String? = null,
    val client: String = "unknown",
)

@Serializable
data class AiChatResponse(
    val conversationId: String,
    val answer: String,
    val model: String,
    val mode: String,
    val toolCalls: List<ToolCallInfo> = emptyList(),
    val pendingAction: PendingAction? = null,
    val sources: List<SourceRef> = emptyList(),
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val latencyMs: Long = 0,
    val contextNotes: Int = 0,
)

@Serializable
data class ToolCallInfo(
    val id: String = "",
    val tool: String,
    val argumentsSummary: String = "",
    val status: String,
    val resultSummary: String? = null,
    val durationMs: Long = 0,
)

@Serializable
data class PendingAction(
    val id: String,
    val tool: String,
    val summary: String,
    val arguments: String,
    val expiresAt: String,
)

@Serializable
data class SourceRef(
    val noteId: String,
    val title: String,
    val snippet: String,
)

@Serializable
data class ApiError(
    val code: String,
    val message: String,
)
