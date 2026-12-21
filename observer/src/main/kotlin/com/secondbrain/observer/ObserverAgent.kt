package com.secondbrain.observer

import com.secondbrain.shared.MonitoringSummary
import com.secondbrain.shared.ObserverAskResponse
import kotlinx.serialization.json.JsonObject
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * Агент-наблюдатель: отвечает только на основе метрик, полученных через инструменты.
 * В live-режиме — LLM tool-loop; в mock-режиме — детерминированный разбор метрик.
 */
class ObserverAgent(
    private val config: ObserverConfig,
    private val tools: ObserverTools,
    private val llm: ObserverLlmClient? = if (config.llmApiKey.isNotBlank()) ObserverLlmClient(config) else null,
    private val clock: () -> Instant = { Instant.now() },
) {
    suspend fun ask(question: String, period: String = "24h"): ObserverAskResponse {
        val normalizedPeriod = normalizePeriod(period)
        if (llm != null) {
            try {
                return liveAsk(question, normalizedPeriod)
            } catch (e: Exception) {
                val fallback = deterministicAsk(question, normalizedPeriod)
                return fallback.copy(
                    answer = "⚠️ LLM наблюдателя недоступен (${e.message}), ответ построен напрямую по метрикам.\n\n" +
                        fallback.answer,
                    mode = "fallback",
                )
            }
        }
        return deterministicAsk(question, normalizedPeriod)
    }

    private suspend fun liveAsk(question: String, period: String): ObserverAskResponse {
        val messages = mutableListOf(
            ObserverLlmMessage(
                role = "system",
                content = buildString {
                    appendLine("Ты — агент-наблюдатель сервиса «Второй мозг». Отвечай по-русски, кратко и по делу.")
                    appendLine("Текущее время: ${clock()}. Период по умолчанию: $period.")
                    appendLine("ПРАВИЛА:")
                    appendLine("1. Для любого утверждения о состоянии сервиса сначала вызови инструменты метрик.")
                    appendLine("2. Не выдумывай числа, причины и коды ошибок. Опирайся только на результаты инструментов.")
                    appendLine("3. В ответе укажи период, ключевые числа, error_code/инструмент/модель, если они есть.")
                    appendLine("4. Если метрик недостаточно или API недоступен — прямо скажи «недостаточно данных», не гадай.")
                    appendLine("5. Для проверки счётчиков/up можно использовать prometheus_query.")
                },
            ),
            ObserverLlmMessage(role = "user", content = question),
        )
        val toolsUsed = mutableListOf<String>()
        val evidence = mutableListOf<String>()
        val specs = tools.definitions

        for (step in 0 until 6) {
            val response = llm!!.complete(messages, specs)
            if (response.toolCalls.isEmpty()) {
                val answer = response.content.ifBlank {
                    "Не удалось сформулировать ответ по метрикам. Уточните вопрос."
                }
                return ObserverAskResponse(
                    answer = answer,
                    toolsUsed = toolsUsed.distinct(),
                    evidence = evidence,
                    model = response.model,
                    mode = "live",
                    period = period,
                )
            }
            // Провайдеры могут вернуть 422, если отправить обратно невалидный JSON в аргументах tool call.
            val sanitizedCalls = response.toolCalls.map { call ->
                call.copy(arguments = sanitizeToolCallArguments(call.arguments))
            }
            messages += ObserverLlmMessage(
                role = "assistant",
                content = response.content,
                toolCalls = sanitizedCalls,
            )
            for (call in response.toolCalls) {
                val outcome = tools.execute(call.name, call.arguments)
                toolsUsed += call.name
                evidence += "${call.name}: ${outcome.summary.take(700)}"
                messages += ObserverLlmMessage(
                    role = "tool",
                    content = outcome.toLlmContent(),
                    toolCallId = call.id,
                    name = call.name,
                )
            }
        }
        val fallback = deterministicAsk(question, period)
        return fallback.copy(
            answer = "⚠️ LLM не завершил анализ за 6 шагов, ответ построен напрямую по метрикам.\n\n" + fallback.answer,
            toolsUsed = (toolsUsed + fallback.toolsUsed).distinct(),
            evidence = (evidence + fallback.evidence),
            mode = "fallback",
        )
    }

    private suspend fun deterministicAsk(question: String, period: String): ObserverAskResponse {
        val selectedPeriod = periodFromQuestion(question, period)
        val now = clock()
        val from = fromPeriod(now, selectedPeriod)
        val toolsUsed = mutableListOf<String>()
        val evidence = mutableListOf<String>()

        val summaryOutcome = tools.execute("metrics_summary", """{"period":"$selectedPeriod"}""")
        toolsUsed += "metrics_summary"
        evidence += "metrics_summary: ${summaryOutcome.summary.take(700)}"

        if (!summaryOutcome.ok || summaryOutcome.data == null) {
            // Fallback на Prometheus API: проверяем up и ошибки напрямую.
            val promUp = tools.execute("prometheus_query", """{"query":"up{job=\"app\"}"}""")
            toolsUsed += "prometheus_query"
            evidence += "prometheus_query(up): ${promUp.summary.take(500)}"
            val errRate = tools.execute(
                "prometheus_query",
                """{"query":"sum(rate(ai_requests_total{status=~\"error|degraded\"}[${config.alertWindowMinutes}m]))"}""",
            )
            toolsUsed += "prometheus_query"
            evidence += "prometheus_query(errors): ${errRate.summary.take(500)}"
            val answer = buildString {
                appendLine("Недостаточно данных в analytics API: ${summaryOutcome.errorMessage ?: summaryOutcome.summary}.")
                appendLine("Проверка через Prometheus API:")
                appendLine("- up{job=\"app\"}: ${if (promUp.ok) promUp.summary.take(300) else promUp.summary}")
                appendLine("- rate ошибок за ${config.alertWindowMinutes} мин: ${if (errRate.ok) errRate.summary.take(300) else errRate.summary}")
                append("Вывод: диагностировать причину по доступным метрикам нельзя, нужна проверка контейнера app/Prometheus.")
            }
            return ObserverAskResponse(
                answer = answer,
                toolsUsed = toolsUsed.distinct(),
                evidence = evidence,
                model = "mock",
                mode = "mock",
                period = selectedPeriod,
            )
        }

        val summary = observerJson.decodeFromJsonElement(
            MonitoringSummary.serializer(),
            summaryOutcome.data,
        )

        val errorsOutcome = tools.execute("errors_breakdown", """{"period":"$selectedPeriod"}""")
        toolsUsed += "errors_breakdown"
        evidence += "errors_breakdown: ${errorsOutcome.summary.take(700)}"
        val toolOutcome = tools.execute("tool_usage", """{"period":"$selectedPeriod"}""")
        toolsUsed += "tool_usage"
        evidence += "tool_usage: ${toolOutcome.summary.take(700)}"
        val costOutcome = tools.execute("top_requests", """{"metric":"cost","limit":3,"period":"$selectedPeriod"}""")
        toolsUsed += "top_requests"
        evidence += "top_requests(cost): ${costOutcome.summary.take(700)}"
        val latencyOutcome = tools.execute("top_requests", """{"metric":"latency","limit":3,"period":"$selectedPeriod"}""")
        toolsUsed += "top_requests"
        evidence += "top_requests(latency): ${latencyOutcome.summary.take(700)}"
        val budgetOutcome = tools.execute("budget_status", "{}")
        toolsUsed += "budget_status"
        evidence += "budget_status: ${budgetOutcome.summary.take(500)}"

        val answer = buildString {
            appendLine("📊 По метрикам за период $selectedPeriod ($from .. $now):")
            if (summary.requests == 0) {
                appendLine("AI-запросов за период не было — метрик для анализа недостаточно.")
                appendLine("Стоимость: \$${ObserverTools.fmtUsd(summary.costUsd)}, ошибок: 0.")
            } else {
                val failed = summary.errorRequests + summary.degradedRequests
                appendLine(
                    "Запросов: ${summary.requests} (ok ${summary.okRequests}, degraded ${summary.degradedRequests}, " +
                        "error ${summary.errorRequests}).",
                )
                appendLine(
                    "Доля ошибок: ${ObserverTools.fmtPercent(summary.errorRate * 100)} " +
                        "($failed из ${summary.requests}; error+degraded).",
                )
                appendLine(
                    "Расход: \$${ObserverTools.fmtUsd(summary.costUsd)} · токены " +
                        "${summary.promptTokens}+${summary.completionTokens}=${summary.totalTokens}.",
                )
                appendLine(
                    "Латентность: avg ${summary.avgLatencyMs.toInt()} ms · p50 ${summary.p50LatencyMs} ms · " +
                        "p95 ${summary.p95LatencyMs} ms.",
                )
                appendLine(
                    "LLM-вызовов: ${summary.llmCalls} · ретраев: ${summary.llmRetries} · " +
                        "повторных запросов: ${summary.repeatedRequests} · tool-вызовов: ${summary.toolCalls} " +
                        "(ошибок ${summary.toolErrors}).",
                )
                if (summary.cacheHits > 0 || summary.cacheSavingsUsd > 0.0) {
                    appendLine(
                        "Кэш ответов: ${summary.cacheHits} хитов · экономия " +
                            "\$${ObserverTools.fmtUsd(summary.cacheSavingsUsd)}.",
                    )
                }
            }

            val errorItems = outcomeItems(errorsOutcome, errorBreakdownFromTool = true)
            if (summary.errorsPresent() && errorItems.isNotEmpty()) {
                appendLine()
                appendLine("Причины ошибок (errors_breakdown):")
                errorItems.take(6).forEach { appendLine("- $it") }
            } else if (summary.errorRequests + summary.degradedRequests + summary.toolErrors > 0) {
                appendLine()
                appendLine("Ошибки зафиксированы, детализация: ${errorsOutcome.summary.take(400)}")
            }

            if (summary.toolErrors > 0) {
                appendLine("Инструменты: ${toolOutcome.summary.take(500)}")
            } else if (summary.toolCalls > 0) {
                appendLine("Инструменты: ${toolOutcome.summary.take(400)}")
            }

            if (summary.requests > 0) {
                appendLine()
                appendLine("Самые дорогие: ${costOutcome.summary.take(450)}")
                appendLine("Самые медленные: ${latencyOutcome.summary.take(450)}")
            }
            appendLine()
            appendLine("Бюджет: ${budgetOutcome.summary}")
            append("Источник: analytics API по ai_runs/llm_calls/tool_calls и Prometheus.")
        }.trim()

        return ObserverAskResponse(
            answer = answer,
            toolsUsed = toolsUsed.distinct(),
            evidence = evidence,
            model = "mock",
            mode = "mock",
            period = selectedPeriod,
        )
    }

    private fun MonitoringSummary.errorsPresent(): Boolean =
        errorRequests > 0 || degradedRequests > 0 || toolErrors > 0

    private fun outcomeItems(outcome: ObserverToolOutcome, errorBreakdownFromTool: Boolean): List<String> {
        if (!outcome.ok || outcome.data == null) return emptyList()
        val items = runCatching {
            observerJson.decodeFromJsonElement(
                kotlinx.serialization.builtins.ListSerializer(com.secondbrain.shared.ErrorBreakdownItem.serializer()),
                outcome.data,
            )
        }.getOrNull() ?: return emptyList()
        return items.map { item ->
            val sample = item.sampleRequestId?.let { " sample_request=${it.take(8)}" } ?: ""
            "${item.source} status=${item.status} error_code=${item.errorCode} × ${item.count}$sample" +
                (item.sampleMessage?.takeIf { it.isNotBlank() }?.let { " — ${it.take(100)}" } ?: "")
        }
    }

    private fun sanitizeToolCallArguments(raw: String): String {
        val trimmed = raw.trim().ifBlank { "{}" }
        return runCatching {
            val element = observerJson.parseToJsonElement(trimmed)
            if (element is JsonObject) trimmed else "{}"
        }.getOrDefault("{}")
    }

    private fun normalizePeriod(raw: String): String =
        raw.lowercase().takeIf { it in setOf("15m", "1h", "6h", "24h", "7d", "30d") } ?: "24h"

    private fun periodFromQuestion(question: String, default: String): String {
        val q = question.lowercase()
        return when {
            "15 мин" in q || "15m" in q -> "15m"
            "30 дн" in q || "30d" in q || "месяц" in q -> "30d"
            "недел" in q || "7d" in q || "7 дн" in q -> "7d"
            "6 час" in q || "6h" in q -> "6h"
            "час" in q && "24" !in q && "сут" !in q && "день" !in q && "вчера" !in q -> "1h"
            else -> default
        }
    }

    private fun fromPeriod(now: Instant, period: String): Instant = when (period) {
        "15m" -> now.minus(15, ChronoUnit.MINUTES)
        "1h" -> now.minus(1, ChronoUnit.HOURS)
        "6h" -> now.minus(6, ChronoUnit.HOURS)
        "7d" -> now.minus(7, ChronoUnit.DAYS)
        "30d" -> now.minus(30, ChronoUnit.DAYS)
        else -> now.minus(24, ChronoUnit.HOURS)
    }
}
