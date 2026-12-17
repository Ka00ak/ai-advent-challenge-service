package com.example.day31.server

import com.example.day31.shared.ApiError
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.log
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import java.io.File

/**
 * Раздаёт собранный веб (wasmJs distribution) с того же сервера.
 * Включается переменной WEB_DIR (в Docker: /app/web).
 */
fun Application.configureStaticWeb() {
    val webDir = System.getenv("WEB_DIR")
        ?.takeIf { it.isNotBlank() }
        ?.let { File(it) }
        ?: return

    if (!webDir.isDirectory) {
        log.warn("WEB_DIR={} не найден — веб-статику не раздаю", webDir.path)
        return
    }

    val root = webDir.canonicalFile

    routing {
        get("/") {
            call.respondWebFile(root, "index.html")
        }

        get("/{path...}") {
            val relativePath = (call.parameters.getAll("path") ?: emptyList()).joinToString("/")
            if (relativePath.startsWith("api/")) {
                call.respond(HttpStatusCode.NotFound, ApiError("not_found", "Not found"))
                return@get
            }

            val candidate = root.resolve(relativePath).canonicalFile
            val insideRoot = candidate.toPath().startsWith(root.toPath())

            when {
                insideRoot && candidate.isFile -> call.respondWebFile(root, relativePath)
                relativePath.contains('.') -> call.respond(
                    HttpStatusCode.NotFound,
                    ApiError("not_found", "Not found"),
                )
                else -> call.respondWebFile(root, "index.html")
            }
        }
    }
}

private suspend fun ApplicationCall.respondWebFile(root: File, relativePath: String) {
    val file = root.resolve(relativePath).canonicalFile
    if (!file.toPath().startsWith(root.toPath()) || !file.isFile) {
        respond(HttpStatusCode.NotFound, ApiError("not_found", "Not found"))
        return
    }

    val contentType = when (file.extension.lowercase()) {
        "html" -> ContentType.Text.Html.withParameter("charset", "utf-8")
        "js" -> ContentType.Application.JavaScript
        "wasm" -> ContentType.parse("application/wasm")
        "css" -> ContentType.Text.CSS
        "json", "map" -> ContentType.Application.Json
        "png" -> ContentType.Image.PNG
        "svg" -> ContentType.parse("image/svg+xml")
        "ico" -> ContentType.parse("image/x-icon")
        "woff2" -> ContentType.parse("font/woff2")
        else -> ContentType.Application.OctetStream
    }

    respondBytes(file.readBytes(), contentType, HttpStatusCode.OK)
}
