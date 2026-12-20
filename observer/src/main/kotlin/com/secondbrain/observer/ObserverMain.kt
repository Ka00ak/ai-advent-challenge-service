package com.secondbrain.observer

import kotlinx.coroutines.runBlocking
import java.time.Duration
import java.time.Instant
import java.time.LocalTime
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

fun main() {
    val config = ObserverConfig.fromEnv()
    println(
        "[observer] start: prometheus=${config.prometheusUrl} analytics=${config.analyticsUrl} " +
            "llm=${if (config.llmApiKey.isBlank()) "mock" else "live:" + config.llmModel} " +
            "telegram=${if (config.telegramToken.isBlank()) "off" else "on"} " +
            "reportAt=${config.reportAt} tz=${config.reportTimezone} " +
            "budget=\$${config.dailyBudgetUsd} errorThreshold=${config.errorRateThresholdPercent}%",
    )

    val analytics = AnalyticsClient(config.analyticsUrl, config.internalToken)
    val prometheus = PrometheusClient(config.prometheusUrl)
    val tools = ObserverTools(analytics, prometheus, config)
    val agent = ObserverAgent(config, tools)
    val telegramClient = TelegramClient(config.telegramToken)
    val sender = TelegramReportSender(telegramClient, config.telegramChatId)
    val reportService = ReportService(analytics, config, sender)
    val stateStore = AlertStateStore(config.stateFile)
    val alerts = AlertEvaluator(config, prometheus, analytics, sender, stateStore)

    val httpServer = ObserverHttpServer(config, agent, reportService)
    httpServer.start()

    val bot = TelegramBot(telegramClient, config.allowedChatIds) { _, text ->
        handleBotMessage(text, agent, reportService)
    }
    bot.start()

    val scheduler = Executors.newScheduledThreadPool(2)
    val reportTask = Runnable {
        runCatching { runBlocking { reportService.sendReport() } }
            .onFailure { System.err.println("[observer] report failed: ${it.message}") }
    }
    if (config.reportIntervalMinutes > 0) {
        val intervalMs = config.reportIntervalMinutes * 60_000L
        val initialDelay = minOf(10_000L, intervalMs)
        scheduler.scheduleAtFixedRate(reportTask, initialDelay, intervalMs, TimeUnit.MILLISECONDS)
        println("[observer] report scheduled every ${config.reportIntervalMinutes} min (first in ${initialDelay / 1000}s)")
    } else {
        val initialDelay = delayUntilNextReport(config)
        scheduler.scheduleAtFixedRate(reportTask, initialDelay, TimeUnit.DAYS.toMillis(1), TimeUnit.MILLISECONDS)
        println("[observer] daily report scheduled at ${config.reportAt} ${config.reportTimezone} (in ${initialDelay / 1000}s)")
    }

    val alertTask = Runnable {
        runCatching {
            val sent = runBlocking { alerts.checkOnce() }
            if (sent.isNotEmpty()) println("[observer] alerts fired: ${sent.size}")
        }.onFailure { System.err.println("[observer] alert check failed: ${it.message}") }
    }
    scheduler.scheduleWithFixedDelay(
        alertTask,
        5,
        config.alertCheckIntervalSeconds.toLong(),
        TimeUnit.SECONDS,
    )
    println(
        "[observer] alert check every ${config.alertCheckIntervalSeconds}s: " +
            "error>${config.errorRateThresholdPercent}%/${config.alertWindowMinutes}m " +
            "(min ${config.alertMinRequests} req), budget=\$${config.dailyBudgetUsd}",
    )

    val shutdown = CountDownLatch(1)
    Runtime.getRuntime().addShutdownHook(Thread {
        println("[observer] shutting down...")
        runCatching { scheduler.shutdownNow() }
        runCatching { bot.stop() }
        runCatching { httpServer.stop() }
        shutdown.countDown()
    })
    shutdown.await()
}

private suspend fun handleBotMessage(
    text: String,
    agent: ObserverAgent,
    reportService: ReportService,
): String {
    val lower = text.trim().lowercase()
    return when {
        lower == "/start" || lower == "/help" || lower.startsWith("/help") -> buildString {
            appendLine("🤖 Агент-наблюдатель «Второго мозга».")
            appendLine("Я отвечаю только по метрикам сервиса (ai_runs + Prometheus).")
            appendLine("Команды:")
            appendLine("/report — сводка за 24 часа (расход, ошибки, топ запросов)")
            appendLine("/status — быстрая проверка за последний час")
            appendLine("Или просто вопрос: «что происходит?», «почему выросла стоимость вчера?», «самые медленные запросы за неделю»")
        }
        lower == "/report" || lower == "/сводка" -> reportService.buildReport()
        lower == "/status" -> formatAskResponse(agent.ask("Что происходит за последний час?", "1h"))
        else -> formatAskResponse(agent.ask(text, "24h"))
    }
}

private fun formatAskResponse(response: com.secondbrain.shared.ObserverAskResponse): String {
    if (response.evidence.isEmpty()) return response.answer
    val evidence = response.evidence.take(5).joinToString("\n") { "• ${it.take(220)}" }
    return "${response.answer}\n\n📎 Использованные метрики (${response.toolsUsed.distinct().joinToString(", ")}):\n$evidence"
}

private fun delayUntilNextReport(config: ObserverConfig): Long {
    val (hour, minute) = parseReportAt(config.reportAt)
    val now = Instant.now()
    val zonedNow = now.atZone(config.zone)
    var target = zonedNow.toLocalDate().atTime(LocalTime.of(hour, minute)).atZone(config.zone).toInstant()
    if (!target.isAfter(now)) target = target.plus(Duration.ofDays(1))
    return Duration.between(now, target).toMillis().coerceAtLeast(1000)
}

private fun parseReportAt(raw: String): Pair<Int, Int> {
    val match = Regex("^(\\d{1,2}):(\\d{2})$").find(raw.trim())
    if (match == null) return 9 to 0
    val hour = match.groupValues[1].toInt().coerceIn(0, 23)
    val minute = match.groupValues[2].toInt().coerceIn(0, 59)
    return hour to minute
}
