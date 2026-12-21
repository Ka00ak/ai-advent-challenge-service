package com.secondbrain.server.storage

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.sql.Connection
import java.sql.DriverManager

/**
 * Единое соединение с SQLite под мьютексом.
 * Для одного пользователя и одного инстанса сервера этого достаточно;
 * WAL и busy_timeout включены на случай внешнего чтения (например, sqlite3).
 */
class SqliteDatabase(val path: String) : Closeable {
    private val mutex = Mutex()
    private val connection: Connection

    init {
        Class.forName("org.sqlite.JDBC")
        if (path != ":memory:") {
            File(path).absoluteFile.parentFile?.mkdirs()
        }
        connection = DriverManager.getConnection("jdbc:sqlite:$path")
        connection.createStatement().use { st ->
            st.execute("PRAGMA foreign_keys = ON")
            st.execute("PRAGMA busy_timeout = 5000")
            if (path != ":memory:") {
                st.execute("PRAGMA journal_mode = WAL")
            }
        }
        migrate(connection)
    }

    suspend fun <T> withConnection(block: (Connection) -> T): T =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                block(connection)
            }
        }

    suspend fun <T> transaction(block: (Connection) -> T): T =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                connection.autoCommit = false
                try {
                    val result = block(connection)
                    connection.commit()
                    result
                } catch (e: Throwable) {
                    connection.rollback()
                    throw e
                } finally {
                    connection.autoCommit = true
                }
            }
        }

    private fun migrate(connection: Connection) {
        val version = connection.createStatement().use { st ->
            st.executeQuery("PRAGMA user_version").use { rs ->
                if (rs.next()) rs.getInt(1) else 0
            }
        }
        if (version >= SCHEMA_VERSION) return

        connection.autoCommit = false
        try {
            if (version < 1) {
            connection.createStatement().use { st ->
                st.executeUpdate(
                    """
                    CREATE TABLE IF NOT EXISTS notes (
                        id TEXT PRIMARY KEY,
                        user_id TEXT NOT NULL,
                        title TEXT NOT NULL,
                        body TEXT NOT NULL,
                        tags TEXT NOT NULL,
                        archived INTEGER NOT NULL DEFAULT 0,
                        created_at TEXT NOT NULL,
                        updated_at TEXT NOT NULL
                    )
                    """.trimIndent(),
                )
                st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_notes_user_updated ON notes(user_id, updated_at)")
                st.executeUpdate(
                    """
                    CREATE TABLE IF NOT EXISTS note_chunks (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        note_id TEXT NOT NULL,
                        user_id TEXT NOT NULL,
                        chunk_index INTEGER NOT NULL,
                        content TEXT NOT NULL,
                        embedding BLOB,
                        created_at TEXT NOT NULL,
                        FOREIGN KEY(note_id) REFERENCES notes(id) ON DELETE CASCADE
                    )
                    """.trimIndent(),
                )
                st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_chunks_note ON note_chunks(note_id)")
                st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_chunks_user ON note_chunks(user_id)")
                st.executeUpdate(
                    """
                    CREATE TABLE IF NOT EXISTS conversations (
                        id TEXT PRIMARY KEY,
                        user_id TEXT NOT NULL,
                        created_at TEXT NOT NULL,
                        updated_at TEXT NOT NULL
                    )
                    """.trimIndent(),
                )
                st.executeUpdate(
                    """
                    CREATE TABLE IF NOT EXISTS messages (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        conversation_id TEXT NOT NULL,
                        role TEXT NOT NULL,
                        content TEXT NOT NULL,
                        created_at TEXT NOT NULL,
                        FOREIGN KEY(conversation_id) REFERENCES conversations(id) ON DELETE CASCADE
                    )
                    """.trimIndent(),
                )
                st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_messages_conversation ON messages(conversation_id, id)")
                st.executeUpdate(
                    """
                    CREATE TABLE IF NOT EXISTS pending_actions (
                        id TEXT PRIMARY KEY,
                        user_id TEXT NOT NULL,
                        conversation_id TEXT NOT NULL,
                        tool_name TEXT NOT NULL,
                        arguments TEXT NOT NULL,
                        summary TEXT NOT NULL,
                        status TEXT NOT NULL,
                        result_summary TEXT,
                        created_at TEXT NOT NULL,
                        expires_at TEXT NOT NULL,
                        resolved_at TEXT
                    )
                    """.trimIndent(),
                )
                st.executeUpdate(
                    """
                    CREATE TABLE IF NOT EXISTS ai_runs (
                        id TEXT PRIMARY KEY,
                        user_id TEXT NOT NULL,
                        conversation_id TEXT,
                        request_id TEXT NOT NULL,
                        client TEXT NOT NULL,
                        model TEXT NOT NULL,
                        mode TEXT NOT NULL,
                        prompt_tokens INTEGER NOT NULL DEFAULT 0,
                        completion_tokens INTEGER NOT NULL DEFAULT 0,
                        latency_ms INTEGER NOT NULL DEFAULT 0,
                        tool_count INTEGER NOT NULL DEFAULT 0,
                        error TEXT,
                        created_at TEXT NOT NULL
                    )
                    """.trimIndent(),
                )
                st.executeUpdate(
                    """
                    CREATE TABLE IF NOT EXISTS tool_calls (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        run_id TEXT NOT NULL,
                        tool_name TEXT NOT NULL,
                        arguments TEXT NOT NULL,
                        status TEXT NOT NULL,
                        result_summary TEXT,
                        duration_ms INTEGER NOT NULL DEFAULT 0,
                        created_at TEXT NOT NULL
                    )
                    """.trimIndent(),
                )
                st.executeUpdate("PRAGMA user_version = 1")
            }
            }
            if (version < 2) {
                connection.createStatement().use { st ->
                    st.executeUpdate("ALTER TABLE ai_runs ADD COLUMN cost_usd REAL NOT NULL DEFAULT 0")
                    st.executeUpdate("ALTER TABLE ai_runs ADD COLUMN status TEXT NOT NULL DEFAULT 'ok'")
                    st.executeUpdate("ALTER TABLE ai_runs ADD COLUMN error_code TEXT")
                    st.executeUpdate("ALTER TABLE ai_runs ADD COLUMN llm_calls INTEGER NOT NULL DEFAULT 0")
                    st.executeUpdate("ALTER TABLE ai_runs ADD COLUMN llm_retries INTEGER NOT NULL DEFAULT 0")
                    st.executeUpdate("ALTER TABLE ai_runs ADD COLUMN repeated INTEGER NOT NULL DEFAULT 0")
                    st.executeUpdate("ALTER TABLE tool_calls ADD COLUMN error_code TEXT")
                    st.executeUpdate(
                        """
                        CREATE TABLE IF NOT EXISTS llm_calls (
                            id INTEGER PRIMARY KEY AUTOINCREMENT,
                            run_id TEXT NOT NULL,
                            step INTEGER NOT NULL,
                            attempt INTEGER NOT NULL DEFAULT 1,
                            is_retry INTEGER NOT NULL DEFAULT 0,
                            model TEXT NOT NULL,
                            mode TEXT NOT NULL,
                            prompt_tokens INTEGER NOT NULL DEFAULT 0,
                            completion_tokens INTEGER NOT NULL DEFAULT 0,
                            cost_usd REAL NOT NULL DEFAULT 0,
                            latency_ms INTEGER NOT NULL DEFAULT 0,
                            status TEXT NOT NULL,
                            error_code TEXT,
                            created_at TEXT NOT NULL
                        )
                        """.trimIndent(),
                    )
                    st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_ai_runs_created ON ai_runs(created_at)")
                    st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_ai_runs_status ON ai_runs(status)")
                    st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_llm_calls_run ON llm_calls(run_id)")
                    st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_tool_calls_run ON tool_calls(run_id)")
                    st.executeUpdate("PRAGMA user_version = 2")
                }
            }
            if (version < 3) {
                connection.createStatement().use { st ->
                    st.executeUpdate("ALTER TABLE ai_runs ADD COLUMN cache_hit INTEGER NOT NULL DEFAULT 0")
                    st.executeUpdate("ALTER TABLE ai_runs ADD COLUMN saved_cost_usd REAL NOT NULL DEFAULT 0")
                    st.executeUpdate(
                        """
                        CREATE TABLE IF NOT EXISTS response_cache (
                            cache_key TEXT PRIMARY KEY,
                            user_id TEXT NOT NULL,
                            response_json TEXT NOT NULL,
                            saved_cost_usd REAL NOT NULL DEFAULT 0,
                            created_at TEXT NOT NULL,
                            expires_at TEXT NOT NULL
                        )
                        """.trimIndent(),
                    )
                    st.executeUpdate(
                        """
                        CREATE TABLE IF NOT EXISTS notes_state (
                            user_id TEXT PRIMARY KEY,
                            version INTEGER NOT NULL DEFAULT 0
                        )
                        """.trimIndent(),
                    )
                    val hasNotesTable = st.executeQuery(
                        "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = 'notes'",
                    ).use { rs -> rs.next() }
                    if (hasNotesTable) {
                        st.executeUpdate(
                            """
                            CREATE TRIGGER IF NOT EXISTS trg_notes_version_insert
                            AFTER INSERT ON notes
                            BEGIN
                                INSERT INTO notes_state(user_id, version) VALUES(NEW.user_id, 1)
                                ON CONFLICT(user_id) DO UPDATE SET version = version + 1;
                            END
                            """.trimIndent(),
                        )
                        st.executeUpdate(
                            """
                            CREATE TRIGGER IF NOT EXISTS trg_notes_version_update
                            AFTER UPDATE ON notes
                            BEGIN
                                INSERT INTO notes_state(user_id, version) VALUES(NEW.user_id, 1)
                                ON CONFLICT(user_id) DO UPDATE SET version = version + 1;
                            END
                            """.trimIndent(),
                        )
                        st.executeUpdate(
                            """
                            CREATE TRIGGER IF NOT EXISTS trg_notes_version_delete
                            AFTER DELETE ON notes
                            BEGIN
                                INSERT INTO notes_state(user_id, version) VALUES(OLD.user_id, 1)
                                ON CONFLICT(user_id) DO UPDATE SET version = version + 1;
                            END
                            """.trimIndent(),
                        )
                    }
                    st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_response_cache_expires ON response_cache(expires_at)")
                    st.executeUpdate("PRAGMA user_version = 3")
                }
            }
            connection.commit()
        } catch (e: Throwable) {
            connection.rollback()
            throw e
        } finally {
            connection.autoCommit = true
        }
    }

    override fun close() {
        connection.close()
    }

    companion object {
        private const val SCHEMA_VERSION = 3
    }
}
