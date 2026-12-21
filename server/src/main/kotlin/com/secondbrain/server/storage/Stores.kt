package com.secondbrain.server.storage

import com.secondbrain.shared.ToolCallInfo
import java.sql.Connection
import java.time.Instant
import java.util.UUID

data class StoredMessage(
    val role: String,
    val content: String,
)

class ConversationStore(private val db: SqliteDatabase) {
    suspend fun createConversation(userId: String): String {
        val id = UUID.randomUUID().toString()
        val now = Instant.now().toString()
        db.withConnection { conn ->
            conn.prepareStatement(
                "INSERT INTO conversations(id, user_id, created_at, updated_at) VALUES(?, ?, ?, ?)",
            ).use { st ->
                st.setString(1, id)
                st.setString(2, userId)
                st.setString(3, now)
                st.setString(4, now)
                st.executeUpdate()
            }
        }
        return id
    }

    suspend fun existsForUser(conversationId: String, userId: String): Boolean =
        db.withConnection { conn ->
            conn.prepareStatement(
                "SELECT 1 FROM conversations WHERE id = ? AND user_id = ?",
            ).use { st ->
                st.setString(1, conversationId)
                st.setString(2, userId)
                st.executeQuery().use { rs -> rs.next() }
            }
        }

    suspend fun appendMessage(conversationId: String, role: String, content: String) {
        val now = Instant.now().toString()
        db.transaction { conn ->
            conn.prepareStatement(
                "INSERT INTO messages(conversation_id, role, content, created_at) VALUES(?, ?, ?, ?)",
            ).use { st ->
                st.setString(1, conversationId)
                st.setString(2, role)
                st.setString(3, content)
                st.setString(4, now)
                st.executeUpdate()
            }
            conn.prepareStatement(
                "UPDATE conversations SET updated_at = ? WHERE id = ?",
            ).use { st ->
                st.setString(1, now)
                st.setString(2, conversationId)
                st.executeUpdate()
            }
        }
    }

    suspend fun recentMessages(conversationId: String, limit: Int = 30): List<StoredMessage> =
        db.withConnection { conn ->
            conn.prepareStatement(
                "SELECT role, content FROM messages WHERE conversation_id = ? ORDER BY id DESC LIMIT ?",
            ).use { st ->
                st.setString(1, conversationId)
                st.setInt(2, limit)
                st.executeQuery().use { rs ->
                    val result = mutableListOf<StoredMessage>()
                    while (rs.next()) {
                        result += StoredMessage(rs.getString("role"), rs.getString("content"))
                    }
                    result.reversed()
                }
            }
        }

    suspend fun recentUserMessages(
        userId: String,
        since: Instant,
        limit: Int = 100,
    ): List<String> = db.withConnection { conn ->
        conn.prepareStatement(
            """
            SELECT m.content
            FROM messages m
            JOIN conversations c ON c.id = m.conversation_id
            WHERE c.user_id = ? AND m.role = 'user' AND m.created_at >= ?
            ORDER BY m.id DESC
            LIMIT ?
            """.trimIndent(),
        ).use { st ->
            st.setString(1, userId)
            st.setString(2, since.toString())
            st.setInt(3, limit)
            st.executeQuery().use { rs ->
                val result = mutableListOf<String>()
                while (rs.next()) result += rs.getString("content")
                result
            }
        }
    }
}

data class StoredPendingAction(
    val id: String,
    val userId: String,
    val conversationId: String,
    val toolName: String,
    val arguments: String,
    val summary: String,
    val status: String,
    val resultSummary: String?,
    val createdAt: String,
    val expiresAt: String,
    val resolvedAt: String?,
)

sealed interface ClaimResult {
    data class Claimed(val action: StoredPendingAction) : ClaimResult
    data class Rejected(val reason: String, val message: String, val action: StoredPendingAction?) : ClaimResult
}

class PendingActionStore(private val db: SqliteDatabase) {
    suspend fun insert(action: StoredPendingAction) {
        db.withConnection { conn ->
            conn.prepareStatement(
                """
                INSERT INTO pending_actions(
                    id, user_id, conversation_id, tool_name, arguments, summary,
                    status, result_summary, created_at, expires_at, resolved_at
                ) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """.trimIndent(),
            ).use { st ->
                st.setString(1, action.id)
                st.setString(2, action.userId)
                st.setString(3, action.conversationId)
                st.setString(4, action.toolName)
                st.setString(5, action.arguments)
                st.setString(6, action.summary)
                st.setString(7, action.status)
                st.setString(8, action.resultSummary)
                st.setString(9, action.createdAt)
                st.setString(10, action.expiresAt)
                st.setString(11, action.resolvedAt)
                st.executeUpdate()
            }
        }
    }

    suspend fun findForUser(id: String, userId: String): StoredPendingAction? =
        db.withConnection { conn ->
            conn.prepareStatement(
                "SELECT * FROM pending_actions WHERE id = ? AND user_id = ?",
            ).use { st ->
                st.setString(1, id)
                st.setString(2, userId)
                st.executeQuery().use { rs -> if (rs.next()) rs.toAction() else null }
            }
        }

    suspend fun claim(id: String, userId: String, now: Instant = Instant.now()): ClaimResult =
        db.transaction { conn ->
            val action = conn.prepareStatement(
                "SELECT * FROM pending_actions WHERE id = ? AND user_id = ?",
            ).use { st ->
                st.setString(1, id)
                st.setString(2, userId)
                st.executeQuery().use { rs -> if (rs.next()) rs.toAction() else null }
            } ?: return@transaction ClaimResult.Rejected(
                reason = "not_found",
                message = "Действие не найдено",
                action = null,
            )

            if (action.status != "pending") {
                return@transaction ClaimResult.Rejected(
                    reason = "already_processed",
                    message = if (action.status == "executed") {
                        "Это действие уже выполнено"
                    } else {
                        "Это действие уже обработано (${action.status})"
                    },
                    action = action,
                )
            }
            if (!Instant.parse(action.expiresAt).isAfter(now)) {
                setStatus(conn, id, "expired", "Время подтверждения истекло", now.toString())
                return@transaction ClaimResult.Rejected(
                    reason = "expired",
                    message = "Время подтверждения истекло — попросите помощника повторить действие",
                    action = action.copy(status = "expired"),
                )
            }
            conn.prepareStatement(
                "UPDATE pending_actions SET status = 'executing' WHERE id = ? AND status = 'pending'",
            ).use { st ->
                st.setString(1, id)
                st.executeUpdate()
            }
            ClaimResult.Claimed(action.copy(status = "executing"))
        }

    suspend fun finish(id: String, status: String, resultSummary: String?, now: Instant = Instant.now()) {
        db.withConnection { conn ->
            setStatus(conn, id, status, resultSummary, now.toString())
        }
    }

    suspend fun cancel(id: String, userId: String, now: Instant = Instant.now()): StoredPendingAction? =
        db.transaction { conn ->
            val action = conn.prepareStatement(
                "SELECT * FROM pending_actions WHERE id = ? AND user_id = ?",
            ).use { st ->
                st.setString(1, id)
                st.setString(2, userId)
                st.executeQuery().use { rs -> if (rs.next()) rs.toAction() else null }
            }
            if (action != null && action.status == "pending") {
                setStatus(conn, id, "cancelled", "Отменено пользователем", now.toString())
                action.copy(status = "cancelled", resultSummary = "Отменено пользователем")
            } else {
                null
            }
        }

    private fun setStatus(conn: Connection, id: String, status: String, resultSummary: String?, resolvedAt: String) {
        conn.prepareStatement(
            "UPDATE pending_actions SET status = ?, result_summary = ?, resolved_at = ? WHERE id = ?",
        ).use { st ->
            st.setString(1, status)
            st.setString(2, resultSummary)
            st.setString(3, resolvedAt)
            st.setString(4, id)
            st.executeUpdate()
        }
    }

    private fun java.sql.ResultSet.toAction(): StoredPendingAction = StoredPendingAction(
        id = getString("id"),
        userId = getString("user_id"),
        conversationId = getString("conversation_id"),
        toolName = getString("tool_name"),
        arguments = getString("arguments"),
        summary = getString("summary"),
        status = getString("status"),
        resultSummary = getString("result_summary"),
        createdAt = getString("created_at"),
        expiresAt = getString("expires_at"),
        resolvedAt = getString("resolved_at"),
    )
}

data class AiRunRecord(
    val id: String,
    val userId: String,
    val conversationId: String?,
    val requestId: String,
    val client: String,
    val model: String,
    val mode: String,
    val promptTokens: Int,
    val completionTokens: Int,
    val latencyMs: Long,
    val toolCount: Int,
    val error: String?,
    val costUsd: Double = 0.0,
    val status: String = "ok",
    val errorCode: String? = null,
    val llmCalls: Int = 0,
    val llmRetries: Int = 0,
    val repeated: Boolean = false,
    val cacheHit: Boolean = false,
    val savedCostUsd: Double = 0.0,
)

data class LlmCallRecord(
    val step: Int,
    val attempt: Int,
    val isRetry: Boolean,
    val model: String,
    val mode: String,
    val promptTokens: Int,
    val completionTokens: Int,
    val costUsd: Double,
    val latencyMs: Long,
    val status: String,
    val errorCode: String? = null,
    val queueWaitMs: Long = 0,
)

class AiRunStore(private val db: SqliteDatabase) {
    suspend fun saveRun(
        record: AiRunRecord,
        toolCalls: List<ToolCallInfo>,
        llmCalls: List<LlmCallRecord> = emptyList(),
    ) {
        val now = Instant.now().toString()
        db.transaction { conn ->
            conn.prepareStatement(
                """
                INSERT INTO ai_runs(
                    id, user_id, conversation_id, request_id, client, model, mode,
                    prompt_tokens, completion_tokens, latency_ms, tool_count, error, created_at,
                    cost_usd, status, error_code, llm_calls, llm_retries, repeated,
                    cache_hit, saved_cost_usd
                ) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """.trimIndent(),
            ).use { st ->
                st.setString(1, record.id)
                st.setString(2, record.userId)
                st.setString(3, record.conversationId)
                st.setString(4, record.requestId)
                st.setString(5, record.client)
                st.setString(6, record.model)
                st.setString(7, record.mode)
                st.setInt(8, record.promptTokens)
                st.setInt(9, record.completionTokens)
                st.setLong(10, record.latencyMs)
                st.setInt(11, record.toolCount)
                st.setString(12, record.error)
                st.setString(13, now)
                st.setDouble(14, record.costUsd)
                st.setString(15, record.status)
                st.setString(16, record.errorCode)
                st.setInt(17, record.llmCalls)
                st.setInt(18, record.llmRetries)
                st.setInt(19, if (record.repeated) 1 else 0)
                st.setInt(20, if (record.cacheHit) 1 else 0)
                st.setDouble(21, record.savedCostUsd)
                st.executeUpdate()
            }
            conn.prepareStatement(
                """
                INSERT INTO tool_calls(
                    run_id, tool_name, arguments, status, result_summary, duration_ms, created_at, error_code
                ) VALUES(?, ?, ?, ?, ?, ?, ?, ?)
                """.trimIndent(),
            ).use { st ->
                for (call in toolCalls) {
                    st.setString(1, record.id)
                    st.setString(2, call.tool)
                    st.setString(3, call.argumentsSummary)
                    st.setString(4, call.status)
                    st.setString(5, call.resultSummary)
                    st.setLong(6, call.durationMs)
                    st.setString(7, now)
                    st.setString(8, call.errorCode)
                    st.addBatch()
                }
                st.executeBatch()
            }
            if (llmCalls.isNotEmpty()) {
                conn.prepareStatement(
                    """
                    INSERT INTO llm_calls(
                        run_id, step, attempt, is_retry, model, mode,
                        prompt_tokens, completion_tokens, cost_usd, latency_ms,
                        status, error_code, created_at
                    ) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """.trimIndent(),
                ).use { st ->
                    for (call in llmCalls) {
                        st.setString(1, record.id)
                        st.setInt(2, call.step)
                        st.setInt(3, call.attempt)
                        st.setInt(4, if (call.isRetry) 1 else 0)
                        st.setString(5, call.model)
                        st.setString(6, call.mode)
                        st.setInt(7, call.promptTokens)
                        st.setInt(8, call.completionTokens)
                        st.setDouble(9, call.costUsd)
                        st.setLong(10, call.latencyMs)
                        st.setString(11, call.status)
                        st.setString(12, call.errorCode)
                        st.setString(13, now)
                        st.addBatch()
                    }
                    st.executeBatch()
                }
            }
        }
    }

    suspend fun costSince(from: Instant, userId: String? = null): Double = db.withConnection { conn ->
        val sql = if (userId != null) {
            "SELECT COALESCE(SUM(cost_usd), 0) FROM ai_runs WHERE created_at >= ? AND user_id = ?"
        } else {
            "SELECT COALESCE(SUM(cost_usd), 0) FROM ai_runs WHERE created_at >= ?"
        }
        conn.prepareStatement(sql).use { st ->
            st.setString(1, from.toString())
            if (userId != null) st.setString(2, userId)
            st.executeQuery().use { rs -> if (rs.next()) rs.getDouble(1) else 0.0 }
        }
    }
}
