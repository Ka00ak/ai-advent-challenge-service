package com.secondbrain.server.llm

import com.secondbrain.server.config.AppConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID

class UpstreamException(
    message: String,
    val code: String = "upstream_error",
    val retryable: Boolean = false,
) : RuntimeException(message)

data class LlmToolCall(
    val id: String,
    val name: String,
    val arguments: String,
)

data class LlmMessage(
    val role: String,
    val content: String = "",
    val toolCalls: List<LlmToolCall> = emptyList(),
    val toolCallId: String? = null,
    val name: String? = null,
)

data class LlmToolSpec(
    val name: String,
    val description: String,
    val parameters: JsonObject,
)

data class LlmRequest(
    val messages: List<LlmMessage>,
    val tools: List<LlmToolSpec> = emptyList(),
    val maxTokens: Int = 800,
    val model: String = "",
)

data class LlmResponse(
    val content: String,
    val toolCalls: List<LlmToolCall> = emptyList(),
    val model: String,
    val mode: String,
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
)

interface LlmClient {
    suspend fun complete(request: LlmRequest): LlmResponse
}

@Serializable
private data class WireFunctionCall(
    val name: String,
    // Без значения по умолчанию: при encodeDefaults = false аргументы "{}" иначе
    // выпадали бы из JSON, и провайдер отвечал 422 missing field `arguments`.
    val arguments: String,
)

@Serializable
private data class WireToolCall(
    val id: String,
    val type: String,
    val function: WireFunctionCall,
)

@Serializable
private data class WireMessage(
    val role: String,
    val content: String = "",
    @SerialName("tool_calls") val toolCalls: List<WireToolCall>? = null,
    @SerialName("tool_call_id") val toolCallId: String? = null,
    val name: String? = null,
)

@Serializable
private data class WireFunctionDef(
    val name: String,
    val description: String,
    val parameters: JsonObject,
)

@Serializable
private data class WireTool(
    val type: String,
    val function: WireFunctionDef,
)

@Serializable
private data class WireRequest(
    val model: String,
    val messages: List<WireMessage>,
    val tools: List<WireTool>? = null,
    @SerialName("max_tokens") val maxTokens: Int = 800,
    val temperature: Double = 0.2,
    val stream: Boolean = false,
)

@Serializable
private data class WireUsage(
    @SerialName("prompt_tokens") val promptTokens: Int = 0,
    @SerialName("completion_tokens") val completionTokens: Int = 0,
)

@Serializable
private data class WireAssistantMessage(
    val role: String = "assistant",
    val content: String? = null,
    @SerialName("tool_calls") val toolCalls: List<WireToolCall>? = null,
)

@Serializable
private data class WireChoice(
    val message: WireAssistantMessage = WireAssistantMessage(),
)

@Serializable
private data class WireResponse(
    val model: String = "",
    val choices: List<WireChoice> = emptyList(),
    val usage: WireUsage? = null,
)

class OpenAiCompatibleLlmClient(private val config: AppConfig) : LlmClient {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
        explicitNulls = false
    }
    private val httpClient: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .build()

    internal fun encodeRequest(request: LlmRequest): String {
        val wire = WireRequest(
            model = request.model.ifBlank { config.deepSeekModel },
            messages = request.messages.map { msg ->
                WireMessage(
                    role = msg.role,
                    content = msg.content,
                    toolCalls = msg.toolCalls.takeIf { it.isNotEmpty() }?.map { call ->
                        WireToolCall(
                            id = call.id,
                            type = "function",
                            function = WireFunctionCall(name = call.name, arguments = call.arguments),
                        )
                    },
                    toolCallId = msg.toolCallId,
                    name = msg.name,
                )
            },
            tools = request.tools.takeIf { it.isNotEmpty() }?.map { tool ->
                WireTool(
                    type = "function",
                    function = WireFunctionDef(tool.name, tool.description, tool.parameters),
                )
            },
            maxTokens = request.maxTokens,
        )
        return json.encodeToString(wire)
    }

    override suspend fun complete(request: LlmRequest): LlmResponse = withContext(Dispatchers.IO) {
        val body = encodeRequest(request)
        val url = config.deepSeekBaseUrl.trimEnd('/') + "/chat/completions"
        val httpRequest = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofMillis(config.llmTimeoutMs.coerceAtLeast(100)))
            .header("Authorization", "Bearer ${config.deepSeekApiKey}")
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()

        val response = try {
            httpClient.send(httpRequest, HttpResponse.BodyHandlers.ofString())
        } catch (e: java.net.http.HttpTimeoutException) {
            throw UpstreamException("Модель не ответила вовремя: ${e.message}", "upstream_timeout", retryable = true)
        } catch (e: java.net.ConnectException) {
            throw UpstreamException("Не удалось подключиться к модели: ${e.message}", "upstream_connect", retryable = true)
        } catch (e: Exception) {
            throw UpstreamException("Не удалось вызвать модель: ${e.message}", "upstream_connect", retryable = false)
        }
        val status = response.statusCode()
        if (status !in 200..299) {
            val code = when {
                status == 401 || status == 403 -> "upstream_http_$status"
                status == 429 -> "upstream_http_429"
                status in 500..599 -> "upstream_http_5xx"
                else -> "upstream_http_$status"
            }
            throw UpstreamException(
                "Модель вернула HTTP $status: ${response.body().take(1500)}",
                code = code,
                retryable = status == 429 || status in 500..599,
            )
        }
        val parsed = try {
            json.decodeFromString(WireResponse.serializer(), response.body())
        } catch (e: Exception) {
            throw UpstreamException("Некорректный JSON от модели: ${e.message}", "upstream_bad_response")
        }
        val message = parsed.choices.firstOrNull()?.message
            ?: throw UpstreamException("Модель вернула пустой ответ", "upstream_bad_response")
        val toolCalls = message.toolCalls.orEmpty().map { call ->
            LlmToolCall(
                id = call.id.ifBlank { UUID.randomUUID().toString() },
                name = call.function.name,
                arguments = call.function.arguments.ifBlank { "{}" },
            )
        }
        return@withContext LlmResponse(
            content = message.content?.trim().orEmpty(),
            toolCalls = toolCalls,
            model = parsed.model.ifBlank { request.model.ifBlank { config.deepSeekModel } },
            mode = "live",
            promptTokens = parsed.usage?.promptTokens ?: 0,
            completionTokens = parsed.usage?.completionTokens ?: 0,
        )
    }
}
