package com.secondbrain

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.secondbrain.shared.AiChatRequest
import com.secondbrain.shared.ApiClient
import com.secondbrain.shared.ApiException
import com.secondbrain.shared.HealthResponse
import com.secondbrain.shared.Note
import com.secondbrain.shared.NoteDraft
import com.secondbrain.shared.PendingAction
import com.secondbrain.shared.SourceRef
import com.secondbrain.shared.ToolCallInfo
import com.secondbrain.shared.defaultApiBaseUrl
import com.secondbrain.shared.platformName
import com.secondbrain.ui.CopyButton
import com.secondbrain.ui.SbColors
import com.secondbrain.ui.SecondBrainTheme
import kotlinx.coroutines.launch

internal fun errorText(e: Exception): String {
    val base = e.message ?: e.toString()
    return if (e is ApiException && e.code.isNotBlank() && !base.contains(e.code)) {
        "[${e.code}] $base"
    } else {
        base
    }
}

private data class UiChatMessage(
    val id: Int,
    val role: String,
    val text: String,
    val toolCalls: List<ToolCallInfo> = emptyList(),
    val pendingActions: List<PendingAction> = emptyList(),
    val sources: List<SourceRef> = emptyList(),
    val ragQuery: String? = null,
    val ragMode: String? = null,
    val meta: String? = null,
)

private val welcomeMessage = UiChatMessage(
    id = 1,
    role = "assistant",
    text = "Привет! Я AI-агент «Второго мозга». Я умею искать, считать и менять заметки " +
        "через инструменты, а любые изменения выполняю только после вашего подтверждения.\n\n" +
        "Попробуйте:\n" +
        "• «Что у меня в заметках про отпуск?» — ответ с RAG-контекстом и источниками\n" +
        "• «Найди заметки про проект и создай заметку с итогом»\n" +
        "• «Создай 10 заметок на тему планирования отпуска» — 10 карточек, каждую можно подтвердить или отменить отдельно\n" +
        "• «Создай заметку» — агент уточнит недостающие данные\n" +
        "• Вкладка «Карта связей» — граф заметок по тегам и смыслу, сироты и объяснение связей",
    meta = "Готов к работе · RAG + инструменты",
)

@Composable
fun App() {
    val api = remember { ApiClient() }
    val scope = rememberCoroutineScope()
    val platform = remember { platformName() }
    val baseUrl = remember { defaultApiBaseUrl() }

    var section by remember { mutableStateOf("workspace") }
    var health by remember { mutableStateOf<HealthResponse?>(null) }
    var healthError by remember { mutableStateOf<String?>(null) }
    var healthLoading by remember { mutableStateOf(false) }

    var notes by remember { mutableStateOf<List<Note>>(emptyList()) }
    var searchQuery by remember { mutableStateOf("") }
    var notesLoading by remember { mutableStateOf(false) }
    var notesError by remember { mutableStateOf<String?>(null) }

    var draftTitle by remember { mutableStateOf("") }
    var draftBody by remember { mutableStateOf("") }
    var draftTags by remember { mutableStateOf("") }
    var savingNote by remember { mutableStateOf(false) }

    var conversationId by remember { mutableStateOf<String?>(null) }
    var messages by remember { mutableStateOf(listOf(welcomeMessage)) }
    var nextMessageId by remember { mutableStateOf(2) }
    var chatInput by remember { mutableStateOf("") }
    var chatLoading by remember { mutableStateOf(false) }
    var actionBusyIds by remember { mutableStateOf(setOf<String>()) }
    var archivedBusyId by remember { mutableStateOf<String?>(null) }

    fun appendMessage(
        role: String,
        text: String,
        toolCalls: List<ToolCallInfo> = emptyList(),
        pendingActions: List<PendingAction> = emptyList(),
        sources: List<SourceRef> = emptyList(),
        ragQuery: String? = null,
        ragMode: String? = null,
        meta: String? = null,
    ) {
        val msg = UiChatMessage(
            id = nextMessageId++,
            role = role,
            text = text,
            toolCalls = toolCalls,
            pendingActions = pendingActions,
            sources = sources,
            ragQuery = ragQuery,
            ragMode = ragMode,
            meta = meta,
        )
        messages = messages + msg
    }

    fun refreshHealth() {
        scope.launch {
            healthLoading = true
            healthError = null
            try {
                health = api.health()
            } catch (e: Exception) {
                healthError = errorText(e)
            } finally {
                healthLoading = false
            }
        }
    }

    fun loadNotes() {
        scope.launch {
            notesLoading = true
            notesError = null
            try {
                notes = api.notes(query = searchQuery).notes
            } catch (e: Exception) {
                notesError = errorText(e)
            } finally {
                notesLoading = false
            }
        }
    }

    fun createNote() {
        if (draftTitle.isBlank() || savingNote) return
        savingNote = true
        notesError = null
        scope.launch {
            try {
                val tags = draftTags
                    .split(',', ' ')
                    .map { it.trim().trimStart('#') }
                    .filter { it.isNotEmpty() }
                api.createNote(
                    NoteDraft(
                        title = draftTitle.trim(),
                        body = draftBody.trim(),
                        tags = tags,
                    ),
                )
                draftTitle = ""
                draftBody = ""
                draftTags = ""
                loadNotes()
                refreshHealth()
            } catch (e: Exception) {
                notesError = errorText(e)
            } finally {
                savingNote = false
            }
        }
    }

    fun archiveNote(note: Note) {
        if (archivedBusyId != null) return
        archivedBusyId = note.id
        notesError = null
        scope.launch {
            try {
                api.archiveNote(note.id)
                loadNotes()
                refreshHealth()
            } catch (e: Exception) {
                notesError = errorText(e)
            } finally {
                archivedBusyId = null
            }
        }
    }

    fun sendMessage() {
        val text = chatInput.trim()
        if (text.isBlank() || chatLoading) return
        chatInput = ""
        appendMessage(role = "user", text = text)
        chatLoading = true
        scope.launch {
            try {
                val response = api.chat(
                    AiChatRequest(
                        message = text,
                        conversationId = conversationId,
                        client = platform,
                    ),
                )
                conversationId = response.conversationId
                val pendings = response.pendingActions.ifEmpty { listOfNotNull(response.pendingAction) }
                appendMessage(
                    role = "assistant",
                    text = response.answer,
                    toolCalls = response.toolCalls,
                    pendingActions = pendings,
                    sources = response.sources,
                    ragQuery = text,
                    ragMode = response.ragMode,
                    meta = "model=${response.model} · mode=${response.mode} · " +
                        (if (response.cacheHit) "cache=HIT · " else "") +
                        (if (response.queueWaitMs > 0) "queue=${response.queueWaitMs} ms · " else "") +
                        "RAG=${response.ragMode}:${response.contextNotes} фрагм. · " +
                        "tools=${response.toolCalls.size} · " +
                        "pending=${pendings.size} · " +
                        "tokens=${response.promptTokens}+${response.completionTokens} · " +
                        "${response.latencyMs} ms",
                )
            } catch (e: Exception) {
                appendMessage(
                    role = "error",
                    text = "Не удалось получить ответ от сервера: ${errorText(e)}",
                )
            } finally {
                chatLoading = false
            }
        }
    }

    fun removePending(actionId: String) {
        messages = messages.map { msg ->
            msg.copy(pendingActions = msg.pendingActions.filterNot { it.id == actionId })
        }
    }

    fun confirmAction(action: PendingAction) {
        if (action.id in actionBusyIds) return
        actionBusyIds = actionBusyIds + action.id
        scope.launch {
            try {
                val response = api.confirmAction(action.id)
                removePending(action.id)
                if (response.conversationId.isNotBlank()) conversationId = response.conversationId
                appendMessage(
                    role = "assistant",
                    text = response.answer,
                    toolCalls = response.toolCalls,
                    sources = response.sources,
                    meta = "Подтверждение действия · model=${response.model} · ${response.latencyMs} ms",
                )
                loadNotes()
                refreshHealth()
            } catch (e: Exception) {
                appendMessage(
                    role = "error",
                    text = "Ошибка подтверждения действия: ${errorText(e)}",
                )
            } finally {
                actionBusyIds = actionBusyIds - action.id
            }
        }
    }

    fun cancelAction(action: PendingAction) {
        if (action.id in actionBusyIds) return
        actionBusyIds = actionBusyIds + action.id
        scope.launch {
            try {
                val response = api.cancelAction(action.id)
                removePending(action.id)
                if (response.conversationId.isNotBlank()) conversationId = response.conversationId
                appendMessage(
                    role = "assistant",
                    text = response.answer,
                    toolCalls = response.toolCalls,
                    meta = "Действие отменено пользователем",
                )
            } catch (e: Exception) {
                appendMessage(
                    role = "error",
                    text = "Ошибка отмены действия: ${errorText(e)}",
                )
            } finally {
                actionBusyIds = actionBusyIds - action.id
            }
        }
    }

    LaunchedEffect(Unit) {
        refreshHealth()
        loadNotes()
    }

    DisposableEffect(api) {
        onDispose { api.close() }
    }

    SecondBrainTheme {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background,
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                AppHeader(
                    health = health,
                    healthError = healthError,
                    healthLoading = healthLoading,
                    baseUrl = baseUrl,
                    platform = platform,
                    onRefresh = { refreshHealth() },
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(1.dp)
                        .background(SbColors.Border),
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(SbColors.Surface)
                        .padding(horizontal = 20.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SectionTab("Заметки и AI", selected = section == "workspace") {
                        section = "workspace"
                        loadNotes()
                        refreshHealth()
                    }
                    SectionTab("Карта связей", selected = section == "graph") { section = "graph" }
                    SectionTab("Мониторинг", selected = section == "monitoring") { section = "monitoring" }
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(1.dp)
                        .background(SbColors.Border),
                )
                if (section == "monitoring") {
                    MonitoringPanel(api)
                } else if (section == "graph") {
                    GraphPanel(api)
                } else BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                    val wide = maxWidth >= 940.dp
                    if (wide) {
                        Row(modifier = Modifier.fillMaxSize()) {
                            NotesPanel(
                                modifier = Modifier
                                    .weight(0.9f)
                                    .fillMaxHeight(),
                                scrollable = true,
                                notes = notes,
                                loading = notesLoading,
                                error = notesError,
                                searchQuery = searchQuery,
                                onSearchChange = { searchQuery = it },
                                onSearch = { loadNotes() },
                                draftTitle = draftTitle,
                                onDraftTitleChange = { draftTitle = it },
                                draftBody = draftBody,
                                onDraftBodyChange = { draftBody = it },
                                draftTags = draftTags,
                                onDraftTagsChange = { draftTags = it },
                                saving = savingNote,
                                onCreate = { createNote() },
                                archivedBusyId = archivedBusyId,
                                onArchive = { archiveNote(it) },
                            )
                            Box(
                                modifier = Modifier
                                    .width(1.dp)
                                    .fillMaxHeight()
                                    .background(SbColors.Border),
                            )
                            ChatPanel(
                                modifier = Modifier
                                    .weight(1.1f)
                                    .fillMaxHeight(),
                                scrollable = true,
                                messages = messages,
                                input = chatInput,
                                onInputChange = { chatInput = it },
                                loading = chatLoading,
                                onSend = { sendMessage() },
                                actionBusyIds = actionBusyIds,
                                onConfirm = { confirmAction(it) },
                                onCancel = { cancelAction(it) },
                            )
                        }
                    } else {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .verticalScroll(rememberScrollState()),
                        ) {
                            NotesPanel(
                                modifier = Modifier.fillMaxWidth(),
                                scrollable = false,
                                notes = notes,
                                loading = notesLoading,
                                error = notesError,
                                searchQuery = searchQuery,
                                onSearchChange = { searchQuery = it },
                                onSearch = { loadNotes() },
                                draftTitle = draftTitle,
                                onDraftTitleChange = { draftTitle = it },
                                draftBody = draftBody,
                                onDraftBodyChange = { draftBody = it },
                                draftTags = draftTags,
                                onDraftTagsChange = { draftTags = it },
                                saving = savingNote,
                                onCreate = { createNote() },
                                archivedBusyId = archivedBusyId,
                                onArchive = { archiveNote(it) },
                            )
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(1.dp)
                                    .background(SbColors.Border),
                            )
                            ChatPanel(
                                modifier = Modifier.fillMaxWidth(),
                                scrollable = false,
                                messages = messages,
                                input = chatInput,
                                onInputChange = { chatInput = it },
                                loading = chatLoading,
                                onSend = { sendMessage() },
                                actionBusyIds = actionBusyIds,
                                onConfirm = { confirmAction(it) },
                                onCancel = { cancelAction(it) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionTab(label: String, selected: Boolean, onClick: () -> Unit) {
    if (selected) {
        Button(
            onClick = onClick,
            colors = ButtonDefaults.buttonColors(
                containerColor = SbColors.Accent,
                contentColor = Color(0xFF1B1000),
            ),
        ) { Text(label) }
    } else {
        OutlinedButton(
            onClick = onClick,
            border = BorderStroke(1.dp, SbColors.Border),
        ) { Text(label) }
    }
}

@Composable
private fun AppHeader(
    health: HealthResponse?,
    healthError: String?,
    healthLoading: Boolean,
    baseUrl: String,
    platform: String,
    onRefresh: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(SbColors.Surface)
            .padding(horizontal = 20.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(SbColors.Accent),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Второй мозг",
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold,
                        color = SbColors.Accent,
                    )
                }
                Text(
                    text = "AI-агент внутри продукта · $platform · API: $baseUrl",
                    style = MaterialTheme.typography.bodySmall,
                    color = SbColors.TextMuted,
                )
            }
            OutlinedButton(
                onClick = onRefresh,
                enabled = !healthLoading,
                border = BorderStroke(1.dp, SbColors.Border),
            ) {
                Text(if (healthLoading) "Проверяем…" else "Обновить статус")
            }
        }
        Surface(
            modifier = Modifier.fillMaxWidth(),
            color = SbColors.SurfaceElevated,
            shape = RoundedCornerShape(10.dp),
            border = BorderStroke(1.dp, SbColors.BorderSoft),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val statusColor = when {
                    healthError != null -> SbColors.Error
                    health != null -> SbColors.Success
                    else -> SbColors.Warning
                }
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(statusColor),
                )
                Spacer(modifier = Modifier.width(8.dp))
                when {
                    healthError != null -> Text(
                        text = "Сервер недоступен: $healthError",
                        color = SbColors.Error,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f),
                    )
                    health != null -> {
                        val h = health
                        Text(
                            text = "status=${h.status} · AI=${h.aiMode} · storage=${h.storage} · " +
                                "RAG=${h.ragMode} · заметок=${h.notesCount} · ${h.time}",
                            color = SbColors.TextSecondary,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    else -> Text(
                        text = "Проверяем соединение с сервером…",
                        color = SbColors.TextSecondary,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f),
                    )
                }
                if (healthError != null) {
                    Spacer(modifier = Modifier.width(8.dp))
                    CopyButton(text = "Сервер недоступен: $healthError", label = "Копировать")
                }
            }
        }
    }
}

@Composable
private fun NotesPanel(
    modifier: Modifier,
    scrollable: Boolean,
    notes: List<Note>,
    loading: Boolean,
    error: String?,
    searchQuery: String,
    onSearchChange: (String) -> Unit,
    onSearch: () -> Unit,
    draftTitle: String,
    onDraftTitleChange: (String) -> Unit,
    draftBody: String,
    onDraftBodyChange: (String) -> Unit,
    draftTags: String,
    onDraftTagsChange: (String) -> Unit,
    saving: Boolean,
    onCreate: () -> Unit,
    archivedBusyId: String?,
    onArchive: (Note) -> Unit,
) {
    val scrollState = rememberScrollState()
    val contentModifier = if (scrollable) {
        Modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
    } else {
        Modifier.fillMaxWidth()
    }
    Column(
        modifier = modifier
            .background(SbColors.Background)
            .then(contentModifier)
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Заметки",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            Surface(
                color = SbColors.AccentDark,
                shape = RoundedCornerShape(50),
            ) {
                Text(
                    text = "${notes.size}",
                    color = SbColors.AccentSoft,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                    style = MaterialTheme.typography.labelMedium,
                )
            }
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = SbColors.Surface),
            border = BorderStroke(1.dp, SbColors.Border),
            shape = RoundedCornerShape(14.dp),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "Новая заметка",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                OutlinedTextField(
                    value = draftTitle,
                    onValueChange = onDraftTitleChange,
                    label = { Text("Заголовок") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                OutlinedTextField(
                    value = draftBody,
                    onValueChange = onDraftBodyChange,
                    label = { Text("Текст") },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 2,
                )
                OutlinedTextField(
                    value = draftTags,
                    onValueChange = onDraftTagsChange,
                    label = { Text("Теги через запятую") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                Button(
                    onClick = onCreate,
                    enabled = !saving && draftTitle.isNotBlank(),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = SbColors.Accent,
                        contentColor = Color(0xFF1B1000),
                    ),
                ) {
                    Text(if (saving) "Сохраняем…" else "Сохранить заметку")
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = searchQuery,
                onValueChange = onSearchChange,
                label = { Text("Поиск по заметкам") },
                modifier = Modifier.weight(1f),
                singleLine = true,
            )
            OutlinedButton(
                onClick = onSearch,
                enabled = !loading,
                border = BorderStroke(1.dp, SbColors.Accent.copy(alpha = 0.6f)),
            ) {
                Text("Найти", color = SbColors.AccentSoft)
            }
        }

        error?.let { message ->
            Surface(
                modifier = Modifier.fillMaxWidth(),
                color = SbColors.Error.copy(alpha = 0.14f),
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, SbColors.Error.copy(alpha = 0.5f)),
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SelectionContainer {
                        Text(
                            text = "Ошибка: $message",
                            color = SbColors.Error,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    CopyButton(text = "Ошибка: $message", label = "Копировать ошибку")
                }
            }
        }

        when {
            loading -> Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp,
                    color = SbColors.Accent,
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text("Загружаем заметки…", color = SbColors.TextSecondary)
            }
            notes.isEmpty() -> Text(
                text = "Заметок пока нет. Добавьте первую мысль выше — или попросите агента создать её в чате.",
                color = SbColors.TextSecondary,
            )
            else -> notes.forEach { note ->
                NoteCard(
                    note = note,
                    archiving = archivedBusyId == note.id,
                    onArchive = { onArchive(note) },
                )
            }
        }
    }
}

@Composable
private fun NoteCard(
    note: Note,
    archiving: Boolean,
    onArchive: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = SbColors.Surface),
        border = BorderStroke(1.dp, SbColors.Border),
        shape = RoundedCornerShape(14.dp),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top,
            ) {
                Text(
                    text = note.title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = "id ${note.id.take(8)}",
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = SbColors.TextMuted,
                )
            }
            if (note.body.isNotBlank()) {
                Text(
                    text = note.body,
                    color = SbColors.TextSecondary,
                    maxLines = 5,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            if (note.tags.isNotEmpty()) {
                Text(
                    text = note.tags.joinToString("   ") { "#$it" },
                    style = MaterialTheme.typography.bodySmall,
                    color = SbColors.AccentSoft,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Обновлено: ${note.updatedAt.take(19).replace('T', ' ')}",
                    style = MaterialTheme.typography.labelSmall,
                    color = SbColors.TextMuted,
                    modifier = Modifier.weight(1f),
                )
                OutlinedButton(
                    onClick = onArchive,
                    enabled = !archiving,
                    border = BorderStroke(1.dp, SbColors.Border),
                ) {
                    Text(
                        text = if (archiving) "Архивируем…" else "В архив",
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
        }
    }
}

@Composable
private fun ChatPanel(
    modifier: Modifier,
    scrollable: Boolean,
    messages: List<UiChatMessage>,
    input: String,
    onInputChange: (String) -> Unit,
    loading: Boolean,
    onSend: () -> Unit,
    actionBusyIds: Set<String>,
    onConfirm: (PendingAction) -> Unit,
    onCancel: (PendingAction) -> Unit,
) {
    val scrollState = rememberScrollState()
    Column(
        modifier = modifier
            .background(SbColors.Background)
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "AI-помощник",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "RAG-контекст из заметок + инструменты · изменения — только после подтверждения, " +
                        "несколько карточек можно подтверждать параллельно",
                    style = MaterialTheme.typography.bodySmall,
                    color = SbColors.TextMuted,
                )
            }
        }
        if (scrollable) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(scrollState),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                MessagesContent(
                    messages = messages,
                    loading = loading,
                    actionBusyIds = actionBusyIds,
                    onConfirm = onConfirm,
                    onCancel = onCancel,
                )
            }
        } else {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                MessagesContent(
                    messages = messages,
                    loading = loading,
                    actionBusyIds = actionBusyIds,
                    onConfirm = onConfirm,
                    onCancel = onCancel,
                )
            }
        }
        Surface(
            modifier = Modifier.fillMaxWidth(),
            color = SbColors.Surface,
            shape = RoundedCornerShape(14.dp),
            border = BorderStroke(1.dp, SbColors.Border),
        ) {
            Column(
                modifier = Modifier.padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = input,
                    onValueChange = onInputChange,
                    label = { Text("Сообщение агенту") },
                    placeholder = { Text("Например: найди заметки про проект и создай заметку с итогом") },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 2,
                    maxLines = 5,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    Button(
                        onClick = onSend,
                        enabled = !loading && input.isNotBlank(),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = SbColors.Accent,
                            contentColor = Color(0xFF1B1000),
                        ),
                    ) {
                        Text(if (loading) "Агент работает…" else "Отправить")
                    }
                }
            }
        }
    }
}

@Composable
private fun MessagesContent(
    messages: List<UiChatMessage>,
    loading: Boolean,
    actionBusyIds: Set<String>,
    onConfirm: (PendingAction) -> Unit,
    onCancel: (PendingAction) -> Unit,
) {
    messages.forEach { message ->
        MessageCard(
            message = message,
            actionBusyIds = actionBusyIds,
            onConfirm = onConfirm,
            onCancel = onCancel,
        )
    }
    if (loading) {
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = SbColors.SurfaceElevated),
            border = BorderStroke(1.dp, SbColors.Accent.copy(alpha = 0.45f)),
            shape = RoundedCornerShape(14.dp),
        ) {
            Row(
                modifier = Modifier.padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                    color = SbColors.Accent,
                )
                Spacer(modifier = Modifier.width(12.dp))
                Column {
                    Text(
                        text = "Агент ищет RAG-контекст, думает и вызывает инструменты…",
                        color = SbColors.AccentSoft,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        text = "Изменяющие инструменты встанут в очередь карточек подтверждения",
                        color = SbColors.TextMuted,
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
        }
    }
}

@Composable
private fun MessageCard(
    message: UiChatMessage,
    actionBusyIds: Set<String>,
    onConfirm: (PendingAction) -> Unit,
    onCancel: (PendingAction) -> Unit,
) {
    val isUser = message.role == "user"
    val isError = message.role == "error"
    val container = when {
        isUser -> SbColors.AccentDark
        isError -> SbColors.Error.copy(alpha = 0.14f)
        else -> SbColors.Surface
    }
    val borderColor = when {
        isUser -> SbColors.Accent.copy(alpha = 0.45f)
        isError -> SbColors.Error.copy(alpha = 0.55f)
        else -> SbColors.Border
    }
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = container),
        border = BorderStroke(1.dp, borderColor),
        shape = RoundedCornerShape(14.dp),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Surface(
                    color = when {
                        isUser -> SbColors.Accent
                        isError -> SbColors.Error
                        else -> SbColors.SurfaceHover
                    },
                    shape = RoundedCornerShape(50),
                ) {
                    Text(
                        text = when {
                            isUser -> "ВЫ"
                            isError -> "ОШИБКА"
                            else -> "АГЕНТ"
                        },
                        color = when {
                            isUser -> Color(0xFF1B1000)
                            isError -> Color(0xFF2A0808)
                            else -> SbColors.AccentSoft
                        },
                        fontWeight = FontWeight.Bold,
                        fontSize = 10.sp,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
                if (!isUser) {
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "трассировка выполнения",
                        color = SbColors.TextMuted,
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
                Spacer(modifier = Modifier.weight(1f))
                if (message.text.isNotBlank()) {
                    CopyButton(
                        text = message.text,
                        label = if (isError) "Копировать ошибку" else "Копировать",
                    )
                }
            }
            SelectionContainer {
                Text(
                    text = message.text,
                    color = if (isError) SbColors.Error else SbColors.TextPrimary,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }

            message.ragQuery?.let { query ->
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(1.dp)
                        .background(SbColors.BorderSoft),
                )
                RagPanel(
                    query = query,
                    mode = message.ragMode ?: "lexical",
                    sources = message.sources,
                )
            }

            if (message.toolCalls.isNotEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(1.dp)
                        .background(SbColors.BorderSoft),
                )
                Text(
                    text = "Инструменты (${message.toolCalls.size})",
                    color = SbColors.AccentSoft,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                message.toolCalls.forEachIndexed { index, call ->
                    ToolCallRow(index = index + 1, call = call)
                }
            }

            if (message.pendingActions.isNotEmpty()) {
                if (message.pendingActions.size > 1) {
                    Text(
                        text = "Ожидают подтверждения: ${message.pendingActions.size} · каждую карточку можно " +
                            "подтвердить или отменить независимо",
                        color = SbColors.AccentSoft,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                message.pendingActions.forEach { action ->
                    val busy = action.id in actionBusyIds
                    PendingActionCard(
                        action = action,
                        busy = busy,
                        onConfirm = { onConfirm(action) },
                        onCancel = { onCancel(action) },
                    )
                }
            }

            message.meta?.let { meta ->
                Text(
                    text = meta,
                    color = SbColors.TextMuted,
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }
    }
}

@Composable
private fun ToolCallRow(index: Int, call: ToolCallInfo) {
    val statusColor = when (call.status) {
        "ok", "executed" -> SbColors.Success
        "error", "failed" -> SbColors.Error
        "pending_confirmation" -> SbColors.Accent
        "cancelled" -> SbColors.TextMuted
        else -> SbColors.Warning
    }
    val statusLabel = when (call.status) {
        "ok" -> "OK"
        "executed" -> "ВЫПОЛНЕНО"
        "error" -> "ОШИБКА"
        "failed" -> "ОШИБКА"
        "pending_confirmation" -> "ЖДЁТ ПОДТВЕРЖДЕНИЯ"
        "cancelled" -> "ОТМЕНЕНО"
        else -> call.status.uppercase()
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = SbColors.Background,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, statusColor.copy(alpha = 0.45f)),
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(statusColor),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "$index. ${call.tool}",
                    fontFamily = FontFamily.Monospace,
                    color = SbColors.AccentSoft,
                    fontWeight = FontWeight.SemiBold,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = statusLabel,
                    color = statusColor,
                    fontWeight = FontWeight.Bold,
                    fontSize = 10.sp,
                )
                if (call.durationMs > 0) {
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "${call.durationMs} ms",
                        color = SbColors.TextMuted,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                    )
                }
            }
            if (call.argumentsSummary.isNotBlank()) {
                Text(
                    text = "args: ${call.argumentsSummary}",
                    fontFamily = FontFamily.Monospace,
                    color = SbColors.TextSecondary,
                    style = MaterialTheme.typography.labelSmall,
                )
            }
            call.resultSummary?.let { summary ->
                Text(
                    text = "result: $summary",
                    color = statusColor.copy(alpha = 0.9f),
                    style = MaterialTheme.typography.labelSmall,
                )
            }
        }
    }
}

@Composable
private fun RagPanel(
    query: String,
    mode: String,
    sources: List<SourceRef>,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = Color(0xFF171F2B),
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, SbColors.AccentSoft.copy(alpha = 0.65f)),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Surface(
                    color = SbColors.Accent,
                    shape = RoundedCornerShape(6.dp),
                ) {
                    Text(
                        text = "RAG",
                        color = Color(0xFF1B1000),
                        fontWeight = FontWeight.Bold,
                        fontSize = 10.sp,
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "RAG-поиск по заметкам → контекст в системном промпте",
                    color = SbColors.AccentSoft,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = mode,
                    color = SbColors.TextMuted,
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.labelSmall,
                )
            }
            Text(
                text = "Запрос для поиска: «$query»",
                color = SbColors.TextSecondary,
                style = MaterialTheme.typography.labelSmall,
            )
            if (sources.isEmpty()) {
                Text(
                    text = "Совпадений в чанках заметок не найдено — модель отвечает без RAG-фрагментов.",
                    color = SbColors.Warning,
                    style = MaterialTheme.typography.labelSmall,
                )
            } else {
                Text(
                    text = "Найдено фрагментов: ${sources.size}. Они добавлены в промпт модели как источник фактов:",
                    color = SbColors.Success,
                    style = MaterialTheme.typography.labelSmall,
                )
                sources.forEach { source ->
                    SourceRow(source = source)
                }
            }
        }
    }
}

@Composable
private fun PendingActionCard(
    action: PendingAction,
    busy: Boolean,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = SbColors.AccentDark.copy(alpha = 0.55f),
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, SbColors.Accent),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "ТРЕБУЕТСЯ ПОДТВЕРЖДЕНИЕ",
                color = SbColors.Accent,
                fontWeight = FontWeight.Bold,
                style = MaterialTheme.typography.labelMedium,
            )
            Text(
                text = action.summary,
                color = SbColors.TextPrimary,
                fontWeight = FontWeight.SemiBold,
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                text = "tool: ${action.tool}\nargs: ${action.arguments}",
                color = SbColors.TextSecondary,
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.labelSmall,
            )
            Text(
                text = "Действие изменит данные и будет выполнено только после подтверждения. " +
                    "Действует до: ${action.expiresAt.take(19).replace('T', ' ')} UTC",
                color = SbColors.TextMuted,
                style = MaterialTheme.typography.labelSmall,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = onConfirm,
                    enabled = !busy,
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = SbColors.Accent,
                        contentColor = Color(0xFF1B1000),
                    ),
                ) {
                    Text(if (busy) "Выполняю…" else "Подтвердить")
                }
                OutlinedButton(
                    onClick = onCancel,
                    enabled = !busy,
                    modifier = Modifier.weight(1f),
                    border = BorderStroke(1.dp, SbColors.Border),
                ) {
                    Text("Отменить")
                }
            }
        }
    }
}

@Composable
private fun SourceRow(source: SourceRef) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = SbColors.Background,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, SbColors.BorderSoft),
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(SbColors.Accent),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = source.title,
                    color = SbColors.TextPrimary,
                    fontWeight = FontWeight.Medium,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = if (source.score > 0.0) {
                        "score ${(source.score * 10).toInt() / 10.0} · note ${source.noteId.take(8)}"
                    } else {
                        "note ${source.noteId.take(8)}"
                    },
                    color = SbColors.TextMuted,
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.labelSmall,
                )
            }
            Text(
                text = source.snippet,
                color = SbColors.TextSecondary,
                style = MaterialTheme.typography.labelSmall,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
