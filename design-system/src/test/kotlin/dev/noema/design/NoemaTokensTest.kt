package dev.noema.design

import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.junit.Assert.assertEquals
import org.junit.Test

class NoemaTokensTest {
    @Test
    fun fixedPaletteMatchesTheWhiteCanvasAndEffortTrack() {
        assertEquals(0xFFFFFFFF.toInt(), NoemaColors.Canvas.toArgb())
        assertEquals(0xFFF4F4F6.toInt(), NoemaColors.Surface.toArgb())
        assertEquals(0xFF0E0F12.toInt(), NoemaColors.Ink.toArgb())
        assertEquals(0xFF1346C9.toInt(), NoemaColors.EffortStart.toArgb())
        assertEquals(0xFF735BF5.toInt(), NoemaColors.EffortMid.toArgb())
        assertEquals(0xFF9F5EF8.toInt(), NoemaColors.EffortEnd.toArgb())
        assertEquals(48.dp, NoemaSpacing.TouchTarget)
        assertEquals(36.dp, NoemaSpacing.EffortRail)
        assertEquals(32.dp, NoemaSpacing.CompactEffortRail)
    }

    @Test
    fun typographyKeepsFamilyWeightAndReadingMetrics() {
        val tokens = NoemaTypography
        assertEquals(tokens.WenKai, tokens.Display.fontFamily)
        assertEquals(FontWeight.Medium, tokens.Display.fontWeight)
        assertEquals(28.sp, tokens.Display.fontSize)
        assertEquals(36.sp, tokens.Display.lineHeight)
        assertEquals(17.sp, tokens.Body.fontSize)
        assertEquals(28.sp, tokens.Body.lineHeight)
        assertEquals(FontFamily.SansSerif, tokens.Micro.fontFamily)
        assertEquals(FontWeight.Normal, tokens.Micro.fontWeight)
        assertEquals(12.sp, tokens.Micro.fontSize)
        assertEquals(18.sp, tokens.Micro.lineHeight)
        assertEquals(FontFamily.SansSerif, tokens.Action.fontFamily)
        assertEquals(FontWeight.Medium, tokens.Action.fontWeight)
        assertEquals(tokens.JetBrainsMono, tokens.Hash.fontFamily)
        assertEquals(FontWeight.Medium, tokens.Hash.fontWeight)
    }
}
