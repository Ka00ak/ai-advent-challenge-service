package com.example.day31.shared

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals

class ModelsTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun helloRoundTrip() {
        val original = HelloResponse(
            reply = "Привет",
            model = "mock",
            mode = "mock",
            promptTokens = 3,
            completionTokens = 5,
            latencyMs = 12,
        )
        val encoded = json.encodeToString(HelloResponse.serializer(), original)
        val decoded = json.decodeFromString(HelloResponse.serializer(), encoded)
        assertEquals(original, decoded)
    }
}
