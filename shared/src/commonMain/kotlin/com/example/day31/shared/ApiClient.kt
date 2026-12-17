package com.example.day31.shared

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.post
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

    suspend fun hello(request: HelloRequest): HelloResponse =
        httpClient.post("$baseUrl${ApiRoutes.AI_HELLO}") {
            contentType(ContentType.Application.Json)
            setBody(request)
        }.body()

    fun close() {
        httpClient.close()
    }
}
