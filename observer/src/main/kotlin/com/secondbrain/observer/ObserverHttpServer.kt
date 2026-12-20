package com.secondbrain.observer

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import com.secondbrain.shared.ObserverAskRequest
import com.secondbrain.shared.ObserverAskResponse
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.InetSocketAddress
import java.time.Instant
import java.util.concurrent.Executors

class ObserverHttpServer(
    private val config: ObserverConfig,
    private val agent: ObserverAgent,
    private val reportService: ReportService,
) {
    private val server: HttpServer = HttpServer.create(InetSocketAddress("0.0.0.0", config.port), 0)
    private val executor = Executors.newFixedThreadPool(4)

    fun start() {
        server.executor = executor
        server.createContext("/healthz") { exchange ->
            handle(exchange) {
                val body = buildJsonObject {
                    put("status", "ok")
                    put("service", "second-brain-observer")
                    put("time", Instant.now().toString())
                    put("llmMode", if (config.llmApiKey.isBlank()) "mock" else "live")
                    put("telegram", config.telegramToken.isNotBlank())
                }
                respondJson(exchange, 200, observerJson.encodeToString(JsonObject.serializer(), body))
            }
        }
        server.createContext("/ask") { exchange ->
            handle(exchange) {
                if (exchange.requestMethod != "POST") {
                    respondJson(exchange, 405, errorJson("method_not_allowed", "POST required"))
                    return@handle
                }
                if (!authorized(exchange)) {
                    respondJson(exchange, 401, errorJson("unauthorized", "Неверный внутренний токен"))
                    return@handle
                }
                val body = exchange.requestBody.bufferedReader().use { it.readText() }
                val request = runCatching {
                    observerJson.decodeFromString(ObserverAskRequest.serializer(), body)
                }.getOrNull()
                if (request == null || request.question.isBlank()) {
                    respondJson(exchange, 400, errorJson("bad_request", "Некорректный вопрос"))
                    return@handle
                }
                val response = runBlocking { agent.ask(request.question.trim(), request.period) }
                respondJson(
                    exchange,
                    200,
                    observerJson.encodeToString(ObserverAskResponse.serializer(), response),
                )
            }
        }
        server.createContext("/report") { exchange ->
            handle(exchange) {
                if (exchange.requestMethod != "POST") {
                    respondJson(exchange, 405, errorJson("method_not_allowed", "POST required"))
                    return@handle
                }
                if (!authorized(exchange)) {
                    respondJson(exchange, 401, errorJson("unauthorized", "Неверный внутренний токен"))
                    return@handle
                }
                val report = runBlocking { reportService.sendReport() }
                val body = buildJsonObject { put("report", report) }
                respondJson(exchange, 200, observerJson.encodeToString(JsonObject.serializer(), body))
            }
        }
        server.createContext("/") { exchange ->
            respondJson(exchange, 404, errorJson("not_found", "Not found"))
        }
        server.start()
        println("[observer] HTTP API listening on 0.0.0.0:${config.port} (/healthz, /ask, /report)")
    }

    fun stop() {
        server.stop(0)
        executor.shutdownNow()
    }

    private fun authorized(exchange: HttpExchange): Boolean {
        if (config.internalToken.isBlank()) return true
        return exchange.requestHeaders.getFirst("X-Internal-Token") == config.internalToken
    }

    private fun handle(exchange: HttpExchange, block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            System.err.println("[observer-http] ${e.message}")
            runCatching { respondJson(exchange, 500, errorJson("internal_error", e.message ?: "error")) }
        } finally {
            exchange.close()
        }
    }

    private fun respondJson(exchange: HttpExchange, status: Int, json: String) {
        val bytes = json.toByteArray(Charsets.UTF_8)
        exchange.responseHeaders.set("Content-Type", "application/json; charset=utf-8")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun errorJson(code: String, message: String): String {
        val obj = buildJsonObject {
            put("code", code)
            put("message", message)
        }
        return observerJson.encodeToString(JsonObject.serializer(), obj)
    }
}
