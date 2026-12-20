package com.secondbrain.shared

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO

actual fun platformName(): String = "jvm"

actual fun defaultApiBaseUrl(): String =
    System.getenv("SECOND_BRAIN_API_URL")?.takeIf { it.isNotBlank() } ?: "http://localhost:8081"

actual fun createHttpClient(): HttpClient = configuredHttpClient(CIO)
