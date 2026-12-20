package com.secondbrain.server

import com.secondbrain.server.domain.Note
import com.secondbrain.server.domain.NoteFilter
import com.secondbrain.server.domain.NoteService
import com.secondbrain.shared.AiAskRequest
import com.secondbrain.shared.AiAskResponse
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
    val corsAllowedHosts: List<String>,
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
            corsAllowedHosts = System.getenv("CORS_ALLOWED_HOSTS")
                ?.split(',')
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                ?: DEFAULT_CORS_HOSTS,
        )

        private val DEFAULT_CORS_HOSTS = listOf(
            "localhost:8080",
            "localhost:8081",
            "127.0.0.1:8080",
            "127.0.0.1:8081",
            "10.0.2.2:8081",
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
    @SerialName("max_tokens") val maxTokens: Int = 512,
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

class AiService(
    private val config: AppConfig,
    private val notes: NoteService,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val httpClient: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .build()

    suspend fun ask(request: AiAskRequest): AiAskResponse = withContext(Dispatchers.IO) {
        val startedAt = System.nanoTime()
        val question = request.question.trim()
        val client = request.client.ifBlank { "unknown" }
        val context = notes.list(NoteFilter()).take(MAX_CONTEXT_NOTES)

        if (config.deepSeekApiKey.isBlank()) {
            val reply = buildMockReply(question, client, context)
            return@withContext AiAskResponse(
                answer = reply,
                model = "mock",
                mode = "mock",
                promptTokens = estimateTokens(question + contextText(context)),
                completionTokens = estimateTokens(reply),
                latencyMs = elapsedMs(startedAt),
                contextNotes = context.size,
            )
        }

        callDeepSeek(question, context, startedAt)
    }

    private fun buildMockReply(question: String, client: String, context: List<Note>): String {
        if (context.isEmpty()) {
            return "Привет! Это mock-ответ «Второго мозга» (клиент: $client). " +
                "Заметок пока нет — создай первую, и я смогу отвечать по ним. " +
                "Вопрос: «$question». Задай DEEPSEEK_API_KEY, чтобы включить настоящую модель."
        }
        val titles = context.take(3).joinToString("; ") { it.title }
        return "Это mock-ответ «Второго мозга» (клиент: $client). " +
            "В контексте ${context.size} заметок: $titles. " +
            "На вопрос «$question» отвечу по-настоящему, когда будет задан DEEPSEEK_API_KEY."
    }

    private fun callDeepSeek(question: String, context: List<Note>, startedAt: Long): AiAskResponse {
        val systemPrompt = buildString {
            appendLine("Ты — AI-помощник сервиса «Второй мозг». Отвечай кратко, по-русски и по делу.")
            appendLine("Опирайся на заметки пользователя ниже. Не выдумывай заметки, которых нет в контексте.")
            if (context.isEmpty()) {
                appendLine("Заметок пользователя пока нет.")
            } else {
                appendLine("Заметки пользователя:")
                append(contextText(context))
            }
        }.trim()

        val body = json.encodeToString(
            ChatRequest(
                model = config.deepSeekModel,
                messages = listOf(
                    ChatMessage(role = "system", content = systemPrompt),
                    ChatMessage(role = "user", content = question),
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

        return AiAskResponse(
            answer = reply,
            model = parsed.model.ifBlank { config.deepSeekModel },
            mode = "live",
            promptTokens = parsed.usage?.promptTokens ?: 0,
            completionTokens = parsed.usage?.completionTokens ?: 0,
            latencyMs = elapsedMs(startedAt),
            contextNotes = context.size,
        )
    }

    private fun contextText(context: List<Note>): String {
        if (context.isEmpty()) return ""
        val builder = StringBuilder()
        for (note in context) {
            val snippet = note.body.replace(Regex("\\s+"), " ").take(MAX_NOTE_SNIPPET)
            val tags = if (note.tags.isEmpty()) "" else " [${note.tags.joinToString(", ")}]"
            builder.appendLine("- id=${note.id} «${note.title}»$tags: $snippet")
            if (builder.length >= MAX_CONTEXT_CHARS) break
        }
        return builder.toString().take(MAX_CONTEXT_CHARS)
    }

    private fun estimateTokens(text: String): Int = (text.length / 4).coerceAtLeast(1)

    private fun elapsedMs(startedAt: Long): Long = (System.nanoTime() - startedAt) / 1_000_000

    companion object {
        private const val MAX_CONTEXT_NOTES = 20
        private const val MAX_NOTE_SNIPPET = 300
        private const val MAX_CONTEXT_CHARS = 6_000
    }
}
