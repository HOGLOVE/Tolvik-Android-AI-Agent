package com.mobileagent.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/** Named icon roles: neutral by default; brand and semantic colors must be selected intentionally. */
object IconPalette {
    @Composable
    fun container(): Color = MaterialTheme.colorScheme.surfaceVariant

    @Composable
    fun onContainer(): Color = MaterialTheme.colorScheme.onSurfaceVariant

    @Composable
    fun brand(): Color = MaterialTheme.colorScheme.primary

    @Composable
    fun success(): Color = LocalSemanticColors.current.success

    @Composable
    fun warning(): Color = LocalSemanticColors.current.warning

    @Composable
    fun error(): Color = MaterialTheme.colorScheme.error

    @Composable
    fun info(): Color = LocalSemanticColors.current.info
}
