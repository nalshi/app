package com.voxshift.voicechanger.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val Obsidian = Color(0xFF0C0E14)
val SurfaceCard = Color(0xFF151822)
val SurfaceElevated = Color(0xFF1E2230)
val BorderHairline = Color(0xFF282E42)
val RoseAccent = Color(0xFFFF4D8D)
val VioletAccent = Color(0xFF7C5CFF)
val MintOk = Color(0xFF2EE59D)
val AmberWarn = Color(0xFFFFB547)
val DangerRed = Color(0xFFFF5C72)
val TextPrimary = Color(0xFFF3F5FA)
val TextMuted = Color(0xFF9BA3BC)

private val VoxShiftDarkColors = darkColorScheme(
    primary = RoseAccent,
    secondary = VioletAccent,
    tertiary = MintOk,
    background = Obsidian,
    surface = SurfaceCard,
    surfaceVariant = SurfaceElevated,
    onPrimary = Color.White,
    onSecondary = Color.White,
    onBackground = TextPrimary,
    onSurface = TextPrimary,
    onSurfaceVariant = TextMuted,
    outline = BorderHairline,
    error = DangerRed
)

@Composable
fun VoxShiftTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = VoxShiftDarkColors,
        content = content
    )
}
