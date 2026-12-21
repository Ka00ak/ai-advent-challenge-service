package com.secondbrain.server.storage

import com.secondbrain.shared.ErrorBreakdownItem
import com.secondbrain.shared.MonitoringRunItem
import com.secondbrain.shared.MonitoringSummary
import com.secondbrain.shared.ToolUsageItem
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.sql.Connection
import java.sql.ResultSet
import java.time.Instant
import kotlin.math.ceil

/**
 * Read-only агрегаты по ai_runs / tool_calls / llm_calls.
 * Используется публичным экраном «Мониторинг» и внутренним API для агента-наблюдателя.
 */
class AnalyticsStore(private val db: SqliteDatabase) {

    suspend fun summary(from: Instant, to: Instant): MonitoringSummary = db.withConnection { conn ->
        val fromText = from.toString()
        val toText = to.toString()
        var requests = 0
        var ok = 0
        var degraded = 0
        var errors = 0
        var prompt = 0L
        var completion = 0L
        var cost = 0.0
        var latencySum = 0L
        var llmCalls = 0
        var retries = 0
        var repeated = 0
        var toolCalls = 0
        var cacheHits = 0
        var cacheSavings = 0.0
        val latencies = mutableListOf<Long>()

        conn.prepareStatement(
            """
            SELECT status, prompt_tokens, completion_tokens, cost_usd, latency_ms,
                   tool_count, llm_calls, llm_retries, repeated, cache_hit, saved_cost_usd
            FROM ai_runs
            WHERE created_at >= ? AND created_at <= ?
            """.trimIndent(),
        ).use { st ->
            st.setString(1, fromText)
            st.setString(2, toText)
            st.executeQuery().use { rs ->
                while (rs.next()) {
                    requests++
                    when (rs.getString("status") ?: "ok") {
                        "error" -> errors++
                        "degraded" -> degraded++
                        else -> ok++
                    }
                    prompt += rs.getLong("prompt_tokens")
                    completion += rs.getLong("completion_tokens")
                    cost += rs.getDouble("cost_usd")
                    val latency = rs.getLong("latency_ms")
                    latencySum += latency
                    latencies += latency
                    toolCalls += rs.getInt("tool_count")
                    llmCalls += rs.getInt("llm_calls")
                    retries += rs.getInt("llm_retries")
                    repeated += rs.getInt("repeated")
                    if (rs.getInt("cache_hit") == 1) cacheHits++
                    cacheSavings += rs.getDouble("saved_cost_usd")
                }
            }
        }

        var toolErrors = 0
        conn.prepareStatement(
            """
            SELECT COUNT(*) AS cnt
            FROM tool_calls tc
            JOIN ai_runs r ON r.id = tc.run_id
            WHERE r.created_at >= ? AND r.created_at <= ? AND tc.status IN ('error', 'failed')
            """.trimIndent(),
        ).use { st ->
            st.setString(1, fromText)
            st.setString(2, toText)
            st.executeQuery().use { rs -> if (rs.next()) toolErrors = rs.getInt("cnt") }
        }

        val sorted = latencies.sorted()
        val failed = errors + degraded
        MonitoringSummary(
            from = fromText,
            to = toText,
            requests = requests,
            okRequests = ok,
            degradedRequests = degraded,
            errorRequests = errors,
            errorRate = if (requests == 0) 0.0 else failed.toDouble() / requests,
            promptTokens = prompt,
            completionTokens = completion,
            totalTokens = prompt + completion,
            costUsd = round6(cost),
            avgLatencyMs = if (requests == 0) 0.0 else latencySum.toDouble() / requests,
            p50LatencyMs = percentile(sorted, 50.0),
            p95LatencyMs = percentile(sorted, 95.0),
            llmCalls = llmCalls,
            llmRetries = retries,
            repeatedRequests = repeated,
            toolCalls = toolCalls,
            toolErrors = toolErrors,
            cacheHits = cacheHits,
            cacheSavingsUsd = round6(cacheSavings),
        )
    }

    suspend fun top(
        from: Instant,
        to: Instant,
        metric: String,
        limit: Int,
    ): List<MonitoringRunItem> = db.withConnection { conn ->
        val orderBy = when (metric) {
            "latency" -> "latency_ms DESC"
            "tokens" -> "(prompt_tokens + completion_tokens) DESC"
            else -> "cost_usd DESC, (prompt_tokens + completion_tokens) DESC"
        }
        val safeLimit = limit.coerceIn(1, 50)
        conn.prepareStatement(
            """
            SELECT request_id, conversation_id, client, model, mode, status, error_code, error,
                   prompt_tokens, completion_tokens, cost_usd, latency_ms, tool_count,
                   llm_calls, llm_retries, repeated, cache_hit, created_at
            FROM ai_runs
            WHERE created_at >= ? AND created_at <= ?
            ORDER BY $orderBy
            LIMIT ?
            """.trimIndent(),
        ).use { st ->
            st.setString(1, from.toString())
            st.setString(2, to.toString())
            st.setInt(3, safeLimit)
            st.executeQuery().use { rs ->
                val items = mutableListOf<MonitoringRunItem>()
                while (rs.next()) items += rs.toRunItem()
                items
            }
        }
    }

    suspend fun tools(from: Instant, to: Instant): List<ToolUsageItem> = db.withConnection { conn ->
        conn.prepareStatement(
            """
            SELECT tc.tool_name,
                   COUNT(*) AS calls,
                   SUM(CASE WHEN tc.status IN ('error', 'failed') THEN 1 ELSE 0 END) AS errors,
                   AVG(tc.duration_ms) AS avg_duration,
                   MAX(tc.duration_ms) AS max_duration
            FROM tool_calls tc
            JOIN ai_runs r ON r.id = tc.run_id
            WHERE r.created_at >= ? AND r.created_at <= ?
            GROUP BY tc.tool_name
            ORDER BY calls DESC, tc.tool_name
            """.trimIndent(),
        ).use { st ->
            st.setString(1, from.toString())
            st.setString(2, to.toString())
            st.executeQuery().use { rs ->
                val items = mutableListOf<ToolUsageItem>()
                while (rs.next()) {
                    val calls = rs.getInt("calls")
                    val errors = rs.getInt("errors")
                    items += ToolUsageItem(
                        tool = rs.getString("tool_name"),
                        calls = calls,
                        errors = errors,
                        errorRate = if (calls == 0) 0.0 else errors.toDouble() / calls,
                        avgDurationMs = round2(rs.getDouble("avg_duration")),
                        maxDurationMs = rs.getLong("max_duration"),
                    )
                }
                items
            }
        }
    }

    suspend fun errors(from: Instant, to: Instant): List<ErrorBreakdownItem> = db.withConnection { conn ->
        val items = mutableListOf<ErrorBreakdownItem>()
        conn.prepareStatement(
            """
            SELECT status, COALESCE(error_code, 'unknown') AS code, COUNT(*) AS cnt,
                   MIN(request_id) AS sample_id, MIN(error) AS sample_message
            FROM ai_runs
            WHERE created_at >= ? AND created_at <= ? AND (status != 'ok' OR error_code IS NOT NULL)
            GROUP BY status, COALESCE(error_code, 'unknown')
            ORDER BY cnt DESC
            """.trimIndent(),
        ).use { st ->
            st.setString(1, from.toString())
            st.setString(2, to.toString())
            st.executeQuery().use { rs ->
                while (rs.next()) {
                    items += ErrorBreakdownItem(
                        source = "run",
                        status = rs.getString("status") ?: "error",
                        errorCode = rs.getString("code") ?: "unknown",
                        count = rs.getInt("cnt"),
                        sampleRequestId = rs.getString("sample_id"),
                        sampleMessage = rs.getString("sample_message")?.take(240),
                    )
                }
            }
        }
        conn.prepareStatement(
            """
            SELECT tc.tool_name, tc.status, COALESCE(tc.error_code, 'unknown') AS code, COUNT(*) AS cnt,
                   MIN(r.request_id) AS sample_id, MIN(tc.result_summary) AS sample_message
            FROM tool_calls tc
            JOIN ai_runs r ON r.id = tc.run_id
            WHERE r.created_at >= ? AND r.created_at <= ? AND tc.status IN ('error', 'failed')
            GROUP BY tc.tool_name, tc.status, COALESCE(tc.error_code, 'unknown')
            ORDER BY cnt DESC
            """.trimIndent(),
        ).use { st ->
            st.setString(1, from.toString())
            st.setString(2, to.toString())
            st.executeQuery().use { rs ->
                while (rs.next()) {
                    items += ErrorBreakdownItem(
                        source = "tool:${rs.getString("tool_name")}",
                        status = rs.getString("status") ?: "error",
                        errorCode = rs.getString("code") ?: "unknown",
                        count = rs.getInt("cnt"),
                        sampleRequestId = rs.getString("sample_id"),
                        sampleMessage = rs.getString("sample_message")?.take(240),
                    )
                }
            }
        }
        items.sortedByDescending { it.count }
    }

    suspend fun runDetails(requestId: String): JsonObject? = db.withConnection { conn ->
        data class RunRow(
            val id: String,
            val requestId: String,
            val conversationId: String,
            val client: String,
            val model: String,
            val mode: String,
            val status: String,
            val errorCode: String,
            val error: String,
            val promptTokens: Int,
            val completionTokens: Int,
            val costUsd: Double,
            val latencyMs: Long,
            val toolCount: Int,
            val llmCallsCount: Int,
            val llmRetries: Int,
            val repeated: Boolean,
            val createdAt: String,
        )
        val run = conn.prepareStatement(
            """
            SELECT id, request_id, conversation_id, client, model, mode, status, error_code, error,
                   prompt_tokens, completion_tokens, cost_usd, latency_ms, tool_count,
                   llm_calls, llm_retries, repeated, created_at
            FROM ai_runs WHERE request_id = ? LIMIT 1
            """.trimIndent(),
        ).use { st ->
            st.setString(1, requestId)
            st.executeQuery().use { rs ->
                if (!rs.next()) return@withConnection null
                RunRow(
                    id = rs.getString("id"),
                    requestId = rs.getString("request_id") ?: requestId,
                    conversationId = rs.getString("conversation_id") ?: "",
                    client = rs.getString("client") ?: "",
                    model = rs.getString("model") ?: "",
                    mode = rs.getString("mode") ?: "",
                    status = rs.getString("status") ?: "ok",
                    errorCode = rs.getString("error_code") ?: "",
                    error = rs.getString("error") ?: "",
                    promptTokens = rs.getInt("prompt_tokens"),
                    completionTokens = rs.getInt("completion_tokens"),
                    costUsd = rs.getDouble("cost_usd"),
                    latencyMs = rs.getLong("latency_ms"),
                    toolCount = rs.getInt("tool_count"),
                    llmCallsCount = rs.getInt("llm_calls"),
                    llmRetries = rs.getInt("llm_retries"),
                    repeated = rs.getInt("repeated") == 1,
                    createdAt = rs.getString("created_at") ?: "",
                )
            }
        }

        val runId = run.id
        val tools = buildJsonArray {
            conn.prepareStatement(
                "SELECT tool_name, status, error_code, duration_ms, result_summary, arguments FROM tool_calls WHERE run_id = ? ORDER BY id",
            ).use { st ->
                st.setString(1, runId)
                st.executeQuery().use { rs ->
                    while (rs.next()) {
                        add(
                            buildJsonObject {
                                put("tool", rs.getString("tool_name") ?: "")
                                put("status", rs.getString("status") ?: "")
                                put("errorCode", rs.getString("error_code") ?: "")
                                put("durationMs", rs.getLong("duration_ms"))
                                put("resultSummary", rs.getString("result_summary") ?: "")
                                put("arguments", (rs.getString("arguments") ?: "").take(300))
                            },
                        )
                    }
                }
            }
        }
        val llmCalls = buildJsonArray {
            conn.prepareStatement(
                "SELECT step, attempt, is_retry, model, mode, prompt_tokens, completion_tokens, cost_usd, latency_ms, status, error_code FROM llm_calls WHERE run_id = ? ORDER BY id",
            ).use { st ->
                st.setString(1, runId)
                st.executeQuery().use { rs ->
                    while (rs.next()) {
                        add(
                            buildJsonObject {
                                put("step", rs.getInt("step"))
                                put("attempt", rs.getInt("attempt"))
                                put("isRetry", rs.getInt("is_retry") == 1)
                                put("model", rs.getString("model") ?: "")
                                put("mode", rs.getString("mode") ?: "")
                                put("promptTokens", rs.getInt("prompt_tokens"))
                                put("completionTokens", rs.getInt("completion_tokens"))
                                put("costUsd", rs.getDouble("cost_usd"))
                                put("latencyMs", rs.getLong("latency_ms"))
                                put("status", rs.getString("status") ?: "")
                                put("errorCode", rs.getString("error_code") ?: "")
                            },
                        )
                    }
                }
            }
        }
        buildJsonObject {
            put("requestId", run.requestId)
            put("conversationId", run.conversationId)
            put("client", run.client)
            put("model", run.model)
            put("mode", run.mode)
            put("status", run.status)
            put("errorCode", run.errorCode)
            put("error", run.error)
            put("promptTokens", run.promptTokens)
            put("completionTokens", run.completionTokens)
            put("costUsd", run.costUsd)
            put("latencyMs", run.latencyMs)
            put("toolCount", run.toolCount)
            put("llmCalls", run.llmCallsCount)
            put("llmRetries", run.llmRetries)
            put("repeated", run.repeated)
            put("createdAt", run.createdAt)
            put("tools", tools)
            put("llmCallsDetail", llmCalls)
        }
    }

    private fun ResultSet.toRunItem(): MonitoringRunItem = MonitoringRunItem(
        requestId = getString("request_id") ?: "",
        conversationId = getString("conversation_id"),
        client = getString("client") ?: "unknown",
        model = getString("model") ?: "",
        mode = getString("mode") ?: "",
        status = getString("status") ?: "ok",
        errorCode = getString("error_code"),
        error = getString("error"),
        promptTokens = getInt("prompt_tokens"),
        completionTokens = getInt("completion_tokens"),
        costUsd = getDouble("cost_usd"),
        latencyMs = getLong("latency_ms"),
        toolCount = getInt("tool_count"),
        llmCalls = getInt("llm_calls"),
        llmRetries = getInt("llm_retries"),
        repeated = getInt("repeated") == 1,
        cacheHit = getInt("cache_hit") == 1,
        createdAt = getString("created_at") ?: "",
    )

    private fun percentile(sorted: List<Long>, p: Double): Long {
        if (sorted.isEmpty()) return 0
        val index = ceil((p / 100.0) * sorted.size).toInt().coerceIn(1, sorted.size) - 1
        return sorted[index]
    }

    private fun round2(value: Double): Double = kotlin.math.round(value * 100.0) / 100.0
    private fun round6(value: Double): Double = kotlin.math.round(value * 1_000_000.0) / 1_000_000.0

    @Suppress("unused")
    private fun unusedConnection(conn: Connection): Connection = conn
}
