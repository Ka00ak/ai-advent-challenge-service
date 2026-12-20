package com.secondbrain.observer

import java.time.ZoneId

data class ObserverConfig(
    val port: Int = 8082,
    val prometheusUrl: String = "http://localhost:9090",
    val analyticsUrl: String = "http://localhost:8081",
    val internalToken: String = "",
    val llmApiKey: String = "",
    val llmBaseUrl: String = "https://api.deepseek.com",
    val llmModel: String = "deepseek-flash",
    val telegramToken: String = "",
    val telegramChatId: String = "",
    val allowedChatIds: Set<String> = emptySet(),
    val reportAt: String = "09:00",
    val reportTimezone: String = "Europe/Moscow",
    val reportIntervalMinutes: Int = 0,
    val dailyBudgetUsd: Double = 1.0,
    val errorRateThresholdPercent: Double = 10.0,
    val alertWindowMinutes: Int = 5,
    val alertMinRequests: Int = 5,
    val alertCooldownMinutes: Int = 30,
    val alertCheckIntervalSeconds: Int = 30,
    val stateFile: String = "observer-state/alert-state.json",
) {
    val zone: ZoneId get() = runCatching { ZoneId.of(reportTimezone) }.getOrDefault(ZoneId.of("UTC"))

    companion object {
        fun fromEnv(env: Map<String, String> = System.getenv()): ObserverConfig {
            fun value(name: String): String = env[name].orEmpty().trim()
            val appKey = value("DEEPSEEK_API_KEY")
            val appBaseUrl = value("DEEPSEEK_BASE_URL").ifBlank { "https://api.deepseek.com" }
            val appModel = value("DEEPSEEK_MODEL").ifBlank { "deepseek-flash" }
            val allowed = value("TELEGRAM_ALLOWED_CHAT_IDS")
                .split(',')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toSet()
                .ifEmpty { value("TELEGRAM_CHAT_ID").takeIf { it.isNotBlank() }?.let { setOf(it) } ?: emptySet() }
            return ObserverConfig(
                port = value("OBSERVER_PORT").toIntOrNull() ?: 8082,
                prometheusUrl = value("PROMETHEUS_URL").ifBlank { "http://prometheus:9090" }.trimEnd('/'),
                analyticsUrl = value("ANALYTICS_URL").ifBlank { "http://app:8081" }.trimEnd('/'),
                internalToken = value("INTERNAL_API_TOKEN"),
                llmApiKey = value("OBSERVER_DEEPSEEK_API_KEY").ifBlank { appKey },
                llmBaseUrl = value("OBSERVER_DEEPSEEK_BASE_URL").ifBlank { appBaseUrl },
                llmModel = value("OBSERVER_DEEPSEEK_MODEL").ifBlank { appModel },
                telegramToken = value("TELEGRAM_BOT_TOKEN"),
                telegramChatId = value("TELEGRAM_CHAT_ID"),
                allowedChatIds = allowed,
                reportAt = value("REPORT_AT").ifBlank { "09:00" },
                reportTimezone = value("REPORT_TZ").ifBlank { "Europe/Moscow" },
                reportIntervalMinutes = value("REPORT_INTERVAL_MINUTES").toIntOrNull()?.coerceIn(0, 60 * 24 * 7) ?: 0,
                dailyBudgetUsd = value("DAILY_BUDGET_USD").toDoubleOrNull()?.coerceAtLeast(0.0) ?: 1.0,
                errorRateThresholdPercent = value("ALERT_ERROR_RATE_PERCENT").toDoubleOrNull()?.coerceIn(0.0, 100.0) ?: 10.0,
                alertWindowMinutes = value("ALERT_WINDOW_MINUTES").toIntOrNull()?.coerceIn(1, 1440) ?: 5,
                alertMinRequests = value("ALERT_MIN_REQUESTS").toIntOrNull()?.coerceIn(1, 100000) ?: 5,
                alertCooldownMinutes = value("ALERT_COOLDOWN_MINUTES").toIntOrNull()?.coerceIn(0, 10080) ?: 30,
                alertCheckIntervalSeconds = value("ALERT_CHECK_INTERVAL_SECONDS").toIntOrNull()?.coerceIn(5, 3600) ?: 30,
                stateFile = value("ALERT_STATE_FILE").ifBlank { "observer-state/alert-state.json" },
            )
        }
    }
}
