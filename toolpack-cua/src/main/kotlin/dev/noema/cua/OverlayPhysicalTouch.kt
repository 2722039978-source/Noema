package dev.noema.cua

import android.os.Build
import android.view.Gravity
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.TextView
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import dev.noema.design.NoemaSpacing
import kotlin.math.abs

internal class OverlayPressGuard(private val slop: Float) {
    private var device = -1
    private var pointer = -1
    private var x = 0f
    private var y = 0f
    private var downAt = 0L

    fun down(device: Int, pointer: Int, x: Float, y: Float, time: Long, trusted: Boolean) {
        reset()
        if (!trusted || device <= 0 || pointer < 0 || !x.isFinite() || !y.isFinite()) return
        this.device = device
        this.pointer = pointer
        this.x = x
        this.y = y
        downAt = time
    }

    fun covers(device: Int, pointer: Int, x: Float, y: Float, time: Long, trusted: Boolean) =
        trusted && this.device > 0 && this.device == device && this.pointer == pointer &&
            time - downAt in 0..1500 && abs(x - this.x) <= slop && abs(y - this.y) <= slop

    fun up(device: Int, pointer: Int, x: Float, y: Float, time: Long, trusted: Boolean): Boolean =
        covers(device, pointer, x, y, time, trusted).also { reset() }

    fun reset() {
        device = -1
        pointer = -1
    }
}

/** Approval has no click listener, keyboard shortcut or accessibility ACTION_CLICK. */
@Composable
internal fun PhysicalOverlayButton(label: String, identity: String, requirePartialFlag: Boolean = true, onResult: (Boolean) -> Unit) {
    val latest = rememberUpdatedState(onResult)
    key(identity, label) {
        AndroidView(modifier = Modifier.fillMaxWidth().heightIn(min = NoemaSpacing.TouchTarget), factory = { context ->
            TextView(context).apply {
                text = label
                gravity = Gravity.CENTER
                setTextColor(android.graphics.Color.rgb(53, 74, 155))
                isClickable = false
                isFocusable = false
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                val guard = OverlayPressGuard(ViewConfiguration.get(context).scaledTouchSlop.toFloat())
                setOnTouchListener { view, event ->
                    val clear = event.flags and MotionEvent.FLAG_WINDOW_IS_OBSCURED == 0 &&
                        (if (Build.VERSION.SDK_INT >= 29) event.flags and MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED == 0
                        else !requirePartialFlag)
                    val trusted = clear && view.isShown && view.isAttachedToWindow && view.windowVisibility == View.VISIBLE &&
                        event.pointerCount == 1 && event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN) &&
                        event.getToolType(0) == MotionEvent.TOOL_TYPE_FINGER &&
                        event.device?.let { !it.isVirtual && it.supportsSource(InputDevice.SOURCE_TOUCHSCREEN) } == true &&
                        event.x >= 0 && event.y >= 0 && event.x < view.width && event.y < view.height
                    val id = event.getPointerId(0)
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            guard.down(event.deviceId, id, event.x, event.y, event.eventTime, trusted)
                            if (!trusted) latest.value(false)
                        }
                        MotionEvent.ACTION_MOVE -> if (!guard.covers(event.deviceId, id, event.x, event.y, event.eventTime, trusted)) {
                            guard.reset()
                            latest.value(false)
                        }
                        MotionEvent.ACTION_UP -> latest.value(guard.up(event.deviceId, id, event.x, event.y, event.eventTime, trusted))
                        else -> { guard.reset(); latest.value(false) }
                    }
                    true
                }
            }
        })
    }
}
