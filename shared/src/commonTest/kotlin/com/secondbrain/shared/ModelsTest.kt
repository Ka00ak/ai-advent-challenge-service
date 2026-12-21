package com.secondbrain.shared

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals

class ModelsTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun noteRoundTrip() {
        val original = Note(
            id = "n-1",
            title = "Идея",
            body = "Записать мысль",
            tags = listOf("идеи"),
            createdAt = "2026-01-01T10:00:00Z",
            updatedAt = "2026-01-01T10:00:00Z",
        )
        val encoded = json.encodeToString(Note.serializer(), original)
        val decoded = json.decodeFromString(Note.serializer(), encoded)
        assertEquals(original, decoded)
    }

    @Test
    fun aiAskRoundTrip() {
        val original = AiAskResponse(
            answer = "Ответ",
            model = "mock",
            mode = "mock",
            promptTokens = 3,
            completionTokens = 5,
            latencyMs = 12,
            contextNotes = 2,
        )
        val encoded = json.encodeToString(AiAskResponse.serializer(), original)
        val decoded = json.decodeFromString(AiAskResponse.serializer(), encoded)
        assertEquals(original, decoded)
    }

    @Test
    fun aiChatRoundTrip() {
        val original = AiChatResponse(
            conversationId = "conv-1",
            answer = "Нужно подтверждение",
            model = "mock",
            mode = "mock",
            toolCalls = listOf(
                ToolCallInfo(
                    id = "call-1",
                    tool = "create_note",
                    argumentsSummary = """{"title":"Итог"}""",
                    status = "pending_confirmation",
                    resultSummary = "Ожидает подтверждения",
                ),
            ),
            pendingAction = PendingAction(
                id = "act-1",
                tool = "create_note",
                summary = "Создать заметку «Итог»",
                arguments = """{"title":"Итог","body":"","tags":[]}""",
                expiresAt = "2026-01-01T10:10:00Z",
            ),
            pendingActions = listOf(
                PendingAction(
                    id = "act-1",
                    tool = "create_note",
                    summary = "Создать заметку «Итог»",
                    arguments = """{"title":"Итог","body":"","tags":[]}""",
                    expiresAt = "2026-01-01T10:10:00Z",
                ),
            ),
            sources = listOf(
                SourceRef(noteId = "n-1", title = "Идея", snippet = "Записать мысль", score = 2.5),
            ),
            promptTokens = 10,
            completionTokens = 5,
            latencyMs = 42,
            contextNotes = 1,
            ragMode = "lexical",
            ragQuery = "Что у меня про идею?",
        )
        val encoded = json.encodeToString(AiChatResponse.serializer(), original)
        val decoded = json.decodeFromString(AiChatResponse.serializer(), encoded)
        assertEquals(original, decoded)
        assertEquals("/api/ai/actions/act-1/confirm", ApiRoutes.confirmAction("act-1"))
        assertEquals("/api/ai/actions/act-1/cancel", ApiRoutes.cancelAction("act-1"))
        assertEquals("/api/notes/n-1/links", ApiRoutes.noteLinks("n-1"))
        assertEquals("/api/graph", ApiRoutes.GRAPH)
    }

    @Test
    fun graphRoundTrip() {
        val original = GraphResponse(
            nodes = listOf(
                GraphNode(
                    id = "n-1",
                    title = "Идея",
                    tags = listOf("идеи", "работа"),
                    degree = 1,
                    clusterTag = "идеи",
                ),
            ),
            edges = listOf(
                GraphEdge(
                    sourceId = "n-1",
                    targetId = "n-2",
                    weight = 0.5,
                    reason = "Общие теги: #работа",
                    sharedTags = listOf("работа"),
                    sharedKeywords = listOf("проект"),
                    similarity = 0.3,
                ),
            ),
            orphanIds = emptyList(),
            tags = listOf("идеи", "работа"),
            ragMode = "lexical",
            generatedAt = "2026-01-01T10:00:00Z",
        )
        val encoded = json.encodeToString(GraphResponse.serializer(), original)
        val decoded = json.decodeFromString(GraphResponse.serializer(), encoded)
        assertEquals(original, decoded)
    }
}
