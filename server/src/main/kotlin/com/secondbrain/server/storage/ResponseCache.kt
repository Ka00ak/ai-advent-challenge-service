package com.secondbrain.server.storage

import com.secondbrain.shared.SourceRef
import com.secondbrain.shared.ToolCallInfo
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.security.MessageDigest
import java.time.Instant

@Serializable
data class CachedChatPayload(
    val answer: String,
    val model: String,
    val mode: String,
    val toolCalls: List<ToolCallInfo> = emptyList(),
    val sources: List<SourceRef> = emptyList(),
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val originalCostUsd: Double = 0.0,
    val contextNotes: Int = 0,
    val ragMode: String = "lexical",
    val ragQuery: String = "",
)

data class CachedChatEntry(
    val payload: CachedChatPayload,
    val savedCostUsd: Double,
)

/**
 * Кэш финальных ответов агента в SQLite.
 * Ключ = пользователь + нормализованный вопрос + выбранная модель + версия заметок.
 * Версия заметок обновляется триггерами notes_state при любом изменении заметок,
 * поэтому старые ответы автоматически перестают использоваться (инвалидация).
 */
class ResponseCache(
    private val db: SqliteDatabase,
    private val ttlMinutes: Long = 30,
    private val clock: () -> Instant = { Instant.now() },
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

    suspend fun get(
        userId: String,
        normalizedMessage: String,
        modelKey: String,
    ): CachedChatEntry? {
        if (ttlMinutes <= 0) return null
        val now = clock()
        val key = db.withConnection { conn ->
            val version = notesVersion(conn, userId)
            val cacheKey = cacheKey(userId, normalizedMessage, modelKey, version)
            val row = conn.prepareStatement(
                "SELECT response_json, saved_cost_usd FROM response_cache WHERE cache_key = ? AND expires_at > ?",
            ).use { st ->
                st.setString(1, cacheKey)
                st.setString(2, now.toString())
                st.executeQuery().use { rs ->
                    if (rs.next()) rs.getString("response_json") to rs.getDouble("saved_cost_usd") else null
                }
            }
            row?.let { return@withConnection cacheKey to it }
            // Заодно чистим истёкшие записи, чтобы таблица не росла бесконечно.
            conn.prepareStatement("DELETE FROM response_cache WHERE expires_at <= ?").use { st ->
                st.setString(1, now.toString())
                st.executeUpdate()
            }
            null
        } ?: return null
        val payload = runCatching {
            json.decodeFromString(CachedChatPayload.serializer(), key.second.first)
        }.getOrNull() ?: return null
        return CachedChatEntry(payload, key.second.second)
    }

    suspend fun put(
        userId: String,
        normalizedMessage: String,
        modelKey: String,
        payload: CachedChatPayload,
    ) {
        if (ttlMinutes <= 0) return
        val now = clock()
        val expiresAt = now.plusSeconds(ttlMinutes * 60)
        val encoded = json.encodeToString(payload)
        db.withConnection { conn ->
            val version = notesVersion(conn, userId)
            val cacheKey = cacheKey(userId, normalizedMessage, modelKey, version)
            conn.prepareStatement(
                """
                INSERT INTO response_cache(cache_key, user_id, response_json, saved_cost_usd, created_at, expires_at)
                VALUES(?, ?, ?, ?, ?, ?)
                ON CONFLICT(cache_key) DO UPDATE SET
                    response_json = excluded.response_json,
                    saved_cost_usd = excluded.saved_cost_usd,
                    created_at = excluded.created_at,
                    expires_at = excluded.expires_at
                """.trimIndent(),
            ).use { st ->
                st.setString(1, cacheKey)
                st.setString(2, userId)
                st.setString(3, encoded)
                st.setDouble(4, payload.originalCostUsd)
                st.setString(5, now.toString())
                st.setString(6, expiresAt.toString())
                st.executeUpdate()
            }
        }
    }

    private fun notesVersion(conn: java.sql.Connection, userId: String): Long =
        conn.prepareStatement("SELECT version FROM notes_state WHERE user_id = ?").use { st ->
            st.setString(1, userId)
            st.executeQuery().use { rs -> if (rs.next()) rs.getLong("version") else 0L }
        }

    private fun cacheKey(userId: String, normalizedMessage: String, modelKey: String, version: Long): String {
        val material = "$userId\n$version\n$modelKey\n$normalizedMessage"
        val digest = MessageDigest.getInstance("SHA-256").digest(material.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}
