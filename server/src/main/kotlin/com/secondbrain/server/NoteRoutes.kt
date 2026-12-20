package com.secondbrain.server

import com.secondbrain.server.domain.DEFAULT_USER_ID
import com.secondbrain.server.domain.Note
import com.secondbrain.server.domain.NoteDraft
import com.secondbrain.server.domain.NoteFilter
import com.secondbrain.server.domain.NoteService
import com.secondbrain.server.rag.RagService
import com.secondbrain.shared.ApiRoutes
import com.secondbrain.shared.Note as NoteDto
import com.secondbrain.shared.NoteDraft as NoteDraftDto
import com.secondbrain.shared.NoteListResponse
import com.secondbrain.shared.TagsResponse
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route

fun Route.noteRoutes(
    notes: NoteService,
    rag: RagService,
    userId: String = DEFAULT_USER_ID,
) {
    route(ApiRoutes.NOTES) {
        get {
            val filter = NoteFilter(
                query = call.request.queryParameters["query"],
                tag = call.request.queryParameters["tag"],
                includeArchived = call.request.queryParameters["includeArchived"]
                    ?.lowercase()
                    ?.let { it == "true" || it == "1" }
                    ?: false,
            )
            val result = notes.list(filter, userId)
            call.respond(
                NoteListResponse(
                    notes = result.map { it.toDto() },
                    total = result.size,
                ),
            )
        }

        post {
            val draft = call.receive<NoteDraftDto>()
            val created = notes.create(draft.toDomain(), userId)
            rag.indexNote(created)
            call.respond(HttpStatusCode.Created, created.toDto())
        }

        get("/{id}") {
            val id = call.parameters["id"].orEmpty()
            call.respond(notes.get(id, userId).toDto())
        }

        put("/{id}") {
            val id = call.parameters["id"].orEmpty()
            val draft = call.receive<NoteDraftDto>()
            val updated = notes.update(id, draft.toDomain(), userId)
            rag.indexNote(updated)
            call.respond(updated.toDto())
        }

        post("/{id}/archive") {
            val id = call.parameters["id"].orEmpty()
            val archived = notes.archive(id, userId)
            rag.indexNote(archived)
            call.respond(archived.toDto())
        }

        delete("/{id}") {
            val id = call.parameters["id"].orEmpty()
            notes.delete(id, userId)
            rag.deleteNote(id)
            call.respond(HttpStatusCode.NoContent)
        }
    }

    get(ApiRoutes.TAGS) {
        call.respond(TagsResponse(tags = notes.tags(userId)))
    }
}

private fun NoteDraftDto.toDomain(): NoteDraft = NoteDraft(
    title = title,
    body = body,
    tags = tags,
)

private fun Note.toDto(): NoteDto = NoteDto(
    id = id,
    title = title,
    body = body,
    tags = tags,
    archived = archived,
    createdAt = createdAt.toString(),
    updatedAt = updatedAt.toString(),
)
