package com.secondbrain.observer

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant

class PrometheusClient(private val baseUrl: String) : PrometheusApi {
    private val client: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(5))
        .build()

    override suspend fun query(query: String, time: Instant?): PrometheusResult = withContext(Dispatchers.IO) {
        val params = buildString {
            append("query=").append(enc(query))
            if (time != null) append("&time=").append(enc(time.toString()))
        }
        call("/api/v1/query?$params")
    }

    override suspend fun queryRange(
        query: String,
        start: Instant,
        end: Instant,
        step: String,
    ): PrometheusResult = withContext(Dispatchers.IO) {
        val params = "query=${enc(query)}&start=${enc(start.toString())}" +
            "&end=${enc(end.toString())}&step=${enc(step)}"
        call("/api/v1/query_range?$params")
    }

    private fun call(path: String): PrometheusResult {
        return try {
            val request = HttpRequest.newBuilder(URI.create(baseUrl.trimEnd('/') + path))
                .timeout(Duration.ofSeconds(15))
                .GET()
                .build()
            val response = client.send(request, HttpResponse.BodyHandlers.ofString())
            if (response.statusCode() !in 200..299) {
                return PrometheusResult(false, error = "Prometheus HTTP ${response.statusCode()}: ${response.body().take(200)}")
            }
            val root = observerJson.parseToJsonElement(response.body()).jsonObject
            val status = root["status"]?.jsonPrimitive?.contentOrNull ?: "error"
            if (status != "success") {
                val err = root["error"]?.jsonPrimitive?.contentOrNull ?: "unknown Prometheus error"
                return PrometheusResult(false, error = err, raw = root)
            }
            PrometheusResult(true, data = root["data"], raw = root)
        } catch (e: Exception) {
            PrometheusResult(false, error = "Prometheus недоступен: ${e.message}")
        }
    }

    private fun enc(value: String): String = URLEncoder.encode(value, Charsets.UTF_8)

    companion object {
        fun extractScalar(result: PrometheusResult): Double? {
            if (!result.ok) return null
            val data = result.data as? JsonObject ?: return null
            val resultType = data["resultType"]?.jsonPrimitive?.contentOrNull
            return when (resultType) {
                "scalar" -> (data["result"] as? kotlinx.serialization.json.JsonArray)
                    ?.getOrNull(1)?.jsonPrimitive?.contentOrNull?.toDoubleOrNull()
                "vector" -> {
                    val array = data["result"] as? kotlinx.serialization.json.JsonArray ?: return null
                    val first = array.firstOrNull() as? JsonObject ?: return null
                    val values = first["value"] as? kotlinx.serialization.json.JsonArray ?: return null
                    (values.getOrNull(1) as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()
                }
                else -> null
            }
        }
    }
}
