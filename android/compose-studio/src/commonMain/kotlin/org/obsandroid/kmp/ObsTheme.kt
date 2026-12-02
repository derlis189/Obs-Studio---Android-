// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.kmp

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

object ObsColors {
    val BgCanvas = Color(0xFF0A0E17)
    val Surface = Color(0xFF121826)
    val SurfaceElevated = Color(0xFF1A2236)
    val SurfaceBorder = Color(0xFF28334D)
    val Accent = Color(0xFF38BDF8)
    val AccentDim = Color(0xFF0EA5E9)
    val LiveRed = Color(0xFFEF4444)
    val RecAmber = Color(0xFFF59E0B)
    val OkGreen = Color(0xFF22C55E)
    val TextPrimary = Color(0xFFF8FAFC)
    val TextSecondary = Color(0xFF94A3B8)
    val Purple = Color(0xFFA855F7)
}

private val ObsDarkScheme = darkColorScheme(
    primary = ObsColors.Accent,
    onPrimary = Color(0xFF05111F),
    secondary = ObsColors.Purple,
    onSecondary = Color.White,
    background = ObsColors.BgCanvas,
    onBackground = ObsColors.TextPrimary,
    surface = ObsColors.Surface,
    onSurface = ObsColors.TextPrimary,
    surfaceVariant = ObsColors.SurfaceElevated,
    onSurfaceVariant = ObsColors.TextSecondary,
    outline = ObsColors.SurfaceBorder,
    error = ObsColors.LiveRed,
    onError = Color.White,
)

@Composable
fun ObsStudioTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = ObsDarkScheme,
        content = content,
    )
}
