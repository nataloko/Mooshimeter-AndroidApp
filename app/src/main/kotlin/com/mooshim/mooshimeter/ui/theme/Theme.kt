package com.mooshim.mooshimeter.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

/**
 * The two channel colours are protocol-adjacent, not decorative: the old app drew CH1 in red
 * and CH2 in blue everywhere (value labels, graph traces, axes), and the graph's split-screen
 * gesture rule is only legible if that mapping holds. Keep them fixed across light and dark
 * rather than letting dynamic colour reassign them.
 */
val Channel1Color = Color(0xFFD32F2F)
val Channel2Color = Color(0xFF1976D2)

@Composable
fun MooshimeterTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = true,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val colorScheme = when {
        // minSdk 31, so dynamic colour is always available.
        dynamicColor && darkTheme -> dynamicDarkColorScheme(context)
        dynamicColor -> dynamicLightColorScheme(context)
        darkTheme -> darkColorScheme()
        else -> lightColorScheme()
    }

    MaterialTheme(
        colorScheme = colorScheme,
        content = content,
    )
}
