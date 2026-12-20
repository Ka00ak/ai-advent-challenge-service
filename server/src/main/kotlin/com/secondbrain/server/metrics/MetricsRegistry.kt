package com.secondbrain.server.metrics

import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Небольшой потокобезопасный реестр метрик в текстовом формате Prometheus.
 * Без внешних зависимостей: счётчики, gauge и гистограммы с фиксированными bucket'ами.
 */
class MetricsRegistry(
    private val defaultBuckets: DoubleArray = doubleArrayOf(
        0.05, 0.1, 0.25, 0.5, 1.0, 2.5, 5.0, 10.0, 20.0, 30.0, 60.0,
    ),
) {
    private class HistogramState(val buckets: DoubleArray) {
        val counts = LongArray(buckets.size)
        var sum: Double = 0.0
        var count: Long = 0
    }

    private val counters = ConcurrentHashMap<String, Double>()
    private val gauges = ConcurrentHashMap<String, Double>()
    private val histograms = ConcurrentHashMap<String, HistogramState>()

    fun incCounter(name: String, labels: Map<String, String> = emptyMap(), value: Double = 1.0) {
        val key = seriesKey(name, labels)
        counters.merge(key, value) { old, add -> old + add }
    }

    fun setGauge(name: String, value: Double, labels: Map<String, String> = emptyMap()) {
        gauges[seriesKey(name, labels)] = value
    }

    fun observeHistogram(
        name: String,
        valueSeconds: Double,
        labels: Map<String, String> = emptyMap(),
    ) {
        val key = seriesKey(name, labels)
        val state = histograms.computeIfAbsent(key) { HistogramState(defaultBuckets.copyOf()) }
        synchronized(state) {
            state.sum += valueSeconds
            state.count++
            for (i in state.buckets.indices) {
                if (valueSeconds <= state.buckets[i]) state.counts[i]++
            }
        }
    }

    fun render(): String = buildString {
        val counterByMetric = counters.entries.groupBy({ metricName(it.key) }, { it })
        counterByMetric.toSortedMap().forEach { (metric, entries) ->
            appendLine("# TYPE $metric counter")
            entries.sortedBy { it.key }.forEach { (key, value) ->
                appendLine("$key ${formatNumber(value)}")
            }
        }
        val gaugeByMetric = gauges.entries.groupBy({ metricName(it.key) }, { it })
        gaugeByMetric.toSortedMap().forEach { (metric, entries) ->
            appendLine("# TYPE $metric gauge")
            entries.sortedBy { it.key }.forEach { (key, value) ->
                appendLine("$key ${formatNumber(value)}")
            }
        }
        val histByMetric = histograms.entries.groupBy({ metricName(it.key) }, { it })
        histByMetric.toSortedMap().forEach { (metric, entries) ->
            appendLine("# TYPE $metric histogram")
            entries.sortedBy { it.key }.forEach { (key, state) ->
                val (name, labels) = splitSeriesKey(key)
                synchronized(state) {
                    state.buckets.forEachIndexed { index, bound ->
                        val bucketLabels = labels + ("le" to formatBucket(bound))
                        appendLine("${name}_bucket${renderLabels(bucketLabels)} ${state.counts[index]}")
                    }
                    val infLabels = labels + ("le" to "+Inf")
                    appendLine("${name}_bucket${renderLabels(infLabels)} ${state.count}")
                    appendLine("${name}_sum${renderLabels(labels)} ${formatNumber(state.sum)}")
                    appendLine("${name}_count${renderLabels(labels)} ${state.count}")
                }
            }
        }
    }

    private fun seriesKey(name: String, labels: Map<String, String>): String {
        val rendered = labels.entries
            .sortedBy { it.key }
            .joinToString(",") { (k, v) -> "${escapeLabel(k)}=\"${escapeLabel(v)}\"" }
        return if (rendered.isEmpty()) name else "$name{$rendered}"
    }

    private fun splitSeriesKey(key: String): Pair<String, Map<String, String>> {
        val brace = key.indexOf('{')
        if (brace < 0) return key to emptyMap()
        val name = key.substring(0, brace)
        val body = key.substring(brace + 1, key.length - 1)
        val labels = mutableMapOf<String, String>()
        // Рендерим только безопасные значения: экранирование уже применено в seriesKey.
        var i = 0
        while (i < body.length) {
            val eq = body.indexOf('=', i)
            if (eq < 0) break
            val k = body.substring(i, eq)
            val startQuote = eq + 1
            if (startQuote >= body.length || body[startQuote] != '"') break
            val sb = StringBuilder()
            var j = startQuote + 1
            while (j < body.length && body[j] != '"') {
                if (body[j] == '\\' && j + 1 < body.length) {
                    sb.append(body[j + 1])
                    j += 2
                } else {
                    sb.append(body[j])
                    j++
                }
            }
            labels[k] = sb.toString()
            j += 1
            if (j < body.length && body[j] == ',') j++
            i = j
        }
        return name to labels
    }

    private fun metricName(seriesKey: String): String {
        val brace = seriesKey.indexOf('{')
        return if (brace < 0) seriesKey else seriesKey.substring(0, brace)
    }

    private fun renderLabels(labels: Map<String, String>): String {
        if (labels.isEmpty()) return ""
        val body = labels.entries.sortedBy { it.key }
            .joinToString(",") { (k, v) -> "${escapeLabel(k)}=\"${escapeLabel(v)}\"" }
        return "{$body}"
    }

    private fun escapeLabel(value: String): String =
        value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")

    private fun formatNumber(value: Double): String {
        if (value.isNaN()) return "NaN"
        if (value.isInfinite()) return if (value > 0) "+Inf" else "-Inf"
        val formatted = String.format(Locale.ROOT, "%.6f", value).trimEnd('0').trimEnd('.')
        return if (formatted == "-0" || formatted.isEmpty()) "0" else formatted
    }

    private fun formatBucket(value: Double): String {
        if (value == value.toLong().toDouble()) return value.toLong().toString()
        return value.toString()
    }
}
