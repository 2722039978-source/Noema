package dev.noema.app

import androidx.compose.ui.res.stringResource

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import dev.noema.agent.EffortTier
import dev.noema.agent.ReasoningEffort
import dev.noema.design.NoemaColors
import dev.noema.design.NoemaShapes
import dev.noema.design.NoemaSpacing
import dev.noema.design.NoemaTypography

/** Compose only while open as a child of the composer's layout. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun EffortPopover(
    effort: ReasoningEffort,
    modelLabel: String,
    effectiveLabel: String,
    onEffortChange: (ReasoningEffort) -> Unit,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    selectedProfileId: String? = null,
    modelChoices: List<ConversationModelChoice> = emptyList(),
    onSelectModel: (String) -> Unit = {},
) {
    val density = LocalDensity.current
    val viewport = LocalWindowInfo.current.containerSize
    val keyboard = WindowInsets.ime.getBottom(density)
    val viewportWidth = with(density) { viewport.width.toDp() }
    val viewportHeight = with(density) { (viewport.height - keyboard).coerceAtLeast(0).toDp() }
    val width = if (viewportWidth > 0.dp) {
        (viewportWidth - NoemaSpacing.Content * 2).coerceIn(1.dp, 360.dp)
    } else {
        288.dp
    }
    val maxHeight = if (viewport.height == 0) 360.dp
        else (viewportHeight - NoemaSpacing.Large).coerceAtLeast(NoemaSpacing.TouchTarget)
    val position = remember(density) {
        EffortPopupPosition(
            gap = with(density) { NoemaSpacing.Small.roundToPx() },
            margin = with(density) { NoemaSpacing.Content.roundToPx() },
        )
    }
    Popup(
        popupPositionProvider = position,
        onDismissRequest = onDismissRequest,
        properties = PopupProperties(focusable = true),
    ) {
        Surface(
            modifier = modifier.width(width).heightIn(max = maxHeight),
            shape = NoemaShapes.Floating,
            color = NoemaColors.Canvas,
            shadowElevation = NoemaSpacing.FloatingElevation,
            border = BorderStroke(NoemaSpacing.Hairline, NoemaColors.Hairline),
        ) {
            Column(
                Modifier.verticalScroll(rememberScrollState()).padding(NoemaSpacing.Content),
                verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                val percent = effort.percentLabel()
                var choosingModel by remember { mutableStateOf(false) }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small),
                ) {
                    NavIcon(NavShape.Bolt, Modifier.size(20.dp), color = NoemaColors.EffortMid)
                    Text(
                        "${stringResource(effort.tier.labelResource())} · $percent",
                        style = NoemaTypography.Title,
                        color = NoemaColors.EffortMid,
                    )
                }
                if (modelChoices.isEmpty()) {
                    Text(modelLabel, style = NoemaTypography.BodySmall, color = NoemaColors.Ink)
                } else {
                    TextButton(
                        onClick = { choosingModel = !choosingModel },
                        modifier = Modifier.heightIn(min = NoemaSpacing.TouchTarget),
                    ) { Text(modelLabel, style = NoemaTypography.Action) }
                    if (choosingModel) {
                        Surface(Modifier.fillMaxWidth(), color = NoemaColors.Surface, shape = NoemaShapes.Control) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                modelChoices.forEach { choice ->
                                    TextButton(
                                        onClick = {
                                            choosingModel = false
                                            onSelectModel(choice.profileId)
                                        },
                                        modifier = Modifier.fillMaxWidth().heightIn(min = NoemaSpacing.TouchTarget)
                                            .semantics { selected = choice.profileId == selectedProfileId },
                                    ) { Text(choice.title, style = NoemaTypography.BodySmall) }
                                }
                            }
                        }
                    }
                }
                Text(effectiveLabel, style = NoemaTypography.Micro, color = NoemaColors.InkMuted)
                EffortSlider(effort, percent, compact, onEffortChange)
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    maxItemsInEachRow = EffortTier.entries.size,
                ) {
                    EffortTier.entries.forEach { tier ->
                        TextButton(
                            onClick = { onEffortChange(ReasoningEffort(tier.anchor)) },
                            modifier = Modifier.heightIn(min = NoemaSpacing.TouchTarget)
                                .semantics { selected = tier == effort.tier },
                        ) {
                            Text(
                                stringResource(tier.labelResource()),
                                style = if (tier == effort.tier) NoemaTypography.Action else NoemaTypography.Micro,
                                color = if (tier == effort.tier) NoemaColors.Focus else NoemaColors.InkMuted,
                            )
                        }
                    }
                }
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small, Alignment.CenterHorizontally),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    Surface(shape = NoemaShapes.Pill, color = NoemaColors.Surface) {
                        Text(
                            stringResource(R.string.ui_select_reasoning_effort),
                            Modifier.padding(horizontal = NoemaSpacing.Medium, vertical = NoemaSpacing.Small),
                            style = NoemaTypography.Micro,
                            color = NoemaColors.InkMuted,
                        )
                    }
                    TextButton(
                        onClick = { onEffortChange(ReasoningEffort()) },
                        modifier = Modifier.heightIn(min = NoemaSpacing.TouchTarget),
                    ) { Text(stringResource(R.string.ui_reset), style = NoemaTypography.Action) }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun EffortSlider(
    effort: ReasoningEffort,
    percent: String,
    compact: Boolean,
    onEffortChange: (ReasoningEffort) -> Unit,
) {
    val sliderDescription = stringResource(R.string.effort_slider)
    val tierDescription = stringResource(effort.tier.labelResource())
    val interactions = remember { MutableInteractionSource() }
    val focused by interactions.collectIsFocusedAsState()
    val frameTime = rememberStardustFrameTime()
    Slider(
        value = effort.value,
        onValueChange = { onEffortChange(ReasoningEffort(it)) },
        modifier = Modifier.fillMaxWidth().heightIn(min = NoemaSpacing.TouchTarget).semantics {
            contentDescription = sliderDescription
            stateDescription = "$tierDescription · $percent"
        },
        interactionSource = interactions,
        steps = 0,
        thumb = {
            Surface(
                modifier = Modifier.size(20.dp),
                shape = CircleShape,
                color = Color.White,
                shadowElevation = 2.dp,
                border = BorderStroke(
                    if (focused) NoemaSpacing.FocusStroke else NoemaSpacing.Hairline,
                    if (focused) NoemaColors.Focus else NoemaColors.Hairline,
                ),
            ) { Box(Modifier.size(20.dp)) }
        },
        track = { state ->
            StardustTrack(
                progress = { state.value },
                frameTime = frameTime,
                height = if (compact) NoemaSpacing.CompactEffortRail else NoemaSpacing.EffortRail,
            )
        },
    )
}

private class EffortPopupPosition(private val gap: Int, private val margin: Int) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val maxX = (windowSize.width - popupContentSize.width).coerceAtLeast(0)
        val minX = minOf(margin, maxX / 2)
        val x = (anchorBounds.center.x - popupContentSize.width / 2).coerceIn(minX, maxX - minX)
        val maxY = (windowSize.height - popupContentSize.height).coerceAtLeast(0)
        val y = (anchorBounds.top - gap - popupContentSize.height).coerceIn(0, maxY)
        return IntOffset(x, y)
    }
}

private fun ReasoningEffort.percentLabel(): String {
    val decimal = permille % 10
    return if (decimal == 0) "${permille / 10}%" else "${permille / 10}.$decimal%"
}

internal fun EffortTier.labelResource(): Int = when (this) {
    EffortTier.Light -> R.string.effort_light
    EffortTier.Standard -> R.string.effort_standard
    EffortTier.High -> R.string.effort_high
    EffortTier.Ultra -> R.string.effort_ultra
}
