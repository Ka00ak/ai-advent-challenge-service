package com.secondbrain

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.secondbrain.shared.ApiClient
import com.secondbrain.shared.GraphResponse
import com.secondbrain.shared.Note
import com.secondbrain.shared.NoteLink
import com.secondbrain.ui.CopyButton
import com.secondbrain.ui.SbColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

private val graphPalette = listOf(
    Color(0xFFFF8A1F),
    Color(0xFF4FD1C5),
    Color(0xFF63B3ED),
    Color(0xFFB794F4),
    Color(0xFFF687B3),
    Color(0xFF68D391),
    Color(0xFFF6E05E),
    Color(0xFFFC8181),
    Color(0xFF90CDF4),
    Color(0xFFD6BCFA),
)

internal data class GraphPoint(val x: Float, val y: Float)

/**
 * Раскладка графа силами: отталкивание всех узлов, притяжение по рёбрам и
 * гравитация к центру. Результат нормализуется в [0, 1] x [0, 1].
 */
internal fun computeGraphLayout(graph: GraphResponse): Map<String, GraphPoint> {
    val nodes = graph.nodes
    if (nodes.isEmpty()) return emptyMap()
    if (nodes.size == 1) return mapOf(nodes.first().id to GraphPoint(0.5f, 0.5f))

    val n = nodes.size
    val indexById = nodes.mapIndexed { index, node -> node.id to index }.toMap()
    val x = FloatArray(n)
    val y = FloatArray(n)
    val anchorX = FloatArray(n)
    val anchorY = FloatArray(n)
    // Стартуем из кластеров (по основному тегу): центры групп на окружности,
    // узлы группы — вокруг своего центра. Сироты-одиночки сразу уходят на периферию.
    val groups = nodes.withIndex().groupBy { it.value.clusterTag ?: "_" }.entries
        .sortedWith(compareByDescending<Map.Entry<String, List<IndexedValue<com.secondbrain.shared.GraphNode>>>> { it.value.size }
            .thenBy { it.key })
    for ((groupIndex, entry) in groups.withIndex()) {
        val groupAngle = 2.0 * PI * groupIndex / groups.size
        val centerX = (0.36 * cos(groupAngle)).toFloat()
        val centerY = (0.36 * sin(groupAngle)).toFloat()
        val members = entry.value
        if (members.size == 1) {
            val index = members.first().index
            x[index] = centerX
            y[index] = centerY
            anchorX[index] = centerX
            anchorY[index] = centerY
        } else {
            val orbit = min(0.12f, 0.045f + members.size * 0.015f)
            members.forEachIndexed { memberIndex, indexed ->
                val angle = 2.0 * PI * memberIndex / members.size + groupIndex * 0.7
                val px = centerX + (orbit * cos(angle)).toFloat()
                val py = centerY + (orbit * sin(angle)).toFloat()
                x[indexed.index] = px
                y[indexed.index] = py
                anchorX[indexed.index] = centerX
                anchorY[indexed.index] = centerY
            }
        }
    }
    val clusterByIndex = nodes.map { it.clusterTag }
    val edges = graph.edges.mapNotNull { edge ->
        val a = indexById[edge.sourceId] ?: return@mapNotNull null
        val b = indexById[edge.targetId] ?: return@mapNotNull null
        // Внутрикластерные связи стягивают группу, межкластерные «мосты» — почти нет,
        // чтобы кластеры оставались визуально отдельными, а мосты были заметны.
        val clusterFactor = if (clusterByIndex[a] == clusterByIndex[b]) 1f else 0.15f
        Triple(a, b, edge.weight.toFloat().coerceIn(0.1f, 1f) * clusterFactor)
    }
    val k = sqrt(2.0 / n).toFloat()
    val iterations = 180
    val dx = FloatArray(n)
    val dy = FloatArray(n)

    for (iteration in 0 until iterations) {
        dx.fill(0f)
        dy.fill(0f)
        for (i in 0 until n) {
            for (j in i + 1 until n) {
                var ddx = x[i] - x[j]
                var ddy = y[i] - y[j]
                var dist = hypot(ddx, ddy)
                if (dist < 0.001f) {
                    ddx = 0.001f * (i - j)
                    ddy = 0.001f
                    dist = hypot(ddx, ddy)
                }
                val force = (k * k) / dist * 1.1f
                val fx = ddx / dist * force
                val fy = ddy / dist * force
                dx[i] += fx
                dy[i] += fy
                dx[j] -= fx
                dy[j] -= fy
            }
        }
        for ((a, b, weight) in edges) {
            val ddx = x[a] - x[b]
            val ddy = y[a] - y[b]
            val dist = hypot(ddx, ddy).coerceAtLeast(0.001f)
            val force = (dist * dist / k) * (0.22f + weight * 0.35f)
            val fx = ddx / dist * force
            val fy = ddy / dist * force
            dx[a] -= fx
            dy[a] -= fy
            dx[b] += fx
            dy[b] += fy
        }
        val temperature = 0.14f * (1f - iteration.toFloat() / iterations) + 0.004f
        for (i in 0 until n) {
            dx[i] += (anchorX[i] - x[i]) * 0.35f
            dy[i] += (anchorY[i] - y[i]) * 0.35f
            val length = hypot(dx[i], dy[i])
            val scale = if (length > temperature) temperature / length else 1f
            x[i] += dx[i] * scale
            y[i] += dy[i] * scale
        }
    }

    val minX = x.min()
    val maxX = x.max()
    val minY = y.min()
    val maxY = y.max()
    val span = max(maxX - minX, maxY - minY).coerceAtLeast(0.001f)
    val midX = (minX + maxX) / 2f
    val midY = (minY + maxY) / 2f
    val nx = FloatArray(n) { index -> ((x[index] - midX) / span + 0.5f).coerceIn(0.04f, 0.96f) }
    val ny = FloatArray(n) { index -> ((y[index] - midY) / span + 0.5f).coerceIn(0.04f, 0.96f) }

    // Разводим слишком сблизившиеся узлы уже в нормализованных координатах,
    // чтобы кружки и подписи не слипались на экране.
    val minDist = 0.085f
    repeat(80) {
        for (i in 0 until n) {
            for (j in i + 1 until n) {
                val ddx = nx[i] - nx[j]
                val ddy = ny[i] - ny[j]
                val dist = hypot(ddx, ddy).coerceAtLeast(0.0001f)
                if (dist < minDist) {
                    val push = (minDist - dist) / 2f
                    val ux = ddx / dist
                    val uy = ddy / dist
                    nx[i] = (nx[i] + ux * push).coerceIn(0.04f, 0.96f)
                    ny[i] = (ny[i] + uy * push).coerceIn(0.04f, 0.96f)
                    nx[j] = (nx[j] - ux * push).coerceIn(0.04f, 0.96f)
                    ny[j] = (ny[j] - uy * push).coerceIn(0.04f, 0.96f)
                }
            }
        }
    }
    return nodes.mapIndexed { index, node ->
        node.id to GraphPoint(x = nx[index], y = ny[index])
    }.toMap()
}

@Composable
fun GraphPanel(api: ApiClient) {
    val scope = rememberCoroutineScope()
    var graph by remember { mutableStateOf<GraphResponse?>(null) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var selectedTag by remember { mutableStateOf<String?>(null) }
    var selectedId by remember { mutableStateOf<String?>(null) }
    var selectedNote by remember { mutableStateOf<Note?>(null) }
    var links by remember { mutableStateOf<List<NoteLink>>(emptyList()) }
    var detailLoading by remember { mutableStateOf(false) }
    var refreshKey by remember { mutableStateOf(0) }
    var seeding by remember { mutableStateOf(false) }
    var seedMessage by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(selectedTag, refreshKey) {
        loading = true
        error = null
        try {
            val loaded = api.graph(tag = selectedTag)
            graph = loaded
            if (selectedId != null && loaded.nodes.none { it.id == selectedId }) {
                selectedId = null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = errorText(e)
        } finally {
            loading = false
        }
    }

    LaunchedEffect(selectedId, graph?.generatedAt) {
        val id = selectedId
        if (id == null) {
            selectedNote = null
            links = emptyList()
            return@LaunchedEffect
        }
        detailLoading = true
        selectedNote = null
        try {
            selectedNote = api.note(id)
            links = api.noteLinks(id).links
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = errorText(e)
            links = emptyList()
        } finally {
            detailLoading = false
        }
    }

    fun seedDemo() {
        if (seeding) return
        seeding = true
        seedMessage = null
        error = null
        scope.launch {
            try {
                val result = api.seedDemo()
                selectedTag = null
                selectedId = null
                seedMessage = "Добавлено демо-заметок: ${result.added} · всего в графе: ${result.total}"
                refreshKey++
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = errorText(e)
            } finally {
                seeding = false
            }
        }
    }

    val layout = remember(graph) { graph?.let { computeGraphLayout(it) } ?: emptyMap() }
    val colorsByCluster = remember(graph) { clusterColors(graph) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(SbColors.Background)
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Карта мозга",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "Связи заметок по общим тегам и тексту · клик по узлу открывает заметку и объясняет связи",
                    style = MaterialTheme.typography.bodySmall,
                    color = SbColors.TextMuted,
                )
            }
            OutlinedButton(
                onClick = { seedDemo() },
                enabled = !seeding,
                border = BorderStroke(1.dp, SbColors.Border),
            ) { Text(if (seeding) "Добавляем…" else "Демо-заметки") }
            OutlinedButton(
                onClick = { refreshKey++ },
                enabled = !loading,
                border = BorderStroke(1.dp, SbColors.Accent.copy(alpha = 0.6f)),
            ) { Text(if (loading) "Обновляем…" else "Обновить", color = SbColors.AccentSoft) }
        }

        val current = graph
        if (current != null && current.tags.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TagFilterChip("Все", selectedTag == null) {
                    selectedTag = null
                    selectedId = null
                    seedMessage = null
                }
                current.tags.forEach { tag ->
                    TagFilterChip("#$tag", selectedTag == tag) {
                        selectedTag = if (selectedTag == tag) null else tag
                        selectedId = null
                        seedMessage = null
                    }
                }
            }
        }

        if (current != null) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "Узлы: ${current.nodes.size} · Связи: ${current.edges.size} · " +
                        "Сироты: ${current.orphanIds.size} · RAG: ${current.ragMode}" +
                        (current.tag?.let { " · фильтр: #$it" } ?: ""),
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = SbColors.TextSecondary,
                )
                if (loading) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(12.dp),
                        strokeWidth = 2.dp,
                        color = SbColors.Accent,
                    )
                }
            }
            if (current.nodes.isNotEmpty()) {
                ClusterLegend(current, colorsByCluster)
            }
        }

        error?.let { message ->
            SurfaceError(message)
        }
        seedMessage?.let { message ->
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = SbColors.Success.copy(alpha = 0.12f)),
                border = BorderStroke(1.dp, SbColors.Success.copy(alpha = 0.45f)),
                shape = RoundedCornerShape(10.dp),
            ) {
                Text(
                    text = message,
                    color = SbColors.Success,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(12.dp),
                )
            }
        }

        BoxWithConstraints(modifier = Modifier.weight(1f).fillMaxWidth()) {
            val wide = maxWidth >= 880.dp
            when {
                current == null && loading -> Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = SbColors.Accent,
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Text("Строим карту связей…", color = SbColors.TextSecondary)
                    }
                }
                current == null || current.nodes.isEmpty() -> Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = SbColors.Surface),
                        border = BorderStroke(1.dp, SbColors.Border),
                        shape = RoundedCornerShape(14.dp),
                    ) {
                        Column(
                            modifier = Modifier.padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Text(
                                text = "В графе пока нет заметок",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = "Создайте заметки с тегами — или добавьте набор демо-заметок " +
                                    "с кластерами, мостами и сиротами для быстрой демонстрации.",
                                color = SbColors.TextSecondary,
                                style = MaterialTheme.typography.bodySmall,
                            )
                            Button(
                                onClick = { seedDemo() },
                                enabled = !seeding,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = SbColors.Accent,
                                    contentColor = Color(0xFF1B1000),
                                ),
                            ) { Text(if (seeding) "Добавляем…" else "Заполнить демо-заметками") }
                        }
                    }
                }
                wide -> Row(
                    modifier = Modifier.fillMaxSize(),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    GraphCanvas(
                        modifier = Modifier.weight(1.45f).fillMaxHeight(),
                        graph = current,
                        layout = layout,
                        colorsByCluster = colorsByCluster,
                        selectedId = selectedId,
                        onSelect = { selectedId = it },
                    )
                    GraphDetailPanel(
                        modifier = Modifier.width(370.dp).fillMaxHeight(),
                        scrollable = true,
                        note = selectedNote,
                        links = links,
                        loading = detailLoading,
                        graph = current,
                        onSelect = { selectedId = it },
                    )
                }
                else -> Column(
                    modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    GraphCanvas(
                        modifier = Modifier.fillMaxWidth().height(430.dp),
                        graph = current,
                        layout = layout,
                        colorsByCluster = colorsByCluster,
                        selectedId = selectedId,
                        onSelect = { selectedId = it },
                    )
                    GraphDetailPanel(
                        modifier = Modifier.fillMaxWidth(),
                        scrollable = false,
                        note = selectedNote,
                        links = links,
                        loading = detailLoading,
                        graph = current,
                        onSelect = { selectedId = it },
                    )
                }
            }
        }
    }
}

@Composable
private fun SurfaceError(message: String) {
    androidx.compose.material3.Surface(
        modifier = Modifier.fillMaxWidth(),
        color = SbColors.Error.copy(alpha = 0.14f),
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, SbColors.Error.copy(alpha = 0.5f)),
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Ошибка: $message",
                color = SbColors.Error,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f),
            )
            CopyButton(text = "Ошибка: $message", label = "Копировать")
        }
    }
}

@Composable
private fun TagFilterChip(label: String, selected: Boolean, onClick: () -> Unit) {
    if (selected) {
        Button(
            onClick = onClick,
            colors = ButtonDefaults.buttonColors(
                containerColor = SbColors.Accent,
                contentColor = Color(0xFF1B1000),
            ),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
            modifier = Modifier.height(30.dp),
        ) {
            Text(label, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        }
    } else {
        OutlinedButton(
            onClick = onClick,
            border = BorderStroke(1.dp, SbColors.Border),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
            modifier = Modifier.height(30.dp),
        ) {
            Text(label, fontSize = 12.sp, color = SbColors.TextSecondary)
        }
    }
}

private fun clusterColors(graph: GraphResponse?): Map<String, Color> {
    if (graph == null) return emptyMap()
    val clusters = graph.nodes.mapNotNull { it.clusterTag }.distinct().sorted()
    return clusters.mapIndexed { index, tag -> tag to graphPalette[index % graphPalette.size] }.toMap()
}

@Composable
private fun ClusterLegend(graph: GraphResponse, colors: Map<String, Color>) {
    val counts = graph.nodes.mapNotNull { it.clusterTag }.groupingBy { it }.eachCount()
    val clusters = counts.entries
        .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
        .map { it.key }
        .take(10)
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "Кластеры:",
            style = MaterialTheme.typography.labelSmall,
            color = SbColors.TextMuted,
        )
        clusters.forEach { tag ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(colors[tag] ?: SbColors.Accent),
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(
                    text = "#$tag",
                    style = MaterialTheme.typography.labelSmall,
                    color = SbColors.TextSecondary,
                )
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .border(1.dp, SbColors.Warning, CircleShape),
            )
            Spacer(modifier = Modifier.width(4.dp))
            Text(
                text = "сироты",
                style = MaterialTheme.typography.labelSmall,
                color = SbColors.Warning,
            )
        }
    }
}

@Composable
private fun GraphCanvas(
    modifier: Modifier,
    graph: GraphResponse,
    layout: Map<String, GraphPoint>,
    colorsByCluster: Map<String, Color>,
    selectedId: String?,
    onSelect: (String?) -> Unit,
) {
    val textMeasurer = rememberTextMeasurer()
    val density = LocalDensity.current
    var canvasSize by remember { mutableStateOf(IntSize.Zero) }
    val padPx = with(density) { 42.dp.toPx() }
    val positions = remember(layout, canvasSize, padPx) {
        if (canvasSize.width <= 0 || canvasSize.height <= 0) {
            emptyMap()
        } else {
            val usableW = (canvasSize.width - 2 * padPx).coerceAtLeast(1f)
            val usableH = (canvasSize.height - 2 * padPx).coerceAtLeast(1f)
            layout.mapValues { (_, point) ->
                Offset(
                    x = padPx + point.x * usableW,
                    y = padPx + point.y * usableH,
                )
            }
        }
    }
    val nodeById = remember(graph) { graph.nodes.associateBy { it.id } }
    val neighborIds = remember(graph, selectedId) {
        val result = mutableSetOf<String>()
        if (selectedId != null) {
            result += selectedId
            graph.edges.forEach { edge ->
                if (edge.sourceId == selectedId) result += edge.targetId
                if (edge.targetId == selectedId) result += edge.sourceId
            }
        }
        result
    }
    val hasSelection = selectedId != null
    val labelWidthPx = with(density) { 108.dp.roundToPx() }

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(SbColors.Surface)
            .border(1.dp, SbColors.Border, RoundedCornerShape(14.dp)),
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .onSizeChanged { canvasSize = it }
                .pointerInput(graph, positions, selectedId) {
                    detectTapGestures { tap ->
                        val hitRadius = 30.dp.toPx()
                        val nearest = positions.minByOrNull { (_, point) ->
                            hypot(point.x - tap.x, point.y - tap.y)
                        }
                        if (nearest != null && hypot(nearest.value.x - tap.x, nearest.value.y - tap.y) <= hitRadius) {
                            onSelect(nearest.key)
                        } else {
                            onSelect(null)
                        }
                    }
                },
        ) {
            if (positions.isEmpty()) return@Canvas
            val strokeUnit = 1.dp.toPx()
            graph.edges.forEach { edge ->
                val start = positions[edge.sourceId] ?: return@forEach
                val end = positions[edge.targetId] ?: return@forEach
                val focused = selectedId != null && (edge.sourceId == selectedId || edge.targetId == selectedId)
                val dimmed = hasSelection && !focused
                val alpha = when {
                    focused -> 0.95f
                    dimmed -> 0.12f
                    else -> (0.35f + edge.weight.toFloat() * 0.45f).coerceIn(0.25f, 0.85f)
                }
                val color = if (focused) SbColors.Accent else SbColors.Border
                val width = (if (focused) 2.2f else 1.0f + edge.weight.toFloat() * 1.3f) * strokeUnit
                drawLine(
                    color = color.copy(alpha = alpha),
                    start = start,
                    end = end,
                    strokeWidth = width,
                )
            }

            graph.nodes.forEach { node ->
                val position = positions[node.id] ?: return@forEach
                val radiusDp = 6f + min(node.degree, 5) * 1.5f
                val radius = radiusDp.dp.toPx()
                val focused = !hasSelection || node.id in neighborIds
                val clusterColor = colorsByCluster[node.clusterTag] ?: SbColors.Accent
                val fill = if (node.orphan) SbColors.SurfaceHover else clusterColor
                drawCircle(
                    color = fill.copy(alpha = if (focused) 0.95f else 0.28f),
                    radius = radius,
                    center = position,
                )
                if (node.orphan) {
                    drawCircle(
                        color = SbColors.Warning.copy(alpha = if (focused) 0.9f else 0.3f),
                        radius = radius + 2.5f * strokeUnit,
                        center = position,
                        style = Stroke(width = 1.6f * strokeUnit),
                    )
                }
                if (node.id == selectedId) {
                    drawCircle(
                        color = SbColors.TextPrimary,
                        radius = radius + 4f * strokeUnit,
                        center = position,
                        style = Stroke(width = 2.2f * strokeUnit),
                    )
                } else if (node.id in neighborIds) {
                    drawCircle(
                        color = SbColors.AccentSoft,
                        radius = radius + 3f * strokeUnit,
                        center = position,
                        style = Stroke(width = 1.2f * strokeUnit),
                    )
                }
            }

            val labels = graph.nodes
                .filter { node ->
                    node.id == selectedId ||
                        node.id in neighborIds ||
                        node.orphan ||
                        (selectedId == null && node.degree >= 5)
                }
                .sortedByDescending { node -> if (node.id == selectedId) 1 else 0 }
            val placedLabels = mutableListOf<Rect>()
            labels.forEach { node ->
                val position = positions[node.id] ?: return@forEach
                val radius = (6f + min(node.degree, 5) * 1.5f).dp.toPx()
                val focused = !hasSelection || node.id in neighborIds
                val isSelected = node.id == selectedId
                val label = if (node.title.length > 24) node.title.take(23) + "…" else node.title
                val style = TextStyle(
                    color = when {
                        isSelected -> SbColors.TextPrimary
                        node.orphan -> SbColors.Warning.copy(alpha = if (focused) 0.95f else 0.4f)
                        focused -> SbColors.TextSecondary
                        else -> SbColors.TextMuted.copy(alpha = 0.55f)
                    },
                    fontSize = if (isSelected) 11.sp else 9.5.sp,
                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                )
                val measured = textMeasurer.measure(
                    text = label,
                    style = style,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    constraints = Constraints(maxWidth = labelWidthPx),
                )
                val labelW = measured.size.width.toFloat()
                val labelH = measured.size.height.toFloat()
                val gap = 4.dp.toPx()
                val candidates = listOf(
                    Offset(position.x - labelW / 2f, position.y + radius + gap),
                    Offset(position.x - labelW / 2f, position.y - radius - gap - labelH),
                    Offset(position.x + radius + gap, position.y - labelH / 2f),
                    Offset(position.x - radius - gap - labelW, position.y - labelH / 2f),
                ).map { offset ->
                    Offset(
                        x = offset.x.coerceIn(4f, (size.width - labelW - 4f).coerceAtLeast(4f)),
                        y = offset.y.coerceIn(4f, (size.height - labelH - 4f).coerceAtLeast(4f)),
                    )
                }
                val chosen = candidates.firstOrNull { offset ->
                    val rect = Rect(offset.x, offset.y, offset.x + labelW, offset.y + labelH)
                    placedLabels.none { existing ->
                        existing.left < rect.right + 2f &&
                            existing.right > rect.left - 2f &&
                            existing.top < rect.bottom + 2f &&
                            existing.bottom > rect.top - 2f
                    }
                } ?: candidates.first()
                val rect = Rect(chosen.x, chosen.y, chosen.x + labelW, chosen.y + labelH)
                val overlaps = placedLabels.any { existing ->
                    existing.left < rect.right && existing.right > rect.left &&
                        existing.top < rect.bottom && existing.bottom > rect.top
                }
                if (overlaps && !isSelected) return@forEach
                placedLabels += rect
                drawText(
                    textLayoutResult = measured,
                    topLeft = chosen,
                )
            }
        }

        Row(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "Клик по узлу — фокус на связях · клик по пустому месту — снять фокус",
                style = MaterialTheme.typography.labelSmall,
                color = SbColors.TextMuted,
            )
            if (selectedId != null) {
                val selectedNode = nodeById[selectedId]
                if (selectedNode != null) {
                    Text(
                        text = "· ${selectedNode.title}",
                        style = MaterialTheme.typography.labelSmall,
                        color = SbColors.AccentSoft,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
    }
}

@Composable
private fun GraphDetailPanel(
    modifier: Modifier,
    scrollable: Boolean,
    note: Note?,
    links: List<NoteLink>,
    loading: Boolean,
    graph: GraphResponse,
    onSelect: (String) -> Unit,
) {
    val contentModifier = if (scrollable) {
        modifier.verticalScroll(rememberScrollState())
    } else {
        modifier
    }
    val node = note?.let { n -> graph.nodes.firstOrNull { it.id == n.id } }
    Column(
        modifier = contentModifier.padding(2.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        when {
            loading -> Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp,
                    color = SbColors.Accent,
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text("Загружаем заметку и связи…", color = SbColors.TextSecondary)
            }
            note == null -> Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = SbColors.Surface),
                border = BorderStroke(1.dp, SbColors.Border),
                shape = RoundedCornerShape(14.dp),
            ) {
                Text(
                    text = "Выберите узел на карте, чтобы прочитать заметку и увидеть объяснение каждой связи.",
                    color = SbColors.TextSecondary,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(16.dp),
                )
            }
            else -> {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = SbColors.Surface),
                    border = BorderStroke(1.dp, SbColors.Accent.copy(alpha = 0.35f)),
                    shape = RoundedCornerShape(14.dp),
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = if (node?.orphan == true) "ЗАМЕТКА-СИРОТА" else "ЗАМЕТКА",
                                color = if (node?.orphan == true) SbColors.Warning else SbColors.AccentSoft,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = "id ${note.id.take(8)} · связей ${node?.degree ?: 0}",
                                color = SbColors.TextMuted,
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                        Text(
                            text = note.title,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        if (note.tags.isNotEmpty()) {
                            Text(
                                text = note.tags.joinToString("   ") { "#$it" },
                                style = MaterialTheme.typography.bodySmall,
                                color = SbColors.AccentSoft,
                            )
                        }
                        Text(
                            text = note.body,
                            style = MaterialTheme.typography.bodyMedium,
                            color = SbColors.TextSecondary,
                        )
                        if (node?.orphan == true) {
                            Text(
                                text = "У этой заметки нет общих тегов и заметного пересечения слов с другими — " +
                                    "добавьте тег или свяжите её с существующей темой.",
                                style = MaterialTheme.typography.labelSmall,
                                color = SbColors.Warning,
                            )
                        }
                    }
                }

                Text(
                    text = "Связанные заметки (${links.size})",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = SbColors.TextPrimary,
                )
                if (links.isEmpty()) {
                    Text(
                        text = "Пока нет связей: заметка стоит отдельно на карте.",
                        style = MaterialTheme.typography.bodySmall,
                        color = SbColors.TextMuted,
                    )
                } else {
                    links.forEach { link ->
                        LinkCard(link = link, onClick = { onSelect(link.noteId) })
                    }
                }
            }
        }
    }
}

@Composable
private fun LinkCard(link: NoteLink, onClick: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
        colors = CardDefaults.cardColors(containerColor = SbColors.SurfaceElevated),
        border = BorderStroke(1.dp, SbColors.BorderSoft),
        shape = RoundedCornerShape(12.dp),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = link.title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = SbColors.AccentSoft,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = "${(link.weight * 100).toInt()}%",
                    style = MaterialTheme.typography.labelSmall,
                    color = SbColors.TextSecondary,
                    fontFamily = FontFamily.Monospace,
                )
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(3.dp)
                    .clip(RoundedCornerShape(50))
                    .background(SbColors.Border),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(link.weight.toFloat().coerceIn(0.06f, 1f))
                        .height(3.dp)
                        .clip(RoundedCornerShape(50))
                        .background(SbColors.Accent),
                )
            }
            Text(
                text = link.reason,
                style = MaterialTheme.typography.bodySmall,
                color = SbColors.TextSecondary,
            )
            if (link.snippet.isNotBlank()) {
                Text(
                    text = "«${link.snippet}»",
                    style = MaterialTheme.typography.bodySmall,
                    fontStyle = FontStyle.Italic,
                    color = SbColors.TextMuted,
                )
            }
        }
    }
}
