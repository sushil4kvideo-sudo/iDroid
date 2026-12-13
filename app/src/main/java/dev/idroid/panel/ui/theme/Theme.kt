// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val IdroidDarkColorScheme = darkColorScheme(
    primary = IdroidAccent,
    onPrimary = Color.Black,
    primaryContainer = Color(0xFF134D2E),
    onPrimaryContainer = IdroidAccent,
    secondary = IdroidTextSecondary,
    onSecondary = Color.Black,
    secondaryContainer = IdroidCardElevated,
    onSecondaryContainer = IdroidTextPrimary,
    tertiary = IdroidWarn,
    background = IdroidBg,
    onBackground = IdroidTextPrimary,
    surface = IdroidCard,
    onSurface = IdroidTextPrimary,
    surfaceVariant = IdroidCardElevated,
    onSurfaceVariant = IdroidTextSecondary,
    outline = IdroidLine,
    outlineVariant = IdroidLine,
    error = IdroidError,
    onError = Color.White
)

@Composable
fun IdroidTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = IdroidDarkColorScheme,
        typography = IdroidTypography,
        content = content
    )
}
