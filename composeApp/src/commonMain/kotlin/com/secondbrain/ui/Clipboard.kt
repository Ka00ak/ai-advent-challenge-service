package com.secondbrain.ui

import androidx.compose.runtime.Composable

/**
 * Возвращает функцию копирования текста в системный буфер обмена.
 * На web используется fallback через textarea/execCommand, чтобы работало и по HTTP.
 */
@Composable
expect fun rememberClipboardWriter(): (String) -> Boolean
