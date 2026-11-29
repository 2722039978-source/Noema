package dev.noema.cua

import android.app.KeyguardManager
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import androidx.annotation.MainThread
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import dev.noema.design.NoemaTheme
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.roundToInt

/** A small, independently owned system window. Only local callbacks can confirm or stop it. */
class CuaOverlayController(
    context: Context,
    private val stop: (StopReason) -> Unit,
    private val confirmVisible: (String) -> Unit,
    private val openAudit: (String) -> Unit,
) : CuaOverlayControl {
    private class OverlaySession(val id: String, val displayId: Int) {
        var position = OverlayPosition(.96f, .72f)
        var expanded by mutableStateOf(true)
        var confirmed by mutableStateOf(false)
        var status by mutableStateOf(OverlayStatus.Paused)
        var hiddenForApproval: String? = null
    }

    private class Mounted(
        val display: Display, val manager: WindowManager, val view: ComposeView, val owner: OverlayOwner,
        val params: WindowManager.LayoutParams, val density: Float,
    ) {
        var availableHeight by mutableStateOf(200.dp)
    }

    private val app = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())
    private val displays = app.getSystemService(DisplayManager::class.java)
    private val mutableState = MutableStateFlow<FloatingOverlayState>(FloatingOverlayState.Hidden)
    val state: StateFlow<FloatingOverlayState> = mutableState.asStateFlow()
    private var session: OverlaySession? = null
    private var mounted: Mounted? = null
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) {
            val active = session ?: return
            if (active.displayId == displayId) stopFromWindow(active, StopReason.PermissionLost)
        }
        override fun onDisplayChanged(displayId: Int) {
            val active = session ?: return
            val window = mounted ?: return
            if (active.displayId == displayId) placeAfterAttach(active, window)
        }
    }

    @MainThread
    fun show(sessionId: String, displayId: Int): Boolean {
        requireMain()
        if (sessionId.isBlank() || !canMount()) return false
        val current = session
        if (current != null) return current.id == sessionId && current.hiddenForApproval == null && mounted != null
        val next = OverlaySession(sessionId, displayId)
        session = next
        if (!attach(next)) {
            session = null
            return false
        }
        publish(next)
        return true
    }

    @MainThread
    fun hasConfirmedSurface(sessionId: String): Boolean {
        if (Looper.myLooper() != Looper.getMainLooper()) return false
        val active = session?.takeIf { it.id == sessionId } ?: return false
        return active.confirmed && attachedSurface(active)
    }

    override fun ready(sessionId: String): Boolean = hasConfirmedSurface(sessionId)

    @MainThread
    fun setStatus(sessionId: String, status: OverlayStatus) {
        requireMain()
        val active = session?.takeIf { it.id == sessionId } ?: return
        active.status = status
        publish(active)
    }

    @MainThread
    override fun hideForApproval(sessionId: String, approvalId: String): Boolean {
        requireMain()
        val active = session?.takeIf { it.id == sessionId && it.hiddenForApproval == null } ?: return false
        if (approvalId.isBlank() || !hasConfirmedSurface(sessionId)) return false
        active.hiddenForApproval = approvalId
        detach()
        publish(active)
        return true
    }

    @MainThread
    fun resumeAfterApproval(sessionId: String, approvalId: String): Boolean {
        requireMain()
        val active = session?.takeIf { it.id == sessionId && it.hiddenForApproval == approvalId } ?: return false
        if (!canMount() || !attach(active)) return false
        active.hiddenForApproval = null
        publish(active)
        return true
    }

    override fun restoreAfterApproval(sessionId: String, approvalId: String): Boolean =
        resumeAfterApproval(sessionId, approvalId)

    override fun stop(sessionId: String) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post { stop(sessionId) }
            return
        }
        if (session?.id == sessionId) dismiss()
    }

    @MainThread
    fun dismiss() {
        requireMain()
        session = null
        detach()
        mutableState.value = FloatingOverlayState.Hidden
    }

    private fun attachedSurface(active: OverlaySession): Boolean {
        val window = mounted ?: return false
        return session === active && active.hiddenForApproval == null && canMount() &&
            window.view.isAttachedToWindow && window.view.isShown && window.view.windowVisibility == View.VISIBLE &&
            window.view.width > 0 && window.view.height > 0
    }

    private fun confirm(active: OverlaySession) {
        if (active.confirmed || !attachedSurface(active)) return
        active.confirmed = true
        confirmVisible(active.id)
        if (session === active) publish(active)
    }

    private fun toggle(active: OverlaySession) {
        val window = mounted ?: return
        if (session !== active || !active.confirmed) return
        active.expanded = !active.expanded
        placeAfterAttach(active, window)
        publish(active)
    }

    private fun drag(active: OverlaySession, dx: Float, dy: Float) {
        val window = mounted ?: return
        if (session !== active || !dx.isFinite() || !dy.isFinite()) return
        val area = usableScreen(window) ?: return
        val width = window.view.width.takeIf { it > 0 } ?: window.params.width
        active.position = OverlayGeometry(area, width, window.view.height).move(active.position, dx, dy)
        placeAfterAttach(active, window)
        publish(active)
    }

    private fun attach(active: OverlaySession): Boolean {
        val displayManager = displays ?: return false
        val display = displayManager.getDisplay(active.displayId)?.takeIf { it.isValid } ?: return false
        val windowType = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        val context = try {
            val displayContext = app.createDisplayContext(display)
            if (Build.VERSION.SDK_INT >= 30) displayContext.createWindowContext(windowType, null) else displayContext
        } catch (_: RuntimeException) {
            return false
        }
        val manager = context.getSystemService(WindowManager::class.java) ?: return false
        val view = ComposeView(context)
        val density = context.resources.displayMetrics.density
        val owner = OverlayOwner()
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT, windowType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_SECURE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            setTitle("Noema 读屏与操控")
            if (Build.VERSION.SDK_INT >= 30) {
                setFitInsetsTypes(0)
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
        }
        val next = Mounted(display, manager, view, owner, params, density)
        if (!positionLayout(active, next)) return false
        mounted = next
        try {
            owner.install(view)
            view.setContent {
                NoemaTheme {
                    OverlayControls(
                        expanded = active.expanded,
                        confirmed = active.confirmed,
                        status = active.status,
                        availableHeight = next.availableHeight,
                        onDrag = { dx, dy -> drag(active, dx, dy) },
                        onToggle = { toggle(active) },
                        onConfirm = { confirm(active) },
                        onAudit = { if (session === active) openAudit(active.id) },
                        onStop = { stopFromWindow(active, StopReason.User) },
                    )
                }
            }
            view.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
                if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) {
                    view.post { placeAfterAttach(active, next) }
                }
            }
            view.setOnApplyWindowInsetsListener { _, insets ->
                view.post { placeAfterAttach(active, next) }
                insets
            }
            view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = Unit
                override fun onViewDetachedFromWindow(v: View) {
                    if (mounted === next && session === active) {
                        stopFromWindow(active, StopReason.PermissionLost)
                    }
                }
            })
            displayManager.registerDisplayListener(displayListener, handler)
            manager.addView(view, params)
            return true
        } catch (_: RuntimeException) {
            detach()
            return false
        }
    }

    private fun placeAfterAttach(active: OverlaySession, window: Mounted) {
        if (session !== active || mounted !== window || !window.view.isAttachedToWindow) return
        if (!canMount()) {
            stopFromWindow(active, currentPermissionFailure())
            return
        }
        val before = Triple(window.params.width, window.params.x, window.params.y)
        if (!positionLayout(active, window)) {
            stopFromWindow(active, StopReason.PermissionLost)
            return
        }
        val after = Triple(window.params.width, window.params.x, window.params.y)
        if (after != before) {
            try {
                window.manager.updateViewLayout(window.view, window.params)
            } catch (_: RuntimeException) {
                stopFromWindow(active, StopReason.PermissionLost)
            }
        }
    }

    private fun positionLayout(active: OverlaySession, window: Mounted): Boolean {
        val area = usableScreen(window) ?: return false
        val desiredWidth = (if (active.expanded) 280 else 128) * window.density
        val minHeight = (48 * window.density).roundToInt()
        if (area.width < (112 * window.density).roundToInt() || area.height < minHeight) return false
        window.availableHeight = (area.height / window.density).dp
        val width = desiredWidth.roundToInt().coerceAtMost(area.width)
        val desiredHeight = if (active.expanded) (140 * window.density).roundToInt() else minHeight
        val height = (window.view.height.takeIf { it > 0 } ?: desiredHeight).coerceAtMost(area.height)
        val point = OverlayGeometry(area, width, height).place(active.position)
        window.params.width = width
        window.params.x = point.x
        window.params.y = point.y
        return true
    }

    private fun usableScreen(window: Mounted): OverlayScreenRect? = try {
        val report = if (Build.VERSION.SDK_INT >= 30) {
            val metrics = window.manager.currentWindowMetrics
            val all = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.mandatorySystemGestures(),
            )
            Rect(all.left, all.top, metrics.bounds.width() - all.right, metrics.bounds.height() - all.bottom)
        } else {
            legacyBounds(window)
        }
        val gap = (6 * window.density).roundToInt()
        OverlayScreenRect(report.left + gap, report.top + gap, report.right - gap, report.bottom - gap)
    } catch (_: RuntimeException) {
        null
    }

    @Suppress("DEPRECATION")
    private fun legacyBounds(window: Mounted): Rect {
        val real = Point().also(window.display::getRealSize)
        val insets = window.view.rootWindowInsets
        if (insets == null) {
            val visible = Point().also(window.display::getSize)
            return Rect(0, (24 * window.density).roundToInt(), visible.x, visible.y)
        }
        val cutout = if (Build.VERSION.SDK_INT >= 28) insets.displayCutout else null
        return Rect(
            maxOf(insets.systemWindowInsetLeft, cutout?.safeInsetLeft ?: 0),
            maxOf(insets.systemWindowInsetTop, cutout?.safeInsetTop ?: 0),
            real.x - maxOf(insets.systemWindowInsetRight, cutout?.safeInsetRight ?: 0),
            real.y - maxOf(insets.systemWindowInsetBottom, cutout?.safeInsetBottom ?: 0),
        )
    }

    private fun detach() {
        val current = mounted ?: return
        mounted = null
        displays?.unregisterDisplayListener(displayListener)
        current.view.setOnApplyWindowInsetsListener(null)
        try {
            current.manager.removeViewImmediate(current.view)
        } catch (_: RuntimeException) {
            // The system may already have removed a revoked window.
        } finally {
            current.owner.destroy(current.view)
        }
    }

    private fun stopFromWindow(active: OverlaySession, reason: StopReason) {
        if (session !== active) return
        try {
            stop.invoke(reason)
        } finally {
            if (session === active) dismiss()
            if (session == null) mutableState.value = FloatingOverlayState.Stopped(active.id, reason)
        }
    }

    private fun publish(active: OverlaySession) {
        mutableState.value = active.hiddenForApproval?.let { FloatingOverlayState.HiddenForApproval(active.id, it) }
            ?: if (active.expanded) FloatingOverlayState.Expanded(active.id, active.position, active.status)
            else FloatingOverlayState.Collapsed(active.id, active.position)
    }

    private fun canMount(): Boolean = Settings.canDrawOverlays(app) && !locked()

    private fun locked(): Boolean = app.getSystemService(KeyguardManager::class.java)
        ?.let { it.isDeviceLocked || it.isKeyguardLocked } != false

    private fun currentPermissionFailure(): StopReason = if (locked()) StopReason.Locked else StopReason.PermissionLost

    private fun requireMain() = check(Looper.myLooper() == Looper.getMainLooper())
}
