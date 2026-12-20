package com.secondbrain.server

import com.secondbrain.server.domain.InMemoryNoteRepository
import com.secondbrain.server.domain.NoteNotFoundException
import com.secondbrain.server.domain.NoteService
import com.secondbrain.server.domain.ValidationException
import com.secondbrain.shared.AiAskRequest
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
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.serialization.json.Json
import org.slf4j.event.Level
import java.time.Instant

fun main() {
    val port = System.getenv("PORT")?.toIntOrNull() ?: 8081
    embeddedServer(Netty, port = port, host = "0.0.0.0") {
        module()
    }.start(wait = true)
}

fun Application.module() {
    val config = AppConfig.fromEnv()
    val noteRepository = InMemoryNoteRepository()
    val notes = NoteService(noteRepository)
    val ai = AiService(config, notes)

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
            call.respond(
                HealthResponse(
                    status = "ok",
                    service = "second-brain",
                    aiMode = if (config.deepSeekApiKey.isBlank()) "mock" else "live",
                    time = Instant.now().toString(),
                    notesCount = notes.countActive(),
                ),
            )
        }

        post(ApiRoutes.AI_ASK) {
            val request = call.receive<AiAskRequest>()
            if (request.question.isBlank()) {
                call.respond(
                    HttpStatusCode.BadRequest,
                    ApiError("empty_question", "Поле question не должно быть пустым"),
                )
                return@post
            }
            try {
                call.respond(ai.ask(request))
            } catch (e: UpstreamException) {
                call.application.log.warn("AI upstream error: {}", e.message)
                call.respond(
                    HttpStatusCode.BadGateway,
                    ApiError("ai_upstream_error", e.message ?: "Ошибка обращения к модели"),
                )
            }
        }

        noteRoutes(notes)

        get("/api") {
            call.respondText(
                "Second Brain API. Health: ${ApiRoutes.HEALTH}",
                ContentType.Text.Plain,
            )
        }
    }

    configureStaticWeb()
}
