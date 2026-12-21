package com.secondbrain.server

import com.secondbrain.server.agent.AgentService
import com.secondbrain.server.agent.ServiceLimitException
import com.secondbrain.server.agent.ToolRegistry
import com.secondbrain.server.config.AppConfig
import com.secondbrain.server.demo.DemoSeeder
import com.secondbrain.server.domain.DEFAULT_USER_ID
import com.secondbrain.server.graph.GraphService
import com.secondbrain.server.domain.NoteNotFoundException
import com.secondbrain.server.domain.NoteService
import com.secondbrain.server.domain.ValidationException
import com.secondbrain.server.llm.LlmClient
import com.secondbrain.server.llm.MockLlmClient
import com.secondbrain.server.llm.OpenAiCompatibleLlmClient
import com.secondbrain.server.llm.UpstreamException
import com.secondbrain.server.metrics.MetricsRegistry
import com.secondbrain.server.rag.OpenAiEmbeddingProvider
import com.secondbrain.server.rag.RagService
import com.secondbrain.server.storage.AiRunStore
import com.secondbrain.server.storage.AnalyticsStore
import com.secondbrain.server.storage.ConversationStore
import com.secondbrain.server.storage.PendingActionStore
import com.secondbrain.server.storage.ResponseCache
import com.secondbrain.server.storage.SqliteDatabase
import com.secondbrain.server.storage.SqliteNoteRepository
import com.secondbrain.shared.AiAskRequest
import com.secondbrain.shared.AiAskResponse
import com.secondbrain.shared.AiChatRequest
import com.secondbrain.shared.ApiError
import com.secondbrain.shared.ApiRoutes
import com.secondbrain.shared.HealthResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.application.log
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.cors.routing.CORS
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.slf4j.event.Level
import java.time.Instant
import java.util.UUID

fun main() {
    val port = System.getenv("PORT")?.toIntOrNull() ?: 8081
    embeddedServer(Netty, port = port, host = "0.0.0.0") {
        module()
    }.start(wait = true)
}

fun Application.module(
    config: AppConfig = AppConfig.fromEnv(),
    llmOverride: LlmClient? = null,
) {
    val db = SqliteDatabase(config.databasePath)
    val noteRepository = SqliteNoteRepository(db)
    val notes = NoteService(noteRepository)
    val embeddingProvider = config.embeddingApiKey.takeIf { it.isNotBlank() }?.let { key ->
        OpenAiEmbeddingProvider(
            apiKey = key,
            baseUrl = config.embeddingBaseUrl,
            model = config.embeddingModel,
        )
    }
    val rag = RagService(db, embeddingProvider)
    val graph = GraphService(notes, db, rag.mode)
    val demoSeeder = DemoSeeder(notes, rag)
    if (config.seedDemoNotes) {
        val seeded = runCatching { runBlocking { demoSeeder.seedIfMissing(DEFAULT_USER_ID) } }
            .onFailure { log.warn("Не удалось добавить демо-заметки: {}", it.message) }
            .getOrDefault(0)
        if (seeded > 0) log.info("Добавлено демо-заметок при старте: {}", seeded)
    }
    val tools = ToolRegistry(notes, rag, config.toolFailureInjection, graph)
    val llm = llmOverride ?: if (config.deepSeekApiKey.isBlank()) {
        MockLlmClient()
    } else {
        OpenAiCompatibleLlmClient(config)
    }
    val metrics = MetricsRegistry()
    val analytics = AnalyticsStore(db)
    val conversations = ConversationStore(db)
    val responseCache = if (config.cacheEnabled) {
        ResponseCache(db, ttlMinutes = config.cacheTtlMinutes)
    } else {
        null
    }
    metrics.setGauge("secondbrain_db_up", 1.0)
    metrics.setGauge("secondbrain_daily_budget_usd", config.dailyBudgetUsd)
    metrics.setGauge(
        "secondbrain_info",
        1.0,
        mapOf(
            "mode" to config.aiMode,
            "rag_mode" to config.ragMode,
            "service" to "second-brain",
            "cache_enabled" to config.cacheEnabled.toString(),
            "cheap_model" to config.cheapModel,
        ),
    )
    val agent = AgentService(
        config = config,
        llm = llm,
        tools = tools,
        rag = rag,
        conversations = conversations,
        pendingActions = PendingActionStore(db),
        runs = AiRunStore(db),
        metrics = metrics,
        cache = responseCache,
        degradeOnUpstreamError = true,
    )

    install(ContentNegotiation) {
        json(
            Json {
                ignoreUnknownKeys = true
                encodeDefaults = true
            },
        )
    }

    install(CallLogging) {
        level = Level.INFO
    }

    install(CORS) {
        if ("*" in config.corsAllowedHosts) {
            anyHost()
        } else {
            config.corsAllowedHosts.forEach { host ->
                allowHost(host, schemes = listOf("http", "https"))
            }
        }
        allowHeader(HttpHeaders.ContentType)
        allowMethod(HttpMethod.Get)
        allowMethod(HttpMethod.Post)
        allowMethod(HttpMethod.Put)
        allowMethod(HttpMethod.Delete)
        allowMethod(HttpMethod.Options)
    }

    install(StatusPages) {
        exception<ValidationException> { call, cause ->
            call.respond(
                HttpStatusCode.BadRequest,
                ApiError("validation_error", cause.message ?: "Некорректные данные"),
            )
        }
        exception<NoteNotFoundException> { call, cause ->
            call.respond(
                HttpStatusCode.NotFound,
                ApiError("note_not_found", cause.message ?: "Заметка не найдена"),
            )
        }
        exception<ServiceLimitException> { call, cause ->
            call.response.header(HttpHeaders.RetryAfter, cause.retryAfterSeconds.toString())
            call.application.log.info(
                "ai_request rejected by limit code={} retry_after={}",
                cause.code,
                cause.retryAfterSeconds,
            )
            call.respond(
                HttpStatusCode.TooManyRequests,
                ApiError(cause.code, cause.message),
            )
        }
        exception<Throwable> { call, cause ->
            call.application.log.error("Unhandled error", cause)
            call.respond(
                HttpStatusCode.InternalServerError,
                ApiError("internal_error", cause.message ?: "Unknown error"),
            )
        }
    }

    routing {
        get(ApiRoutes.HEALTH) {
            val dbOk = runCatching {
                db.withConnection { conn ->
                    conn.createStatement().use { st ->
                        st.executeQuery("SELECT 1").use { rs -> rs.next() }
                    }
                }
            }.getOrDefault(false)
            metrics.setGauge("secondbrain_db_up", if (dbOk) 1.0 else 0.0)
            call.respond(
                HealthResponse(
                    status = if (dbOk) "ok" else "degraded",
                    service = "second-brain",
                    aiMode = config.aiMode,
                    time = Instant.now().toString(),
                    notesCount = if (dbOk) notes.countActive(DEFAULT_USER_ID) else 0,
                    storage = "sqlite",
                    ragMode = rag.mode,
                ),
            )
        }

        post(ApiRoutes.AI_CHAT) {
            val request = call.receive<AiChatRequest>()
            val requestId = call.request.headers["X-Request-Id"]
                ?.takeIf { it.isNotBlank() && it.length <= 128 }
                ?: UUID.randomUUID().toString()
            call.response.header("X-Request-Id", requestId)
            if (request.message.isBlank()) {
                call.respond(
                    HttpStatusCode.BadRequest,
                    ApiError("empty_question", "Поле message не должно быть пустым"),
                )
                return@post
            }
            if (request.message.length > config.maxMessageChars) {
                call.respond(
                    HttpStatusCode.PayloadTooLarge,
                    ApiError(
                        "message_too_long",
                        "Сообщение слишком длинное: ${request.message.length} символов " +
                            "при лимите ${config.maxMessageChars}",
                    ),
                )
                return@post
            }
            if ((request.conversationId?.length ?: 0) > 128) {
                call.respond(
                    HttpStatusCode.BadRequest,
                    ApiError("validation_error", "conversationId слишком длинный"),
                )
                return@post
            }
            try {
                val response = agent.chat(DEFAULT_USER_ID, request, requestId)
                call.application.log.info(
                    "ai_request request_id={} client={} model={} status=ok tools={} prompt_tokens={} completion_tokens={} latency_ms={}",
                    requestId,
                    request.client,
                    response.model,
                    response.toolCalls.size,
                    response.promptTokens,
                    response.completionTokens,
                    response.latencyMs,
                )
                call.respond(response)
            } catch (e: UpstreamException) {
                call.application.log.warn(
                    "ai_request request_id={} client={} status=error error_code={} error={}",
                    requestId,
                    request.client,
                    e.code,
                    e.message,
                )
                call.respond(
                    HttpStatusCode.BadGateway,
                    ApiError("ai_upstream_error", e.message ?: "Ошибка обращения к модели"),
                )
            }
        }

        // Совместимость с прежним API: обычный вопрос без карточки подтверждения.
        post(ApiRoutes.AI_ASK) {
            val request = call.receive<AiAskRequest>()
            if (request.question.isBlank()) {
                call.respond(
                    HttpStatusCode.BadRequest,
                    ApiError("empty_question", "Поле question не должно быть пустым"),
                )
                return@post
            }
            if (request.question.length > config.maxMessageChars) {
                call.respond(
                    HttpStatusCode.PayloadTooLarge,
                    ApiError(
                        "message_too_long",
                        "Вопрос слишком длинный: ${request.question.length} символов " +
                            "при лимите ${config.maxMessageChars}",
                    ),
                )
                return@post
            }
            try {
                val response = agent.chat(
                    DEFAULT_USER_ID,
                    AiChatRequest(
                        message = request.question,
                        client = request.client,
                    ),
                )
                call.respond(
                    AiAskResponse(
                        answer = response.answer,
                        model = response.model,
                        mode = response.mode,
                        promptTokens = response.promptTokens,
                        completionTokens = response.completionTokens,
                        latencyMs = response.latencyMs,
                        contextNotes = response.sources.size,
                    ),
                )
            } catch (e: UpstreamException) {
                call.application.log.warn("AI upstream error: {}", e.message)
                call.respond(
                    HttpStatusCode.BadGateway,
                    ApiError("ai_upstream_error", e.message ?: "Ошибка обращения к модели"),
                )
            }
        }

        post("/api/ai/actions/{id}/confirm") {
            val actionId = call.parameters["id"].orEmpty()
            call.respond(agent.confirm(DEFAULT_USER_ID, actionId))
        }

        post("/api/ai/actions/{id}/cancel") {
            val actionId = call.parameters["id"].orEmpty()
            call.respond(agent.cancel(DEFAULT_USER_ID, actionId))
        }

        noteRoutes(notes, rag)
        graphRoutes(graph, demoSeeder)
        metricsRoutes { metrics.render() }
        internalAnalyticsRoutes(analytics, config.internalApiToken)
        monitoringRoutes(analytics, config)

        get("/api") {
            call.respondText(
                "Second Brain API. Health: ${ApiRoutes.HEALTH}",
                ContentType.Text.Plain,
            )
        }
    }

    configureStaticWeb()
}
