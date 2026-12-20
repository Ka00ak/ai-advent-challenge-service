package com.secondbrain.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.height
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

/**
 * Небольшая кнопка «Копировать» для веба и Android.
 * В вебе использует безопасный fallback, работающий в том числе по HTTP.
 */
@Composable
fun CopyButton(
    text: String,
    modifier: Modifier = Modifier,
    label: String = "Копировать",
) {
    val copyToClipboard = rememberClipboardWriter()
    var copied by remember(text) { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(1600)
            copied = false
        }
    }
    OutlinedButton(
        onClick = {
            if (copyToClipboard(text)) copied = true
        },
        modifier = modifier.height(30.dp),
        border = BorderStroke(1.dp, SbColors.Border),
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
    ) {
        Text(
            text = if (copied) "Скопировано ✓" else label,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            color = if (copied) SbColors.Success else SbColors.TextSecondary,
        )
    }
}
