package com.example.day31

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import com.example.day31.shared.ApiClient
import com.example.day31.shared.HealthResponse
import com.example.day31.shared.HelloRequest
import com.example.day31.shared.HelloResponse
import com.example.day31.shared.defaultApiBaseUrl
import com.example.day31.shared.platformName
import kotlinx.coroutines.launch

@Composable
fun App() {
    val api = remember { ApiClient() }
    val scope = rememberCoroutineScope()
    val platform = remember { platformName() }
    val baseUrl = remember { defaultApiBaseUrl() }

    var health by remember { mutableStateOf<HealthResponse?>(null) }
    var healthError by remember { mutableStateOf<String?>(null) }
    var prompt by remember { mutableStateOf("Привет! Представься одним предложением.") }
    var response by remember { mutableStateOf<HelloResponse?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }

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

    LaunchedEffect(Unit) {
        refreshHealth()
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
                    text = "Day 31 · Второй мозг · Hello World",
                    style = MaterialTheme.typography.headlineSmall,
                )
                Text(
                    text = "Клиент: $platform · API: $baseUrl",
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
                            healthError != null -> Text("Ошибка: $healthError")
                            health != null -> {
                                val h = health!!
                                Text("status=${h.status} · AI=${h.aiMode} · ${h.time}")
                            }
                            else -> Text("Проверяем...")
                        }
                        OutlinedButton(onClick = { refreshHealth() }) {
                            Text("Проверить снова")
                        }
                    }
                }

                OutlinedTextField(
                    value = prompt,
                    onValueChange = { prompt = it },
                    label = { Text("Запрос к AI") },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 2,
                )

                Button(
                    onClick = {
                        loading = true
                        error = null
                        scope.launch {
                            try {
                                response = api.hello(
                                    HelloRequest(prompt = prompt.trim(), client = platform),
                                )
                            } catch (e: Exception) {
                                error = e.message ?: e.toString()
                            } finally {
                                loading = false
                            }
                        }
                    },
                    enabled = !loading && prompt.isNotBlank(),
                ) {
                    Text(if (loading) "Думаем..." else "Отправить в AI")
                }

                error?.let { message ->
                    Text(
                        text = "Ошибка: $message",
                        color = MaterialTheme.colorScheme.error,
                    )
                }

                response?.let { r ->
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = "Ответ AI",
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Text(r.reply)
                            Text(
                                text = "model=${r.model} · mode=${r.mode} · " +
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
