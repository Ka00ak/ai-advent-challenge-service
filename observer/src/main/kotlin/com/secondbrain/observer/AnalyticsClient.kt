package com.secondbrain.observer

import com.secondbrain.shared.ErrorBreakdownItem
import com.secondbrain.shared.MonitoringErrorsResponse
import com.secondbrain.shared.MonitoringRunItem
import com.secondbrain.shared.MonitoringSummary
import com.secondbrain.shared.MonitoringToolsResponse
import com.secondbrain.shared.MonitoringTopResponse
import com.secondbrain.shared.ToolUsageItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant

class AnalyticsClient(
    private val baseUrl: String,
    private val internalToken: String,
) : AnalyticsApi {
    private val client: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(5))
        .build()

    override suspend fun summary(from: Instant, to: Instant): MonitoringSummary =
        get("/internal/analytics/summary?from=${enc(from.toString())}&to=${enc(to.toString())}")

    override suspend fun top(
        from: Instant,
        to: Instant,
        metric: String,
        limit: Int,
    ): List<MonitoringRunItem> {
        val response: MonitoringTopResponse = get(
            "/internal/analytics/top?metric=${enc(metric)}&limit=$limit" +
                "&from=${enc(from.toString())}&to=${enc(to.toString())}",
        )
        return response.items
    }

    override suspend fun tools(from: Instant, to: Instant): List<ToolUsageItem> {
        val response: MonitoringToolsResponse = get(
            "/internal/analytics/tools?from=${enc(from.toString())}&to=${enc(to.toString())}",
        )
        return response.items
    }

    override suspend fun errors(from: Instant, to: Instant): List<ErrorBreakdownItem> {
        val response: MonitoringErrorsResponse = get(
            "/internal/analytics/errors?from=${enc(from.toString())}&to=${enc(to.toString())}",
        )
        return response.items
    }

    suspend fun rawRun(requestId: String): String = getRaw("/internal/analytics/runs/${enc(requestId)}")

    private suspend inline fun <reified T> get(path: String): T {
        val body = getRaw(path)
        return runCatching { observerJson.decodeFromString<T>(body) }
            .getOrElse { throw ObserverApiException("Некорректный ответ analytics API: ${it.message}") }
    }

    private suspend fun getRaw(path: String): String = withContext(Dispatchers.IO) {
        try {
            val builder = HttpRequest.newBuilder(URI.create(baseUrl.trimEnd('/') + path))
                .timeout(Duration.ofSeconds(15))
                .GET()
            if (internalToken.isNotBlank()) builder.header("X-Internal-Token", internalToken)
            val response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString())
            if (response.statusCode() !in 200..299) {
                throw ObserverApiException("Analytics API HTTP ${response.statusCode()}: ${response.body().take(200)}")
            }
            response.body()
        } catch (e: ObserverApiException) {
            throw e
        } catch (e: Exception) {
            throw ObserverApiException("Analytics API недоступен: ${e.message}")
        }
    }

    private fun enc(value: String): String = URLEncoder.encode(value, Charsets.UTF_8)
}
