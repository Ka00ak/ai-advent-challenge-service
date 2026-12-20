package com.secondbrain.shared

import io.ktor.client.HttpClient
import io.ktor.client.engine.android.Android

actual fun platformName(): String = "android"

// Значение задаётся при сборке через -PsecondBrainApiUrl=... или SECOND_BRAIN_API_URL,
// а также может быть переопределено в приложении (сохраняется в SharedPreferences).
// По умолчанию 10.0.2.2 — localhost хост-машины из Android-эмулятора.
actual fun defaultApiBaseUrl(): String = BuildConfig.API_BASE_URL

actual fun createHttpClient(): HttpClient = configuredHttpClient(Android)
