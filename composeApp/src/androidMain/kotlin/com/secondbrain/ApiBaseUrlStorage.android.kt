package com.secondbrain

import android.content.Context
import android.content.SharedPreferences

private const val PREFS_NAME = "second_brain_settings"
private const val KEY_API_BASE_URL = "api_base_url"

object AndroidAppContext {
    private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    fun prefs(): SharedPreferences? =
        appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}

actual fun loadApiBaseUrlOverride(): String? =
    AndroidAppContext.prefs()?.getString(KEY_API_BASE_URL, null)?.takeIf { it.isNotBlank() }

actual fun saveApiBaseUrlOverride(url: String?) {
    val prefs = AndroidAppContext.prefs() ?: return
    prefs.edit().apply {
        if (url == null) remove(KEY_API_BASE_URL) else putString(KEY_API_BASE_URL, url)
    }.apply()
}
