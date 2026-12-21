package com.secondbrain.observer

import com.secondbrain.shared.ErrorBreakdownItem
import com.secondbrain.shared.MonitoringRunItem
import com.secondbrain.shared.MonitoringSummary
import com.secondbrain.shared.ToolUsageItem
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import kotlin.math.roundToInt

data class ObserverToolSpec(
    val name: String,
    val description: String,
    val parameters: JsonObject,
)

data class ObserverToolOutcome(
    val ok: Boolean,
    val summary: String,
    val data: JsonElement? = null,
    val errorCode: String? = null,
    val errorMessage: String? = null,
) {
    fun toLlmContent(): String {
        val obj = if (ok) {
            buildJsonObject {
                put("ok", true)
                put("summary", summary)
                data?.let { put("data", it) }
            }
        } else {
            buildJsonObject {
                put("ok", false)
                put("summary", summary)
                put(
                    "error",
                    buildJsonObject {
                        put("code", errorCode ?: "tool_error")
                        put("message", errorMessage ?: summary)
                    },
                )
            }
        }
        return observerJson.encodeToString(JsonObject.serializer(), obj)
    }
}

class ObserverTools(
    private val analytics: AnalyticsApi,
    private val prometheus: PrometheusApi,
    private val config: ObserverConfig,
    private val clock: () -> Instant = { Instant.now() },
) {
    val definitions: List<ObserverToolSpec> = listOf(
        ObserverToolSpec(
            name = "metrics_summary",
            description = "Агрегаты по AI-запросам за период: количество, доля ошибок, стоимость, токены, латентность, ретраи, повторы, вызовы инструментов. Период: period=15m|1h|6h|24h|7d|30d или from/to в ISO-8601.",
            parameters = schema(
                "period" to stringProp("Относительный период: 15m, 1h, 6h, 24h, 7d, 30d (по умолчанию 24h)"),
                "from" to stringProp("Начало периода ISO-8601 (необязательно)"),
                "to" to stringProp("Конец периода ISO-8601 (необязательно)"),
            ),
        ),
        ObserverToolSpec(
            name = "top_requests",
            description = "Самые дорогие, медленные или токеноёмкие запросы за период.",
            parameters = schema(
                "metric" to stringProp("cost | latency | tokens (по умолчанию cost)"),
                "period" to stringProp("Период: 15m, 1h, 6h, 24h, 7d, 30d"),
                "from" to stringProp("Начало периода ISO-8601"),
                "to" to stringProp("Конец периода ISO-8601"),
                "limit" to intProp("Сколько запросов вернуть, 1..10"),
            ),
        ),
        ObserverToolSpec(
            name = "tool_usage",
            description = "Статистика вызовов инструментов агента: количество, ошибки, средняя и максимальная длительность.",
            parameters = schema(
                "period" to stringProp("Период: 15m, 1h, 6h, 24h, 7d, 30d"),
                "from" to stringProp("Начало периода ISO-8601"),
                "to" to stringProp("Конец периода ISO-8601"),
            ),
        ),
        ObserverToolSpec(
            name = "errors_breakdown",
            description = "Ошибки за период в разбивке по статусу, error_code и инструментам, с примерами request_id.",
            parameters = schema(
                "period" to stringProp("Период: 15m, 1h, 6h, 24h, 7d, 30d"),
                "from" to stringProp("Начало периода ISO-8601"),
                "to" to stringProp("Конец периода ISO-8601"),
            ),
        ),
        ObserverToolSpec(
            name = "prometheus_query",
            description = "Мгновенный PromQL-запрос к Prometheus HTTP API (/api/v1/query). Используй для проверки up, rate(), counter'ов.",
            parameters = schema(
                "query" to stringProp("PromQL-выражение"),
                "time" to stringProp("Момент времени ISO-8601 (необязательно)"),
                required = listOf("query"),
            ),
        ),
        ObserverToolSpec(
            name = "prometheus_range",
            description = "Range-запрос к Prometheus HTTP API (/api/v1/query_range) за интервал.",
            parameters = schema(
                "query" to stringProp("PromQL-выражение"),
                "start" to stringProp("Начало ISO-8601"),
                "end" to stringProp("Конец ISO-8601"),
                "step" to stringProp("Шаг, например 60s (по умолчанию 60s)"),
                required = listOf("query", "start", "end"),
            ),
        ),
        ObserverToolSpec(
            name = "budget_status",
            description = "Расход за сегодня против дневного бюджета DAILY_BUDGET_USD.",
            parameters = schema(),
        ),
    )

    suspend fun execute(name: String, argumentsJson: String): ObserverToolOutcome {
        val args = runCatching { observerJson.parseToJsonElement(argumentsJson).jsonObject }
            .getOrElse { return failure("invalid_arguments", "Аргументы должны быть JSON-объектом") }
        return try {
            when (name) {
                "metrics_summary" -> metricsSummary(args)
                "top_requests" -> topRequests(args)
                "tool_usage" -> toolUsage(args)
                "errors_breakdown" -> errorsBreakdown(args)
                "prometheus_query" -> prometheusQuery(args)
                "prometheus_range" -> prometheusRange(args)
                "budget_status" -> budgetStatus()
                else -> failure("unknown_tool", "Неизвестный инструмент: $name")
            }
        } catch (e: ObserverApiException) {
            failure("metrics_unavailable", e.message ?: "Analytics API недоступен")
        } catch (e: Exception) {
            failure("tool_error", e.message ?: "Ошибка выполнения инструмента")
        }
    }

    private suspend fun metricsSummary(args: JsonObject): ObserverToolOutcome {
        val (from, to) = range(args)
        val summary = analytics.summary(from, to)
        val summaryText = formatSummary(from, to, summary)
        return ObserverToolOutcome(
            ok = true,
            summary = summaryText,
            data = observerJson.encodeToJsonElement(MonitoringSummary.serializer(), summary),
        )
    }

    private suspend fun topRequests(args: JsonObject): ObserverToolOutcome {
        val (from, to) = range(args)
        val metric = args.string("metric")?.lowercase()?.takeIf { it in setOf("cost", "latency", "tokens") } ?: "cost"
        val limit = (args.int("limit") ?: 5).coerceIn(1, 10)
        val items = analytics.top(from, to, metric, limit)
        val summary = if (items.isEmpty()) {
            "За период ${from}..${to} запросов нет."
        } else {
            val lines = items.joinToString("; ") { item ->
                "request=${item.requestId.take(8)} model=${item.model} cost=\$${fmtUsd(item.costUsd)} " +
                    "latency=${item.latencyMs}ms tokens=${item.promptTokens + item.completionTokens} " +
                    "status=${item.status}${item.errorCode?.let { " error_code=$it" } ?: ""}"
            }
            "Топ запросов по $metric ($from..$to): $lines"
        }
        return ObserverToolOutcome(
            ok = true,
            summary = summary,
            data = observerJson.encodeToJsonElement(ListSerializer(MonitoringRunItem.serializer()), items),
        )
    }

    private suspend fun toolUsage(args: JsonObject): ObserverToolOutcome {
        val (from, to) = range(args)
        val items = analytics.tools(from, to)
        val summary = if (items.isEmpty()) {
            "За период инструменты не вызывались."
        } else {
            items.joinToString("; ") { item ->
                "${item.tool}: вызовов=${item.calls}, ошибок=${item.errors}, " +
                    "средняя=${fmtMs(item.avgDurationMs)}, макс=${item.maxDurationMs}ms"
            }
        }
        return ObserverToolOutcome(
            ok = true,
            summary = "Инструменты ($from..$to): $summary",
            data = observerJson.encodeToJsonElement(ListSerializer(ToolUsageItem.serializer()), items),
        )
    }

    private suspend fun errorsBreakdown(args: JsonObject): ObserverToolOutcome {
        val (from, to) = range(args)
        val items = analytics.errors(from, to)
        val summary = if (items.isEmpty()) {
            "Ошибок за период нет."
        } else {
            items.joinToString("; ") { item ->
                "${item.source} status=${item.status} error_code=${item.errorCode} count=${item.count}" +
                    (item.sampleRequestId?.let { " sample_request=${it.take(8)}" } ?: "")
            }
        }
        return ObserverToolOutcome(
            ok = true,
            summary = "Ошибки ($from..$to): $summary",
            data = observerJson.encodeToJsonElement(ListSerializer(ErrorBreakdownItem.serializer()), items),
        )
    }

    private suspend fun prometheusQuery(args: JsonObject): ObserverToolOutcome {
        val query = args.string("query")?.takeIf { it.isNotBlank() }
            ?: return failure("invalid_arguments", "Не указан query")
        val time = args.string("time")?.let { runCatching { Instant.parse(it) }.getOrNull() }
        val result = prometheus.query(query, time)
        if (!result.ok) return failure("prometheus_error", result.error ?: "Ошибка Prometheus")
        val snippet = observerJson.encodeToString(JsonElement.serializer(), result.data ?: JsonNull).take(700)
        return ObserverToolOutcome(
            ok = true,
            summary = "PromQL `$query` → $snippet",
            data = result.data,
        )
    }

    private suspend fun prometheusRange(args: JsonObject): ObserverToolOutcome {
        val query = args.string("query")?.takeIf { it.isNotBlank() }
            ?: return failure("invalid_arguments", "Не указан query")
        val start = args.string("start")?.let { runCatching { Instant.parse(it) }.getOrNull() }
            ?: return failure("invalid_arguments", "Некорректный start (нужен ISO-8601)")
        val end = args.string("end")?.let { runCatching { Instant.parse(it) }.getOrNull() }
            ?: return failure("invalid_arguments", "Некорректный end (нужен ISO-8601)")
        val step = args.string("step") ?: "60s"
        val result = prometheus.queryRange(query, start, end, step)
        if (!result.ok) return failure("prometheus_error", result.error ?: "Ошибка Prometheus")
        val snippet = observerJson.encodeToString(JsonElement.serializer(), result.data ?: JsonNull).take(700)
        return ObserverToolOutcome(
            ok = true,
            summary = "PromQL range `$query` ($start..$end, step=$step) → $snippet",
            data = result.data,
        )
    }

    private suspend fun budgetStatus(): ObserverToolOutcome {
        val zone = config.zone
        val now = clock()
        val startOfDay = LocalDate.ofInstant(now, zone).atStartOfDay(zone).toInstant()
        val summary = analytics.summary(startOfDay, now)
        val percent = if (config.dailyBudgetUsd <= 0.0) {
            if (summary.costUsd > 0) 100.0 else 0.0
        } else {
            summary.costUsd / config.dailyBudgetUsd * 100.0
        }
        val exceeded = config.dailyBudgetUsd >= 0.0 && summary.costUsd > config.dailyBudgetUsd
        val data = buildJsonObject {
            put("costUsdToday", summary.costUsd)
            put("budgetUsd", config.dailyBudgetUsd)
            put("usedPercent", (percent * 100).roundToInt() / 100.0)
            put("exceeded", exceeded)
            put("requestsToday", summary.requests)
            put("errorsToday", summary.errorRequests + summary.degradedRequests)
            put("from", startOfDay.toString())
            put("to", now.toString())
        }
        return ObserverToolOutcome(
            ok = true,
            summary = "Бюджет за сегодня (${startOfDay}..$now): \$${fmtUsd(summary.costUsd)} из " +
                "\$${fmtUsd(config.dailyBudgetUsd)} (${fmtPercent(percent)}), " +
                if (exceeded) "БЮДЖЕТ ПРЕВЫШЕН" else "в пределах бюджета",
            data = data,
        )
    }

    private fun range(args: JsonObject): Pair<Instant, Instant> {
        val now = clock()
        val to = args.string("to")?.let { parseInstant(it) } ?: now
        val from = args.string("from")?.let { parseInstant(it) }
            ?: when (args.string("period")?.lowercase()) {
                "15m" -> to.minus(15, ChronoUnit.MINUTES)
                "1h" -> to.minus(1, ChronoUnit.HOURS)
                "6h" -> to.minus(6, ChronoUnit.HOURS)
                "7d" -> to.minus(7, ChronoUnit.DAYS)
                "30d" -> to.minus(30, ChronoUnit.DAYS)
                else -> to.minus(24, ChronoUnit.HOURS)
            }
        if (!from.isBefore(to)) throw IllegalArgumentException("from должен быть раньше to")
        return from to to
    }

    private fun parseInstant(raw: String): Instant =
        runCatching { Instant.parse(raw.trim()) }.getOrElse {
            runCatching { LocalDate.parse(raw.trim()).atStartOfDay(ZoneOffset.UTC).toInstant() }
                .getOrElse { throw IllegalArgumentException("Некорректная дата/время: $raw") }
        }

    private fun formatSummary(from: Instant, to: Instant, s: MonitoringSummary): String =
        "Период $from..$to: запросов=${s.requests} (ok=${s.okRequests}, degraded=${s.degradedRequests}, " +
            "error=${s.errorRequests}), доля_ошибок=${fmtPercent(s.errorRate * 100)} " +
            "(error+degraded=${s.errorRequests + s.degradedRequests}), стоимость=\$${fmtUsd(s.costUsd)}, " +
            "токены=${s.promptTokens}+${s.completionTokens}=${s.totalTokens}, " +
            "латентность_avg=${s.avgLatencyMs.roundToInt()}ms p50=${s.p50LatencyMs}ms p95=${s.p95LatencyMs}ms, " +
            "llm_вызовов=${s.llmCalls}, ретраев=${s.llmRetries}, повторных=${s.repeatedRequests}, " +
            "кэш_хитов=${s.cacheHits}, экономия_кэша=\$${fmtUsd(s.cacheSavingsUsd)}, " +
            "tool_вызовов=${s.toolCalls}, tool_ошибок=${s.toolErrors}"

    private fun failure(code: String, message: String): ObserverToolOutcome =
        ObserverToolOutcome(false, "Ошибка: $message", errorCode = code, errorMessage = message)

    private fun JsonObject.string(key: String): String? =
        this[key]?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull

    private fun JsonObject.int(key: String): Int? =
        this[key]?.takeIf { it !is JsonNull }?.jsonPrimitive?.intOrNull

    private fun schema(vararg properties: Pair<String, JsonObject>, required: List<String> = emptyList()): JsonObject =
        buildJsonObject {
            put("type", "object")
            put("properties", buildJsonObject { properties.forEach { (name, prop) -> put(name, prop) } })
            if (required.isNotEmpty()) {
                put("required", buildJsonArray { required.forEach { add(JsonPrimitive(it)) } })
            }
        }

    private fun stringProp(description: String) = buildJsonObject {
        put("type", "string")
        put("description", description)
    }

    private fun intProp(description: String) = buildJsonObject {
        put("type", "integer")
        put("description", description)
    }

    companion object {
        fun fmtUsd(value: Double): String {
            if (value == 0.0) return "0.00"
            if (value < 0.01) return String.format(java.util.Locale.ROOT, "%.6f", value)
            return String.format(java.util.Locale.ROOT, "%.4f", value)
        }

        fun fmtPercent(value: Double): String =
            String.format(java.util.Locale.ROOT, "%.1f%%", value)

        fun fmtMs(value: Double): String = "${value.roundToInt()}ms"
    }
}
