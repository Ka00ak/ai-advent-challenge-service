package com.secondbrain.server.agent

import com.secondbrain.server.domain.DEFAULT_USER_ID
import com.secondbrain.server.domain.Note
import com.secondbrain.server.domain.NoteDraft
import com.secondbrain.server.domain.NoteFilter
import com.secondbrain.server.domain.NoteNotFoundException
import com.secondbrain.server.domain.NoteService
import com.secondbrain.server.domain.ValidationException
import com.secondbrain.server.graph.GraphService
import com.secondbrain.server.llm.LlmToolSpec
import com.secondbrain.server.rag.RagService
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

class ToolValidationException(message: String) : RuntimeException(message)

data class ToolResult(
    val ok: Boolean,
    val data: JsonElement? = null,
    val errorCode: String? = null,
    val errorMessage: String? = null,
    val summary: String = "",
) {
    fun toLlmContent(json: Json): String {
        val obj = if (ok) {
            buildJsonObject {
                put("ok", true)
                data?.let { put("data", it) }
            }
        } else {
            buildJsonObject {
                put("ok", false)
                put(
                    "error",
                    buildJsonObject {
                        put("code", errorCode ?: "tool_error")
                        put("message", errorMessage ?: "Ошибка инструмента")
                    },
                )
            }
        }
        return json.encodeToString(JsonObject.serializer(), obj)
    }

    companion object {
        fun failure(code: String, message: String): ToolResult =
            ToolResult(ok = false, errorCode = code, errorMessage = message, summary = "Ошибка: $message")
    }
}

data class PreparedAction(
    val toolName: String,
    val argumentsJson: String,
    val summary: String,
)

data class ToolDefinition(
    val name: String,
    val description: String,
    val parameters: JsonObject,
    val mutating: Boolean,
)

class ToolRegistry(
    private val notes: NoteService,
    private val rag: RagService,
    private val failureInjection: Set<String> = emptySet(),
    private val graph: GraphService? = null,
) {
    private val json = Json { encodeDefaults = false; explicitNulls = false }

    val definitions: List<ToolDefinition> = listOf(
        ToolDefinition(
            name = "search_notes",
            description = "Найти заметки (query/tag/даты). Возвращает сниппеты и total.",
            parameters = schema(
                "query" to stringProp("Подстрока поиска"),
                "tag" to stringProp("Тег без #"),
                "dateFrom" to stringProp("С даты: YYYY-MM-DD/ISO"),
                "dateTo" to stringProp("По дату: YYYY-MM-DD/ISO"),
                "includeArchived" to boolProp("Включая архив"),
                "limit" to intProp("Лимит 1..20, по умолчанию 5"),
            ),
            mutating = false,
        ),
        ToolDefinition(
            name = "get_note",
            description = "Получить заметку по id.",
            parameters = schema(
                "id" to stringProp("id заметки"),
                required = listOf("id"),
            ),
            mutating = false,
        ),
        ToolDefinition(
            name = "count_notes",
            description = "Посчитать заметки по фильтрам.",
            parameters = schema(
                "query" to stringProp("Подстрока поиска"),
                "tag" to stringProp("Тег без #"),
                "dateFrom" to stringProp("С даты: YYYY-MM-DD/ISO"),
                "dateTo" to stringProp("По дату: YYYY-MM-DD/ISO"),
                "includeArchived" to boolProp("Включая архив"),
            ),
            mutating = false,
        ),
        ToolDefinition(
            name = "list_tags",
            description = "Список тегов активных заметок.",
            parameters = schema(),
            mutating = false,
        ),
        ToolDefinition(
            name = "related_notes",
            description = "Найти связанные заметки по тегам и тексту (из карты связей).",
            parameters = schema(
                "id" to stringProp("id заметки"),
                "limit" to intProp("Лимит 1..10, по умолчанию 5"),
                required = listOf("id"),
            ),
            mutating = false,
        ),
        ToolDefinition(
            name = "create_note",
            description = "Создать заметку (подтверждение пользователя).",
            parameters = schema(
                "title" to stringProp("Заголовок"),
                "body" to stringProp("Текст"),
                "tags" to arrayProp("Теги"),
                required = listOf("title"),
            ),
            mutating = true,
        ),
        ToolDefinition(
            name = "update_note",
            description = "Изменить заметку (подтверждение пользователя).",
            parameters = schema(
                "id" to stringProp("id заметки"),
                "title" to stringProp("Новый заголовок"),
                "body" to stringProp("Новый текст"),
                "tags" to arrayProp("Новый список тегов"),
                required = listOf("id"),
            ),
            mutating = true,
        ),
        ToolDefinition(
            name = "archive_note",
            description = "Архивировать заметку (подтверждение пользователя).",
            parameters = schema(
                "id" to stringProp("id заметки"),
                required = listOf("id"),
            ),
            mutating = true,
        ),
        ToolDefinition(
            name = "add_tags",
            description = "Добавить теги к заметке (подтверждение пользователя).",
            parameters = schema(
                "id" to stringProp("id заметки"),
                "tags" to arrayProp("Теги"),
                required = listOf("id", "tags"),
            ),
            mutating = true,
        ),
    )

    fun llmSpecs(): List<LlmToolSpec> = definitions.map {
        LlmToolSpec(name = it.name, description = it.description, parameters = it.parameters)
    }

    fun isMutating(toolName: String): Boolean =
        definitions.firstOrNull { it.name == toolName }?.mutating ?: false

    fun exists(toolName: String): Boolean = definitions.any { it.name == toolName }

    suspend fun prepareMutation(
        userId: String,
        toolName: String,
        argumentsJson: String,
    ): PreparedAction {
        val args = parseArgs(argumentsJson)
        val normalized: JsonObject = when (toolName) {
            "create_note" -> {
                val draft = notes.normalizeDraft(
                    NoteDraft(
                        title = requiredString(args, "title"),
                        body = optionalString(args, "body").orEmpty(),
                        tags = parseTags(args["tags"]),
                    ),
                )
                buildJsonObject {
                    put("title", draft.title)
                    put("body", draft.body)
                    put("tags", buildJsonArray { draft.tags.forEach { add(JsonPrimitive(it)) } })
                }
            }
            "update_note" -> {
                val id = requiredString(args, "id")
                val existing = notes.get(id, userId)
                val draft = notes.normalizeDraft(
                    NoteDraft(
                        title = optionalString(args, "title") ?: existing.title,
                        body = optionalString(args, "body") ?: existing.body,
                        tags = if (args.containsKey("tags")) parseTags(args["tags"]) else existing.tags,
                    ),
                )
                buildJsonObject {
                    put("id", id)
                    put("title", draft.title)
                    put("body", draft.body)
                    put("tags", buildJsonArray { draft.tags.forEach { add(JsonPrimitive(it)) } })
                }
            }
            "archive_note" -> {
                val id = requiredString(args, "id")
                notes.get(id, userId)
                buildJsonObject { put("id", id) }
            }
            "add_tags" -> {
                val id = requiredString(args, "id")
                val existing = notes.get(id, userId)
                val added = parseTags(args["tags"])
                if (added.isEmpty()) throw ToolValidationException("Нужно указать хотя бы один тег")
                val draft = notes.normalizeDraft(
                    NoteDraft(existing.title, existing.body, (existing.tags + added).distinct()),
                )
                buildJsonObject {
                    put("id", id)
                    put("tags", buildJsonArray { draft.tags.forEach { add(JsonPrimitive(it)) } })
                }
            }
            else -> throw ToolValidationException("Неизвестный изменяющий инструмент: $toolName")
        }
        return PreparedAction(
            toolName = toolName,
            argumentsJson = json.encodeToString(JsonObject.serializer(), normalized),
            summary = buildSummary(userId, toolName, normalized),
        )
    }

    suspend fun execute(userId: String, toolName: String, argumentsJson: String): ToolResult {
        if (toolName in failureInjection) {
            return ToolResult.failure(
                "tool_unavailable",
                "Инструмент «$toolName» временно недоступен (имитация отказа)",
            )
        }
        if (!exists(toolName)) {
            return ToolResult.failure("unknown_tool", "Неизвестный инструмент: $toolName")
        }
        return try {
            val args = parseArgs(argumentsJson)
            when (toolName) {
                "search_notes" -> searchNotes(userId, args)
                "get_note" -> getNote(userId, args)
                "count_notes" -> countNotes(userId, args)
                "list_tags" -> listTags(userId)
                "related_notes" -> relatedNotes(userId, args)
                "create_note" -> createNote(userId, args)
                "update_note" -> updateNote(userId, args)
                "archive_note" -> archiveNote(userId, args)
                "add_tags" -> addTags(userId, args)
                else -> ToolResult.failure("unknown_tool", "Неизвестный инструмент: $toolName")
            }
        } catch (e: ToolValidationException) {
            ToolResult.failure("invalid_arguments", e.message ?: "Некорректные аргументы")
        } catch (e: ValidationException) {
            ToolResult.failure("validation_error", e.message ?: "Некорректные данные")
        } catch (e: NoteNotFoundException) {
            ToolResult.failure("note_not_found", e.message ?: "Заметка не найдена")
        } catch (e: Exception) {
            ToolResult.failure("tool_error", e.message ?: "Ошибка выполнения инструмента")
        }
    }

    private suspend fun searchNotes(userId: String, args: JsonObject): ToolResult {
        val filtered = filteredNotes(userId, args)
        val limit = optionalInt(args, "limit", default = 5).coerceIn(1, 20)
        val items = filtered.take(limit).map { note ->
            buildJsonObject {
                put("id", note.id)
                put("title", note.title)
                put("snippet", note.body.replace(Regex("\\s+"), " ").take(220))
                put("tags", buildJsonArray { note.tags.forEach { add(JsonPrimitive(it)) } })
                put("updatedAt", note.updatedAt.toString())
            }
        }
        val data = buildJsonObject {
            put("total", filtered.size)
            put("notes", JsonArray(items))
        }
        return ToolResult(
            ok = true,
            data = data,
            summary = if (filtered.isEmpty()) "Ничего не найдено" else "Найдено заметок: ${filtered.size}",
        )
    }

    private suspend fun getNote(userId: String, args: JsonObject): ToolResult {
        val id = requiredString(args, "id")
        val note = notes.get(id, userId)
        val data = buildJsonObject {
            put(
                "note",
                buildJsonObject {
                    put("id", note.id)
                    put("title", note.title)
                    put("body", note.body)
                    put("tags", buildJsonArray { note.tags.forEach { add(JsonPrimitive(it)) } })
                    put("archived", note.archived)
                    put("createdAt", note.createdAt.toString())
                    put("updatedAt", note.updatedAt.toString())
                },
            )
        }
        return ToolResult(ok = true, data = data, summary = "Заметка «${note.title}»")
    }

    private suspend fun countNotes(userId: String, args: JsonObject): ToolResult {
        val filtered = filteredNotes(userId, args)
        val data = buildJsonObject { put("count", filtered.size) }
        return ToolResult(ok = true, data = data, summary = "Найдено заметок: ${filtered.size}")
    }

    private suspend fun listTags(userId: String): ToolResult {
        val tags = notes.tags(userId)
        val data = buildJsonObject {
            put("tags", buildJsonArray { tags.forEach { add(JsonPrimitive(it)) } })
        }
        return ToolResult(
            ok = true,
            data = data,
            summary = if (tags.isEmpty()) "Тегов нет" else "Тегов: ${tags.size}",
        )
    }

    private suspend fun relatedNotes(userId: String, args: JsonObject): ToolResult {
        val id = requiredString(args, "id")
        val service = graph ?: return ToolResult.failure("tool_unavailable", "Карта связей недоступна")
        val limit = optionalInt(args, "limit", default = 5).coerceIn(1, 10)
        val response = service.links(id, userId, limit)
        val data = buildJsonObject {
            put("noteId", response.noteId)
            put(
                "links",
                JsonArray(
                    response.links.map { link ->
                        buildJsonObject {
                            put("id", link.noteId)
                            put("title", link.title)
                            put("reason", link.reason)
                            put("weight", link.weight)
                            put("snippet", link.snippet)
                        }
                    },
                ),
            )
        }
        return ToolResult(
            ok = true,
            data = data,
            summary = if (response.links.isEmpty()) {
                "Связанных заметок нет"
            } else {
                "Связанных заметок: ${response.links.size}"
            },
        )
    }

    private suspend fun createNote(userId: String, args: JsonObject): ToolResult {
        val draft = NoteDraft(
            title = requiredString(args, "title"),
            body = optionalString(args, "body").orEmpty(),
            tags = parseTags(args["tags"]),
        )
        val created = notes.create(draft, userId)
        rag.indexNote(created)
        return ToolResult(
            ok = true,
            data = buildJsonObject { put("note", created.toToolJson()) },
            summary = "Создана заметка «${created.title}» (id=${created.id})",
        )
    }

    private suspend fun updateNote(userId: String, args: JsonObject): ToolResult {
        val id = requiredString(args, "id")
        val existing = notes.get(id, userId)
        val draft = NoteDraft(
            title = optionalString(args, "title") ?: existing.title,
            body = optionalString(args, "body") ?: existing.body,
            tags = if (args.containsKey("tags")) parseTags(args["tags"]) else existing.tags,
        )
        val updated = notes.update(id, draft, userId)
        rag.indexNote(updated)
        return ToolResult(
            ok = true,
            data = buildJsonObject { put("note", updated.toToolJson()) },
            summary = "Обновлена заметка «${updated.title}» (id=${updated.id})",
        )
    }

    private suspend fun archiveNote(userId: String, args: JsonObject): ToolResult {
        val id = requiredString(args, "id")
        val archived = notes.archive(id, userId)
        rag.indexNote(archived)
        return ToolResult(
            ok = true,
            data = buildJsonObject { put("note", archived.toToolJson()) },
            summary = "Заметка «${archived.title}» отправлена в архив",
        )
    }

    private suspend fun addTags(userId: String, args: JsonObject): ToolResult {
        val id = requiredString(args, "id")
        val existing = notes.get(id, userId)
        val added = parseTags(args["tags"])
        if (added.isEmpty()) throw ToolValidationException("Нужно указать хотя бы один тег")
        val updated = notes.update(
            id,
            NoteDraft(existing.title, existing.body, (existing.tags + added).distinct()),
            userId,
        )
        rag.indexNote(updated)
        return ToolResult(
            ok = true,
            data = buildJsonObject { put("note", updated.toToolJson()) },
            summary = "К заметке «${updated.title}» добавлены теги: ${updated.tags.joinToString(", ")}",
        )
    }

    private suspend fun filteredNotes(userId: String, args: JsonObject): List<Note> {
        val filter = NoteFilter(
            query = optionalString(args, "query"),
            tag = optionalString(args, "tag"),
            includeArchived = args["includeArchived"]?.jsonPrimitive?.booleanOrNull ?: false,
            userId = userId,
        )
        val from = optionalString(args, "dateFrom")?.let { parseBoundary(it, endOfDay = false) }
        val to = optionalString(args, "dateTo")?.let { parseBoundary(it, endOfDay = true) }
        return notes.list(filter, userId).filter { note ->
            (from == null || !note.updatedAt.isBefore(from)) &&
                (to == null || note.updatedAt.isBefore(to))
        }
    }

    private fun parseBoundary(raw: String, endOfDay: Boolean): Instant {
        val trimmed = raw.trim()
        return if (Regex("\\d{4}-\\d{2}-\\d{2}").matches(trimmed)) {
            val date = LocalDate.parse(trimmed)
            val instant = if (endOfDay) date.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant()
            else date.atStartOfDay(ZoneOffset.UTC).toInstant()
            instant
        } else {
            try {
                Instant.parse(trimmed)
            } catch (e: Exception) {
                throw ToolValidationException("Некорректная дата: $raw (ожидается YYYY-MM-DD или ISO)")
            }
        }
    }

    private suspend fun buildSummary(userId: String, toolName: String, args: JsonObject): String =
        when (toolName) {
            "create_note" -> {
                val title = optionalString(args, "title").orEmpty()
                val tags = parseTags(args["tags"])
                val body = optionalString(args, "body").orEmpty()
                buildString {
                    append("Создать заметку «$title»")
                    if (tags.isNotEmpty()) append(" с тегами ${tags.joinToString(" ") { "#$it" }}")
                    if (body.isNotBlank()) append(" (текст ${body.length} символов)")
                }
            }
            "update_note" -> {
                val id = optionalString(args, "id").orEmpty()
                val existing = runCatching { notes.get(id, userId) }.getOrNull()
                "Изменить заметку «${existing?.title ?: id}» (id=$id): " +
                    "заголовок, текст и теги из аргументов"
            }
            "archive_note" -> {
                val id = optionalString(args, "id").orEmpty()
                val existing = runCatching { notes.get(id, userId) }.getOrNull()
                "Отправить заметку «${existing?.title ?: id}» (id=$id) в архив"
            }
            "add_tags" -> {
                val id = optionalString(args, "id").orEmpty()
                val existing = runCatching { notes.get(id, userId) }.getOrNull()
                val tags = parseTags(args["tags"])
                "Добавить теги ${tags.joinToString(" ") { "#$it" }} к заметке «${existing?.title ?: id}»"
            }
            else -> toolName
        }

    private fun parseArgs(argumentsJson: String): JsonObject = try {
        json.parseToJsonElement(argumentsJson).jsonObject
    } catch (e: Exception) {
        throw ToolValidationException(
            "Аргументы инструмента должны быть корректным JSON-объектом " +
                "(похоже, ответ модели обрезан по лимиту токенов — верни корректный JSON " +
                "или сократи/разбей изменение на несколько вызовов)",
        )
    }

    private fun requiredString(args: JsonObject, key: String): String =
        optionalString(args, key)?.takeIf { it.isNotBlank() }
            ?: throw ToolValidationException("Не указано обязательное поле «$key»")

    private fun optionalString(args: JsonObject, key: String): String? {
        val element = args[key] ?: return null
        if (element is JsonNull) return null
        return try {
            element.jsonPrimitive.contentOrNull
        } catch (e: Exception) {
            throw ToolValidationException("Поле «$key» должно быть строкой")
        }
    }

    private fun optionalInt(args: JsonObject, key: String, default: Int): Int {
        val element = args[key] ?: return default
        if (element is JsonNull) return default
        return try {
            element.jsonPrimitive.intOrNull ?: default
        } catch (e: Exception) {
            default
        }
    }

    private fun parseTags(element: JsonElement?): List<String> {
        if (element == null || element is JsonNull) return emptyList()
        return try {
            when (element) {
                is JsonArray -> element.mapNotNull { it.jsonPrimitive.contentOrNull }
                is JsonPrimitive -> element.contentOrNull
                    ?.split(',', ' ')
                    ?.map { it.trim() }
                    ?.filter { it.isNotEmpty() }
                    .orEmpty()
                else -> emptyList()
            }
        } catch (e: Exception) {
            throw ToolValidationException("Поле tags должно быть массивом строк")
        }
    }

    private fun Note.toToolJson(): JsonObject = buildJsonObject {
        put("id", id)
        put("title", title)
        put("body", body)
        put("tags", buildJsonArray { tags.forEach { add(JsonPrimitive(it)) } })
        put("archived", archived)
        put("createdAt", createdAt.toString())
        put("updatedAt", updatedAt.toString())
    }

    private fun schema(
        vararg properties: Pair<String, JsonObject>,
        required: List<String> = emptyList(),
    ): JsonObject = buildJsonObject {
        put("type", "object")
        put(
            "properties",
            buildJsonObject {
                properties.forEach { (name, prop) -> put(name, prop) }
            },
        )
        if (required.isNotEmpty()) {
            put("required", buildJsonArray { required.forEach { add(JsonPrimitive(it)) } })
        }
    }

    private fun stringProp(description: String) = buildJsonObject {
        put("type", "string")
        put("description", description)
    }

    private fun boolProp(description: String) = buildJsonObject {
        put("type", "boolean")
        put("description", description)
    }

    private fun intProp(description: String) = buildJsonObject {
        put("type", "integer")
        put("description", description)
    }

    private fun arrayProp(description: String) = buildJsonObject {
        put("type", "array")
        put("description", description)
        put(
            "items",
            buildJsonObject { put("type", "string") },
        )
    }
}
