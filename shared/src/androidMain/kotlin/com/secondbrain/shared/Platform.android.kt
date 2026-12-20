package com.secondbrain.shared

import io.ktor.client.HttpClient
import io.ktor.client.engine.android.Android

actual fun platformName(): String = "android"

// Значение задаётся только при сборке через -PsecondBrainApiUrl=... или SECOND_BRAIN_API_URL.
// По умолчанию 10.0.2.2 — localhost хост-машины из Android-эмулятора.
actual fun defaultApiBaseUrl(): String = BuildConfig.API_BASE_URL

actual fun createHttpClient(): HttpClient = configuredHttpClient(Android)
