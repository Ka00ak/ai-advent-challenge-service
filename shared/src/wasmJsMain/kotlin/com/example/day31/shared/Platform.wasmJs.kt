package com.example.day31.shared

import io.ktor.client.HttpClient
import io.ktor.client.engine.js.Js
import kotlinx.browser.window

actual fun platformName(): String = "web"

actual fun defaultApiBaseUrl(): String {
    val location = window.location
    val protocol = location.protocol
    val host = location.host
    // В dev-режиме веб крутится на webpack-порту 8080, а Ktor API — на 8081.
    // В production веб раздаётся тем же сервером, поэтому origin совпадает.
    val apiHost = if (location.port == "8080") {
        "${host.substringBefore(':')}:8081"
    } else {
        host
    }
    return "$protocol//$apiHost"
}

actual fun createHttpClient(): HttpClient = configuredHttpClient(Js)
