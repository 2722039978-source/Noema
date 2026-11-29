package dev.noema.cua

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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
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
    expanded: Boolean,
    confirmed: Boolean,
    status: OverlayStatus,
    availableHeight: Dp,
    onDrag: (Float, Float) -> Unit,
    onToggle: () -> Unit,
    onConfirm: () -> Unit,
    onAudit: () -> Unit,
    onStop: () -> Unit,
) {
    val outer = Modifier.fillMaxWidth()
        .heightIn(max = availableHeight)
        .shadow(NoemaSpacing.FloatingElevation, NoemaShapes.Pill)
        .clip(NoemaShapes.Pill)
        .background(NoemaColors.Canvas.copy(alpha = .96f))
        .border(NoemaSpacing.Hairline, Brush.horizontalGradient(listOf(
            NoemaColors.EffortStart.copy(alpha = .5f), NoemaColors.EffortEnd.copy(alpha = .5f),
        )), NoemaShapes.Pill)
    if (!expanded) {
        Row(
            outer.padding(horizontal = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier.size(NoemaSpacing.TouchTarget).overlayHandle(onDrag, onToggle).semantics {
                    role = Role.Button
                    contentDescription = "展开读屏悬浮窗"
                    onClick { onToggle(); true }
                },
                contentAlignment = Alignment.Center,
            ) { OverlayOrb() }
            OverlayStop(onStop)
        }
        return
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
                    .overlayHandle(onDrag).semantics { contentDescription = "拖动读屏悬浮窗" }
                    .padding(horizontal = NoemaSpacing.Small),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small),
            ) {
                OverlayOrb()
                Text(
                    if (confirmed) status.label else "确认控制窗",
                    style = NoemaTypography.Action,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    color = NoemaColors.Ink,
                )
            }
            OverlayStop(onStop)
        }
        Column(Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState())) {
            if (!confirmed) {
                TextButton(onClick = onConfirm, modifier = Modifier.heightIn(min = NoemaSpacing.TouchTarget)) {
                    Text("我已看到停止键", style = NoemaTypography.Action)
                }
            } else {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(onClick = onAudit, modifier = Modifier.weight(1f).heightIn(min = NoemaSpacing.TouchTarget)) {
                        Text("查看审计", style = NoemaTypography.Micro)
                    }
                    TextButton(onClick = onToggle, modifier = Modifier.weight(1f).heightIn(min = NoemaSpacing.TouchTarget)) {
                        Text("缩成光球", style = NoemaTypography.Micro)
                    }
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
private fun OverlayStop(onStop: () -> Unit) {
    Surface(
        onClick = onStop,
        color = NoemaColors.Danger,
        contentColor = NoemaColors.Canvas,
        shape = NoemaShapes.Pill,
        modifier = Modifier.sizeIn(minWidth = NoemaSpacing.TouchTarget, minHeight = NoemaSpacing.TouchTarget)
            .semantics { contentDescription = "立即停止读屏与操控" },
    ) {
        Box(Modifier.padding(horizontal = 7.dp), contentAlignment = Alignment.Center) {
            Text("停止", style = NoemaTypography.Action, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

private val OverlayStatus.label get() = when (this) {
    OverlayStatus.Observing -> "观察中"
    OverlayStatus.AwaitingApproval -> "等待确认"
    OverlayStatus.ExecutingStep -> "正在执行"
    OverlayStatus.Paused -> "已暂停"
}

private class OverlayPointer {
    var active = false
    var dragging = false
    var x = 0f
    var y = 0f
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun Modifier.overlayHandle(onDrag: (Float, Float) -> Unit, onTap: (() -> Unit)? = null): Modifier {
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
                if (pointer.active && !pointer.dragging) onTap?.invoke()
                pointer.active = false
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> pointer.active = false
        }
        true
    }
}
