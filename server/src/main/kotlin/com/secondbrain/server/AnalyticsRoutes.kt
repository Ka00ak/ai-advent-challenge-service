package com.secondbrain.server

import com.secondbrain.server.config.AppConfig
import com.secondbrain.server.storage.AnalyticsStore
import com.secondbrain.shared.ApiError
import com.secondbrain.shared.ApiRoutes
import com.secondbrain.shared.MonitoringErrorsResponse
import com.secondbrain.shared.MonitoringOverviewResponse
import com.secondbrain.shared.MonitoringToolsResponse
import com.secondbrain.shared.MonitoringTopResponse
import com.secondbrain.shared.ObserverAskRequest
import com.secondbrain.shared.ObserverAskResponse
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.log
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

data class PeriodRange(val from: Instant, val to: Instant, val label: String)

fun resolvePeriod(
    period: String?,
    fromRaw: String? = null,
    toRaw: String? = null,
): PeriodRange {
    val to = parseInstantOrDate(toRaw, endOfDay = true) ?: Instant.now()
    val from = parseInstantOrDate(fromRaw, endOfDay = false)
        ?: when (period?.lowercase()) {
            "15m" -> to.minus(15, ChronoUnit.MINUTES)
            "1h" -> to.minus(1, ChronoUnit.HOURS)
            "6h" -> to.minus(6, ChronoUnit.HOURS)
            "7d" -> to.minus(7, ChronoUnit.DAYS)
            "30d" -> to.minus(30, ChronoUnit.DAYS)
            else -> to.minus(24, ChronoUnit.HOURS)
        }
    return PeriodRange(from, to, period ?: "24h")
}

private fun parseInstantOrDate(raw: String?, endOfDay: Boolean): Instant? {
    val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return runCatching { Instant.parse(value) }.getOrNull()
        ?: runCatching {
            val date = LocalDate.parse(value)
            val base = if (endOfDay) date.plusDays(1) else date
            base.atStartOfDay(ZoneOffset.UTC).toInstant()
        }.getOrNull()
}

fun Route.metricsRoutes(metricsProvider: () -> String) {
    get("/metrics") {
        call.respondText(
            text = metricsProvider(),
            contentType = io.ktor.http.ContentType.parse("text/plain; version=0.0.4; charset=utf-8"),
        )
    }
}

fun Route.internalAnalyticsRoutes(analytics: AnalyticsStore, internalToken: String) {
    route("/internal/analytics") {
        get("/summary") {
            if (!call.authorizeInternal(internalToken)) return@get
            val range = call.periodRange()
            call.respond(analytics.summary(range.from, range.to))
        }
        get("/top") {
            if (!call.authorizeInternal(internalToken)) return@get
            val range = call.periodRange()
            val metric = call.request.queryParameters["metric"] ?: "cost"
            val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: 10
            call.respond(
                MonitoringTopResponse(
                    metric = metric,
                    items = analytics.top(range.from, range.to, metric, limit),
                ),
            )
        }
        get("/tools") {
            if (!call.authorizeInternal(internalToken)) return@get
            val range = call.periodRange()
            call.respond(MonitoringToolsResponse(analytics.tools(range.from, range.to)))
        }
        get("/errors") {
            if (!call.authorizeInternal(internalToken)) return@get
            val range = call.periodRange()
            call.respond(MonitoringErrorsResponse(analytics.errors(range.from, range.to)))
        }
        get("/runs/{requestId}") {
            if (!call.authorizeInternal(internalToken)) return@get
            val requestId = call.parameters["requestId"].orEmpty()
            val details = analytics.runDetails(requestId)
            if (details == null) {
                call.respond(HttpStatusCode.NotFound, ApiError("run_not_found", "Запрос не найден: $requestId"))
            } else {
                call.respond(details)
            }
        }
        get("/budget") {
            if (!call.authorizeInternal(internalToken)) return@get
            val range = call.periodRange()
            call.respond(analytics.summary(range.from, range.to))
        }
    }
}

private suspend fun ApplicationCall.authorizeInternal(token: String): Boolean {
    if (token.isBlank()) return true
    val provided = request.headers["X-Internal-Token"]
        ?: request.headers[HttpHeaders.Authorization]
            ?.removePrefix("Bearer ")
            ?.trim()
    if (provided != token) {
        respond(HttpStatusCode.Unauthorized, ApiError("unauthorized", "Неверный внутренний токен"))
        return false
    }
    return true
}

private fun ApplicationCall.periodRange(): PeriodRange {
    val params = request.queryParameters
    return resolvePeriod(params["period"], params["from"], params["to"])
}

fun Route.monitoringRoutes(analytics: AnalyticsStore, config: AppConfig) {
    val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }
    val proxyClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofMillis(500))
        .build()

    get(ApiRoutes.MONITORING_OVERVIEW) {
        val range = resolvePeriod(
            call.request.queryParameters["period"],
            call.request.queryParameters["from"],
            call.request.queryParameters["to"],
        )
        val summary = analytics.summary(range.from, range.to)
        val observerConfigured = config.observerUrl.isNotBlank()
        val observerOnline = if (observerConfigured) {
            withContext(Dispatchers.IO) { checkObserverOnline(proxyClient, config.observerUrl) }
        } else {
            false
        }
        call.respond(
            MonitoringOverviewResponse(
                period = range.label,
                summary = summary,
                topCost = analytics.top(range.from, range.to, "cost", 5),
                topLatency = analytics.top(range.from, range.to, "latency", 5),
                tools = analytics.tools(range.from, range.to),
                errors = analytics.errors(range.from, range.to),
                generatedAt = Instant.now().toString(),
                observerConfigured = observerConfigured,
                observerOnline = observerOnline,
            ),
        )
    }

    post(ApiRoutes.MONITORING_ASK) {
        val request = call.receive<ObserverAskRequest>()
        if (request.question.isBlank()) {
            call.respond(HttpStatusCode.BadRequest, ApiError("empty_question", "Поле question не должно быть пустым"))
            return@post
        }
        if (config.observerUrl.isBlank()) {
            call.respond(
                HttpStatusCode.ServiceUnavailable,
                ApiError(
                    "observer_unavailable",
                    "Агент-наблюдатель не настроен. Запустите observer или задайте OBSERVER_URL.",
                ),
            )
            return@post
        }
        try {
            val response = withContext(Dispatchers.IO) {
                val body = json.encodeToString(request)
                val httpRequest = HttpRequest.newBuilder(URI.create("${config.observerUrl}/ask"))
                    .timeout(Duration.ofSeconds(60))
                    .header("Content-Type", "application/json")
                    .apply {
                        if (config.internalApiToken.isNotBlank()) {
                            header("X-Internal-Token", config.internalApiToken)
                        }
                    }
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build()
                proxyClient.send(httpRequest, HttpResponse.BodyHandlers.ofString())
            }
            if (response.statusCode() !in 200..299) {
                call.application.log.warn("Observer error HTTP {}: {}", response.statusCode(), response.body().take(300))
                call.respond(
                    HttpStatusCode.BadGateway,
                    ApiError("observer_error", "Наблюдатель ответил HTTP ${response.statusCode()}"),
                )
            } else {
                call.respond(json.decodeFromString(ObserverAskResponse.serializer(), response.body()))
            }
        } catch (e: Exception) {
            call.application.log.warn("Observer request failed: {}", e.message)
            call.respond(
                HttpStatusCode.BadGateway,
                ApiError("observer_unavailable", "Не удалось связаться с наблюдателем: ${e.message}"),
            )
        }
    }
}

private fun checkObserverOnline(client: HttpClient, observerUrl: String): Boolean = runCatching {
    val request = HttpRequest.newBuilder(URI.create("$observerUrl/healthz"))
        .timeout(Duration.ofMillis(400))
        .GET()
        .build()
    val response = client.send(request, HttpResponse.BodyHandlers.ofString())
    response.statusCode() in 200..299
}.getOrDefault(false)
