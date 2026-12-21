package com.secondbrain.shared

import kotlinx.serialization.Serializable

object ApiRoutes {
    const val HEALTH = "/api/health"
    const val AI_ASK = "/api/ai/ask"
    const val AI_CHAT = "/api/ai/chat"
    const val NOTES = "/api/notes"
    const val TAGS = "/api/tags"
    const val MONITORING_OVERVIEW = "/api/monitoring/overview"
    const val MONITORING_ASK = "/api/monitoring/ask"
    const val GRAPH = "/api/graph"
    const val DEMO_SEED = "/api/demo/seed"

    fun note(id: String): String = "$NOTES/$id"
    fun noteLinks(id: String): String = "$NOTES/$id/links"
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
    val pendingActions: List<PendingAction> = emptyList(),
    val sources: List<SourceRef> = emptyList(),
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val latencyMs: Long = 0,
    val contextNotes: Int = 0,
    val ragMode: String = "lexical",
    val ragQuery: String = "",
    val cacheHit: Boolean = false,
    val queueWaitMs: Long = 0,
)

@Serializable
data class ToolCallInfo(
    val id: String = "",
    val tool: String,
    val argumentsSummary: String = "",
    val status: String,
    val resultSummary: String? = null,
    val durationMs: Long = 0,
    val errorCode: String? = null,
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
    val score: Double = 0.0,
)

@Serializable
data class ApiError(
    val code: String,
    val message: String,
)

class ApiException(
    val code: String,
    override val message: String,
) : Exception(message)

@Serializable
data class MonitoringSummary(
    val from: String,
    val to: String,
    val requests: Int,
    val okRequests: Int,
    val degradedRequests: Int,
    val errorRequests: Int,
    val errorRate: Double,
    val promptTokens: Long,
    val completionTokens: Long,
    val totalTokens: Long,
    val costUsd: Double,
    val avgLatencyMs: Double,
    val p50LatencyMs: Long,
    val p95LatencyMs: Long,
    val llmCalls: Int,
    val llmRetries: Int,
    val repeatedRequests: Int,
    val toolCalls: Int,
    val toolErrors: Int,
    val cacheHits: Int = 0,
    val cacheSavingsUsd: Double = 0.0,
)

@Serializable
data class MonitoringRunItem(
    val requestId: String,
    val conversationId: String? = null,
    val client: String,
    val model: String,
    val mode: String,
    val status: String,
    val errorCode: String? = null,
    val error: String? = null,
    val promptTokens: Int,
    val completionTokens: Int,
    val costUsd: Double,
    val latencyMs: Long,
    val toolCount: Int,
    val llmCalls: Int,
    val llmRetries: Int,
    val repeated: Boolean = false,
    val cacheHit: Boolean = false,
    val createdAt: String,
)

@Serializable
data class MonitoringTopResponse(
    val metric: String,
    val items: List<MonitoringRunItem>,
)

@Serializable
data class ToolUsageItem(
    val tool: String,
    val calls: Int,
    val errors: Int,
    val errorRate: Double,
    val avgDurationMs: Double,
    val maxDurationMs: Long,
)

@Serializable
data class MonitoringToolsResponse(
    val items: List<ToolUsageItem>,
)

@Serializable
data class ErrorBreakdownItem(
    val source: String,
    val status: String,
    val errorCode: String,
    val count: Int,
    val sampleRequestId: String? = null,
    val sampleMessage: String? = null,
)

@Serializable
data class MonitoringErrorsResponse(
    val items: List<ErrorBreakdownItem>,
)

@Serializable
data class MonitoringOverviewResponse(
    val period: String,
    val summary: MonitoringSummary,
    val topCost: List<MonitoringRunItem>,
    val topLatency: List<MonitoringRunItem>,
    val tools: List<ToolUsageItem>,
    val errors: List<ErrorBreakdownItem>,
    val generatedAt: String,
    val observerConfigured: Boolean = false,
    val observerOnline: Boolean = false,
)

@Serializable
data class ObserverAskRequest(
    val question: String,
    val period: String = "24h",
)

@Serializable
data class ObserverAskResponse(
    val answer: String,
    val toolsUsed: List<String> = emptyList(),
    val evidence: List<String> = emptyList(),
    val model: String = "mock",
    val mode: String = "mock",
    val period: String = "24h",
)


@Serializable
data class GraphNode(
    val id: String,
    val title: String,
    val tags: List<String> = emptyList(),
    val degree: Int = 0,
    val clusterTag: String? = null,
    val orphan: Boolean = false,
    val updatedAt: String = "",
)

@Serializable
data class GraphEdge(
    val sourceId: String,
    val targetId: String,
    val weight: Double,
    val reason: String = "",
    val sharedTags: List<String> = emptyList(),
    val sharedKeywords: List<String> = emptyList(),
    val similarity: Double = 0.0,
)

@Serializable
data class GraphResponse(
    val nodes: List<GraphNode> = emptyList(),
    val edges: List<GraphEdge> = emptyList(),
    val orphanIds: List<String> = emptyList(),
    val tags: List<String> = emptyList(),
    val tag: String? = null,
    val ragMode: String = "lexical",
    val generatedAt: String = "",
)

@Serializable
data class NoteLink(
    val noteId: String,
    val title: String,
    val weight: Double,
    val reason: String = "",
    val sharedTags: List<String> = emptyList(),
    val sharedKeywords: List<String> = emptyList(),
    val similarity: Double = 0.0,
    val snippet: String = "",
)

@Serializable
data class NoteLinksResponse(
    val noteId: String,
    val links: List<NoteLink> = emptyList(),
)

@Serializable
data class DemoSeedResponse(
    val added: Int,
    val total: Int,
)
