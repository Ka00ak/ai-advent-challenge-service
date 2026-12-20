package com.secondbrain.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import kotlinx.browser.document
import org.w3c.dom.HTMLTextAreaElement

@Composable
actual fun rememberClipboardWriter(): (String) -> Boolean = remember {
    { text ->
        runCatching {
            val textarea = document.createElement("textarea") as HTMLTextAreaElement
            textarea.value = text
            textarea.style.position = "fixed"
            textarea.style.top = "0"
            textarea.style.left = "0"
            textarea.style.opacity = "0"
            document.body?.appendChild(textarea)
            textarea.focus()
            textarea.select()
            val ok = document.execCommand("copy")
            textarea.parentNode?.removeChild(textarea)
            ok
        }.getOrDefault(false)
    }
}
