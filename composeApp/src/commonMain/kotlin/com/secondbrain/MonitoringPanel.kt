package com.secondbrain

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import com.secondbrain.shared.ApiClient
import com.secondbrain.shared.ErrorBreakdownItem
import com.secondbrain.shared.MonitoringOverviewResponse
import com.secondbrain.shared.MonitoringRunItem
import com.secondbrain.shared.MonitoringSummary
import com.secondbrain.shared.ObserverAskRequest
import com.secondbrain.shared.ObserverAskResponse
import com.secondbrain.shared.ToolUsageItem
import com.secondbrain.ui.CopyButton
import com.secondbrain.ui.SbColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@Composable
fun MonitoringPanel(api: ApiClient) {
    val scope = rememberCoroutineScope()
    var period by remember { mutableStateOf("24h") }
    var overview by remember { mutableStateOf<MonitoringOverviewResponse?>(null) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var refreshKey by remember { mutableStateOf(0) }

    var question by remember { mutableStateOf("") }
    var asking by remember { mutableStateOf(false) }
    var askResult by remember { mutableStateOf<ObserverAskResponse?>(null) }
    var askError by remember { mutableStateOf<String?>(null) }
    var lastQuestion by remember { mutableStateOf("") }

    LaunchedEffect(period, refreshKey) {
        while (true) {
            loading = true
            try {
                overview = api.monitoringOverview(period)
                error = null
            } catch (e: Exception) {
                error = errorText(e)
            } finally {
                loading = false
            }
            delay(5000)
        }
    }

    fun submitQuestion(raw: String) {
        val q = raw.trim()
        if (q.isBlank() || asking) return
        question = ""
        lastQuestion = q
        asking = true
        askError = null
        scope.launch {
            try {
                askResult = api.askObserver(ObserverAskRequest(question = q, period = period))
            } catch (e: Exception) {
                askError = errorText(e)
                askResult = null
            } finally {
                asking = false
            }
        }
    }

    val scrollState = rememberScrollState()
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(SbColors.Background)
            .verticalScroll(scrollState)
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Мониторинг сервиса",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "Метрики по каждому AI-запросу · обновление каждые 5 секунд",
                    style = MaterialTheme.typography.bodySmall,
                    color = SbColors.TextMuted,
                )
            }
            PeriodButton("15м", "15m", period) { period = it; askResult = null }
            PeriodButton("1ч", "1h", period) { period = it; askResult = null }
            PeriodButton("24ч", "24h", period) { period = it; askResult = null }
            PeriodButton("7д", "7d", period) { period = it; askResult = null }
            OutlinedButton(
                onClick = { refreshKey++ },
                enabled = !loading,
                border = BorderStroke(1.dp, SbColors.Border),
            ) { Text(if (loading) "Обновляем…" else "Обновить") }
        }

        error?.let { message ->
            ErrorBanner("Не удалось загрузить метрики: $message")
        }

        val ov = overview
        if (ov == null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp,
                    color = SbColors.Accent,
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text("Загружаем метрики…", color = SbColors.TextSecondary)
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val observerColor = when {
                    ov.observerOnline -> SbColors.Success
                    ov.observerConfigured -> SbColors.Warning
                    else -> SbColors.TextMuted
                }
                val observerText = when {
                    ov.observerOnline -> "Агент-наблюдатель: ОНЛАЙН"
                    ov.observerConfigured -> "Агент-наблюдатель: недоступен"
                    else -> "Агент-наблюдатель: не настроен (OBSERVER_URL)"
                }
                StatusChip(observerText, observerColor)
                Text(
                    text = "период ${ov.period} · с ${ov.summary.from.take(16).replace('T', ' ')} " +
                        "по ${ov.summary.to.take(16).replace('T', ' ')} UTC · обновлено ${ov.generatedAt.take(19).replace('T', ' ')}",
                    style = MaterialTheme.typography.labelSmall,
                    color = SbColors.TextMuted,
                    fontFamily = FontFamily.Monospace,
                )
            }

            SummaryCards(ov.summary)

            AskObserverCard(
                question = question,
                onQuestionChange = { question = it },
                asking = asking,
                askResult = askResult,
                askError = askError,
                lastQuestion = lastQuestion,
                onSubmit = { submitQuestion(question) },
                onQuick = { submitQuestion(it) },
            )

            if (ov.errors.isNotEmpty()) {
                SectionTitle("Ошибки и деградации (${ov.errors.sumOf { it.count }})")
                ov.errors.forEach { ErrorRow(it) }
            } else {
                SectionTitle("Ошибки и деградации")
                InfoBox("Ошибок за выбранный период нет.", SbColors.Success)
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SectionTitle("Самые дорогие запросы")
                    if (ov.topCost.isEmpty()) InfoBox("Запросов за период нет.", SbColors.TextSecondary)
                    ov.topCost.forEach { RunRow(it, accentCost = true) }
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SectionTitle("Самые медленные запросы")
                    if (ov.topLatency.isEmpty()) InfoBox("Запросов за период нет.", SbColors.TextSecondary)
                    ov.topLatency.forEach { RunRow(it, accentCost = false) }
                }
            }

            SectionTitle("Инструменты агента")
            if (ov.tools.isEmpty()) {
                InfoBox("Инструменты за период не вызывались.", SbColors.TextSecondary)
            } else {
                ov.tools.forEach { ToolRow(it) }
            }
        }
    }
}

@Composable
private fun PeriodButton(label: String, value: String, selected: String, onSelect: (String) -> Unit) {
    val active = value == selected
    if (active) {
        Button(
            onClick = { onSelect(value) },
            colors = ButtonDefaults.buttonColors(
                containerColor = SbColors.Accent,
                contentColor = Color(0xFF1B1000),
            ),
        ) { Text(label) }
    } else {
        OutlinedButton(
            onClick = { onSelect(value) },
            border = BorderStroke(1.dp, SbColors.Border),
        ) { Text(label) }
    }
}

@Composable
private fun SummaryCards(summary: MonitoringSummary) {
    val failed = summary.errorRequests + summary.degradedRequests
    val errorColor = when {
        summary.requests == 0 -> SbColors.TextSecondary
        summary.errorRate > 0.1 -> SbColors.Error
        summary.errorRate > 0.0 -> SbColors.Warning
        else -> SbColors.Success
    }
    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val narrow = maxWidth < 760.dp
        if (narrow) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    MetricCard(
                        Modifier.weight(1f),
                        "Запросы",
                        summary.requests.toString(),
                        "ok ${summary.okRequests} · degraded ${summary.degradedRequests} · error ${summary.errorRequests}",
                    )
                    MetricCard(
                        Modifier.weight(1f),
                        "Доля ошибок",
                        percentSummary(summary.errorRate),
                        "$failed из ${summary.requests}",
                        errorColor,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    MetricCard(
                        Modifier.weight(1f),
                        "Расход",
                        money(summary.costUsd),
                        "токены ${summary.promptTokens}+${summary.completionTokens}",
                    )
                    MetricCard(
                        Modifier.weight(1f),
                        "Латентность p95",
                        "${summary.p95LatencyMs} ms",
                        "avg ${summary.avgLatencyMs.roundToInt()} ms · p50 ${summary.p50LatencyMs} ms",
                    )
                }
            }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                MetricCard(
                    Modifier.weight(1f),
                    "Запросы",
                    summary.requests.toString(),
                    "ok ${summary.okRequests} · degraded ${summary.degradedRequests} · error ${summary.errorRequests}",
                )
                MetricCard(
                    Modifier.weight(1f),
                    "Доля ошибок",
                    percentSummary(summary.errorRate),
                    "$failed из ${summary.requests} (error+degraded)",
                    errorColor,
                )
                MetricCard(
                    Modifier.weight(1f),
                    "Расход",
                    money(summary.costUsd),
                    "токены ${summary.promptTokens}+${summary.completionTokens} = ${summary.totalTokens}",
                )
                MetricCard(
                    Modifier.weight(1f),
                    "Латентность p95",
                    "${summary.p95LatencyMs} ms",
                    "avg ${summary.avgLatencyMs.roundToInt()} ms · p50 ${summary.p50LatencyMs} ms",
                )
            }
        }
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        MetricCard(
            Modifier.weight(1f),
            "LLM-вызовы",
            summary.llmCalls.toString(),
            "ретраи: ${summary.llmRetries} · повторные запросы: ${summary.repeatedRequests}",
        )
        MetricCard(
            Modifier.weight(1f),
            "Вызовы инструментов",
            summary.toolCalls.toString(),
            "ошибок инструментов: ${summary.toolErrors}",
            if (summary.toolErrors > 0) SbColors.Error else SbColors.TextPrimary,
        )
        MetricCard(
            Modifier.weight(1f),
            "Кэш ответов",
            summary.cacheHits.toString(),
            "экономия ${money(summary.cacheSavingsUsd)} · доля ${if (summary.requests == 0) "0%" else "${summary.cacheHits * 100 / summary.requests}%"}",
            SbColors.Success,
        )
    }
}

@Composable
private fun MetricCard(
    modifier: Modifier,
    title: String,
    value: String,
    subtitle: String,
    valueColor: Color = SbColors.TextPrimary,
) {
    Card(
        modifier = modifier,
        colors = CardDefaults.cardColors(containerColor = SbColors.Surface),
        border = BorderStroke(1.dp, SbColors.Border),
        shape = RoundedCornerShape(14.dp),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(title, style = MaterialTheme.typography.labelMedium, color = SbColors.TextMuted)
            Text(
                value,
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                color = valueColor,
            )
            Text(
                subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = SbColors.TextSecondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun AskObserverCard(
    question: String,
    onQuestionChange: (String) -> Unit,
    asking: Boolean,
    askResult: ObserverAskResponse?,
    askError: String?,
    lastQuestion: String,
    onSubmit: () -> Unit,
    onQuick: (String) -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = SbColors.Surface),
        border = BorderStroke(1.dp, SbColors.Accent.copy(alpha = 0.55f)),
        shape = RoundedCornerShape(14.dp),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                "Агент-наблюдатель",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = SbColors.AccentSoft,
            )
            Text(
                "Агент сам запрашивает метрики через API и отвечает только по цифрам: расход, ошибки, медленные запросы.",
                style = MaterialTheme.typography.bodySmall,
                color = SbColors.TextSecondary,
            )
            OutlinedTextField(
                value = question,
                onValueChange = onQuestionChange,
                label = { Text("Спросите о состоянии сервиса") },
                placeholder = { Text("Например: что происходит? почему выросли ошибки?") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                QuickAskButton("Что происходит?", enabled = !asking) { onQuick("Что происходит?") }
                QuickAskButton("Сводка", enabled = !asking) { onQuick("Сводка за 24 часа") }
                QuickAskButton("Дорогие", enabled = !asking) { onQuick("Самые дорогие запросы") }
                QuickAskButton("Медленные", enabled = !asking) { onQuick("Самые медленные запросы за час") }
                Spacer(modifier = Modifier.weight(1f))
                Button(
                    onClick = onSubmit,
                    enabled = !asking && question.isNotBlank(),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = SbColors.Accent,
                        contentColor = Color(0xFF1B1000),
                    ),
                ) { Text(if (asking) "Анализирую метрики…" else "Спросить") }
            }
            if (asking) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        strokeWidth = 2.dp,
                        color = SbColors.Accent,
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Агент вызывает инструменты метрик…", color = SbColors.TextSecondary)
                }
            }
            askError?.let { ErrorBanner("Наблюдатель недоступен: $it") }
            askResult?.let { result ->
                val copyText = buildString {
                    append(result.answer)
                    if (result.evidence.isNotEmpty()) {
                        append("\n\nМетрики (${result.toolsUsed.distinct().joinToString(", ")}):\n")
                        result.evidence.forEach { append("• $it\n") }
                    }
                    append("\nmodel=${result.model} · mode=${result.mode} · period=${result.period}")
                }
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    color = SbColors.Background,
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, SbColors.Border),
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                "Вопрос: $lastQuestion",
                                style = MaterialTheme.typography.labelMedium,
                                color = SbColors.TextMuted,
                                modifier = Modifier.weight(1f),
                            )
                            CopyButton(text = copyText, label = "Копировать ответ")
                        }
                        SelectionContainer {
                            Text(
                                result.answer,
                                style = MaterialTheme.typography.bodyMedium,
                                color = SbColors.TextPrimary,
                            )
                        }
                        if (result.evidence.isNotEmpty()) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(1.dp)
                                    .background(SbColors.BorderSoft),
                            )
                            Text(
                                "Использованные метрики (${result.toolsUsed.distinct().joinToString(", ")})",
                                style = MaterialTheme.typography.labelSmall,
                                color = SbColors.AccentSoft,
                                fontWeight = FontWeight.SemiBold,
                            )
                            result.evidence.take(8).forEach { item ->
                                Text(
                                    "• ${item.take(320)}",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = FontFamily.Monospace,
                                    color = SbColors.TextSecondary,
                                )
                            }
                        }
                        Text(
                            "model=${result.model} · mode=${result.mode} · period=${result.period}",
                            style = MaterialTheme.typography.labelSmall,
                            color = SbColors.TextMuted,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun QuickAskButton(label: String, enabled: Boolean, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        border = BorderStroke(1.dp, SbColors.Border),
    ) { Text(label, fontSize = 12.sp) }
}

@Composable
private fun RunRow(item: MonitoringRunItem, accentCost: Boolean) {
    val statusColor = when (item.status) {
        "ok" -> SbColors.Success
        "degraded" -> SbColors.Warning
        else -> SbColors.Error
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = SbColors.Surface,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, SbColors.Border),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    item.requestId.take(8),
                    fontFamily = FontFamily.Monospace,
                    color = SbColors.AccentSoft,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                StatusChip(item.status.uppercase(), statusColor)
            }
            Text(
                text = if (accentCost) {
                    "${money(item.costUsd)} · ${item.latencyMs} ms · ${item.model} · " +
                        "${item.promptTokens + item.completionTokens} токенов"
                } else {
                    "${item.latencyMs} ms · ${money(item.costUsd)} · ${item.model} · " +
                        "${item.promptTokens + item.completionTokens} токенов"
                },
                style = MaterialTheme.typography.labelMedium,
                color = SbColors.TextPrimary,
            )
            val repeatedText = if (item.repeated) " · повторный" else ""
            val errorCodeText = item.errorCode?.let { " · error_code=$it" } ?: ""
            val systemText = if (item.toolCount > 0 || item.llmCalls > 0) "" else " · system"
            Text(
                text = "client=${item.client} · tools=${item.toolCount} · llm=${item.llmCalls} " +
                    "· retries=${item.llmRetries}$repeatedText$errorCodeText$systemText",
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                color = SbColors.TextSecondary,
            )
            val itemError = item.error
            if (!itemError.isNullOrBlank()) {
                Text(
                    itemError.take(180),
                    style = MaterialTheme.typography.labelSmall,
                    color = SbColors.Error,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun ToolRow(item: ToolUsageItem) {
    val errorColor = if (item.errors > 0) SbColors.Error else SbColors.Success
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = SbColors.Surface,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, SbColors.Border),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                item.tool,
                fontFamily = FontFamily.Monospace,
                color = SbColors.AccentSoft,
                fontWeight = FontWeight.SemiBold,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f),
            )
            Text(
                "вызовов ${item.calls} · ошибок ${item.errors} · avg ${item.avgDurationMs.roundToInt()} ms " +
                    "· max ${item.maxDurationMs} ms",
                style = MaterialTheme.typography.labelSmall,
                color = errorColor,
                fontFamily = FontFamily.Monospace,
            )
        }
    }
}

@Composable
private fun ErrorRow(item: ErrorBreakdownItem) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = SbColors.Error.copy(alpha = 0.12f),
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, SbColors.Error.copy(alpha = 0.5f)),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "${item.source} · ${item.status} · ${item.errorCode}",
                    fontFamily = FontFamily.Monospace,
                    color = SbColors.Error,
                    fontWeight = FontWeight.SemiBold,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.weight(1f),
                )
                Text("× ${item.count}", color = SbColors.Error, fontWeight = FontWeight.Bold)
            }
            item.sampleRequestId?.let { sample ->
                Text(
                    "sample request: ${sample.take(12)}${item.sampleMessage?.let { " — ${it.take(160)}" } ?: ""}",
                    style = MaterialTheme.typography.labelSmall,
                    color = SbColors.TextSecondary,
                )
            }
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
        color = SbColors.TextPrimary,
    )
}

@Composable
private fun InfoBox(text: String, color: Color) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = SbColors.Surface,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, SbColors.BorderSoft),
    ) {
        Text(
            text,
            modifier = Modifier.padding(12.dp),
            color = color,
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

@Composable
private fun ErrorBanner(text: String) {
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
                    text,
                    color = SbColors.Error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            CopyButton(text = text, label = "Копировать ошибку")
        }
    }
}

@Composable
private fun StatusChip(text: String, color: Color) {
    Surface(
        color = color.copy(alpha = 0.16f),
        shape = RoundedCornerShape(50),
        border = BorderStroke(1.dp, color.copy(alpha = 0.55f)),
    ) {
        Text(
            text,
            color = color,
            fontWeight = FontWeight.Bold,
            fontSize = 10.sp,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
        )
    }
}

private fun money(value: Double): String {
    if (value == 0.0) return "0.00"
    if (value < 0.01) {
        val micros = (value * 1_000_000).roundToInt()
        return "\$${micros / 1_000_000}.${(micros % 1_000_000).toString().padStart(6, '0')}"
    }
    val tenThousandths = (value * 10_000).roundToInt()
    return "\$${tenThousandths / 10_000}.${(tenThousandths % 10_000).toString().padStart(4, '0')}"
}

private fun percentSummary(rate: Double): String {
    val tenths = (rate * 1000).roundToInt()
    return "${tenths / 10}.${tenths % 10}%"
}
