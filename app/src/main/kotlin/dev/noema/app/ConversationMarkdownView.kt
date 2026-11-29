package dev.noema.app

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontSynthesis
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.noema.design.IconGlyph
import dev.noema.design.NoemaColors
import dev.noema.design.NoemaIcon
import dev.noema.design.NoemaShapes
import dev.noema.design.NoemaSpacing
import dev.noema.design.NoemaTypography
import dev.noema.design.StatusTone

@Composable
internal fun ConversationMarkdownView(source: String, onCopy: ((String) -> Unit)?) {
    val blocks = remember(source) { parseConversationMarkdown(source) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
        blocks.forEach { block ->
            when (block) {
                is ConversationMarkdownBlock.Paragraph -> MarkdownText(block.text)
                is ConversationMarkdownBlock.Heading -> MarkdownText(
                    block.text,
                    modifier = Modifier.semantics { heading() },
                    style = when (block.level) {
                        1 -> NoemaTypography.Display
                        2 -> NoemaTypography.Title.copy(fontWeight = FontWeight.Medium)
                        else -> NoemaTypography.Body.copy(fontWeight = FontWeight.Medium)
                    },
                )
                is ConversationMarkdownBlock.ListItem -> {
                    Row(
                        Modifier.fillMaxWidth().padding(start = 14.dp * block.depth.coerceAtMost(4)),
                        horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small),
                    ) {
                        Text(block.marker, style = NoemaTypography.Body, color = NoemaColors.InkMuted)
                        MarkdownText(block.text, Modifier.weight(1f))
                    }
                }
                is ConversationMarkdownBlock.Quote -> MarkdownText(
                    block.text,
                    Modifier.fillMaxWidth().padding(start = 12.dp * (block.depth - 1).coerceIn(0, 4))
                        .conversationLeadingRule(NoemaColors.Hairline).padding(start = NoemaSpacing.Medium),
                    color = NoemaColors.InkMuted,
                )
                is ConversationMarkdownBlock.Code -> CodeFence(block, onCopy)
            }
        }
    }
}

@Composable
private fun MarkdownText(
    source: String,
    modifier: Modifier = Modifier,
    style: TextStyle = NoemaTypography.Body,
    color: Color = NoemaColors.Ink,
) {
    val text = remember(source) {
        buildAnnotatedString {
            parseConversationMarkdownSpans(source).forEach { span ->
                withStyle(SpanStyle(
                    fontWeight = if (span.bold) FontWeight.Bold else null,
                    fontSynthesis = if (span.bold) FontSynthesis.Weight else null,
                    fontFamily = if (span.code) NoemaTypography.JetBrainsMono else null,
                    fontSize = if (span.code) NoemaTypography.Code.fontSize else androidx.compose.ui.unit.TextUnit.Unspecified,
                    background = if (span.code) StatusTone.Neutral.background else Color.Unspecified,
                )) {
                    if (span.code) append('\u2009')
                    append(span.text)
                    if (span.code) append('\u2009')
                }
            }
        }
    }
    Text(text, modifier, color = color, style = style)
}

@Composable
private fun CodeFence(block: ConversationMarkdownBlock.Code, onCopy: ((String) -> Unit)?) {
    val horizontal = remember { ScrollState(0) }
    Column(
        Modifier.fillMaxWidth().clip(NoemaShapes.Card).background(NoemaColors.Surface)
            .border(NoemaSpacing.Hairline, NoemaColors.Hairline, NoemaShapes.Card),
    ) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = NoemaSpacing.TouchTarget)
                .padding(start = NoemaSpacing.Medium, end = NoemaSpacing.ExtraSmall),
            horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconGlyph(NoemaIcon.Code, Modifier.size(16.dp))
            Text(block.language ?: "代码", Modifier.weight(1f), style = NoemaTypography.Hash, color = NoemaColors.InkMuted)
            if (onCopy != null && block.text.isNotEmpty()) {
                ConversationIconButton(NoemaIcon.Clipboard, "复制代码") { onCopy(block.text) }
            }
        }
        HorizontalDivider(color = NoemaColors.Hairline)
        Text(
            block.text,
            Modifier.fillMaxWidth().horizontalScroll(horizontal).padding(NoemaSpacing.Medium),
            color = NoemaColors.Ink,
            style = NoemaTypography.Code,
            softWrap = false,
        )
    }
}

@Composable
internal fun ConversationIconButton(icon: NoemaIcon, description: String, onClick: () -> Unit) {
    IconButton(onClick = onClick) {
        IconGlyph(icon, contentDescription = description)
    }
}

internal fun Modifier.conversationLeadingRule(color: Color): Modifier = drawBehind {
    val width = 2.dp.toPx()
    val x = if (layoutDirection == LayoutDirection.Ltr) width / 2 else size.width - width / 2
    drawLine(color, Offset(x, 0f), Offset(x, size.height), strokeWidth = width)
}
