package com.secondbrain.observer

import kotlinx.serialization.json.Json

val observerJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
}

class ObserverApiException(message: String) : RuntimeException(message)

data class PrometheusResult(
    val ok: Boolean,
    val data: kotlinx.serialization.json.JsonElement? = null,
    val error: String? = null,
    val raw: kotlinx.serialization.json.JsonElement? = null,
)

interface AnalyticsApi {
    suspend fun summary(from: java.time.Instant, to: java.time.Instant): com.secondbrain.shared.MonitoringSummary
    suspend fun top(
        from: java.time.Instant,
        to: java.time.Instant,
        metric: String,
        limit: Int = 10,
    ): List<com.secondbrain.shared.MonitoringRunItem>
    suspend fun tools(from: java.time.Instant, to: java.time.Instant): List<com.secondbrain.shared.ToolUsageItem>
    suspend fun errors(from: java.time.Instant, to: java.time.Instant): List<com.secondbrain.shared.ErrorBreakdownItem>
}

interface PrometheusApi {
    suspend fun query(query: String, time: java.time.Instant? = null): PrometheusResult
    suspend fun queryRange(
        query: String,
        start: java.time.Instant,
        end: java.time.Instant,
        step: String,
    ): PrometheusResult
}

interface MessageSender {
    suspend fun send(text: String)
}
