package com.secondbrain.observer

import com.secondbrain.shared.ErrorBreakdownItem
import com.secondbrain.shared.MonitoringRunItem
import com.secondbrain.shared.MonitoringSummary
import com.secondbrain.shared.ToolUsageItem
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ObserverTest {
    private val fixedNow: Instant = Instant.parse("2026-12-21T12:00:00Z")

    private fun sampleSummary(
        from: Instant,
        to: Instant,
        requests: Int = 10,
        degraded: Int = 2,
        errors: Int = 1,
        cost: Double = 0.5,
    ): MonitoringSummary {
        val failed = degraded + errors
        return MonitoringSummary(
            from = from.toString(),
            to = to.toString(),
            requests = requests,
            okRequests = requests - failed,
            degradedRequests = degraded,
            errorRequests = errors,
            errorRate = if (requests == 0) 0.0 else failed.toDouble() / requests,
            promptTokens = 1000,
            completionTokens = 500,
            totalTokens = 1500,
            costUsd = cost,
            avgLatencyMs = 420.0,
            p50LatencyMs = 300,
            p95LatencyMs = 1200,
            llmCalls = requests * 2,
            llmRetries = 1,
            repeatedRequests = 1,
            toolCalls = 7,
            toolErrors = 2,
        )
    }

    private fun sampleErrors(): List<ErrorBreakdownItem> = listOf(
        ErrorBreakdownItem("run", "error", "upstream_http_401", 1, "req-401", "HTTP 401 invalid key"),
        ErrorBreakdownItem("tool:search_notes", "error", "tool_unavailable", 2, "req-tool", "Инструмент недоступен"),
    )

    private fun sampleRun(metric: String = "cost") = MonitoringRunItem(
        requestId = if (metric == "cost") "req-expensive-1" else "req-slow-1",
        conversationId = "conv-1",
        client = "web",
        model = "deepseek-flash",
        mode = "live",
        status = "ok",
        promptTokens = 100,
        completionTokens = 50,
        costUsd = 0.12,
        latencyMs = 2400,
        toolCount = 2,
        llmCalls = 3,
        llmRetries = 0,
        repeated = false,
        createdAt = fixedNow.toString(),
    )

    private val sampleTools = listOf(
        ToolUsageItem("search_notes", 5, 2, 0.4, 120.0, 300),
        ToolUsageItem("count_notes", 2, 0, 0.0, 40.0, 60),
    )

    private fun keepAlive(vararg values: Any?) = Unit

    @Test
    fun mockObserverAnswersOnlyFromMetricsAndShowsErrors() = runBlocking {
        val analytics = FakeAnalytics(
            summary = { from, to -> sampleSummary(from, to) },
            errors = { _, _ -> sampleErrors() },
            tools = { _, _ -> sampleTools },
            top = { _, _, metric, _ -> listOf(sampleRun(metric)) },
        )
        val prometheus = FakePrometheus { PrometheusResult(true, error = "not used") }
        val config = ObserverConfig(dailyBudgetUsd = 0.25)
        val tools = ObserverTools(analytics, prometheus, config, clock = { fixedNow })
        val agent = ObserverAgent(config, tools, llm = null, clock = { fixedNow })

        val response = agent.ask("Что происходит?", "24h")

        assertEquals("mock", response.mode)
        assertTrue(response.answer.contains("Доля ошибок: 30.0%"), response.answer)
        assertTrue(response.answer.contains("upstream_http_401"), response.answer)
        assertTrue(response.answer.contains("tool_unavailable"), response.answer)
        assertTrue(response.answer.contains("search_notes"), response.answer)
        assertTrue(response.answer.contains("БЮДЖЕТ ПРЕВЫШЕН"), response.answer)
        assertTrue(response.toolsUsed.contains("metrics_summary"))
        assertTrue(response.toolsUsed.contains("errors_breakdown"))
        assertTrue(response.evidence.isNotEmpty())
    }

    @Test
    fun mockObserverSaysInsufficientDataWhenMetricsUnavailableOrEmpty() = runBlocking {
        val failingAnalytics = FakeAnalytics(
            summary = { _, _ -> throw ObserverApiException("Analytics API HTTP 503") },
        )
        val failingProm = FakePrometheus { PrometheusResult(false, error = "Prometheus недоступен") }
        val config = ObserverConfig()
        val tools = ObserverTools(failingAnalytics, failingProm, config, clock = { fixedNow })
        val agent = ObserverAgent(config, tools, llm = null, clock = { fixedNow })

        val response = agent.ask("Почему выросли ошибки?", "1h")
        assertTrue(response.answer.contains("Недостаточно данных"), response.answer)
        assertTrue(response.answer.contains("Analytics API"), response.answer)
        assertTrue(response.toolsUsed.contains("prometheus_query"))
        assertTrue(!response.answer.contains("виноват"), "агент не должен гадать")

        val emptyAnalytics = FakeAnalytics(
            summary = { from, to -> sampleSummary(from, to, requests = 0, degraded = 0, errors = 0, cost = 0.0) },
            errors = { _, _ -> emptyList() },
            tools = { _, _ -> emptyList() },
            top = { _, _, _, _ -> emptyList() },
        )
        val emptyPrometheus = FakePrometheus { PrometheusResult(false, error = "not used") }
        val emptyTools = ObserverTools(emptyAnalytics, emptyPrometheus, config, clock = { fixedNow })
        val emptyAgent = ObserverAgent(config, emptyTools, llm = null, clock = { fixedNow })
        val emptyResponse = emptyAgent.ask("Что происходит?", "24h")
        assertTrue(emptyResponse.answer.contains("метрик для анализа недостаточно"), emptyResponse.answer)
    }

    @Test
    fun alertEvaluatorFiresCooldownAndRecovery() = runBlocking {
        val stateFile = File.createTempFile("observer-state-", ".json").also { it.delete() }
        var ratio = 0.25
        var cost = 0.0
        val prometheus = FakePrometheus { query ->
            when {
                query.contains("up{job=\"app\"}") -> scalar(1.0)
                query.contains("clamp_min") -> scalar(ratio)
                query.contains("increase(ai_requests_total") -> scalar(20.0)
                else -> PrometheusResult(true, data = null)
            }
        }
        val analytics = FakeAnalytics(
            summary = { from, to -> sampleSummary(from, to, cost = cost) },
        )
        val sender = FakeSender()
        val config = ObserverConfig(
            dailyBudgetUsd = 1.0,
            alertCooldownMinutes = 30,
            alertMinRequests = 5,
            errorRateThresholdPercent = 10.0,
            stateFile = stateFile.absolutePath,
        )
        val evaluator = AlertEvaluator(
            config = config,
            prometheus = prometheus,
            analytics = analytics,
            sender = sender,
            stateStore = AlertStateStore(stateFile.absolutePath),
            clock = { fixedNow },
        )
        try {
            val first = evaluator.checkOnce()
            assertEquals(1, first.size)
            assertTrue(first.single().contains("всплеск ошибок"))
            assertTrue(first.single().contains("25.0%"))

            val second = evaluator.checkOnce()
            assertTrue(second.isEmpty(), "cooldown должен подавить повторный алерт")

            ratio = 0.0
            val third = evaluator.checkOnce()
            assertEquals(1, third.size)
            assertTrue(third.single().contains("Восстановление"))

            ratio = 0.5
            val fourth = evaluator.checkOnce()
            assertTrue(fourth.isEmpty(), "cooldown действует и после восстановления в пределах окна")

            // Бюджет проверяется отдельно на новом состоянии.
            val budgetSender = FakeSender()
            val budgetEvaluator = AlertEvaluator(
                config = config.copy(alertCooldownMinutes = 0),
                prometheus = FakePrometheus { scalar(1.0) },
                analytics = FakeAnalytics(summary = { from, to -> sampleSummary(from, to, cost = 2.0) }),
                sender = budgetSender,
                stateStore = AlertStateStore(File.createTempFile("observer-budget-", ".json").absolutePath),
                clock = { fixedNow },
            )
            val budgetAlerts = budgetEvaluator.checkOnce()
            assertEquals(1, budgetAlerts.size)
            assertTrue(budgetAlerts.single().contains("дневной бюджет"))
            assertTrue(budgetAlerts.single().contains("2.00"))
        } finally {
            stateFile.delete()
        }
    }

    @Test
    fun reportContainsCostErrorsTopRequestsAndBudget() = runBlocking {
        val analytics = FakeAnalytics(
            summary = { from, to -> sampleSummary(from, to) },
            tools = { _, _ -> sampleTools },
            errors = { _, _ -> sampleErrors() },
            top = { _, _, metric, _ -> listOf(sampleRun(metric)) },
        )
        val sender = FakeSender()
        val config = ObserverConfig(dailyBudgetUsd = 1.0)
        val service = ReportService(analytics, config, sender, clock = { fixedNow })
        val report = service.sendReport()
        assertEquals(1, sender.messages.size)
        assertTrue(report.contains("Сводка «Второй мозг»"))
        assertTrue(report.contains("Расход: $0.50"))
        assertTrue(report.contains("Доля ошибок: 30.0%"))
        assertTrue(report.contains("req-expe"))
        assertTrue(report.contains("upstream_http_401"))
        assertTrue(report.contains("Бюджет за сегодня"))
    }

    private fun scalar(value: Double): PrometheusResult = PrometheusResult(
        ok = true,
        data = buildJsonObject {
            put("resultType", "scalar")
            put(
                "result",
                buildJsonArray {
                    add(JsonPrimitive(1766318400))
                    add(JsonPrimitive(value.toString()))
                },
            )
        },
    )

    private class FakeAnalytics(
        private val summaryFn: suspend (Instant, Instant) -> MonitoringSummary = { from, to ->
            MonitoringSummary(
                from = from.toString(), to = to.toString(), requests = 0, okRequests = 0,
                degradedRequests = 0, errorRequests = 0, errorRate = 0.0, promptTokens = 0,
                completionTokens = 0, totalTokens = 0, costUsd = 0.0, avgLatencyMs = 0.0,
                p50LatencyMs = 0, p95LatencyMs = 0, llmCalls = 0, llmRetries = 0,
                repeatedRequests = 0, toolCalls = 0, toolErrors = 0,
            )
        },
        private val topFn: suspend (Instant, Instant, String, Int) -> List<MonitoringRunItem> = { _, _, _, _ -> emptyList() },
        private val toolsFn: suspend (Instant, Instant) -> List<ToolUsageItem> = { _, _ -> emptyList() },
        private val errorsFn: suspend (Instant, Instant) -> List<ErrorBreakdownItem> = { _, _ -> emptyList() },
    ) : AnalyticsApi {
        constructor(
            summary: suspend (Instant, Instant) -> MonitoringSummary,
            errors: suspend (Instant, Instant) -> List<ErrorBreakdownItem> = { _, _ -> emptyList() },
            tools: suspend (Instant, Instant) -> List<ToolUsageItem> = { _, _ -> emptyList() },
            top: suspend (Instant, Instant, String, Int) -> List<MonitoringRunItem> = { _, _, _, _ -> emptyList() },
        ) : this(
            summaryFn = summary,
            topFn = { from, to, metric, limit -> top(from, to, metric, limit) },
            toolsFn = tools,
            errorsFn = errors,
        )

        override suspend fun summary(from: Instant, to: Instant): MonitoringSummary = summaryFn(from, to)
        override suspend fun top(from: Instant, to: Instant, metric: String, limit: Int): List<MonitoringRunItem> =
            topFn(from, to, metric, limit)
        override suspend fun tools(from: Instant, to: Instant): List<ToolUsageItem> = toolsFn(from, to)
        override suspend fun errors(from: Instant, to: Instant): List<ErrorBreakdownItem> = errorsFn(from, to)
    }

    private class FakePrometheus(
        private val handler: (String) -> PrometheusResult,
    ) : PrometheusApi {
        override suspend fun query(query: String, time: Instant?): PrometheusResult = handler(query)
        override suspend fun queryRange(
            query: String,
            start: Instant,
            end: Instant,
            step: String,
        ): PrometheusResult = handler(query)
    }

    private class FakeSender : MessageSender {
        val messages = mutableListOf<String>()
        override suspend fun send(text: String) {
            messages += text
        }
    }
}
