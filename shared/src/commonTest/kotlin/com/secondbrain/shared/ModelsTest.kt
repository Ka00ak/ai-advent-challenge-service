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
}
