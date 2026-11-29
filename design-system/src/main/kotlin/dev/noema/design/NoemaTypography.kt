package dev.noema.design

import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontSynthesis
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

object NoemaTypography {
    val WenKai = FontFamily(
        Font(R.font.wenkai_regular, FontWeight.Normal),
        Font(R.font.wenkai_medium, FontWeight.Medium),
    )
    val JetBrainsMono = FontFamily(
        Font(R.font.jetbrains_mono_regular, FontWeight.Normal),
        Font(R.font.jetbrains_mono_medium, FontWeight.Medium),
    )

    val Display = style(WenKai, FontWeight.Medium, 28, 36)
    val Title = style(WenKai, FontWeight.Normal, 21, 30)
    val Body = style(WenKai, FontWeight.Normal, 17, 28)
    val BodySmall = style(WenKai, FontWeight.Normal, 15, 24)
    val Micro = style(FontFamily.SansSerif, FontWeight.Normal, 12, 18)
    val Action = style(FontFamily.SansSerif, FontWeight.Medium, 14, 20)
    val Code = style(JetBrainsMono, FontWeight.Normal, 13, 20)
    val Hash = style(JetBrainsMono, FontWeight.Medium, 12, 18)

    private fun style(family: FontFamily, weight: FontWeight, size: Int, lineHeight: Int) = TextStyle(
        fontFamily = family,
        fontWeight = weight,
        fontSynthesis = FontSynthesis.None,
        fontSize = size.sp,
        lineHeight = lineHeight.sp,
    )
}
