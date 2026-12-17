package com.example.day31.shared

import io.ktor.client.HttpClient
import io.ktor.client.engine.android.Android

actual fun platformName(): String = "android"

// 10.0.2.2 — это localhost хост-машины из Android-эмулятора.
// Для запуска на физическом устройстве замени на IP компьютера в локальной сети.
actual fun defaultApiBaseUrl(): String = "http://10.0.2.2:8081"

actual fun createHttpClient(): HttpClient = configuredHttpClient(Android)
