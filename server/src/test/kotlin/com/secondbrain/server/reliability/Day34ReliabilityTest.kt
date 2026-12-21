package com.secondbrain.server.reliability

import com.secondbrain.server.agent.AgentService
import com.secondbrain.server.agent.ServiceLimitException
import com.secondbrain.server.agent.ToolRegistry
import com.secondbrain.server.config.AppConfig
import com.secondbrain.server.domain.DEFAULT_USER_ID
import com.secondbrain.server.domain.NoteDraft
import com.secondbrain.server.domain.NoteService
import com.secondbrain.server.llm.LlmClient
import com.secondbrain.server.llm.LlmRequest
import com.secondbrain.server.llm.LlmResponse
import com.secondbrain.server.llm.LlmToolCall
import com.secondbrain.server.llm.UpstreamException
import com.secondbrain.server.metrics.MetricsRegistry
import com.secondbrain.server.rag.RagService
import com.secondbrain.server.storage.AiRunStore
import com.secondbrain.server.storage.AnalyticsStore
import com.secondbrain.server.storage.ConversationStore
import com.secondbrain.server.storage.PendingActionStore
import com.secondbrain.server.storage.ResponseCache
import com.secondbrain.server.storage.SqliteDatabase
import com.secondbrain.server.storage.SqliteNoteRepository
import com.secondbrain.shared.AiChatRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.io.File
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class Day34ReliabilityTest {
    private class Env(
        llm: LlmClient,
        configModifier: (AppConfig) -> AppConfig = { it },
        cacheEnabled: Boolean = true,
        degrade: Boolean = false,
    ) {
        private val file = File.createTempFile("second-brain-day34-", ".db").also { it.delete() }
        val db = SqliteDatabase(file.absolutePath)
        val notes = NoteService(SqliteNoteRepository(db))
        val rag = RagService(db)
        val metrics = MetricsRegistry()
        val analytics = AnalyticsStore(db)
        val baseConfig = AppConfig(
            deepSeekApiKey = "live-key",
            deepSeekBaseUrl = "https://api.deepseek.com",
            deepSeekModel = "main-model",
            corsAllowedHosts = emptyList(),
            databasePath = file.absolutePath,
            cheapModel = "cheap-model",
            inputCostPer1M = 1.0,
            outputCostPer1M = 2.0,
            cheapInputCostPer1M = 0.1,
            cheapOutputCostPer1M = 0.2,
            maxLlmRetries = 1,
            llmRetryDelayMs = 0,
            userRateLimitPerMinute = 1000,
            dailyBudgetUsd = 100.0,
            userDailyLimitUsd = 100.0,
            llmTimeoutMs = 3_000,
            llmQueueTimeoutMs = 3_000,
        )
        val config = configModifier(baseConfig)
        val cache = if (cacheEnabled) ResponseCache(db, ttlMinutes = 30) else null
        val agent = AgentService(
            config = config,
            llm = llm,
            tools = ToolRegistry(notes, rag),
            rag = rag,
            conversations = ConversationStore(db),
            pendingActions = PendingActionStore(db),
            runs = AiRunStore(db),
            metrics = metrics,
            cache = cache,
            degradeOnUpstreamError = degrade,
        )

        fun close() {
            db.close()
            file.delete()
        }
    }

    private class DynamicLlm(
        private val handler: (LlmRequest, Int) -> LlmResponse,
    ) : LlmClient {
        val calls = mutableListOf<LlmRequest>()
        override suspend fun complete(request: LlmRequest): LlmResponse {
            calls += request
            return handler(request, calls.size)
        }
    }

    private fun countNotesHandler(request: LlmRequest, callNumber: Int): LlmResponse {
        val last = request.messages.lastOrNull()
        return if (last?.role == "tool") {
            LlmResponse(
                content = "В ваших заметках сейчас записей: 0.",
                model = request.model,
                mode = "live",
                promptTokens = 200,
                completionTokens = 100,
            )
        } else {
            LlmResponse(
                content = "",
                toolCalls = listOf(LlmToolCall("c$callNumber", "count_notes", "{}")),
                model = request.model,
                mode = "live",
                promptTokens = 100,
                completionTokens = 50,
            )
        }
    }

    @Test
    fun repeatedRequestHitsCacheAndNoteMutationInvalidatesIt() = runBlocking {
        val fake = DynamicLlm(::countNotesHandler)
        val env = Env(fake)
        try {
            val first = env.agent.chat(DEFAULT_USER_ID, AiChatRequest("Сколько заметок?", client = "web"))
            assertFalse(first.cacheHit)
            assertEquals(2, fake.calls.size)
            assertEquals("cheap-model", fake.calls.first().model, "простой запрос должен идти на дешёвую модель")
            assertTrue(first.promptTokens > 0)

            val second = env.agent.chat(DEFAULT_USER_ID, AiChatRequest("  сколько   заметок? ", client = "web"))
            assertTrue(second.cacheHit)
            assertEquals("cache", second.mode)
            assertEquals(first.answer, second.answer)
            assertEquals(0, second.promptTokens)
            assertEquals(2, fake.calls.size, "кэш-хит не должен вызывать модель")

            val from = Instant.now().minus(1, ChronoUnit.HOURS)
            val to = Instant.now().plus(1, ChronoUnit.HOURS)
            val summary = env.analytics.summary(from, to)
            assertEquals(2, summary.requests)
            assertEquals(1, summary.cacheHits)
            assertTrue(summary.cacheSavingsUsd > 0.0, "экономия кэша должна быть посчитана")
            val metrics = env.metrics.render()
            assertTrue(metrics.contains("ai_cache_requests_total{result=\"hit\"} 1"))
            assertTrue(metrics.contains("ai_cache_requests_total{result=\"miss\"} 1"))

            // Любое изменение заметок через триггер notes_state инвалидирует кэш.
            env.notes.create(NoteDraft("Новая заметка", "Текст"), DEFAULT_USER_ID)
            val afterMutation = env.agent.chat(DEFAULT_USER_ID, AiChatRequest("Сколько заметок?", client = "web"))
            assertFalse(afterMutation.cacheHit)
            assertEquals(4, fake.calls.size)
        } finally {
            env.close()
        }
    }

    @Test
    fun rateLimitReturnsClear429Exception() = runBlocking {
        val fake = DynamicLlm { request, _ ->
            LlmResponse(content = "Готово", model = request.model, mode = "live", promptTokens = 10, completionTokens = 5)
        }
        val env = Env(fake, configModifier = { it.copy(userRateLimitPerMinute = 1) })
        try {
            env.agent.chat(DEFAULT_USER_ID, AiChatRequest("Привет", client = "web"))
            val error = assertFailsWith<ServiceLimitException> {
                env.agent.chat(DEFAULT_USER_ID, AiChatRequest("Привет ещё раз", client = "web"))
            }
            assertEquals("rate_limited", error.code)
            assertTrue(error.retryAfterSeconds >= 1)
            assertTrue(error.message.contains("лимит"), error.message)
            assertTrue(env.metrics.render().contains("ai_rate_limited_total{reason=\"rate_limit\"} 1"))
        } finally {
            env.close()
        }
    }

    @Test
    fun dailyBudgetBlocksNewRequestsWithBudgetExceeded() = runBlocking {
        val fake = DynamicLlm { _, _ ->
            LlmResponse(
                content = "Готово",
                model = "main-model",
                mode = "live",
                promptTokens = 1_000_000,
                completionTokens = 0,
            )
        }
        val env = Env(
            fake,
            configModifier = { it.copy(dailyBudgetUsd = 0.5, inputCostPer1M = 1.0) },
        )
        try {
            env.agent.chat(DEFAULT_USER_ID, AiChatRequest("Привет", client = "web"))
            val error = assertFailsWith<ServiceLimitException> {
                env.agent.chat(DEFAULT_USER_ID, AiChatRequest("Ещё вопрос", client = "web"))
            }
            assertEquals("budget_exceeded", error.code)
            assertTrue(error.message.contains("Дневной бюджет"), error.message)
            assertTrue(env.metrics.render().contains("ai_rate_limited_total{reason=\"daily_budget\"} 1"))
        } finally {
            env.close()
        }
    }

    @Test
    fun perUserDailyLimitReturnsUserBudgetExceeded() = runBlocking {
        val fake = DynamicLlm { _, _ ->
            LlmResponse(
                content = "Готово",
                model = "main-model",
                mode = "live",
                promptTokens = 1_000_000,
                completionTokens = 0,
            )
        }
        val env = Env(
            fake,
            configModifier = { it.copy(userDailyLimitUsd = 0.5, dailyBudgetUsd = 100.0, inputCostPer1M = 1.0) },
        )
        try {
            env.agent.chat(DEFAULT_USER_ID, AiChatRequest("Привет", client = "web"))
            val error = assertFailsWith<ServiceLimitException> {
                env.agent.chat(DEFAULT_USER_ID, AiChatRequest("Ещё вопрос", client = "web"))
            }
            assertEquals("user_budget_exceeded", error.code)
            assertTrue(error.message.contains("пользователя"), error.message)
            assertTrue(env.metrics.render().contains("ai_rate_limited_total{reason=\"user_budget\"} 1"))
        } finally {
            env.close()
        }
    }

    @Test
    fun hangingModelTimesOutRetriesAndReturnsDegradedAnswer() = runBlocking {
        val hanging = object : LlmClient {
            var calls = 0
            override suspend fun complete(request: LlmRequest): LlmResponse {
                calls++
                delay(500)
                return LlmResponse(content = "никогда", model = "main-model", mode = "live")
            }
        }
        val env = Env(
            hanging,
            configModifier = { it.copy(llmTimeoutMs = 50, maxLlmRetries = 1) },
            degrade = true,
        )
        try {
            val response = env.agent.chat(DEFAULT_USER_ID, AiChatRequest("Привет", client = "web"))
            assertEquals("degraded", response.mode)
            assertEquals("fallback", response.model)
            assertTrue(response.answer.contains("недоступна", ignoreCase = true))
            assertTrue(response.answer.contains("не ответила вовремя"), response.answer)
            assertEquals(2, hanging.calls, "должен быть таймаут и один повтор")
            val metrics = env.metrics.render()
            assertTrue(metrics.contains("error_code=\"upstream_timeout\""))
            assertTrue(metrics.contains("ai_degraded_fallback_total{reason=\"upstream_timeout\"} 1"))
            val summary = env.analytics.summary(
                Instant.now().minus(1, ChronoUnit.HOURS),
                Instant.now().plus(1, ChronoUnit.HOURS),
            )
            assertEquals(1, summary.errorRequests)
            assertEquals(1, summary.llmRetries)
        } finally {
            env.close()
        }
    }

    @Test
    fun concurrentCallsQueueAndTimedOutQueueGivesClearError() = runBlocking {
        val enteredModel = CompletableDeferred<Unit>()
        val slow = object : LlmClient {
            override suspend fun complete(request: LlmRequest): LlmResponse {
                enteredModel.complete(Unit)
                delay(400)
                return LlmResponse(
                    content = "Медленный ответ",
                    model = request.model,
                    mode = "live",
                    promptTokens = 10,
                    completionTokens = 5,
                )
            }
        }
        val env = Env(
            slow,
            configModifier = {
                it.copy(
                    maxConcurrentLlmCalls = 1,
                    llmQueueTimeoutMs = 100,
                    maxLlmRetries = 0,
                )
            },
        )
        try {
            val first = async {
                env.agent.chat(DEFAULT_USER_ID, AiChatRequest("Первый запрос", client = "web"))
            }
            enteredModel.await()
            val second = async {
                runCatching { env.agent.chat(DEFAULT_USER_ID, AiChatRequest("Второй запрос", client = "web")) }
            }
            val firstResult = first.await()
            assertEquals("Медленный ответ", firstResult.answer)
            val error = second.await().exceptionOrNull()
            assertTrue(error is UpstreamException, "ожидался queue_timeout, получено $error")
            assertEquals("queue_timeout", (error as UpstreamException).code)
            assertTrue(error.message.orEmpty().contains("перегружен"))
            val metrics = env.metrics.render()
            assertTrue(metrics.contains("ai_llm_queue_timeouts_total 1"))
            assertTrue(metrics.contains("ai_llm_queue_wait_seconds_count"))
        } finally {
            env.close()
        }
    }

    @Test
    fun routesSimpleToCheapModelComplexToMainAndKeepsPromptCompact() = runBlocking {
        val fake = DynamicLlm { request, _ ->
            LlmResponse(content = "Ок", model = request.model, mode = "live", promptTokens = 10, completionTokens = 5)
        }
        val env = Env(fake)
        try {
            val simple = env.agent.chat(DEFAULT_USER_ID, AiChatRequest("Сколько заметок?", client = "web"))
            assertEquals("cheap-model", simple.model)
            assertEquals("cheap-model", fake.calls.first().model)
            val systemPrompt = fake.calls.first().messages.first { it.role == "system" }.content
            assertTrue(systemPrompt.length < 1200, "системный промпт должен быть компактным: ${systemPrompt.length}")
            assertTrue(fake.calls.first().tools.all { it.description.length < 100 }, "описания инструментов короткие")

            val complex = env.agent.chat(
                DEFAULT_USER_ID,
                AiChatRequest("Создай заметку: Тест — текст", client = "web"),
            )
            assertEquals("main-model", complex.model)
            assertEquals("main-model", fake.calls.last().model)
            val rendered = env.metrics.render()
            assertTrue(rendered.contains("ai_model_routes_total{model=\"cheap-model\",tier=\"simple\"} 1"))
            assertTrue(rendered.contains("ai_model_routes_total{model=\"main-model\",tier=\"complex\"} 1"))
        } finally {
            env.close()
        }
    }
}
