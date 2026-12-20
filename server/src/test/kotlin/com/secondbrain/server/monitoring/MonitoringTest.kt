package com.secondbrain.server.monitoring

import com.secondbrain.server.agent.AgentService
import com.secondbrain.server.agent.ToolRegistry
import com.secondbrain.server.config.AppConfig
import com.secondbrain.server.domain.DEFAULT_USER_ID
import com.secondbrain.server.domain.NoteService
import com.secondbrain.server.llm.LlmClient
import com.secondbrain.server.llm.LlmRequest
import com.secondbrain.server.llm.LlmResponse
import com.secondbrain.server.llm.LlmToolCall
import com.secondbrain.server.llm.MockLlmClient
import com.secondbrain.server.llm.UpstreamException
import com.secondbrain.server.metrics.MetricsRegistry
import com.secondbrain.server.rag.RagService
import com.secondbrain.server.storage.AiRunStore
import com.secondbrain.server.storage.AnalyticsStore
import com.secondbrain.server.storage.ConversationStore
import com.secondbrain.server.storage.PendingActionStore
import com.secondbrain.server.storage.SqliteDatabase
import com.secondbrain.server.storage.SqliteNoteRepository
import com.secondbrain.shared.AiChatRequest
import kotlinx.coroutines.runBlocking
import java.io.File
import java.sql.DriverManager
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class MonitoringTest {
    private class Env(
        llm: LlmClient = MockLlmClient(),
        failureInjection: Set<String> = emptySet(),
        maxRetries: Int = 1,
    ) {
        private val file = File.createTempFile("second-brain-monitoring-", ".db").also { it.delete() }
        val db = SqliteDatabase(file.absolutePath)
        val notes = NoteService(SqliteNoteRepository(db))
        val rag = RagService(db)
        val tools = ToolRegistry(notes, rag, failureInjection)
        val metrics = MetricsRegistry()
        val analytics = AnalyticsStore(db)
        val config = AppConfig(
            deepSeekApiKey = "live-key",
            deepSeekBaseUrl = "https://api.deepseek.com",
            deepSeekModel = "deepseek-flash",
            corsAllowedHosts = emptyList(),
            databasePath = file.absolutePath,
            inputCostPer1M = 2.0,
            outputCostPer1M = 4.0,
            maxLlmRetries = maxRetries,
            llmRetryDelayMs = 0,
        )
        val agent = AgentService(
            config = config,
            llm = llm,
            tools = tools,
            rag = rag,
            conversations = ConversationStore(db),
            pendingActions = PendingActionStore(db),
            runs = AiRunStore(db),
            metrics = metrics,
        )

        fun close() {
            db.close()
            file.delete()
        }
    }

    @Test
    fun chatStoresCostLlmsAndRepeatedRequests() = runBlocking {
        val fake = ScriptedLlm(
            listOf(
                Result.success(
                    LlmResponse(
                        content = "",
                        toolCalls = listOf(LlmToolCall("c1", "count_notes", "{}")),
                        model = "test-model",
                        mode = "live",
                        promptTokens = 100,
                        completionTokens = 50,
                    ),
                ),
                Result.success(
                    LlmResponse(
                        content = "У вас 0 заметок.",
                        model = "test-model",
                        mode = "live",
                        promptTokens = 200,
                        completionTokens = 100,
                    ),
                ),
                Result.success(
                    LlmResponse(
                        content = "По-прежнему 0 заметок.",
                        model = "test-model",
                        mode = "live",
                        promptTokens = 200,
                        completionTokens = 100,
                    ),
                ),
            ),
        )
        val env = Env(llm = fake)
        try {
            val first = env.agent.chat(DEFAULT_USER_ID, AiChatRequest("Сколько заметок?", client = "web"))
            val second = env.agent.chat(
                DEFAULT_USER_ID,
                AiChatRequest("  сколько заметок?  ", client = "web"),
            )
            val from = Instant.now().minus(1, ChronoUnit.HOURS)
            val to = Instant.now().plus(1, ChronoUnit.HOURS)
            val summary = env.analytics.summary(from, to)
            assertEquals(2, summary.requests)
            assertEquals(2, summary.okRequests)
            assertEquals(0, summary.errorRequests)
            assertEquals(500, summary.promptTokens)
            assertEquals(250, summary.completionTokens)
            assertEquals(0.002, summary.costUsd, 1e-9)
            assertEquals(3, summary.llmCalls)
            assertEquals(0, summary.llmRetries)
            assertEquals(1, summary.repeatedRequests)
            assertEquals(1, summary.toolCalls)
            assertEquals(0, summary.toolErrors)

            val top = env.analytics.top(from, to, "cost", 5)
            assertEquals(2, top.size)
            assertTrue(top.any { it.conversationId == first.conversationId })
            assertTrue(top.all { it.requestId.isNotBlank() })

            val tools = env.analytics.tools(from, to)
            assertEquals("count_notes", tools.single().tool)
            assertEquals(1, tools.single().calls)
            assertEquals(0, tools.single().errors)

            val rendered = env.metrics.render()
            assertTrue(rendered.contains("ai_requests_total{"))
            assertTrue(rendered.contains("ai_llm_tokens_total{"))
            assertTrue(rendered.contains("ai_repeated_requests_total 1"))
            assertTrue(rendered.contains("ai_llm_cost_usd_total{model=\"test-model\"} 0.002"))
            assertTrue(second.answer.contains("0 заметок"))
        } finally {
            env.close()
        }
    }

    @Test
    fun nonRetryableUpstreamErrorIsRecordedWithCode() = runBlocking {
        val fake = ScriptedLlm(
            listOf(
                Result.failure(UpstreamException("bad key", "upstream_http_401", retryable = false)),
            ),
        )
        val env = Env(llm = fake, maxRetries = 2)
        try {
            val error = runCatching {
                env.agent.chat(DEFAULT_USER_ID, AiChatRequest("Привет", client = "web"))
            }.exceptionOrNull()
            assertTrue(error is UpstreamException)
            assertEquals("upstream_http_401", (error as UpstreamException).code)
            val from = Instant.now().minus(1, ChronoUnit.HOURS)
            val to = Instant.now().plus(1, ChronoUnit.HOURS)
            val summary = env.analytics.summary(from, to)
            assertEquals(1, summary.requests)
            assertEquals(1, summary.errorRequests)
            assertEquals(1.0, summary.errorRate, 1e-9)
            assertEquals(1, summary.llmCalls)
            assertEquals(0, summary.llmRetries)
            val errors = env.analytics.errors(from, to)
            assertTrue(errors.any { it.source == "run" && it.errorCode == "upstream_http_401" && it.count == 1 })
            assertTrue(env.metrics.render().contains("error_code=\"upstream_http_401\""))
        } finally {
            env.close()
        }
    }

    @Test
    fun retryableErrorIsRetriedAndCounted() = runBlocking {
        val fake = ScriptedLlm(
            listOf(
                Result.failure(UpstreamException("overloaded", "upstream_http_5xx", retryable = true)),
                Result.success(
                    LlmResponse(
                        content = "Готово",
                        model = "test-model",
                        mode = "live",
                        promptTokens = 10,
                        completionTokens = 5,
                    ),
                ),
            ),
        )
        val env = Env(llm = fake, maxRetries = 1)
        try {
            val response = env.agent.chat(DEFAULT_USER_ID, AiChatRequest("Привет", client = "web"))
            assertEquals("Готово", response.answer)
            val from = Instant.now().minus(1, ChronoUnit.HOURS)
            val to = Instant.now().plus(1, ChronoUnit.HOURS)
            val summary = env.analytics.summary(from, to)
            assertEquals(1, summary.requests)
            assertEquals(1, summary.okRequests)
            assertEquals(2, summary.llmCalls)
            assertEquals(1, summary.llmRetries)
            assertEquals(2, fake.calls.size)
            assertTrue(env.metrics.render().contains("ai_llm_retries_total{"))
        } finally {
            env.close()
        }
    }

    @Test
    fun toolFailureMarksRunDegradedAndExposesToolError() = runBlocking {
        val env = Env(failureInjection = setOf("search_notes"))
        try {
            env.agent.chat(DEFAULT_USER_ID, AiChatRequest("Найди заметки про проект", client = "web"))
            val from = Instant.now().minus(1, ChronoUnit.HOURS)
            val to = Instant.now().plus(1, ChronoUnit.HOURS)
            val summary = env.analytics.summary(from, to)
            assertEquals(1, summary.requests)
            assertEquals(1, summary.degradedRequests)
            assertEquals(0, summary.errorRequests)
            assertEquals(1.0, summary.errorRate, 1e-9)
            assertEquals(1, summary.toolErrors)
            val errors = env.analytics.errors(from, to)
            assertTrue(errors.any { it.source == "tool:search_notes" && it.errorCode == "tool_unavailable" })
            val top = env.analytics.top(from, to, "latency", 1).single()
            val details = env.analytics.runDetails(top.requestId)
            assertNotNull(details)
            assertTrue(details.toString().contains("search_notes"))
            assertTrue(env.metrics.render().contains("ai_tool_calls_total{error_code=\"tool_unavailable\",status=\"error\",tool=\"search_notes\"}"))
        } finally {
            env.close()
        }
    }

    @Test
    fun invalidToolCallArgumentsAreSanitizedBeforeResending() = runBlocking {
        val fake = ScriptedLlm(
            listOf(
                Result.success(
                    LlmResponse(
                        content = "",
                        toolCalls = listOf(
                            LlmToolCall(id = "c1", name = "create_note", arguments = """{"title":"обрезанный json"""),
                        ),
                        model = "test-model",
                        mode = "live",
                        promptTokens = 10,
                        completionTokens = 5,
                    ),
                ),
                Result.success(
                    LlmResponse(
                        content = "Повторил корректно",
                        model = "test-model",
                        mode = "live",
                        promptTokens = 10,
                        completionTokens = 5,
                    ),
                ),
            ),
        )
        val env = Env(llm = fake)
        try {
            val response = env.agent.chat(
                DEFAULT_USER_ID,
                AiChatRequest("Создай заметку: Тест — длинный текст", client = "web"),
            )
            assertTrue(response.answer.contains("Повторил корректно"))
            val assistantMessage = fake.calls[1].messages.last { it.role == "assistant" }
            assertEquals("{}", assistantMessage.toolCalls.single().arguments)
            val summary = env.analytics.summary(
                Instant.now().minus(1, ChronoUnit.HOURS),
                Instant.now().plus(1, ChronoUnit.HOURS),
            )
            assertEquals(1, summary.degradedRequests)
            assertEquals(1, summary.toolErrors)
            assertTrue(response.toolCalls.single().resultSummary.orEmpty().contains("JSON"))
        } finally {
            env.close()
        }
    }

    @Test
    fun migratesVersionOneSchemaToVersionTwo() {
        val file = File.createTempFile("second-brain-v1-", ".db").also { it.delete() }
        try {
            DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}").use { conn ->
                conn.createStatement().use { st ->
                    st.executeUpdate(
                        """
                        CREATE TABLE ai_runs (
                            id TEXT PRIMARY KEY,
                            user_id TEXT NOT NULL,
                            conversation_id TEXT,
                            request_id TEXT NOT NULL,
                            client TEXT NOT NULL,
                            model TEXT NOT NULL,
                            mode TEXT NOT NULL,
                            prompt_tokens INTEGER NOT NULL DEFAULT 0,
                            completion_tokens INTEGER NOT NULL DEFAULT 0,
                            latency_ms INTEGER NOT NULL DEFAULT 0,
                            tool_count INTEGER NOT NULL DEFAULT 0,
                            error TEXT,
                            created_at TEXT NOT NULL
                        )
                        """.trimIndent(),
                    )
                    st.executeUpdate(
                        """
                        CREATE TABLE tool_calls (
                            id INTEGER PRIMARY KEY AUTOINCREMENT,
                            run_id TEXT NOT NULL,
                            tool_name TEXT NOT NULL,
                            arguments TEXT NOT NULL,
                            status TEXT NOT NULL,
                            result_summary TEXT,
                            duration_ms INTEGER NOT NULL DEFAULT 0,
                            created_at TEXT NOT NULL
                        )
                        """.trimIndent(),
                    )
                    st.executeUpdate(
                        """
                        INSERT INTO ai_runs(id, user_id, request_id, client, model, mode, prompt_tokens, completion_tokens, latency_ms, tool_count, created_at)
                        VALUES('r1', 'default', 'req1', 'web', 'mock', 'mock', 10, 5, 100, 0, '${Instant.now()}')
                        """.trimIndent(),
                    )
                    st.executeUpdate("PRAGMA user_version = 1")
                }
            }
            val db = SqliteDatabase(file.absolutePath)
            try {
                val columns = mutableListOf<String>()
                runBlocking {
                    db.withConnection { conn ->
                        conn.createStatement().use { st ->
                            st.executeQuery("PRAGMA table_info(ai_runs)").use { rs ->
                                while (rs.next()) columns += rs.getString("name")
                            }
                        }
                    }
                }
                assertTrue(columns.containsAll(listOf("cost_usd", "status", "error_code", "llm_calls", "llm_retries", "repeated")))
                val summary = runBlocking {
                    AnalyticsStore(db).summary(
                        Instant.now().minus(1, ChronoUnit.HOURS),
                        Instant.now().plus(1, ChronoUnit.HOURS),
                    )
                }
                assertEquals(1, summary.requests)
                assertEquals(10, summary.promptTokens)
            } finally {
                db.close()
            }
        } finally {
            file.delete()
        }
    }

    private class ScriptedLlm(private val results: List<Result<LlmResponse>>) : LlmClient {
        val calls = mutableListOf<LlmRequest>()
        override suspend fun complete(request: LlmRequest): LlmResponse {
            calls += request
            val result = results[calls.size - 1]
            return result.getOrThrow()
        }
    }
}
