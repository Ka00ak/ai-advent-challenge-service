package com.example.day31.server

import com.example.day31.shared.HelloRequest
import com.example.day31.shared.HelloResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

data class AppConfig(
    val deepSeekApiKey: String,
    val deepSeekBaseUrl: String,
    val deepSeekModel: String,
) {
    companion object {
        fun fromEnv(): AppConfig = AppConfig(
            deepSeekApiKey = System.getenv("DEEPSEEK_API_KEY").orEmpty().trim(),
            deepSeekBaseUrl = System.getenv("DEEPSEEK_BASE_URL")
                ?.takeIf { it.isNotBlank() }
                ?: "https://api.deepseek.com",
            deepSeekModel = System.getenv("DEEPSEEK_MODEL")
                ?.takeIf { it.isNotBlank() }
                ?: "deepseek-flash",
        )
    }
}

class UpstreamException(message: String) : RuntimeException(message)

@Serializable
private data class ChatMessage(
    val role: String,
    val content: String = "",
)

@Serializable
private data class ChatRequest(
    val model: String,
    val messages: List<ChatMessage>,
    @SerialName("max_tokens") val maxTokens: Int = 256,
    val temperature: Double = 0.2,
    val stream: Boolean = false,
)

@Serializable
private data class ChatUsage(
    @SerialName("prompt_tokens") val promptTokens: Int = 0,
    @SerialName("completion_tokens") val completionTokens: Int = 0,
)

@Serializable
private data class ChatChoice(
    val message: ChatMessage,
)

@Serializable
private data class ChatResponse(
    val model: String = "",
    val choices: List<ChatChoice> = emptyList(),
    val usage: ChatUsage? = null,
)

class AiService(private val config: AppConfig) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val httpClient: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .build()

    suspend fun hello(request: HelloRequest): HelloResponse = withContext(Dispatchers.IO) {
        val startedAt = System.nanoTime()
        val prompt = request.prompt.trim()
        val client = request.client.ifBlank { "unknown" }

        if (config.deepSeekApiKey.isBlank()) {
            val reply = "Привет! Это mock-ответ сервера «Второй мозг». " +
                "Ты написал: «$prompt» (клиент: $client). " +
                "Задай DEEPSEEK_API_KEY, чтобы получить ответ настоящей модели."
            return@withContext HelloResponse(
                reply = reply,
                model = "mock",
                mode = "mock",
                promptTokens = estimateTokens(prompt),
                completionTokens = estimateTokens(reply),
                latencyMs = elapsedMs(startedAt),
            )
        }

        callDeepSeek(prompt, startedAt)
    }

    private fun callDeepSeek(prompt: String, startedAt: Long): HelloResponse {
        val body = json.encodeToString(
            ChatRequest(
                model = config.deepSeekModel,
                messages = listOf(
                    ChatMessage(
                        role = "system",
                        content = "Ты — дружелюбный AI-помощник сервиса «Второй мозг». Отвечай кратко, по-русски и по делу.",
                    ),
                    ChatMessage(role = "user", content = prompt),
                ),
            ),
        )

        val url = config.deepSeekBaseUrl.trimEnd('/') + "/chat/completions"
        val httpRequest = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(45))
            .header("Authorization", "Bearer ${config.deepSeekApiKey}")
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()

        val response = try {
            httpClient.send(httpRequest, HttpResponse.BodyHandlers.ofString())
        } catch (e: Exception) {
            throw UpstreamException("Не удалось вызвать модель: ${e.message}")
        }

        if (response.statusCode() !in 200..299) {
            throw UpstreamException(
                "Модель вернула HTTP ${response.statusCode()}: ${response.body().take(300)}",
            )
        }

        val parsed = try {
            json.decodeFromString(ChatResponse.serializer(), response.body())
        } catch (e: Exception) {
            throw UpstreamException("Некорректный JSON от модели: ${e.message}")
        }

        val reply = parsed.choices.firstOrNull()?.message?.content?.trim().orEmpty()
        if (reply.isEmpty()) {
            throw UpstreamException("Модель вернула пустой ответ")
        }

        return HelloResponse(
            reply = reply,
            model = parsed.model.ifBlank { config.deepSeekModel },
            mode = "live",
            promptTokens = parsed.usage?.promptTokens ?: 0,
            completionTokens = parsed.usage?.completionTokens ?: 0,
            latencyMs = elapsedMs(startedAt),
        )
    }

    private fun estimateTokens(text: String): Int = (text.length / 4).coerceAtLeast(1)

    private fun elapsedMs(startedAt: Long): Long = (System.nanoTime() - startedAt) / 1_000_000
}
