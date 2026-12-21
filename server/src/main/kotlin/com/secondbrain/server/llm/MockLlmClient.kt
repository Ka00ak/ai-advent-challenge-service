package com.secondbrain.server.llm

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.UUID

/**
 * Детерминированный локальный «агент» для mock-режима (без DEEPSEEK_API_KEY).
 * Повторяет тот же протокол tool calls, что и настоящая модель, поэтому UI,
 * подтверждения, RAG и отказ инструментов можно проверять без внешнего API.
 */
class MockLlmClient : LlmClient {
    private val json = Json { encodeDefaults = false; explicitNulls = false }

    override suspend fun complete(request: LlmRequest): LlmResponse {
        val messages = request.messages
        val last = messages.lastOrNull()
        val promptEstimate = request.messages.sumOf { estimateTokens(it.content) }

        if (last?.role == "tool" && last.name != null) {
            return handleToolResult(messages, last, promptEstimate)
        }

        val lastUserIndex = messages.indexOfLast { it.role == "user" }
        if (lastUserIndex < 0) {
            return finalResponse("Напишите, что нужно сделать с заметками.", promptEstimate)
        }
        val userText = messages[lastUserIndex].content.trim()
        val lower = userText.lowercase()
        val previousAssistant = messages.take(lastUserIndex)
            .lastOrNull { it.role == "assistant" }
            ?.content
            .orEmpty()

        if (previousAssistant.contains("Уточните", ignoreCase = true)) {
            val spec = parseFreeNote(userText)
            return createNoteCall(spec, promptEstimate)
        }

        if (containsAny(lower, "архивир", "в архив")) {
            val id = extractNoteId(userText)
            if (id != null) {
                return toolCall(
                    "archive_note",
                    JsonObject(mapOf("id" to JsonPrimitive(id))),
                    promptEstimate,
                )
            }
            return finalResponse(
                "Уточните, какую заметку архивировать: пришлите её идентификатор (id) из списка заметок.",
                promptEstimate,
            )
        }

        if (isCreateIntent(lower)) {
            if (isFindIntent(lower)) {
                return searchCall(extractQuery(userText), promptEstimate)
            }
            val bulk = parseBulkCreate(userText)
            if (bulk != null) {
                return bulkCreateCall(bulk, promptEstimate)
            }
            val spec = parseCreateSpec(userText)
            if (spec == null) {
                return finalResponse(
                    "Уточните, пожалуйста, что записать: нужен заголовок и текст заметки. " +
                        "Например: «Создай заметку: Созвон с командой — обсудили сроки».",
                    promptEstimate,
                )
            }
            return createNoteCall(spec, promptEstimate)
        }

        if (isCountIntent(lower)) {
            return countCall(userText, promptEstimate)
        }

        if (isTagsIntent(lower)) {
            return toolCall("list_tags", JsonObject(emptyMap()), promptEstimate)
        }

        if (containsAny(lower, "связанн", "связи между", "карт")) {
            val id = extractNoteId(userText)
            if (id != null) {
                return toolCall(
                    "related_notes",
                    JsonObject(mapOf("id" to JsonPrimitive(id), "limit" to JsonPrimitive(5))),
                    promptEstimate,
                )
            }
        }

        if (isFindIntent(lower)) {
            return searchCall(extractQuery(userText), promptEstimate)
        }

        val ragAnswer = answerFromSystemRag(messages)
        if (ragAnswer != null) {
            return finalResponse(ragAnswer, promptEstimate)
        }

        return finalResponse(
            "Я AI-помощник «Второго мозга». Могу найти, посчитать, создать или изменить заметки. " +
                "Попробуйте: «Найди заметки про проект», «Сколько у меня заметок?», " +
                "«Создай заметку: Заголовок — текст».",
            promptEstimate,
        )
    }

    private fun handleToolResult(
        messages: List<LlmMessage>,
        toolMessage: LlmMessage,
        promptEstimate: Int,
    ): LlmResponse {
        val toolName = toolMessage.name.orEmpty()
        val parsed = runCatching { json.parseToJsonElement(toolMessage.content).jsonObject }.getOrNull()
        val ok = parsed?.get("ok")?.jsonPrimitive?.booleanOrNull ?: false
        if (!ok) {
            val errorMessage = parsed?.get("error")?.let { err ->
                runCatching { err.jsonObject["message"]?.jsonPrimitive?.contentOrNull }.getOrNull()
            } ?: "неизвестная ошибка"
            return finalResponse(
                "Не удалось выполнить инструмент «$toolName»: $errorMessage. " +
                    "Я не могу выдать достоверный результат — проверьте сервис и попробуйте ещё раз.",
                promptEstimate,
            )
        }
        val data = parsed.get("data")
        val lastUserIndex = messages.indexOfLast { it.role == "user" }
        val userText = if (lastUserIndex >= 0) messages[lastUserIndex].content else ""

        val dataObject = data as? JsonObject
        val pendingStatus = dataObject?.get("status")?.jsonPrimitive?.contentOrNull
        if (pendingStatus == "pending_confirmation") {
            val pendingMessages = pendingToolMessages(messages)
            val pendingCreates = pendingMessages.count { it.name == "create_note" }
            if (pendingCreates > 1) {
                return finalResponse(
                    "Подготовил заметок к созданию: $pendingCreates. " +
                        "Подтвердите или отмените каждую карточку — действия выполняются независимо.",
                    promptEstimate,
                )
            }
            if (pendingMessages.size > 1) {
                return finalResponse(
                    "Подготовил действий к подтверждению: ${pendingMessages.size}. " +
                        "Подтвердите или отмените каждую карточку — действия выполняются независимо.",
                    promptEstimate,
                )
            }
            val summary = dataObject["summary"]?.jsonPrimitive?.contentOrNull ?: "изменение"
            return finalResponse(
                "Нужно ваше подтверждение: $summary. Подтвердить действие?",
                promptEstimate,
            )
        }

        return when (toolName) {
            "search_notes" -> {
                val notes = data?.jsonObject?.get("notes") as? JsonArray ?: JsonArray(emptyList())
                val total = data?.jsonObject?.get("total")?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: notes.size
                if (isCreateIntent(userText.lowercase())) {
                    if (total == 0) {
                        return finalResponse(
                            "Я не нашёл заметок по запросу «${extractQuery(userText) ?: "все заметки"}», " +
                                "поэтому не из чего собирать итоговую заметку. Уточните запрос или данные.",
                            promptEstimate,
                        )
                    }
                    val query = extractQuery(userText)
                    val title = if (query.isNullOrBlank()) "Итог по заметкам" else "Итог: $query"
                    val body = buildString {
                        appendLine("Итог по найденным заметкам:")
                        for (item in notes.take(5)) {
                            val obj = item.jsonObject
                            val noteTitle = obj["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
                            val snippet = obj["snippet"]?.jsonPrimitive?.contentOrNull.orEmpty()
                            appendLine("- $noteTitle: $snippet")
                        }
                    }.trim()
                    return createNoteCall(
                        NoteSpec(title = title.take(120), body = body, tags = listOf("итоги")),
                        promptEstimate,
                    )
                }
                summarizeSearch(userText, data?.jsonObject, notes, total, promptEstimate)
            }
            "count_notes" -> {
                val count = data?.jsonObject?.get("count")?.jsonPrimitive?.contentOrNull ?: "0"
                finalResponse("В ваших заметках сейчас $count записей.", promptEstimate)
            }
            "list_tags" -> {
                val tags = (data?.jsonObject?.get("tags") as? JsonArray)
                    ?.mapNotNull { it.jsonPrimitive.contentOrNull }
                    .orEmpty()
                if (tags.isEmpty()) {
                    finalResponse("В ваших заметках пока нет тегов.", promptEstimate)
                } else {
                    finalResponse("Теги ваших заметок: ${tags.joinToString(", ") { "#$it" }}.", promptEstimate)
                }
            }
            "get_note" -> {
                val note = data?.jsonObject?.get("note")?.jsonObject
                val title = note?.get("title")?.jsonPrimitive?.contentOrNull.orEmpty()
                val body = note?.get("body")?.jsonPrimitive?.contentOrNull.orEmpty()
                finalResponse("Заметка «$title»:\n$body", promptEstimate)
            }
            "related_notes" -> {
                val links = (data?.jsonObject?.get("links") as? JsonArray).orEmpty()
                if (links.isEmpty()) {
                    finalResponse("У этой заметки пока нет связей на карте мозга.", promptEstimate)
                } else {
                    val lines = links.map { item ->
                        val obj = item.jsonObject
                        val title = obj["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        val reason = obj["reason"]?.jsonPrimitive?.contentOrNull.orEmpty()
                        "- «$title»: $reason"
                    }
                    finalResponse("Связанные заметки:\n${lines.joinToString("\n")}", promptEstimate)
                }
            }
            else -> finalResponse("Готово: результат инструмента $toolName получен.", promptEstimate)
        }
    }

    private fun summarizeSearch(
        userText: String,
        data: JsonObject?,
        notes: JsonArray,
        total: Int,
        promptEstimate: Int,
    ): LlmResponse {
        val query = extractQuery(userText)
        if (total == 0) {
            val suffix = if (query.isNullOrBlank()) "" else " по запросу «$query»"
            return finalResponse("Ничего не нашлось$suffix. Попробуйте изменить формулировку.", promptEstimate)
        }
        val lines = notes.take(5).map { item ->
            val obj = item.jsonObject
            val title = obj["title"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val snippet = obj["snippet"]?.jsonPrimitive?.contentOrNull.orEmpty()
            "- «$title»: $snippet"
        }
        val header = if (query.isNullOrBlank()) {
            "Нашёл $total заметок:"
        } else {
            "По запросу «$query» нашёл $total заметок:"
        }
        return finalResponse("$header\n${lines.joinToString("\n")}", promptEstimate)
    }

    private fun searchCall(query: String?, promptEstimate: Int): LlmResponse {
        val args = if (query.isNullOrBlank()) {
            JsonObject(mapOf("limit" to JsonPrimitive(5)))
        } else {
            JsonObject(mapOf("query" to JsonPrimitive(query), "limit" to JsonPrimitive(5)))
        }
        return toolCall("search_notes", args, promptEstimate)
    }

    private fun countCall(userText: String, promptEstimate: Int): LlmResponse {
        val tag = Regex("(?iu)с\\s+тегом\\s+#?([\\p{L}\\p{N}_-]+)").find(userText)?.groupValues?.get(1)
        val query = Regex("(?iu)про\\s+([^?]+)").find(userText)?.groupValues?.get(1)?.trim()
        val map = mutableMapOf<String, JsonPrimitive>()
        tag?.let { map["tag"] = JsonPrimitive(it) }
        query?.takeIf { it.isNotBlank() }?.let { map["query"] = JsonPrimitive(it) }
        return toolCall("count_notes", JsonObject(map), promptEstimate)
    }

    private fun pendingToolMessages(messages: List<LlmMessage>): List<LlmMessage> {
        val lastAssistantIndex = messages.indexOfLast { it.role == "assistant" && it.toolCalls.isNotEmpty() }
        val tail = if (lastAssistantIndex >= 0) messages.drop(lastAssistantIndex + 1) else messages
        return tail.filter { msg ->
            msg.role == "tool" &&
                msg.content.contains("\"pending_confirmation\"") &&
                msg.content.contains("\"executed\":false")
        }
    }

    private fun parseBulkCreate(text: String): BulkCreateSpec? {
        val match = Regex(
            "(?iu)(?:создай|создать|сгенерируй|запиши|добавь)\\s+(\\d+|несколько)\\s+замет(?:ок|ки|ку|ку|ок)?(.*)$",
        ).find(text) ?: return null
        val rawCount = match.groupValues[1].lowercase()
        val requested = if (rawCount == "несколько") 5 else rawCount.toIntOrNull() ?: return null
        if (requested < 2) return null
        val count = requested.coerceAtMost(MAX_BULK_NOTES)
        var topic = match.groupValues[2].trim().trim(':', '-', '—').trim()
        topic = topic.replace(
            Regex("(?iu)^(?:на\\s+тему|про|по|о|об|насч[её]т)\\s+"),
            "",
        ).trim().trim('"', '«', '»', '.', '!', '?')
        return BulkCreateSpec(count, topic.takeIf { it.isNotBlank() })
    }

    private fun bulkCreateCall(bulk: BulkCreateSpec, promptEstimate: Int): LlmResponse {
        val aspectList = listOf(
            "Идея и цель" to "Сформулировать главную идею и цель",
            "План действий" to "Разбить работу на понятные шаги",
            "Чек-лист" to "Составить список обязательных дел",
            "Ресурсы" to "Перечислить нужные материалы и инструменты",
            "Сроки" to "Определить ключевые даты и дедлайны",
            "Бюджет" to "Оценить расходы и ограничения",
            "Риски" to "Отметить возможные сложности и способы их избежать",
            "Вопросы" to "Записать открытые вопросы",
            "Идеи для улучшения" to "Придумать варианты улучшения",
            "Примеры" to "Собрать примеры и ссылки",
            "Решения" to "Зафиксировать принятые решения",
            "Итоги" to "Подвести итоги и следующие шаги",
        )
        val topicLabel = bulk.topic ?: "общая тема"
        val calls = (1..bulk.count).map { number ->
            val aspect = aspectList[(number - 1) % aspectList.size]
            val title = if (bulk.topic != null) {
                "${bulk.topic.take(70)}: ${aspect.first}"
            } else {
                "Заметка $number: ${aspect.first}"
            }
            val body = "${aspect.second} по теме «$topicLabel».\n\n" +
                "Черновик №$number, подготовлен агентом и ждёт подтверждения."
            val args = JsonObject(
                mapOf(
                    "title" to JsonPrimitive(title),
                    "body" to JsonPrimitive(body),
                    "tags" to JsonArray(listOf(JsonPrimitive("черновики"))),
                ),
            )
            val arguments = json.encodeToString(JsonObject.serializer(), args)
            LlmToolCall(
                id = UUID.randomUUID().toString(),
                name = "create_note",
                arguments = arguments,
            )
        }
        val completion = calls.sumOf { estimateTokens(it.arguments) }
        return LlmResponse(
            content = "",
            toolCalls = calls,
            model = "mock",
            mode = "mock",
            promptTokens = promptEstimate,
            completionTokens = completion,
        )
    }

    private fun createNoteCall(spec: NoteSpec, promptEstimate: Int): LlmResponse {
        val args = JsonObject(
            mapOf(
                "title" to JsonPrimitive(spec.title),
                "body" to JsonPrimitive(spec.body),
                "tags" to JsonArray(spec.tags.map { JsonPrimitive(it) }),
            ),
        )
        return toolCall("create_note", args, promptEstimate)
    }

    private fun toolCall(name: String, args: JsonObject, promptEstimate: Int): LlmResponse {
        val arguments = json.encodeToString(JsonObject.serializer(), args)
        return LlmResponse(
            content = "",
            toolCalls = listOf(LlmToolCall(id = UUID.randomUUID().toString(), name = name, arguments = arguments)),
            model = "mock",
            mode = "mock",
            promptTokens = promptEstimate,
            completionTokens = estimateTokens(arguments),
        )
    }

    private fun finalResponse(text: String, promptEstimate: Int): LlmResponse = LlmResponse(
        content = text,
        model = "mock",
        mode = "mock",
        promptTokens = promptEstimate,
        completionTokens = estimateTokens(text),
    )

    private fun answerFromSystemRag(messages: List<LlmMessage>): String? {
        val system = messages.firstOrNull { it.role == "system" }?.content ?: return null
        val marker = "=== RAG-КОНТЕКСТ ==="
        val index = system.indexOf(marker)
        if (index < 0) return null
        val tail = system.substring(index + marker.length)
        val lines = tail.lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("- [") }
            .take(3)
            .toList()
        if (lines.isEmpty()) return null
        return "Вот что нашлось в ваших заметках (RAG-контекст):\n${lines.joinToString("\n")}"
    }

    private fun isCreateIntent(lower: String): Boolean {
        val hasVerb = containsAny(lower, "создай", "создать", "запиши", "добавь", "новая заметка")
        val hasNote = lower.contains("замет")
        return hasVerb && hasNote
    }

    private fun isFindIntent(lower: String): Boolean = containsAny(
        lower,
        "найди",
        "найти",
        "покажи",
        "поиск",
        "ищи",
        "что у меня",
        "что я",
        "расскажи",
        "напомни",
        "где ",
        "когда ",
    )

    private fun isCountIntent(lower: String): Boolean =
        lower.contains("сколько") && (lower.contains("замет") || lower.contains("запис"))

    private fun isTagsIntent(lower: String): Boolean =
        lower.contains("тег") && containsAny(lower, "какие", "список", "покажи", "все", "всё")

    private fun containsAny(text: String, vararg needles: String): Boolean =
        needles.any { text.contains(it) }

    private fun parseCreateSpec(text: String): NoteSpec? {
        val match = Regex(
            "(?iu)(?:создай|создать|запиши|добавь)\\s+заметку\\s*[:\\-—]?\\s*(.*)$",
        ).find(text)
            ?: Regex("(?iu)новая заметка\\s*[:\\-—]?\\s*(.*)$").find(text)
            ?: return null
        var remainder = match.groupValues[1].trim().trim('"', '«', '»', '.', '?', '!')
        if (remainder.isBlank()) return null
        if (remainder.lowercase().startsWith("про ")) {
            remainder = remainder.substring(4).trim()
        }
        if (remainder.length < 2) return null
        val tags = extractTags(remainder)
        val withoutTags = Regex("#[\\p{L}\\p{N}_-]+").replace(remainder, "").trim()
        if (withoutTags.isBlank()) return null

        if (withoutTags.contains('|')) {
            val parts = withoutTags.split('|').map { it.trim() }
            val title = qualifyTitle(parts.getOrElse(0) { withoutTags })
            val body = parts.getOrElse(1) { title }
            val tailTags = parts.getOrNull(2)?.split(',', ' ')?.map { it.trim().trimStart('#') }
                ?.filter { it.isNotEmpty() }.orEmpty()
            return NoteSpec(title.take(120), body, (tags + tailTags).distinct())
        }
        val colon = Regex("^([^:\\n]{2,120}?)\\s*[:—]\\s*(.+)$", RegexOption.DOT_MATCHES_ALL)
            .find(withoutTags)
        if (colon != null) {
            return NoteSpec(
                title = qualifyTitle(colon.groupValues[1]),
                body = colon.groupValues[2].trim(),
                tags = tags,
            )
        }
        val dash = Regex("^([^—\\n]{2,120}?)\\s+—\\s+(.+)$", RegexOption.DOT_MATCHES_ALL).find(withoutTags)
        if (dash != null) {
            return NoteSpec(qualifyTitle(dash.groupValues[1]), dash.groupValues[2].trim(), tags)
        }
        return NoteSpec(title = qualifyTitle(withoutTags).take(120), body = withoutTags, tags = tags)
    }

    private fun parseFreeNote(text: String): NoteSpec {
        val clean = text.trim().trim('"', '«', '»')
        val tags = extractTags(clean)
        val withoutTags = Regex("#[\\p{L}\\p{N}_-]+").replace(clean, "").trim()
        val dash = Regex("^([^\\n]{2,120}?)\\s+(?:—|-)\\s+(.+)$", RegexOption.DOT_MATCHES_ALL)
            .find(withoutTags)
        return if (dash != null) {
            NoteSpec(qualifyTitle(dash.groupValues[1]), dash.groupValues[2].trim(), tags)
        } else {
            NoteSpec(qualifyTitle(withoutTags).take(120), withoutTags, tags)
        }
    }

    private fun extractTags(text: String): List<String> = Regex("#([\\p{L}\\p{N}_-]+)")
        .findAll(text)
        .map { it.groupValues[1].lowercase() }
        .distinct()
        .toList()

    private fun qualifyTitle(raw: String): String {
        val clean = raw.trim().trim('"', '«', '»').take(120)
        if (clean.isEmpty()) return "Заметка"
        return clean.replaceFirstChar { it.uppercase() }
    }

    private fun extractQuery(text: String): String? {
        val original = text.trim()
        val afterPreposition = Regex(
            "(?iu)\\b(?:про|по|о|об|насч[её]т)\\s+(.+)$",
            RegexOption.DOT_MATCHES_ALL,
        ).find(original)?.groupValues?.get(1)
        var candidate = afterPreposition?.let { raw ->
            raw.replace(
                Regex("(?iu)\\s+и\\s+(?:создай|создать|запиши|добавь|найди|покажи).*$"),
                "",
            )
        }?.trim()?.trim('"', '«', '»', '?', '.', '!', ',')
        if (candidate.isNullOrBlank() || candidate.lowercase() in setOf("заметках", "заметки", "всё", "все")) {
            val lower = original.lowercase()
            if (containsAny(lower, "в заметках", "список заметок", "все заметки", "всё заметк") ||
                lower.trim('?', ' ', '.') in setOf("что у меня в заметках", "покажи заметки", "что у меня")
            ) {
                return null
            }
            val stop = setOf(
                "что", "где", "когда", "как", "какие", "какой", "какая", "у", "меня", "в", "на",
                "о", "об", "про", "по", "заметках", "заметки", "заметка", "заметок", "найди",
                "найти", "покажи", "расскажи", "напомни", "писал", "писала", "мы", "я", "и", "с",
                "для", "к", "от", "до", "мне", "моих", "мои", "есть", "ли", "это", "сейчас",
                "последнюю", "неделю", "недели", "создай", "создать", "запиши", "добавь", "тегом",
                "сколько", "архивируй", "архивировать",
            )
            candidate = Regex("[\\p{L}\\p{N}-]+")
                .findAll(original.lowercase())
                .map { it.value }
                .filter { it.length >= 3 && it !in stop }
                .joinToString(" ")
        }
        return candidate.takeIf { it.isNotBlank() }
    }

    private fun extractNoteId(text: String): String? =
        Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
            .find(text)?.value
            ?: Regex("(?iu)\\bid[=:\\s]+([\\w-]+)").find(text)?.groupValues?.get(1)

    private fun estimateTokens(text: String): Int = (text.length / 4).coerceAtLeast(1)

    private data class NoteSpec(
        val title: String,
        val body: String,
        val tags: List<String>,
    )

    private data class BulkCreateSpec(
        val count: Int,
        val topic: String?,
    )

    companion object {
        private const val MAX_BULK_NOTES = 12
    }
}
