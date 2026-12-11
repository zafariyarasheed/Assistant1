package com.aura.launcher.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

object AuraColors {
    val BgObsidian = Color(0xCC06080F)
    val CardGlass = Color(0xB3101626)
    val CardBorder = Color(0x3300F0FF)
    val Cyan = Color(0xFF00F0FF)
    val Violet = Color(0xFF7B61FF)
    val Emerald = Color(0xFF10B981)
    val Amber = Color(0xFFF59E0B)
    val Rose = Color(0xFFF43F5E)
    val TextPrimary = Color(0xFFF8FAFC)
    val TextSecondary = Color(0xFF94A3B8)
}

private val AuraDarkScheme = darkColorScheme(
    primary = AuraColors.Cyan,
    secondary = AuraColors.Violet,
    tertiary = AuraColors.Emerald,
    background = Color(0xFF05070E),
    surface = Color(0xFF0F1629),
    onPrimary = Color(0xFF041016),
    onSecondary = Color.White,
    onBackground = AuraColors.TextPrimary,
    onSurface = AuraColors.TextPrimary
)

@Composable
fun AuraLauncherTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = AuraDarkScheme,
        content = content
    )
}
