package com.secondbrain.observer

import kotlinx.serialization.Serializable
import java.io.File
import java.time.Instant
import java.time.LocalDate

@Serializable
data class AlertState(
    val lastSent: Map<String, Long> = emptyMap(),
    val active: Set<String> = emptySet(),
)

class AlertStateStore(private val filePath: String) {
    private var state: AlertState = load()

    @Synchronized
    fun snapshot(): AlertState = state

    @Synchronized
    fun update(transform: (AlertState) -> AlertState) {
        state = transform(state)
        save()
    }

    private fun load(): AlertState {
        if (filePath.isBlank()) return AlertState()
        return runCatching {
            val file = File(filePath)
            if (!file.isFile) return AlertState()
            observerJson.decodeFromString(AlertState.serializer(), file.readText())
        }.getOrDefault(AlertState())
    }

    private fun save() {
        if (filePath.isBlank()) return
        runCatching {
            val file = File(filePath)
            file.absoluteFile.parentFile?.mkdirs()
            file.writeText(observerJson.encodeToString(AlertState.serializer(), state))
        }.onFailure { System.err.println("[alert] failed to save state: ${it.message}") }
    }
}

class AlertEvaluator(
    private val config: ObserverConfig,
    private val prometheus: PrometheusApi,
    private val analytics: AnalyticsApi,
    private val sender: MessageSender,
    private val stateStore: AlertStateStore,
    private val clock: () -> Instant = { Instant.now() },
) {
    private data class FiringAlert(val key: String, val label: String, val message: String)

    suspend fun checkOnce(): List<String> {
        val now = clock()
        val nowMs = now.toEpochMilli()
        val alerts = mutableListOf<FiringAlert>()

        checkAppUp(alerts)
        checkErrorRate(alerts)
        checkBudget(now, alerts)

        val sent = mutableListOf<String>()
        val firingKeys = alerts.map { it.key }.toSet()
        val before = stateStore.snapshot()
        val previouslyActive = before.active
        val cooldownMs = config.alertCooldownMinutes * 60_000L

        for (alert in alerts) {
            val last = before.lastSent[alert.key]
            if (last == null || nowMs - last >= cooldownMs) {
                sender.send(alert.message)
                sent += alert.message
                stateStore.update {
                    it.copy(
                        lastSent = it.lastSent + (alert.key to nowMs),
                        active = it.active + alert.key,
                    )
                }
            } else {
                stateStore.update { it.copy(active = it.active + alert.key) }
            }
        }

        for (key in previouslyActive - firingKeys) {
            val label = when (key) {
                "app_down" -> "Сервис снова доступен"
                "error_rate" -> "Доля ошибок вернулась в норму"
                "daily_budget" -> "Расход больше не превышает дневной бюджет"
                else -> "Алерт снят"
            }
            val message = "✅ Восстановление: $label (alert=$key)."
            sender.send(message)
            sent += message
            stateStore.update { it.copy(active = it.active - key) }
        }
        return sent
    }

    private suspend fun checkAppUp(alerts: MutableList<FiringAlert>) {
        val result = prometheus.query("""up{job="app"}""")
        val value = PrometheusClient.extractScalar(result)
        if (value != null && value < 1.0) {
            alerts += FiringAlert(
                key = "app_down",
                label = "app down",
                message = "🚨 АЛЕРТ: сервис недоступен\n" +
                    "Метрика: up{job=\"app\"} = $value (Prometheus не может собрать /metrics).\n" +
                    "Проверьте контейнер app: docker compose ps / logs app.",
            )
        }
    }

    private suspend fun checkErrorRate(alerts: MutableList<FiringAlert>) {
        val window = config.alertWindowMinutes
        val ratioQuery = "sum(rate(ai_requests_total{status=~\"error|degraded\"}[${window}m])) / " +
            "clamp_min(sum(rate(ai_requests_total[${window}m])), 1e-9)"
        val countQuery = "sum(increase(ai_requests_total[${window}m]))"
        val ratio = PrometheusClient.extractScalar(prometheus.query(ratioQuery))
        val count = PrometheusClient.extractScalar(prometheus.query(countQuery))
        if (ratio == null || count == null) return
        val percent = ratio * 100.0
        if (count >= config.alertMinRequests && percent > config.errorRateThresholdPercent) {
            alerts += FiringAlert(
                key = "error_rate",
                label = "error rate",
                message = "🚨 АЛЕРТ: всплеск ошибок\n" +
                    "Доля ошибок (error+degraded) за ${window} мин: ${ObserverTools.fmtPercent(percent)} " +
                    "(порог ${ObserverTools.fmtPercent(config.errorRateThresholdPercent)}).\n" +
                    "Запросов за окно: ${count.toInt()} (минимум для алерта: ${config.alertMinRequests}).\n" +
                    "Метрика: ai_requests_total{status=~\"error|degraded\"} / ai_requests_total. " +
                    "Детали: errors_breakdown / дашборд Grafana.",
            )
        }
    }

    private suspend fun checkBudget(now: Instant, alerts: MutableList<FiringAlert>) {
        val zone = config.zone
        val startOfDay = LocalDate.ofInstant(now, zone).atStartOfDay(zone).toInstant()
        val summary = runCatching { analytics.summary(startOfDay, now) }.getOrNull() ?: return
        if (config.dailyBudgetUsd >= 0.0 && summary.costUsd > config.dailyBudgetUsd) {
            val percent = if (config.dailyBudgetUsd <= 0.0) 100.0 else summary.costUsd / config.dailyBudgetUsd * 100.0
            alerts += FiringAlert(
                key = "daily_budget",
                label = "daily budget",
                message = "🚨 АЛЕРТ: превышен дневной бюджет\n" +
                    "Расход за сегодня: \$${ObserverTools.fmtUsd(summary.costUsd)} из " +
                    "\$${ObserverTools.fmtUsd(config.dailyBudgetUsd)} (${ObserverTools.fmtPercent(percent)}).\n" +
                    "Запросов сегодня: ${summary.requests}, ошибок: ${summary.errorRequests + summary.degradedRequests}.\n" +
                    "Источник: ai_runs.cost_usd (analytics API).",
            )
        }
    }
}
