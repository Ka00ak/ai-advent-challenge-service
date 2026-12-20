package com.secondbrain.observer

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

data class TelegramUpdate(
    val updateId: Long,
    val chatId: String,
    val text: String,
)

class TelegramClient(private val token: String) {
    val configured: Boolean get() = token.isNotBlank()
    private val httpClient: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .build()

    suspend fun sendMessage(chatId: String, text: String): Boolean = withContext(Dispatchers.IO) {
        if (token.isBlank() || chatId.isBlank()) return@withContext false
        var allOk = true
        for (chunk in splitMessage(text)) {
            val body = buildJsonObject {
                put("chat_id", chatId)
                put("text", chunk)
                put("disable_web_page_preview", true)
            }
            val request = HttpRequest.newBuilder(URI.create("https://api.telegram.org/bot$token/sendMessage"))
                .timeout(Duration.ofSeconds(20))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(observerJson.encodeToString(JsonObject.serializer(), body)))
                .build()
            val response = runCatching {
                httpClient.send(request, HttpResponse.BodyHandlers.ofString())
            }.getOrNull()
            if (response == null || response.statusCode() !in 200..299) {
                allOk = false
                System.err.println("[telegram] sendMessage failed: ${response?.statusCode()} ${response?.body()?.take(300)}")
            }
        }
        allOk
    }

    suspend fun getUpdates(offset: Long, timeoutSeconds: Int = 25): List<TelegramUpdate> =
        withContext(Dispatchers.IO) {
            if (token.isBlank()) return@withContext emptyList()
            val url = "https://api.telegram.org/bot$token/getUpdates" +
                "?offset=$offset&timeout=$timeoutSeconds&allowed_updates=" +
                URLEncoder.encode("[\"message\"]", Charsets.UTF_8)
            val request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(timeoutSeconds + 10L))
                .GET()
                .build()
            val response = runCatching {
                httpClient.send(request, HttpResponse.BodyHandlers.ofString())
            }.getOrNull() ?: return@withContext emptyList()
            if (response.statusCode() !in 200..299) {
                System.err.println("[telegram] getUpdates HTTP ${response.statusCode()}")
                return@withContext emptyList()
            }
            val root = runCatching { observerJson.parseToJsonElement(response.body()).jsonObject }.getOrNull()
                ?: return@withContext emptyList()
            val result = root["result"] as? JsonArray ?: return@withContext emptyList()
            val updates = mutableListOf<TelegramUpdate>()
            for (item in result) {
                val obj = item as? JsonObject ?: continue
                val updateId = obj["update_id"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: continue
                val message = obj["message"] as? JsonObject ?: continue
                val chat = message["chat"] as? JsonObject ?: continue
                val chatId = chat["id"]?.jsonPrimitive?.contentOrNull ?: continue
                val text = message["text"]?.jsonPrimitive?.contentOrNull ?: continue
                updates += TelegramUpdate(updateId, chatId, text.trim())
            }
            updates
        }

    private fun splitMessage(text: String, maxLength: Int = 3900): List<String> {
        val clean = text.ifBlank { "(пустой ответ)" }
        if (clean.length <= maxLength) return listOf(clean)
        val chunks = mutableListOf<String>()
        var remaining = clean
        while (remaining.length > maxLength) {
            var cut = remaining.lastIndexOf('\n', maxLength).let { if (it > maxLength / 2) it else maxLength }
            if (cut <= 0) cut = maxLength
            chunks += remaining.substring(0, cut).trimEnd()
            remaining = remaining.substring(cut).trimStart()
        }
        if (remaining.isNotEmpty()) chunks += remaining
        return chunks
    }
}

class TelegramReportSender(
    private val client: TelegramClient,
    private val chatId: String,
    private val enabled: Boolean = client.configured,
) : MessageSender {
    override suspend fun send(text: String) {
        if (!enabled || chatId.isBlank()) {
            println("[report]\n$text")
            return
        }
        val ok = client.sendMessage(chatId, text)
        if (!ok) println("[report:fallback]\n$text")
    }
}

class LoggingSender(private val prefix: String = "[alert]") : MessageSender {
    override suspend fun send(text: String) {
        println("$prefix $text")
    }
}
