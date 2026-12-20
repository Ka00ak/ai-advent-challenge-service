package com.secondbrain

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.secondbrain.shared.AiAskRequest
import com.secondbrain.shared.AiAskResponse
import com.secondbrain.shared.ApiClient
import com.secondbrain.shared.HealthResponse
import com.secondbrain.shared.Note
import com.secondbrain.shared.NoteDraft
import com.secondbrain.shared.defaultApiBaseUrl
import com.secondbrain.shared.platformName
import kotlinx.coroutines.launch

@Composable
fun App() {
    val defaultBaseUrl = remember { defaultApiBaseUrl() }
    val savedBaseUrl = remember {
        loadApiBaseUrlOverride()
            ?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
    }
    var baseUrl by remember { mutableStateOf(savedBaseUrl ?: defaultBaseUrl) }
    var apiInput by remember { mutableStateOf(baseUrl) }
    var hasApiOverride by remember { mutableStateOf(savedBaseUrl != null) }
    var settingsError by remember { mutableStateOf<String?>(null) }
    var api by remember { mutableStateOf(ApiClient(baseUrl)) }
    val scope = rememberCoroutineScope()
    val platform = remember { platformName() }

    var health by remember { mutableStateOf<HealthResponse?>(null) }
    var healthError by remember { mutableStateOf<String?>(null) }

    var notes by remember { mutableStateOf<List<Note>>(emptyList()) }
    var searchQuery by remember { mutableStateOf("") }
    var notesLoading by remember { mutableStateOf(false) }
    var notesError by remember { mutableStateOf<String?>(null) }

    var draftTitle by remember { mutableStateOf("") }
    var draftBody by remember { mutableStateOf("") }
    var draftTags by remember { mutableStateOf("") }
    var savingNote by remember { mutableStateOf(false) }

    var question by remember { mutableStateOf("Что у меня в заметках?") }
    var answer by remember { mutableStateOf<AiAskResponse?>(null) }
    var aiError by remember { mutableStateOf<String?>(null) }
    var aiLoading by remember { mutableStateOf(false) }

    fun refreshHealth() {
        scope.launch {
            healthError = null
            try {
                health = api.health()
            } catch (e: Exception) {
                healthError = e.message ?: e.toString()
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
                notesError = e.message ?: e.toString()
            } finally {
                notesLoading = false
            }
        }
    }

    fun applyApiUrl(rawUrl: String, persist: Boolean) {
        val normalized = rawUrl.trim().trimEnd('/')
        if (!normalized.startsWith("http://") && !normalized.startsWith("https://")) {
            settingsError = "Адрес должен начинаться с http:// или https://"
            return
        }
        settingsError = null
        if (persist) {
            saveApiBaseUrlOverride(normalized)
            hasApiOverride = true
        }
        baseUrl = normalized
        apiInput = normalized
        api = ApiClient(normalized)
        health = null
        healthError = null
        notes = emptyList()
        notesError = null
        answer = null
        aiError = null
        searchQuery = ""
    }

    LaunchedEffect(api) {
        refreshHealth()
        loadNotes()
    }

    DisposableEffect(api) {
        onDispose { api.close() }
    }

    MaterialTheme {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text(
                    text = "Второй мозг",
                    style = MaterialTheme.typography.headlineMedium,
                )
                Text(
                    text = "Личные заметки и AI-помощник · $platform · API: $baseUrl",
                    style = MaterialTheme.typography.bodySmall,
                )

                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "Статус сервера",
                            style = MaterialTheme.typography.titleMedium,
                        )
                        when {
                            healthError != null -> Text(
                                text = "Ошибка: $healthError",
                                color = MaterialTheme.colorScheme.error,
                            )
                            health != null -> {
                                val h = health!!
                                Text(
                                    "status=${h.status} · AI=${h.aiMode} · заметок=${h.notesCount} · ${h.time}",
                                )
                            }
                            else -> Text("Проверяем...")
                        }
                        OutlinedButton(onClick = { refreshHealth() }) {
                            Text("Проверить снова")
                        }
                    }
                }

                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "Адрес API",
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            text = "Эмулятор Android: http://10.0.2.2:8081. " +
                                "Телефон: IP компьютера в локальной сети или адрес сервера.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        OutlinedTextField(
                            value = apiInput,
                            onValueChange = { apiInput = it },
                            label = { Text("http://host:port") },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                        )
                        settingsError?.let { message ->
                            Text(
                                text = message,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { applyApiUrl(apiInput, persist = true) }) {
                                Text("Применить адрес")
                            }
                            if (hasApiOverride) {
                                OutlinedButton(
                                    onClick = {
                                        saveApiBaseUrlOverride(null)
                                        hasApiOverride = false
                                        applyApiUrl(defaultBaseUrl, persist = false)
                                    },
                                ) {
                                    Text("Сбросить")
                                }
                            }
                        }
                    }
                }

                Text(
                    text = "Новая заметка",
                    style = MaterialTheme.typography.titleMedium,
                )
                OutlinedTextField(
                    value = draftTitle,
                    onValueChange = { draftTitle = it },
                    label = { Text("Заголовок") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                OutlinedTextField(
                    value = draftBody,
                    onValueChange = { draftBody = it },
                    label = { Text("Текст") },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 2,
                )
                OutlinedTextField(
                    value = draftTags,
                    onValueChange = { draftTags = it },
                    label = { Text("Теги через запятую") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                Button(
                    onClick = {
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
                                notesError = e.message ?: e.toString()
                            } finally {
                                savingNote = false
                            }
                        }
                    },
                    enabled = !savingNote && draftTitle.isNotBlank(),
                ) {
                    Text(if (savingNote) "Сохраняем..." else "Сохранить заметку")
                }

                Text(
                    text = "Заметки (${notes.size})",
                    style = MaterialTheme.typography.titleMedium,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        label = { Text("Поиск по заметкам") },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                    )
                    OutlinedButton(
                        onClick = { loadNotes() },
                        enabled = !notesLoading,
                    ) {
                        Text("Найти")
                    }
                }
                notesError?.let { message ->
                    Text(
                        text = "Ошибка: $message",
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                when {
                    notesLoading -> Text("Загружаем заметки...")
                    notes.isEmpty() -> Text("Заметок пока нет. Добавь первую мысль выше.")
                    else -> notes.forEach { note ->
                        Card(modifier = Modifier.fillMaxWidth()) {
                            Column(
                                modifier = Modifier.padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = note.title,
                                    style = MaterialTheme.typography.titleMedium,
                                )
                                if (note.body.isNotBlank()) {
                                    Text(note.body)
                                }
                                if (note.tags.isNotEmpty()) {
                                    Text(
                                        text = note.tags.joinToString(" ") { "#$it" },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                }
                                Text(
                                    text = "Обновлено: ${note.updatedAt.take(10)}",
                                    style = MaterialTheme.typography.bodySmall,
                                )
                                OutlinedButton(
                                    onClick = {
                                        scope.launch {
                                            try {
                                                api.archiveNote(note.id)
                                                loadNotes()
                                                refreshHealth()
                                            } catch (e: Exception) {
                                                notesError = e.message ?: e.toString()
                                            }
                                        }
                                    },
                                ) {
                                    Text("В архив")
                                }
                            }
                        }
                    }
                }

                Text(
                    text = "Спросить AI о заметках",
                    style = MaterialTheme.typography.titleMedium,
                )
                OutlinedTextField(
                    value = question,
                    onValueChange = { question = it },
                    label = { Text("Вопрос") },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 2,
                )
                Button(
                    onClick = {
                        aiLoading = true
                        aiError = null
                        scope.launch {
                            try {
                                answer = api.ask(
                                    AiAskRequest(question = question.trim(), client = platform),
                                )
                            } catch (e: Exception) {
                                aiError = e.message ?: e.toString()
                            } finally {
                                aiLoading = false
                            }
                        }
                    },
                    enabled = !aiLoading && question.isNotBlank(),
                ) {
                    Text(if (aiLoading) "Думаем..." else "Спросить AI")
                }
                aiError?.let { message ->
                    Text(
                        text = "Ошибка: $message",
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                answer?.let { r ->
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = "Ответ AI",
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Text(r.answer)
                            Text(
                                text = "model=${r.model} · mode=${r.mode} · " +
                                    "заметок в контексте=${r.contextNotes} · " +
                                    "tokens=${r.promptTokens}+${r.completionTokens} · ${r.latencyMs} ms",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }
            }
        }
    }
}
