package dev.noema.app

import androidx.compose.ui.platform.LocalContext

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
import androidx.compose.runtime.*
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.foundation.layout.width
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
internal fun ConversationMarkdownView(source: String, onCopy: ((String) -> Unit)?, persistentTurnId: String? = null) {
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
                is ConversationMarkdownBlock.Code -> CodeFence(block, onCopy, persistentTurnId)
                ConversationMarkdownBlock.Divider -> HorizontalDivider(color = NoemaColors.Hairline)
                is ConversationMarkdownBlock.Math -> Text(basicMath(block.expression), style = NoemaTypography.Code, color = NoemaColors.Ink)
                is ConversationMarkdownBlock.Table -> Column(Modifier.horizontalScroll(androidx.compose.foundation.rememberScrollState())) {
                    val columns = block.rows.first().size
                    block.rows.forEachIndexed { index, cells ->
                        Row { repeat(columns) { column ->
                            MarkdownText(cells.getOrNull(column).orEmpty(), Modifier.width(144.dp).padding(NoemaSpacing.Small),
                                if (index == 0) NoemaTypography.Action else NoemaTypography.BodySmall)
                        } }
                        HorizontalDivider(Modifier.width(144.dp * columns), color = NoemaColors.Hairline)
                    }
                }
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
    var pending by remember(source) { mutableStateOf<java.net.URI?>(null) }
    pending?.let { url -> ExternalLinkConfirmation(url) { pending = null } }
    val palette = NoemaColors
    val codeBackground = StatusTone.Neutral.background
    val text = remember(source, palette, codeBackground) {
        buildAnnotatedString {
            parseConversationMarkdownSpans(source).forEach { span ->
                withStyle(SpanStyle(
                    fontWeight = if (span.bold) FontWeight.Bold else null,
                    fontSynthesis = if (span.bold) FontSynthesis.Weight else null,
                    fontFamily = if (span.code) NoemaTypography.JetBrainsMono else null,
                    fontSize = if (span.code) NoemaTypography.Code.fontSize else androidx.compose.ui.unit.TextUnit.Unspecified,
                    background = if (span.code) codeBackground else Color.Unspecified,
                )) {
                    if (span.code) append('\u2009')
                    if (span.link != null) withLink(LinkAnnotation.Clickable(span.link.toASCIIString(), linkInteractionListener = { pending = span.link })) {
                        withStyle(SpanStyle(color = palette.Focus, textDecoration = TextDecoration.Underline)) { append(span.text) }
                    } else if (span.code || span.literal) append(span.text) else {
                        var offset = 0
                        for (token in richInline.findAll(span.text)) {
                            append(span.text.substring(offset, token.range.first))
                            val href = token.groups["url"]?.value?.let(::webLink)
                            when {
                                href != null -> withLink(LinkAnnotation.Clickable(href.toASCIIString(), linkInteractionListener = { pending = href })) {
                                    withStyle(SpanStyle(color = palette.Focus, textDecoration = TextDecoration.Underline)) {
                                        append(token.groups["label"]!!.value)
                                    }
                                }
                                token.groups["deleted"] != null -> withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) { append(token.groups["deleted"]!!.value) }
                                token.groups["math"] != null -> append(basicMath(token.groups["math"]!!.value))
                                token.groups["italic"] != null || token.groups["em"] != null -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                                    append((token.groups["italic"] ?: token.groups["em"])!!.value)
                                }
                                else -> append(token.value)
                            }
                            offset = token.range.last + 1
                        }
                        append(span.text.substring(offset))
                    }
                    if (span.code) append('\u2009')
                }
            }
        }
    }
    Text(text, modifier, color = color, style = style)
}

@Composable
internal fun ExternalLinkConfirmation(url: java.net.URI, dismiss: () -> Unit) {
    val handler = androidx.compose.ui.platform.LocalUriHandler.current
    val context = androidx.compose.ui.platform.LocalContext.current
    TrustedAlertDialog(url, onInvalidated = dismiss,
        title = { Text(stringResource(R.string.open_site, url.host)) },
        text = { Text(url.toASCIIString()) },
        confirmButton = { ticket -> dev.noema.design.NoemaAction(stringResource(R.string.open_link), {
            ticket.approve {
                dismiss()
                try { handler.openUri(url.toASCIIString()) }
                catch (_: IllegalArgumentException) {
                    android.widget.Toast.makeText(context, context.getString(R.string.action_failed), android.widget.Toast.LENGTH_SHORT).show()
                }
            }
        }) }, dismissButton = { ticket -> dev.noema.design.NoemaAction(stringResource(R.string.cancel_action), ticket::invalidate) })
}

@Composable
private fun CodeFence(block: ConversationMarkdownBlock.Code, onCopy: ((String) -> Unit)?, turnId: String?) {
    val labelContext = LocalContext.current
    val horizontal = remember { ScrollState(0) }
    var wrap by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    if (saving && turnId != null) SaveCodeDraft(turnId, block) { saving = false }
    val palette = NoemaColors
    val highlighted = remember(block, palette) { buildAnnotatedString {
        append(block.text)
        for (token in syntaxTokens(block.text, block.language)) {
            val ink = when (token.kind) {
                SyntaxKind.Keyword -> palette.Focus
                SyntaxKind.StringValue -> palette.DiffAddInk
                SyntaxKind.Number -> palette.Attention
                SyntaxKind.Comment -> palette.InkMuted
            }
            addStyle(SpanStyle(color = ink), token.start, token.end)
        }
    } }
    Column(
        Modifier.fillMaxWidth().clip(NoemaShapes.Card).background(NoemaColors.Surface)
            .border(NoemaSpacing.Hairline, NoemaColors.Hairline, NoemaShapes.Card),
    ) {
        androidx.compose.foundation.text.selection.DisableSelection {
            Row(
                Modifier.fillMaxWidth().heightIn(min = NoemaSpacing.TouchTarget)
                    .padding(start = NoemaSpacing.Medium, end = NoemaSpacing.ExtraSmall),
                horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconGlyph(NoemaIcon.Code, Modifier.size(16.dp))
                Text(block.language ?: labelContext.getString(R.string.label_code), Modifier.weight(1f), style = NoemaTypography.Hash, color = NoemaColors.InkMuted)
                if (onCopy != null && block.text.isNotEmpty()) {
                    ConversationIconButton(NoemaIcon.Clipboard, labelContext.getString(R.string.label_copy_code)) { onCopy(block.text) }
                }
            }
            HorizontalDivider(color = NoemaColors.Hairline)
            androidx.compose.foundation.layout.FlowRow(
                modifier = Modifier.padding(NoemaSpacing.Small),
                horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small),
                verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small),
            ) {
                dev.noema.design.NoemaAction(stringResource(if (wrap) R.string.no_wrap else R.string.wrap_code), { wrap = !wrap })
                if (turnId != null) dev.noema.design.NoemaAction(stringResource(R.string.save_workspace), { saving = true })
            }
        }
        Text(
            highlighted,
            Modifier.fillMaxWidth().then(if (wrap) Modifier else Modifier.horizontalScroll(horizontal)).padding(NoemaSpacing.Medium),
            color = NoemaColors.Ink,
            style = NoemaTypography.Code,
            softWrap = wrap,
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
