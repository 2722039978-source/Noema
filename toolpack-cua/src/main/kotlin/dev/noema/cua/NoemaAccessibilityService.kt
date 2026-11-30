package dev.noema.cua

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.view.Display
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

/** Android nodes and framework dispatch stay on the service's main thread. */
class NoemaAccessibilityService : AccessibilityService() {
    override fun onServiceConnected() = CuaRuntime.onServiceConnected(this)

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, AccessibilityEvent.TYPE_WINDOWS_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, AccessibilityEvent.TYPE_VIEW_SCROLLED,
            AccessibilityEvent.TYPE_VIEW_FOCUSED, AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED ->
                CuaRuntime.onWindowEvent(this, event)
        }
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN && event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            CuaRuntime.onVolumeKey(this)
        }
        return false
    }

    override fun onInterrupt() = CuaRuntime.onServiceDisconnected(this)

    override fun onUnbind(intent: Intent?): Boolean {
        CuaRuntime.onServiceDisconnected(this)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        CuaRuntime.onServiceDisconnected(this)
        super.onDestroy()
    }

    internal fun <T> withCurrentWindow(packageName: String, expectedId: Int? = null, use: (LocalWindow) -> T): T? {
        val all = windows
        try {
            val apps = all.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            val focused = apps.singleOrNull { it.isFocused }
            val active = focused ?: apps.singleOrNull { it.isActive }
                ?: apps.maxByOrNull { it.layer }?.takeIf {
                    all.any { item -> item.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD && (item.isActive || item.isFocused) }
                } ?: return null
            if (expectedId != null && expectedId != active.id) return null
            val display = if (Build.VERSION.SDK_INT >= 33) active.displayId else Display.DEFAULT_DISPLAY
            if (display != Display.DEFAULT_DISPLAY) return null
            val root = active.root ?: return null
            try {
                if (root.packageName?.toString() != packageName || root.windowId != active.id || !root.isVisibleToUser) return null
                val bounds = Rect().also(active::getBoundsInScreen)
                if (bounds.isEmpty) return null
                val coverage = higherWindowCoverage(all, active, bounds) ?: return null
                return use(LocalWindow(root, packageName, active.id, display, bounds,
                    coverage.isEmpty(), coverage))
            } finally {
                root.release()
            }
        } finally {
            all.forEach { it.release() }
        }
    }

    private fun higherWindowCoverage(
        windows: List<AccessibilityWindowInfo>, active: AccessibilityWindowInfo, app: Rect,
    ): List<NodeBounds>? {
        val coverage = mutableListOf<NodeBounds>()
        for (window in windows) {
            if (window.id == active.id || window.layer <= active.layer) continue
            if (Build.VERSION.SDK_INT >= 33 && window.displayId != active.displayId) continue
            val rectangle = Rect().also(window::getBoundsInScreen)
            val keyboard = window.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD
            if (!keyboard && window.isFocused) return null
            if (!Rect.intersects(app, rectangle)) continue
            if (knownControlOverlay(window)) continue
            val systemEdge = window.type == AccessibilityWindowInfo.TYPE_SYSTEM &&
                ((rectangle.height() <= app.height() / 6 && (rectangle.top <= app.top || rectangle.bottom >= app.bottom)) ||
                    (rectangle.width() <= app.width() / 6 && (rectangle.left <= app.left || rectangle.right >= app.right)))
            if (!keyboard && !systemEdge) return null
            rectangle.toNodeBounds()?.let(coverage::add)
        }
        return coverage
    }

    private fun knownControlOverlay(window: AccessibilityWindowInfo): Boolean {
        if (window.isFocused || (window.type != AccessibilityWindowInfo.TYPE_SYSTEM &&
                window.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY)) return false
        val root = window.root ?: return false
        try {
            return root.packageName?.toString() == packageName && root.windowId == window.id
        } finally {
            root.release()
        }
    }

    @Suppress("DEPRECATION")
    internal fun canUseGestureCoordinates(): Boolean =
        getSystemService(AccessibilityManager::class.java)?.isTouchExplorationEnabled == false &&
            runCatching {
                if (Build.VERSION.SDK_INT >= 33) {
                    val config = magnificationController.magnificationConfig
                    config != null && config.scale == 1f && (Build.VERSION.SDK_INT < 34 || !config.isActivated)
                } else magnificationController.scale == 1f
            }.getOrDefault(false)

    internal fun sendGesture(plan: CuaGesturePlan, finished: (Boolean) -> Unit): Boolean {
        if (!canUseGestureCoordinates()) return false
        val path = Path().apply {
            moveTo(plan.start.x.toFloat(), plan.start.y.toFloat())
            if (plan.end != plan.start) lineTo(plan.end.x.toFloat(), plan.end.y.toFloat())
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, if (plan.start == plan.end) 60L else 260L)
        return dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription) = finished(true)
            override fun onCancelled(gestureDescription: GestureDescription) = finished(false)
        }, null)
    }

    internal fun sendSystemAction(action: CuaSystemAction): Boolean = performGlobalAction(when (action) {
        CuaSystemAction.Back -> GLOBAL_ACTION_BACK
        CuaSystemAction.Home -> GLOBAL_ACTION_HOME
    })
}

internal fun Rect.toNodeBounds(): NodeBounds? = if (isEmpty) null else NodeBounds(left, top, right, bottom)

@Suppress("DEPRECATION")
internal fun AccessibilityNodeInfo.release() { if (Build.VERSION.SDK_INT < 33) recycle() }

@Suppress("DEPRECATION")
private fun AccessibilityWindowInfo.release() { if (Build.VERSION.SDK_INT < 33) recycle() }
