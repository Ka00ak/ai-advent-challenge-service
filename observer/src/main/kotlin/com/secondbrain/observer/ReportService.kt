package com.secondbrain.observer

import com.secondbrain.shared.MonitoringRunItem
import com.secondbrain.shared.MonitoringSummary
import java.time.Instant
import java.time.LocalDate
import java.time.temporal.ChronoUnit

class ReportService(
    private val analytics: AnalyticsApi,
    private val config: ObserverConfig,
    private val sender: MessageSender,
    private val clock: () -> Instant = { Instant.now() },
) {
    suspend fun buildReport(periodLabel: String = "24h"): String {
        val now = clock()
        val from = now.minus(24, ChronoUnit.HOURS)
        return try {
            val summary = analytics.summary(from, now)
            val topCost = analytics.top(from, now, "cost", 5)
            val topLatency = analytics.top(from, now, "latency", 5)
            val tools = analytics.tools(from, now)
            val errors = analytics.errors(from, now)
            val dayStart = LocalDate.ofInstant(now, config.zone).atStartOfDay(config.zone).toInstant()
            val today = analytics.summary(dayStart, now)
            formatReport(now, from, summary, topCost, topLatency, tools.map { Triple(it.tool, it.calls, it.errors) }, errors, today)
        } catch (e: Exception) {
            "⚠️ Не удалось собрать сводку мониторинга: ${e.message}"
        }
    }

    suspend fun sendReport(periodLabel: String = "24h"): String {
        val report = buildReport(periodLabel)
        sender.send(report)
        return report
    }

    private fun formatReport(
        now: Instant,
        from: Instant,
        s: MonitoringSummary,
        topCost: List<MonitoringRunItem>,
        topLatency: List<MonitoringRunItem>,
        tools: List<Triple<String, Int, Int>>,
        errors: List<com.secondbrain.shared.ErrorBreakdownItem>,
        today: MonitoringSummary,
    ): String = buildString {
        appendLine("📊 Сводка «Второй мозг» за 24 часа")
        appendLine("Период: ${from.toString().take(16)} — ${now.toString().take(16)} UTC")
        appendLine()
        val failed = s.errorRequests + s.degradedRequests
        appendLine("Запросов: ${s.requests} (ok ${s.okRequests}, degraded ${s.degradedRequests}, error ${s.errorRequests})")
        appendLine("Доля ошибок: ${ObserverTools.fmtPercent(s.errorRate * 100)} ($failed из ${s.requests})")
        appendLine("Расход: \$${ObserverTools.fmtUsd(s.costUsd)}")
        appendLine("Токены: ${s.promptTokens} prompt + ${s.completionTokens} completion = ${s.totalTokens}")
        appendLine(
            "Латентность: avg ${s.avgLatencyMs.toInt()} ms · p50 ${s.p50LatencyMs} ms · p95 ${s.p95LatencyMs} ms",
        )
        appendLine(
            "LLM-вызовов: ${s.llmCalls} · ретраев: ${s.llmRetries} · повторных запросов: ${s.repeatedRequests}",
        )
        appendLine("Tool-вызовов: ${s.toolCalls} · ошибок инструментов: ${s.toolErrors}")
        appendLine()

        appendLine("💸 Самые дорогие запросы:")
        if (topCost.isEmpty()) appendLine("— нет данных")
        topCost.forEach { item ->
            appendLine(
                "• ${item.requestId.take(8)} · ${item.model} · \$${ObserverTools.fmtUsd(item.costUsd)} · " +
                    "${item.latencyMs} ms · ${item.status}${item.errorCode?.let { " ($it)" } ?: ""}",
            )
        }
        appendLine()

        appendLine("🐢 Самые медленные запросы:")
        if (topLatency.isEmpty()) appendLine("— нет данных")
        topLatency.forEach { item ->
            appendLine(
                "• ${item.requestId.take(8)} · ${item.model} · ${item.latencyMs} ms · " +
                    "\$${ObserverTools.fmtUsd(item.costUsd)} · ${item.status}",
            )
        }
        appendLine()

        appendLine("🧰 Инструменты:")
        if (tools.isEmpty()) appendLine("— не вызывались")
        tools.take(7).forEach { (tool, calls, toolErrors) ->
            appendLine("• $tool — $calls вызовов, ошибок: $toolErrors")
        }
        appendLine()

        if (errors.isNotEmpty()) {
            appendLine("⚠️ Ошибки:")
            errors.take(6).forEach { err ->
                appendLine(
                    "• ${err.source} · ${err.status} · ${err.errorCode} × ${err.count}" +
                        (err.sampleRequestId?.let { " (${it.take(8)})" } ?: ""),
                )
            }
            appendLine()
        }

        val budgetPercent = if (config.dailyBudgetUsd <= 0.0) {
            if (today.costUsd > 0) 100.0 else 0.0
        } else {
            today.costUsd / config.dailyBudgetUsd * 100.0
        }
        val exceeded = today.costUsd > config.dailyBudgetUsd
        appendLine(
            "💰 Бюджет за сегодня: \$${ObserverTools.fmtUsd(today.costUsd)} / " +
                "\$${ObserverTools.fmtUsd(config.dailyBudgetUsd)} " +
                "(${ObserverTools.fmtPercent(budgetPercent)})" +
                if (exceeded) " — ПРЕВЫШЕН" else "",
        )
    }
}
