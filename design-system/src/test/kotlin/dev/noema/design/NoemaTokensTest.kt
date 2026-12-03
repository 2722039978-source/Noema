package dev.noema.design

import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.junit.Assert.assertEquals
import org.junit.Test

class NoemaTokensTest {
    @Test
    fun darkStatusAndDiffTextRetainReadableContrast() {
        val palette = NoemaPalette(dark = true)
        assertEquals(0xFF15171B.toInt(), palette.Canvas.toArgb())
        val pairs = StatusTone.entries.map { it.foreground(true) to it.background(true) } + listOf(
            palette.DiffAddInk to palette.DiffAddSurface,
            palette.DiffRemoveInk to palette.DiffRemoveSurface,
            palette.InkMuted to palette.Canvas,
        )
        for ((ink, background) in pairs) {
            val ratio = (ink.luminance() + .05f) / (background.luminance() + .05f)
            org.junit.Assert.assertTrue("contrast $ratio", ratio >= 4.5f)
        }
    }

    @Test
    fun fixedPaletteMatchesTheWhiteCanvasAndEffortTrack() {
        val palette = NoemaPalette(dark = false)
        assertEquals(0xFFFFFFFF.toInt(), palette.Canvas.toArgb())
        assertEquals(0xFFF6F7FA.toInt(), palette.Surface.toArgb())
        assertEquals(0xFFE6E8F0.toInt(), palette.Hairline.toArgb())
        assertEquals(0xFFF2F4F8.toInt(), palette.UserMessage.toArgb())
        assertEquals(0xFF0E0F12.toInt(), palette.Ink.toArgb())
        assertEquals(0xFF1346C9.toInt(), palette.EffortStart.toArgb())
        assertEquals(0xFF735BF5.toInt(), palette.EffortMid.toArgb())
        assertEquals(0xFF9F5EF8.toInt(), palette.EffortEnd.toArgb())
        assertEquals(48.dp, NoemaSpacing.TouchTarget)
        assertEquals(36.dp, NoemaSpacing.EffortRail)
        assertEquals(32.dp, NoemaSpacing.CompactEffortRail)
    }

    @Test
    fun statusTonesUseTheFixedBackgroundAndForegroundPairs() {
        val expected = mapOf(
            StatusTone.Active to (0xFFEEF0FF to 0xFF4338CA),
            StatusTone.Ready to (0xFFEAF7EF to 0xFF14613B),
            StatusTone.Pending to (0xFFFFF6E5 to 0xFF8A5300),
            StatusTone.Danger to (0xFFFDECEF to 0xFFA72C3B),
            StatusTone.Neutral to (0xFFF1F2F6 to 0xFF4A4E59),
        )
        assertEquals(StatusTone.entries.toSet(), expected.keys)
        expected.forEach { (tone, pair) ->
            assertEquals(tone.name, pair.first.toInt(), tone.background(false).toArgb())
            assertEquals(tone.name, pair.second.toInt(), tone.foreground(false).toArgb())
        }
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
