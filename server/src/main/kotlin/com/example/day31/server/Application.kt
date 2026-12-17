package com.example.day31.server

import com.example.day31.shared.ApiError
import com.example.day31.shared.ApiRoutes
import com.example.day31.shared.HealthResponse
import com.example.day31.shared.HelloRequest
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
    val ai = AiService(config)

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
        anyHost()
        allowHeader(HttpHeaders.ContentType)
        allowMethod(HttpMethod.Get)
        allowMethod(HttpMethod.Post)
        allowMethod(HttpMethod.Options)
    }

    install(StatusPages) {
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
                    service = "day31-hello",
                    aiMode = if (config.deepSeekApiKey.isBlank()) "mock" else "live",
                    time = Instant.now().toString(),
                ),
            )
        }

        post(ApiRoutes.AI_HELLO) {
            val request = call.receive<HelloRequest>()
            if (request.prompt.isBlank()) {
                call.respond(
                    HttpStatusCode.BadRequest,
                    ApiError("empty_prompt", "Поле prompt не должно быть пустым"),
                )
                return@post
            }
            try {
                call.respond(ai.hello(request))
            } catch (e: UpstreamException) {
                call.application.log.warn("AI upstream error: {}", e.message)
                call.respond(
                    HttpStatusCode.BadGateway,
                    ApiError("ai_upstream_error", e.message ?: "Ошибка обращения к модели"),
                )
            }
        }

        get("/api") {
            call.respondText(
                "Day 31 hello API. Health: ${ApiRoutes.HEALTH}",
                ContentType.Text.Plain,
            )
        }
    }

    configureStaticWeb()
}
