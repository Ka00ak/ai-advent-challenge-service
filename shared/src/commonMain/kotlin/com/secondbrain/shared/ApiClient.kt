package com.secondbrain.shared

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType

/**
 * Общий API-клиент для веба и Android.
 * Контракты (Models.kt) и пути (ApiRoutes) одни и те же на всех слоях.
 */
class ApiClient(
    baseUrl: String = defaultApiBaseUrl(),
    private val httpClient: HttpClient = createHttpClient(),
) {
    private val baseUrl: String = baseUrl.trimEnd('/')

    suspend fun health(): HealthResponse =
        httpClient.get("$baseUrl${ApiRoutes.HEALTH}").body()

    suspend fun chat(request: AiChatRequest): AiChatResponse =
        httpClient.post("$baseUrl${ApiRoutes.AI_CHAT}") {
            contentType(ContentType.Application.Json)
            setBody(request)
        }.body()

    suspend fun confirmAction(actionId: String): AiChatResponse =
        httpClient.post("$baseUrl${ApiRoutes.confirmAction(actionId)}").body()

    suspend fun cancelAction(actionId: String): AiChatResponse =
        httpClient.post("$baseUrl${ApiRoutes.cancelAction(actionId)}").body()

    suspend fun notes(
        query: String? = null,
        tag: String? = null,
        includeArchived: Boolean = false,
    ): NoteListResponse =
        httpClient.get("$baseUrl${ApiRoutes.NOTES}") {
            query?.takeIf { it.isNotBlank() }?.let { parameter("query", it) }
            tag?.takeIf { it.isNotBlank() }?.let { parameter("tag", it) }
            if (includeArchived) parameter("includeArchived", true)
        }.body()

    suspend fun note(id: String): Note =
        httpClient.get("$baseUrl${ApiRoutes.note(id)}").body()

    suspend fun createNote(draft: NoteDraft): Note =
        httpClient.post("$baseUrl${ApiRoutes.NOTES}") {
            contentType(ContentType.Application.Json)
            setBody(draft)
        }.body()

    suspend fun updateNote(id: String, draft: NoteDraft): Note =
        httpClient.put("$baseUrl${ApiRoutes.note(id)}") {
            contentType(ContentType.Application.Json)
            setBody(draft)
        }.body()

    suspend fun archiveNote(id: String): Note =
        httpClient.post("$baseUrl${ApiRoutes.archiveNote(id)}").body()

    suspend fun deleteNote(id: String) {
        httpClient.delete("$baseUrl${ApiRoutes.note(id)}")
    }

    suspend fun tags(): TagsResponse =
        httpClient.get("$baseUrl${ApiRoutes.TAGS}").body()

    suspend fun monitoringOverview(period: String = "24h"): MonitoringOverviewResponse =
        httpClient.get("$baseUrl${ApiRoutes.MONITORING_OVERVIEW}") {
            parameter("period", period)
        }.body()

    suspend fun askObserver(request: ObserverAskRequest): ObserverAskResponse =
        httpClient.post("$baseUrl${ApiRoutes.MONITORING_ASK}") {
            contentType(ContentType.Application.Json)
            setBody(request)
        }.body()

    fun close() {
        httpClient.close()
    }
}
