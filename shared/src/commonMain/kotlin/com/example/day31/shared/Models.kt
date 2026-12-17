package com.example.day31.shared

import kotlinx.serialization.Serializable

object ApiRoutes {
    const val HEALTH = "/api/health"
    const val AI_HELLO = "/api/ai/hello"
}

@Serializable
data class HealthResponse(
    val status: String,
    val service: String,
    val aiMode: String,
    val time: String,
)

@Serializable
data class HelloRequest(
    val prompt: String,
    val client: String,
)

@Serializable
data class HelloResponse(
    val reply: String,
    val model: String,
    val mode: String,
    val promptTokens: Int,
    val completionTokens: Int,
    val latencyMs: Long,
)

@Serializable
data class ApiError(
    val code: String,
    val message: String,
)
