package com.secondbrain.server.agent

import com.secondbrain.server.config.AppConfig
import com.secondbrain.server.domain.DEFAULT_USER_ID
import com.secondbrain.server.domain.NoteDraft
import com.secondbrain.server.domain.NoteService
import com.secondbrain.server.llm.LlmClient
import com.secondbrain.server.llm.LlmRequest
import com.secondbrain.server.llm.LlmResponse
import com.secondbrain.server.llm.LlmToolCall
import com.secondbrain.server.llm.MockLlmClient
import com.secondbrain.server.rag.RagService
import com.secondbrain.server.storage.AiRunStore
import com.secondbrain.server.storage.ConversationStore
import com.secondbrain.server.storage.PendingActionStore
import com.secondbrain.server.storage.SqliteDatabase
import com.secondbrain.server.storage.SqliteNoteRepository
import com.secondbrain.shared.AiChatRequest
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AgentServiceTest {
    private class Env(
        llm: LlmClient = MockLlmClient(),
        failureInjection: Set<String> = emptySet(),
    ) {
        private val file = File.createTempFile("second-brain-test-", ".db").also { it.delete() }
        val db = SqliteDatabase(file.absolutePath)
        val notes = NoteService(SqliteNoteRepository(db))
        val rag = RagService(db)
        val tools = ToolRegistry(notes, rag, failureInjection)
        val config = AppConfig(
            deepSeekApiKey = "",
            deepSeekBaseUrl = "https://api.deepseek.com",
            deepSeekModel = "deepseek-flash",
            corsAllowedHosts = emptyList(),
            databasePath = file.absolutePath,
        )
        val agent = AgentService(
            config = config,
            llm = llm,
            tools = tools,
            rag = rag,
            conversations = ConversationStore(db),
            pendingActions = PendingActionStore(db),
            runs = AiRunStore(db),
        )

        suspend fun seed(title: String, body: String, tags: List<String> = emptyList()) {
            val note = notes.create(NoteDraft(title, body, tags), DEFAULT_USER_ID)
            rag.indexNote(note)
        }

        fun close() {
            db.close()
            file.delete()
        }
    }

    @Test
    fun twoToolsInRowRequireConfirmationAndCreateNote() = runBlocking {
        val env = Env()
        try {
            env.seed("Проект Альфа: созвон", "Обсудили сроки запуска проекта Альфа")
            env.seed("Проект Альфа: бюджет", "Бюджет проекта Альфа на квартал")

            val response = env.agent.chat(
                DEFAULT_USER_ID,
                AiChatRequest(
                    message = "Найди заметки про Альфа и создай заметку с итогом",
                    client = "web",
                ),
            )

            assertEquals(2, response.toolCalls.size)
            assertEquals("search_notes", response.toolCalls[0].tool)
            assertEquals("ok", response.toolCalls[0].status)
            assertEquals("create_note", response.toolCalls[1].tool)
            assertEquals("pending_confirmation", response.toolCalls[1].status)
            val pending = assertNotNull(response.pendingAction)
            assertEquals("create_note", pending.tool)
            assertTrue(pending.summary.contains("Итог"))
            assertEquals(2, env.notes.countActive(DEFAULT_USER_ID), "мутация не должна выполняться до подтверждения")
            assertTrue(response.sources.isNotEmpty(), "RAG должен вернуть источники по запросу")
            assertEquals("lexical", response.ragMode)
            assertEquals("Найди заметки про Альфа и создай заметку с итогом", response.ragQuery)
            assertTrue(response.sources.all { it.score > 0.0 }, "RAG-источники должны содержать score")
            assertEquals(response.pendingActions.single(), response.pendingAction)

            val confirmed = env.agent.confirm(DEFAULT_USER_ID, pending.id)
            assertTrue(confirmed.answer.contains("Готово"))
            assertEquals("executed", confirmed.toolCalls.single().status)
            assertEquals(3, env.notes.countActive(DEFAULT_USER_ID))
            val created = env.notes.list(com.secondbrain.server.domain.NoteFilter(query = "Итог"), DEFAULT_USER_ID)
                .single()
            assertTrue(created.body.contains("Проект Альфа: созвон"))

            val repeated = env.agent.confirm(DEFAULT_USER_ID, pending.id)
            assertTrue(repeated.answer.contains("уже выполнено"))
            assertEquals(3, env.notes.countActive(DEFAULT_USER_ID))
        } finally {
            env.close()
        }
    }

    @Test
    fun asksClarifyingQuestionWhenDataIsMissing() = runBlocking {
        val env = Env()
        try {
            val first = env.agent.chat(DEFAULT_USER_ID, AiChatRequest("Создай заметку", client = "android"))
            assertNull(first.pendingAction)
            assertTrue(first.toolCalls.isEmpty())
            assertTrue(first.answer.contains("Уточните", ignoreCase = true))
            assertEquals(0, env.notes.countActive(DEFAULT_USER_ID))

            val second = env.agent.chat(
                DEFAULT_USER_ID,
                AiChatRequest(
                    message = "Созвон с командой — обсудили сроки",
                    conversationId = first.conversationId,
                    client = "android",
                ),
            )
            val pending = assertNotNull(second.pendingAction)
            assertTrue(pending.summary.contains("Созвон с командой"))

            env.agent.confirm(DEFAULT_USER_ID, pending.id)
            val created = env.notes.list().single()
            assertEquals("Созвон с командой", created.title)
            assertEquals("обсудили сроки", created.body)
        } finally {
            env.close()
        }
    }

    @Test
    fun toolFailureIsReportedWithoutInventingResult() = runBlocking {
        val env = Env(failureInjection = setOf("search_notes"))
        try {
            val response = env.agent.chat(
                DEFAULT_USER_ID,
                AiChatRequest("Найди заметки про проект", client = "web"),
            )
            val call = response.toolCalls.single()
            assertEquals("search_notes", call.tool)
            assertEquals("error", call.status)
            assertTrue(response.answer.contains("Не удалось"), "ответ должен сообщать об ошибке: ${response.answer}")
            assertTrue(response.answer.contains("search_notes"))
            assertNull(response.pendingAction)
            assertEquals(0, env.notes.countActive(DEFAULT_USER_ID))
        } finally {
            env.close()
        }
    }

    @Test
    fun mutationFailureOnConfirmMarksActionFailed() = runBlocking {
        val env = Env(failureInjection = setOf("create_note"))
        try {
            val response = env.agent.chat(
                DEFAULT_USER_ID,
                AiChatRequest("Создай заметку: Тест — текст", client = "web"),
            )
            val pending = assertNotNull(response.pendingAction, "response=$response")
            assertEquals(0, env.notes.countActive(DEFAULT_USER_ID))

            val confirmed = env.agent.confirm(DEFAULT_USER_ID, pending.id)
            assertTrue(confirmed.answer.contains("Не удалось выполнить действие"))
            assertEquals("failed", confirmed.toolCalls.single().status)
            assertEquals(0, env.notes.countActive(DEFAULT_USER_ID))
            assertTrue(env.agent.confirm(DEFAULT_USER_ID, pending.id).answer.contains("уже обработано"))
        } finally {
            env.close()
        }
    }

    @Test
    fun cancelDoesNotExecuteMutation() = runBlocking {
        val env = Env()
        try {
            val response = env.agent.chat(
                DEFAULT_USER_ID,
                AiChatRequest("Создай заметку: Черновик — не сохранять", client = "web"),
            )
            val pending = assertNotNull(response.pendingAction)
            val cancelled = env.agent.cancel(DEFAULT_USER_ID, pending.id)
            assertTrue(cancelled.answer.contains("отменено", ignoreCase = true))
            assertEquals("cancelled", cancelled.toolCalls.single().status)
            assertEquals(0, env.notes.countActive(DEFAULT_USER_ID))

            val after = env.agent.confirm(DEFAULT_USER_ID, pending.id)
            assertTrue(after.answer.contains("уже обработано"))
            assertEquals(0, env.notes.countActive(DEFAULT_USER_ID))
        } finally {
            env.close()
        }
    }

    @Test
    fun arbitraryTwoReadToolsInARowAreExecutedByLoop() = runBlocking {
        val fake = ScriptedLlm(
            listOf(
                LlmResponse(
                    content = "",
                    toolCalls = listOf(
                        LlmToolCall(
                            id = "call-1",
                            name = "search_notes",
                            arguments = """{"query":"Альфа"}""",
                        ),
                    ),
                    model = "fake",
                    mode = "live",
                    promptTokens = 10,
                    completionTokens = 5,
                ),
                LlmResponse(
                    content = "",
                    toolCalls = listOf(
                        LlmToolCall(
                            id = "call-2",
                            name = "count_notes",
                            arguments = """{"tag":"работа"}""",
                        ),
                    ),
                    model = "fake",
                    mode = "live",
                    promptTokens = 12,
                    completionTokens = 5,
                ),
                LlmResponse(
                    content = "Нашёл заметки и посчитал их.",
                    model = "fake",
                    mode = "live",
                    promptTokens = 14,
                    completionTokens = 8,
                ),
            ),
        )
        val env = Env(llm = fake)
        try {
            env.seed("Проект Альфа", "Текст про Альфа", listOf("работа"))
            val response = env.agent.chat(DEFAULT_USER_ID, AiChatRequest("Сложный запрос", client = "web"))
            assertEquals(listOf("search_notes", "count_notes"), response.toolCalls.map { it.tool })
            assertTrue(response.toolCalls.all { it.status == "ok" })
            assertEquals("Нашёл заметки и посчитал их.", response.answer)
            assertEquals(3, fake.calls.size)
            assertTrue(response.promptTokens > 0)
            assertTrue(response.completionTokens > 0)
        } finally {
            env.close()
        }
    }

    @Test
    fun legacyNoErrorMarkerIsGuardedWhenToolFails() = runBlocking {
        val fake = ScriptedLlm(
            listOf(
                LlmResponse(
                    content = "",
                    toolCalls = listOf(
                        LlmToolCall(id = "c1", name = "count_notes", arguments = "{}"),
                    ),
                    model = "fake",
                    mode = "live",
                ),
                LlmResponse(
                    content = "У вас 42 заметки.",
                    model = "fake",
                    mode = "live",
                ),
            ),
        )
        val env = Env(llm = fake, failureInjection = setOf("count_notes"))
        try {
            val response = env.agent.chat(DEFAULT_USER_ID, AiChatRequest("Сколько заметок?", client = "web"))
            assertTrue(response.answer.contains("Инструмент вернул ошибку"))
            assertTrue(response.answer.contains("count_notes"))
        } finally {
            env.close()
        }
    }

    @Test
    fun createsManyPendingNotesInOneTurnAndConfirmsAllIndependently() = runBlocking {
        val env = Env()
        try {
            val response = env.agent.chat(
                DEFAULT_USER_ID,
                AiChatRequest("Создай 10 заметок на тему «Планирование отпуска»", client = "web"),
            )
            assertEquals(10, response.pendingActions.size)
            assertEquals(response.pendingActions.first(), response.pendingAction)
            assertEquals(10, response.toolCalls.count { it.tool == "create_note" && it.status == "pending_confirmation" })
            assertEquals(0, env.notes.countActive(DEFAULT_USER_ID), "до подтверждения заметки не создаются")
            assertTrue(response.answer.contains("10"), "ответ должен сообщать о количестве карточек: ${response.answer}")

            for (action in response.pendingActions) {
                val confirmed = env.agent.confirm(DEFAULT_USER_ID, action.id)
                assertEquals("executed", confirmed.toolCalls.single().status)
            }
            assertEquals(10, env.notes.countActive(DEFAULT_USER_ID))
            assertTrue(
                env.notes.list().all { it.tags.contains("черновики") },
                "все созданные заметки должны быть результатом пакетного сценария",
            )
        } finally {
            env.close()
        }
    }

    @Test
    fun multiplePendingActionsCanBeConfirmedAndCancelledIndependently() = runBlocking {
        val env = Env()
        try {
            val response = env.agent.chat(
                DEFAULT_USER_ID,
                AiChatRequest("Создай 4 заметки про проект Альфа", client = "android"),
            )
            assertEquals(4, response.pendingActions.size)
            val (first, second, third, fourth) = response.pendingActions

            assertEquals("executed", env.agent.confirm(DEFAULT_USER_ID, first.id).toolCalls.single().status)
            assertEquals("executed", env.agent.confirm(DEFAULT_USER_ID, third.id).toolCalls.single().status)
            assertEquals("cancelled", env.agent.cancel(DEFAULT_USER_ID, second.id).toolCalls.single().status)
            assertEquals(2, env.notes.countActive(DEFAULT_USER_ID))

            assertTrue(env.agent.confirm(DEFAULT_USER_ID, second.id).answer.contains("уже обработано"))
            assertEquals("executed", env.agent.confirm(DEFAULT_USER_ID, fourth.id).toolCalls.single().status)
            assertEquals(3, env.notes.countActive(DEFAULT_USER_ID))
        } finally {
            env.close()
        }
    }

    @Test
    fun loopContinuesAfterPendingActionUntilModelFinishes() = runBlocking {
        val fake = ScriptedLlm(
            listOf(
                LlmResponse(
                    content = "",
                    toolCalls = listOf(
                        LlmToolCall(id = "c1", name = "create_note", arguments = """{"title":"Первая","body":"A"}"""),
                    ),
                    model = "fake",
                    mode = "live",
                ),
                LlmResponse(
                    content = "",
                    toolCalls = listOf(
                        LlmToolCall(id = "c2", name = "create_note", arguments = """{"title":"Вторая","body":"B"}"""),
                    ),
                    model = "fake",
                    mode = "live",
                ),
                LlmResponse(
                    content = "Подготовил две заметки к подтверждению.",
                    model = "fake",
                    mode = "live",
                ),
            ),
        )
        val env = Env(llm = fake)
        try {
            val response = env.agent.chat(DEFAULT_USER_ID, AiChatRequest("Создай две заметки", client = "web"))
            assertEquals(2, response.pendingActions.size)
            assertEquals(2, response.toolCalls.count { it.status == "pending_confirmation" })
            assertEquals(0, env.notes.countActive(DEFAULT_USER_ID))
            assertEquals("Подготовил две заметки к подтверждению.", response.answer)
            assertEquals(3, fake.calls.size)
            val lastToolMessage = fake.calls.last().messages.last { it.role == "tool" }
            assertTrue(lastToolMessage.content.contains("pending_confirmation"))
        } finally {
            env.close()
        }
    }

    @Test
    fun nudgesModelWhenItStopsBeforeRequestedNoteCount() = runBlocking {
        val fake = ScriptedLlm(
            listOf(
                LlmResponse(
                    content = "",
                    toolCalls = listOf(
                        LlmToolCall(id = "c1", name = "create_note", arguments = """{"title":"Одна","body":"A"}"""),
                    ),
                    model = "fake",
                    mode = "live",
                ),
                LlmResponse(
                    content = "Готова одна заметка.",
                    model = "fake",
                    mode = "live",
                ),
                LlmResponse(
                    content = "",
                    toolCalls = listOf(
                        LlmToolCall(id = "c2", name = "create_note", arguments = """{"title":"Две","body":"B"}"""),
                    ),
                    model = "fake",
                    mode = "live",
                ),
                LlmResponse(
                    content = "Готовы две заметки.",
                    model = "fake",
                    mode = "live",
                ),
            ),
        )
        val env = Env(llm = fake)
        try {
            val response = env.agent.chat(DEFAULT_USER_ID, AiChatRequest("Создай 2 заметки на тему тест", client = "web"))
            assertEquals(2, response.pendingActions.size)
            assertEquals("Готовы две заметки.", response.answer)
            assertEquals(4, fake.calls.size)
            val nudge = fake.calls[2].messages.last { it.role == "user" && it.content.contains("Не останавливайся") }
            assertTrue(nudge.content.contains("Уже подготовлено карточек create_note: 1"))
        } finally {
            env.close()
        }
    }

    private class ScriptedLlm(private val responses: List<LlmResponse>) : LlmClient {
        val calls = mutableListOf<LlmRequest>()
        override suspend fun complete(request: LlmRequest): LlmResponse {
            calls += request
            return responses[calls.size - 1]
        }
    }
}
