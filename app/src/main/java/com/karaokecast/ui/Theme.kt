package com.karaokecast.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val Magenta = Color(0xFFE040FB)
val Gold = Color(0xFFFFD54F)
val MeterGreen = Color(0xFF66BB6A)
val MeterYellow = Color(0xFFFFCA28)
val MeterRed = Color(0xFFEF5350)

@Composable
fun KaraokeTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Magenta,
            onPrimary = Color.Black,
            secondary = Gold,
            onSecondary = Color.Black,
            background = Color(0xFF121018),
            surface = Color(0xFF121018),
            surfaceVariant = Color(0xFF2A2436),
            surfaceContainer = Color(0xFF1E1A28),
            surfaceContainerHigh = Color(0xFF262130),
        ),
        content = content,
    )
}
