package dev.noema.design

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

object NoemaColors {
    val Canvas = Color(0xFFFFFFFF)
    val Surface = Color(0xFFF6F7FA)
    val CanvasMuted = Surface
    val UserMessage = Color(0xFFF2F4F8)
    val Ink = Color(0xFF0E0F12)
    val InkMuted = Color(0xFF555963)
    val Hairline = Color(0xFFE6E8F0)
    val Focus = Color(0xFF1346C9)
    val EffortStart = Color(0xFF1346C9)
    val EffortMid = Color(0xFF735BF5)
    val EffortEnd = Color(0xFF9F5EF8)
    val DiffAddInk = Color(0xFF14613B)
    val DiffAddSurface = Color(0xFFEAF7EF)
    val DiffRemoveInk = Color(0xFFA72C3B)
    val DiffRemoveSurface = Color(0xFFFCEDEF)
    val Danger = Color(0xFFB3261E)
    val Attention = Color(0xFF795000)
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

private val colorScheme = NoemaColors.run {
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

@Composable
fun NoemaTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = colorScheme, typography = typography, shapes = shapes, content = content)
}
