package com.secondbrain.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext

@Composable
actual fun rememberClipboardWriter(): (String) -> Boolean {
    val context = LocalContext.current
    return remember(context) {
        { text ->
            runCatching {
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("Второй мозг", text))
                true
            }.getOrDefault(false)
        }
    }
}
