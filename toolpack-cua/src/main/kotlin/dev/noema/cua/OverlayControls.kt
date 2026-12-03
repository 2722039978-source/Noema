package dev.noema.cua

import android.content.res.Resources
import android.view.MotionEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.noema.design.NoemaColors
import dev.noema.design.NoemaShapes
import dev.noema.design.NoemaSpacing
import dev.noema.design.NoemaTypography
import kotlin.math.abs

@Composable
internal fun OverlayControls(
    resources: Resources,
    confirmed: Boolean,
    status: OverlayStatus,
    stepLabel: CuaOverlayText?,
    availableHeight: Dp,
    onDrag: (Float, Float) -> Unit,
    onConfirm: () -> Unit,
    onReturn: () -> Unit,
    onStop: () -> Unit,
    review: CuaOverlayReview?,
    paused: Boolean,
    stepNumber: Int,
    collapsed: Boolean,
    onReview: (String, Boolean) -> Unit,
    onPause: (Boolean) -> Unit,
    onToggle: () -> Unit,
) {
    val step = stepLabel?.resolve(resources) ?: resources.getString(status.label)
    val header = when {
        !confirmed -> resources.getString(R.string.cua_overlay_confirm_controls)
        stepNumber > 0 -> resources.getString(R.string.cua_overlay_progress, stepNumber, step)
        else -> step
    }
    Column(
        Modifier.fillMaxWidth()
            .heightIn(max = availableHeight)
            .shadow(NoemaSpacing.FloatingElevation, NoemaShapes.Floating)
            .clip(NoemaShapes.Floating)
            .background(Brush.linearGradient(listOf(
                NoemaColors.Canvas.copy(alpha = .98f), NoemaColors.Surface.copy(alpha = .96f),
            )))
            .border(NoemaSpacing.Hairline, Brush.horizontalGradient(listOf(
                NoemaColors.EffortStart.copy(alpha = .5f), NoemaColors.EffortEnd.copy(alpha = .55f),
            )), NoemaShapes.Floating)
            .padding(horizontal = 4.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                Modifier.weight(1f).heightIn(min = NoemaSpacing.TouchTarget)
                    .overlayHandle(onDrag).semantics { contentDescription = resources.getString(R.string.cua_overlay_drag) }
                    .padding(horizontal = NoemaSpacing.Small),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small),
            ) {
                OverlayOrb()
                Text(
                    header,
                    style = NoemaTypography.Action,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    color = NoemaColors.Ink,
                )
            }
            OverlayStop(resources, onStop)
        }
        Column(Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState())) {
            if (!confirmed) {
                TextButton(onClick = onConfirm, modifier = Modifier.heightIn(min = NoemaSpacing.TouchTarget)) {
                    Text(resources.getString(R.string.cua_overlay_seen_stop), style = NoemaTypography.Action)
                }
            } else if (review != null) {
                Text(review.packageName, style = NoemaTypography.Action)
                Text(resources.getString(R.string.cua_overlay_review_action, review.actionLabel.resolve(resources), review.entityLabel), style = NoemaTypography.Action)
                PhysicalOverlayButton(resources.getString(R.string.cua_overlay_approve_step), review.id) { accepted -> onReview(review.id, accepted) }
                Row {
                    TextButton(onClick = { onReview(review.id, false) }) { Text(resources.getString(R.string.cua_overlay_deny)) }
                    TextButton(onClick = { onPause(true) }) { Text(resources.getString(R.string.cua_overlay_pause)) }
                }
            } else if (collapsed) {
                TextButton(onClick = onToggle) { Text(resources.getString(R.string.cua_overlay_expand)) }
            } else {
                Row {
                    if ((status == OverlayStatus.Observing || status == OverlayStatus.ExecutingStep) && !paused) {
                        TextButton(onClick = { onPause(true) }) { Text(resources.getString(R.string.cua_overlay_pause)) }
                    }
                    TextButton(onClick = onToggle) { Text(resources.getString(R.string.cua_overlay_collapse)) }
                }
                if (paused) PhysicalOverlayButton(resources.getString(R.string.cua_overlay_resume), "resume", requirePartialFlag = false) { if (it) onPause(false) }
                TextButton(onClick = onReturn, modifier = Modifier.heightIn(min = NoemaSpacing.TouchTarget)) {
                    Text(resources.getString(R.string.cua_overlay_return), style = NoemaTypography.Action)
                }
            }
        }
    }
}

@Composable
private fun OverlayOrb() {
    Box(
        Modifier.size(20.dp).clip(CircleShape).background(
            Brush.radialGradient(listOf(NoemaColors.Canvas, NoemaColors.EffortMid, NoemaColors.EffortStart)),
        ),
    )
}

@Composable
private fun OverlayStop(resources: Resources, onStop: () -> Unit) {
    Surface(
        onClick = onStop,
        color = NoemaColors.Danger,
        contentColor = NoemaColors.Canvas,
        shape = NoemaShapes.Pill,
        modifier = Modifier.sizeIn(minWidth = NoemaSpacing.TouchTarget, minHeight = NoemaSpacing.TouchTarget)
            .semantics { contentDescription = resources.getString(R.string.cua_overlay_stop_description) },
    ) {
        Box(Modifier.padding(horizontal = 7.dp), contentAlignment = Alignment.Center) {
            Text(resources.getString(R.string.cua_overlay_stop), style = NoemaTypography.Action, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

private val OverlayStatus.label get() = when (this) {
    OverlayStatus.Observing -> R.string.cua_overlay_observing
    OverlayStatus.HandedOff -> R.string.cua_overlay_handed_off
    OverlayStatus.Completed -> R.string.cua_overlay_completed
    OverlayStatus.ExecutingStep -> R.string.cua_overlay_executing
    OverlayStatus.Paused -> R.string.cua_overlay_paused
}

private class OverlayPointer {
    var active = false
    var dragging = false
    var x = 0f
    var y = 0f
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun Modifier.overlayHandle(onDrag: (Float, Float) -> Unit): Modifier {
    val pointer = remember { OverlayPointer() }
    val slop = LocalViewConfiguration.current.touchSlop
    return pointerInteropFilter { event ->
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pointer.active = true
                pointer.dragging = false
                pointer.x = event.rawX
                pointer.y = event.rawY
            }
            MotionEvent.ACTION_MOVE -> if (pointer.active && event.pointerCount == 1) {
                val dx = event.rawX - pointer.x
                val dy = event.rawY - pointer.y
                if (pointer.dragging || abs(dx) > slop || abs(dy) > slop) {
                    pointer.dragging = true
                    pointer.x = event.rawX
                    pointer.y = event.rawY
                    onDrag(dx, dy)
                }
            }
            MotionEvent.ACTION_UP -> {
                pointer.active = false
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> pointer.active = false
        }
        true
    }
}
