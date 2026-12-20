package com.secondbrain

import kotlinx.browser.window

private const val KEY_API_BASE_URL = "second_brain_api_base_url"

actual fun loadApiBaseUrlOverride(): String? =
    window.localStorage.getItem(KEY_API_BASE_URL)?.takeIf { it.isNotBlank() }

actual fun saveApiBaseUrlOverride(url: String?) {
    if (url == null) {
        window.localStorage.removeItem(KEY_API_BASE_URL)
    } else {
        window.localStorage.setItem(KEY_API_BASE_URL, url)
    }
}
