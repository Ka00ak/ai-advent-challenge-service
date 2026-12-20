package com.secondbrain.observer

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID

data class ObserverLlmToolCall(
    val id: String,
    val name: String,
    val arguments: String,
)

data class ObserverLlmMessage(
    val role: String,
    val content: String = "",
    val toolCalls: List<ObserverLlmToolCall> = emptyList(),
    val toolCallId: String? = null,
    val name: String? = null,
)

data class ObserverLlmResponse(
    val content: String,
    val toolCalls: List<ObserverLlmToolCall>,
    val model: String,
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
)

@Serializable
private data class WireFunctionCall(val name: String, val arguments: String = "{}")

@Serializable
private data class WireToolCall(
    val id: String,
    val type: String = "function",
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
private data class WireFunctionDef(val name: String, val description: String, val parameters: JsonObject)

@Serializable
private data class WireTool(val type: String = "function", val function: WireFunctionDef)

@Serializable
private data class WireRequest(
    val model: String,
    val messages: List<WireMessage>,
    val tools: List<WireTool>? = null,
    @SerialName("max_tokens") val maxTokens: Int = 1000,
    val temperature: Double = 0.2,
    val stream: Boolean = false,
)

@Serializable
private data class WireAssistantMessage(
    val role: String = "assistant",
    val content: String? = null,
    @SerialName("tool_calls") val toolCalls: List<WireToolCall>? = null,
)

@Serializable
private data class WireChoice(val message: WireAssistantMessage = WireAssistantMessage())

@Serializable
private data class WireResponse(
    val model: String = "",
    val choices: List<WireChoice> = emptyList(),
)

class ObserverLlmClient(private val config: ObserverConfig) {
    private val httpClient: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .build()

    suspend fun complete(
        messages: List<ObserverLlmMessage>,
        tools: List<ObserverToolSpec>,
    ): ObserverLlmResponse = withContext(Dispatchers.IO) {
        val wire = WireRequest(
            model = config.llmModel,
            messages = messages.map { msg ->
                WireMessage(
                    role = msg.role,
                    content = msg.content,
                    toolCalls = msg.toolCalls.takeIf { it.isNotEmpty() }?.map { call ->
                        WireToolCall(
                            id = call.id,
                            function = WireFunctionCall(call.name, call.arguments),
                        )
                    },
                    toolCallId = msg.toolCallId,
                    name = msg.name,
                )
            },
            tools = tools.takeIf { it.isNotEmpty() }?.map {
                WireTool(type = "function", function = WireFunctionDef(it.name, it.description, it.parameters))
            },
        )
        val body = observerJson.encodeToString(wire)
        val url = config.llmBaseUrl.trimEnd('/') + "/chat/completions"
        val request = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(45))
            .header("Authorization", "Bearer ${config.llmApiKey}")
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
        val response = try {
            httpClient.send(request, HttpResponse.BodyHandlers.ofString())
        } catch (e: Exception) {
            throw ObserverApiException("LLM наблюдателя недоступен: ${e.message}")
        }
        if (response.statusCode() !in 200..299) {
            throw ObserverApiException(
                "LLM наблюдателя вернул HTTP ${response.statusCode()}: ${response.body().take(1200)}",
            )
        }
        val parsed = runCatching { observerJson.decodeFromString<WireResponse>(response.body()) }
            .getOrElse { throw ObserverApiException("Некорректный ответ LLM наблюдателя: ${it.message}") }
        val message = parsed.choices.firstOrNull()?.message
            ?: throw ObserverApiException("LLM наблюдателя вернул пустой ответ")
        ObserverLlmResponse(
            content = message.content?.trim().orEmpty(),
            toolCalls = message.toolCalls.orEmpty().map { call ->
                ObserverLlmToolCall(
                    id = call.id.ifBlank { UUID.randomUUID().toString() },
                    name = call.function.name,
                    arguments = call.function.arguments.ifBlank { "{}" },
                )
            },
            model = parsed.model.ifBlank { config.llmModel },
        )
    }
}
