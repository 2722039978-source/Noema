package dev.noema.design

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.material3.darkColorScheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

private val lightPalette = NoemaPalette(false)
private val darkPalette = NoemaPalette(true)
private val LocalPalette = staticCompositionLocalOf { lightPalette }

val NoemaColors: NoemaPalette @Composable get() = LocalPalette.current

class NoemaPalette internal constructor(val dark: Boolean) {
    val Canvas get() = if (dark) Color(0xFF15171B) else Color(0xFFFFFFFF)
    val Surface get() = if (dark) Color(0xFF1D2027) else Color(0xFFF6F7FA)
    val CanvasMuted get() = Surface
    val UserMessage get() = if (dark) Color(0xFF2B303C) else Color(0xFFF2F4F8)
    val Ink get() = if (dark) Color(0xFFF3F3F7) else Color(0xFF0E0F12)
    val InkMuted get() = if (dark) Color(0xFFB8BECC) else Color(0xFF555963)
    val Hairline get() = if (dark) Color(0xFF434958) else Color(0xFFE6E8F0)
    val Focus get() = if (dark) Color(0xFFADBFFF) else Color(0xFF1346C9)
    val EffortStart get() = if (dark) Color(0xFF8EA5FF) else Color(0xFF1346C9)
    val EffortMid get() = if (dark) Color(0xFFACA0FF) else Color(0xFF735BF5)
    val EffortEnd get() = if (dark) Color(0xFFD5A0FF) else Color(0xFF9F5EF8)
    val DiffAddInk get() = if (dark) Color(0xFFA1E5B8) else Color(0xFF14613B)
    val DiffAddSurface get() = if (dark) Color(0xFF173B2B) else Color(0xFFEAF7EF)
    val DiffRemoveInk get() = if (dark) Color(0xFFFFB4BE) else Color(0xFFA72C3B)
    val DiffRemoveSurface get() = if (dark) Color(0xFF48252E) else Color(0xFFFCEDEF)
    val Danger get() = if (dark) Color(0xFFFFB4AB) else Color(0xFFB3261E)
    val Attention get() = if (dark) Color(0xFFFFCF83) else Color(0xFF795000)
}

object NoemaSpacing {
    val ExtraSmall = 4.dp
    val Small = 8.dp
    val Medium = 12.dp
    val Content = 16.dp
    val Large = 24.dp
    val ExtraLarge = 32.dp
    val ReadingWidth = 720.dp
    val TouchTarget = 48.dp
    val SettingsRow = 56.dp
    val EffortRail = 36.dp
    val CompactEffortRail = 32.dp
    val Hairline = 1.dp
    val FocusStroke = 2.dp
    val FloatingElevation = 4.dp
}

object NoemaShapes {
    val Control = RoundedCornerShape(8.dp)
    val Card = RoundedCornerShape(16.dp)
    val Floating = RoundedCornerShape(24.dp)
    val Pill = RoundedCornerShape(50)
}

private val lightScheme = lightPalette.run {
    lightColorScheme(
        primary = Focus,
        onPrimary = Canvas,
        primaryContainer = Color(0xFFDFE7FF),
        onPrimaryContainer = Ink,
        inversePrimary = Color(0xFFACBFFF),
        secondary = InkMuted,
        onSecondary = Canvas,
        secondaryContainer = Surface,
        onSecondaryContainer = Ink,
        tertiary = Attention,
        onTertiary = Canvas,
        tertiaryContainer = Color(0xFFFFE8C2),
        onTertiaryContainer = Attention,
        background = Canvas,
        onBackground = Ink,
        surface = Canvas,
        onSurface = Ink,
        surfaceVariant = Surface,
        onSurfaceVariant = InkMuted,
        surfaceTint = Canvas,
        inverseSurface = Ink,
        inverseOnSurface = Canvas,
        error = Danger,
        onError = Canvas,
        errorContainer = DiffRemoveSurface,
        onErrorContainer = DiffRemoveInk,
        outline = InkMuted,
        outlineVariant = Hairline,
        surfaceBright = Canvas,
        surfaceDim = Surface,
        surfaceContainerLowest = Canvas,
        surfaceContainerLow = Surface,
        surfaceContainer = Surface,
        surfaceContainerHigh = Surface,
        surfaceContainerHighest = Surface,
    )
}

private val typography = NoemaTypography.run {
    Typography(
        displayLarge = Display,
        displayMedium = Display,
        displaySmall = Display,
        headlineLarge = Display,
        headlineMedium = Title,
        headlineSmall = Title,
        titleLarge = Title,
        titleMedium = Body,
        titleSmall = BodySmall,
        bodyLarge = Body,
        bodyMedium = Body,
        bodySmall = BodySmall,
        labelLarge = Action,
        labelMedium = Micro,
        labelSmall = Micro,
    )
}

private val shapes = NoemaShapes.run {
    Shapes(extraSmall = Control, small = Control, medium = Card, large = Floating, extraLarge = Floating)
}

private val darkScheme = darkPalette.run {
    darkColorScheme(
        primary = Focus, onPrimary = Color(0xFF10264D), primaryContainer = Color(0xFF223961),
        onPrimaryContainer = Color(0xFFDFE7FF), inversePrimary = Color(0xFF1346C9),
        secondary = InkMuted, onSecondary = Canvas, secondaryContainer = UserMessage, onSecondaryContainer = Ink,
        tertiary = Attention, onTertiary = Color(0xFF422C06), tertiaryContainer = Color(0xFF574016),
        onTertiaryContainer = Color(0xFFFFE8C2),
        background = Canvas, onBackground = Ink, surface = Canvas, onSurface = Ink,
        surfaceVariant = UserMessage, onSurfaceVariant = InkMuted, surfaceTint = Focus,
        inverseSurface = Ink, inverseOnSurface = Canvas, error = Danger, onError = Color(0xFF5F1419),
        errorContainer = DiffRemoveSurface, onErrorContainer = DiffRemoveInk,
        outline = InkMuted, outlineVariant = Hairline, surfaceBright = Color(0xFF383C46), surfaceDim = Canvas,
        surfaceContainerLowest = Color(0xFF101216), surfaceContainerLow = Color(0xFF191C22),
        surfaceContainer = Surface, surfaceContainerHigh = UserMessage, surfaceContainerHighest = Color(0xFF333845),
    )
}

@Composable
fun NoemaTheme(dark: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalPalette provides if (dark) darkPalette else lightPalette) {
        MaterialTheme(colorScheme = if (dark) darkScheme else lightScheme, typography = typography,
            shapes = shapes, content = content)
    }
}
