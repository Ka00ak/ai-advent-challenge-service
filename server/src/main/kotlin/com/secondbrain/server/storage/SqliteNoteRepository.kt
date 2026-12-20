package com.secondbrain.server.storage

import com.secondbrain.server.domain.Note
import com.secondbrain.server.domain.NoteFilter
import com.secondbrain.server.domain.NoteRepository
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.sql.Connection
import java.sql.ResultSet
import java.time.Instant

class SqliteNoteRepository(private val db: SqliteDatabase) : NoteRepository {
    private val json = Json { ignoreUnknownKeys = true }
    private val tagsSerializer = ListSerializer(String.serializer())

    override suspend fun findById(id: String): Note? = db.withConnection { conn ->
        conn.prepareStatement("SELECT * FROM notes WHERE id = ?").use { st ->
            st.setString(1, id)
            st.executeQuery().use { rs ->
                if (rs.next()) rs.toNote() else null
            }
        }
    }

    override suspend fun findAll(filter: NoteFilter): List<Note> = db.withConnection { conn ->
        val where = mutableListOf<String>()
        val params = mutableListOf<Any>()
        if (filter.userId != null) {
            where += "user_id = ?"
            params += filter.userId
        }
        if (!filter.includeArchived) {
            where += "archived = 0"
        }
        val sql = buildString {
            append("SELECT * FROM notes")
            if (where.isNotEmpty()) append(" WHERE ").append(where.joinToString(" AND "))
            append(" ORDER BY updated_at DESC")
        }
        conn.prepareStatement(sql).use { st ->
            params.forEachIndexed { index, value -> st.setObject(index + 1, value) }
            st.executeQuery().use { rs ->
                val result = mutableListOf<Note>()
                while (rs.next()) result += rs.toNote()
                result
            }
        }
    }.filter { note ->
        val query = filter.query?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val tag = filter.tag?.trim()?.trimStart('#')?.lowercase()?.takeIf { it.isNotEmpty() }
        val matchesQuery = query == null ||
            note.title.lowercase().contains(query) ||
            note.body.lowercase().contains(query) ||
            note.tags.any { it.lowercase().contains(query) }
        val matchesTag = tag == null || note.tags.any { it.equals(tag, ignoreCase = true) }
        matchesQuery && matchesTag
    }

    override suspend fun save(note: Note): Note = db.withConnection { conn ->
        conn.prepareStatement(
            """
            INSERT INTO notes(id, user_id, title, body, tags, archived, created_at, updated_at)
            VALUES(?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(id) DO UPDATE SET
                user_id = excluded.user_id,
                title = excluded.title,
                body = excluded.body,
                tags = excluded.tags,
                archived = excluded.archived,
                created_at = excluded.created_at,
                updated_at = excluded.updated_at
            """.trimIndent(),
        ).use { st ->
            st.setString(1, note.id)
            st.setString(2, note.userId)
            st.setString(3, note.title)
            st.setString(4, note.body)
            st.setString(5, json.encodeToString(tagsSerializer, note.tags))
            st.setInt(6, if (note.archived) 1 else 0)
            st.setString(7, note.createdAt.toString())
            st.setString(8, note.updatedAt.toString())
            st.executeUpdate()
        }
        note
    }

    override suspend fun deleteById(id: String): Boolean = db.withConnection { conn ->
        conn.prepareStatement("DELETE FROM notes WHERE id = ?").use { st ->
            st.setString(1, id)
            st.executeUpdate() > 0
        }
    }

    fun deleteChunks(conn: Connection, noteId: String) {
        conn.prepareStatement("DELETE FROM note_chunks WHERE note_id = ?").use { st ->
            st.setString(1, noteId)
            st.executeUpdate()
        }
    }

    private fun ResultSet.toNote(): Note = Note(
        id = getString("id"),
        userId = getString("user_id"),
        title = getString("title"),
        body = getString("body"),
        tags = json.decodeFromString(tagsSerializer, getString("tags")),
        archived = getInt("archived") != 0,
        createdAt = Instant.parse(getString("created_at")),
        updatedAt = Instant.parse(getString("updated_at")),
    )
}
