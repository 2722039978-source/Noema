package dev.noema.cua

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.graphics.Point
import android.graphics.Rect
import android.graphics.Region
import android.graphics.RegionIterator
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.Display
import android.view.KeyEvent
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.annotation.RequiresApi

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

    internal fun <T> withCurrentWindow(
        target: String, expectedId: Int? = null, forScreenshot: Boolean = false,
        onManual: () -> Unit = {}, use: (LocalWindow) -> T,
    ): T? {
        if (!CuaTargetPackagePolicy.allows(packageName, target)) {
            onManual()
            return null
        }
        val displays = getSystemService(DisplayManager::class.java) ?: return null
        val display = displays.getDisplay(Display.DEFAULT_DISPLAY)?.takeIf { it.isValid } ?: return null
        val screen = display.realBounds()
        val all = windows
        val roots = mutableMapOf<Int, AccessibilityNodeInfo?>()
        var activeRoot: AccessibilityNodeInfo? = null

        fun rootOf(window: AccessibilityWindowInfo): AccessibilityNodeInfo? {
            if (window.id !in roots) {
                roots[window.id] = if (Build.VERSION.SDK_INT >= 33) window.getRoot(0) else window.root
            }
            return roots[window.id]
        }

        try {
            val facts = all.map { window ->
                val kind = window.kind()
                val root = if (kind == CuaWindowKind.Application) rootOf(window) else null
                CuaWindowFacts(window.id, window.layer, kind, window.isFocused,
                    root?.takeIf { it.windowId == window.id }?.packageName?.toString(), root?.isVisibleToUser == true)
            }
            val selection = selectCuaWindow(facts, target)
            val selected = when (selection) {
                CuaWindowSelection.Manual -> {
                    onManual()
                    return null
                }
                CuaWindowSelection.TargetNotVisible -> return null
                is CuaWindowSelection.Target -> all.firstOrNull { it.id == selection.id }
                CuaWindowSelection.ActiveRootFallback -> {
                    val fallback = if (Build.VERSION.SDK_INT >= 33) getRootInActiveWindow(0) else rootInActiveWindow
                    activeRoot = fallback ?: return null
                    val owner = fallback.packageName?.toString()
                    if (owner != target) {
                        if (owner != null && CuaTargetPackagePolicy.requiresManual(owner)) onManual()
                        return null
                    }
                    val known = all.firstOrNull { it.id == fallback.windowId }
                    val verification = known ?: fallback.window
                    try {
                        val displayId = if (verification != null && Build.VERSION.SDK_INT >= 30) verification.displayId else null
                        if (!provesWindowSource(Build.VERSION.SDK_INT, fallback.windowId, verification?.id,
                                verification?.kind() == CuaWindowKind.Application, displayId,
                                displays.displays.any { it.displayId != Display.DEFAULT_DISPLAY })) {
                            onManual()
                            return null
                        }
                    } finally {
                        if (verification !== known) verification?.release()
                    }
                    if (facts.any { it.focused && it.kind == CuaWindowKind.Application && it.id != fallback.windowId }) return null
                    known
                }
            }
            if (selected != null && Build.VERSION.SDK_INT >= 30 && selected.displayId != Display.DEFAULT_DISPLAY) {
                onManual()
                return null
            }
            val root = activeRoot ?: selected?.let(::rootOf) ?: return null
            if ((expectedId != null && root.windowId != expectedId) || (selected != null && root.windowId != selected.id) ||
                !root.refresh() || root.packageName?.toString() != target || !root.isVisibleToUser
            ) return null
            val bounds = Rect()
            if (selected != null) selected.getBoundsInScreen(bounds) else root.getBoundsInScreen(bounds)
            if (!bounds.intersect(screen)) return null
            val higher = all.filter { window ->
                window.id != root.windowId &&
                    (window.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD || selected == null || window.layer > selected.layer)
            }
            val overlaps = higher.mapNotNull { window ->
                val rect = Rect().also(window::getBoundsInScreen)
                rect.takeIf { it.intersect(bounds) }?.toNodeBounds()?.let { window to it }
            }
            val unobscured = selected != null && overlaps.none { (window, _) ->
                window.kind() == CuaWindowKind.Keyboard ||
                    window.kind() == CuaWindowKind.Application || rootOf(window)?.packageName?.toString() != packageName
            }
            val coordinateWindowProven = selected != null && higher.none { Rect().also(it::getBoundsInScreen).isEmpty }
            val viewport = if (forScreenshot && Build.VERSION.SDK_INT >= 30 && selected != null &&
                canUseGestureCoordinates() && coordinateWindowProven
            ) screenshotViewport(display, screen, bounds, selected, all, facts, target) else emptyList()
            val coverage = overlaps.map { it.second }
            return use(LocalWindow(root, target, root.windowId, Display.DEFAULT_DISPLAY, bounds, unobscured,
                coverage, screen.toNodeBounds(), viewport, display.rotation, coverage,
                coordinateWindowProven && canAccountForHiddenSensitivity(Build.VERSION.SDK_INT,
                    Build.VERSION.SDK_INT >= 34 && serviceInfo?.isAccessibilityTool == true)))
        } finally {
            val fallback = activeRoot
            if (fallback != null && roots.values.none { it === fallback }) fallback.release()
            roots.values.filterNotNull().forEach { it.release() }
            all.forEach { it.release() }
        }
    }

    @RequiresApi(30)
    private fun screenshotViewport(
        display: Display, screen: Rect, windowBounds: Rect, selected: AccessibilityWindowInfo,
        all: List<AccessibilityWindowInfo>, facts: List<CuaWindowFacts>, target: String,
    ): List<NodeBounds> = runCatching {
        val displayContext = createDisplayContext(display)
            .createWindowContext(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, null)
        val metrics = displayContext.getSystemService(WindowManager::class.java)?.maximumWindowMetrics
            ?: return emptyList()
        if (metrics.bounds != screen) return emptyList()
        val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
            WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
        )
        val appArea = Rect(insets.left, insets.top, screen.right - insets.right, screen.bottom - insets.bottom)
        if (appArea.isEmpty) return emptyList()
        // A translucent dialog can expose another app underneath. Require the display's app area, or a
        // visible same-package backing window for a partial foreground window.
        val backing = all.filter { window ->
            window.layer < selected.layer && window.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                Rect.intersects(Rect().also(window::getBoundsInScreen), windowBounds)
        }
        if (backing.any { window -> facts.none { it.id == window.id && it.packageName == target } } ||
            (!windowBounds.contains(appArea) && backing.isEmpty())
        ) return emptyList()
        val area = Region().also(selected::getRegionInScreen)
        if (!area.op(appArea, Region.Op.INTERSECT)) return emptyList()
        val iterator = RegionIterator(area)
        val rect = Rect()
        buildList {
            while (iterator.next(rect)) rect.toNodeBounds()?.let(::add)
        }
    }.getOrDefault(emptyList())

    @Suppress("DEPRECATION") // Android 26–29 only expose the full logical display via Display.
    private fun Display.realBounds(): Rect {
        val size = Point().also(::getRealSize)
        return Rect(0, 0, size.x, size.y)
    }

    private fun AccessibilityWindowInfo.kind(): CuaWindowKind = when (type) {
        AccessibilityWindowInfo.TYPE_APPLICATION -> CuaWindowKind.Application
        AccessibilityWindowInfo.TYPE_INPUT_METHOD -> CuaWindowKind.Keyboard
        AccessibilityWindowInfo.TYPE_SYSTEM, AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> CuaWindowKind.System
        else -> CuaWindowKind.Other
    }

    @Suppress("DEPRECATION")
    /** Request an accessibility editor only for one explicitly approved field and release it after the attempt. */
    internal fun openEditorLease(): (() -> Unit)? {
        if (Build.VERSION.SDK_INT < 33) return null
        val flag = android.accessibilityservice.AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR
        val settings = serviceInfo ?: return null
        if (settings.flags and flag != 0) return null
        settings.flags = settings.flags or flag
        serviceInfo = settings
        return {
            serviceInfo?.let { current ->
                current.flags = current.flags and flag.inv()
                serviceInfo = current
            }
        }
    }

    internal fun actOnBoundEditor(pkg: String, resource: String, operation: CuaOperation, beforeCommit: () -> Unit): Boolean {
        if (Build.VERSION.SDK_INT < 33) return false
        val ime = inputMethod ?: return false
        val editor = ime.currentInputEditorInfo ?: return false
        if (!ime.currentInputStarted || editor.packageName != pkg || editor.fieldId <= 0 || editor.inputType == 0) return false
        val name = try {
            packageManager.getResourcesForApplication(pkg).getResourceName(editor.fieldId)
        } catch (_: android.content.pm.PackageManager.NameNotFoundException) {
            return false
        } catch (_: android.content.res.Resources.NotFoundException) {
            return false
        }
        if (name != resource) return false
        val metadata = CuaNodeMetadata(null, name, editor.inputType, password = false, dataSensitive = false, editable = true)
        if (CuaNodePolicy.sensitivity(metadata).redacted) return false
        val connection = ime.currentInputConnection ?: return false
        if (ime.currentInputEditorInfo !== editor) return false
        when (operation) {
            is CuaOperation.InputText -> {
                if (!CuaNodePolicy.ordinaryText(operation.value, name) ||
                    (CuaNodePolicy.isAddressField(metadata) && !CuaNodePolicy.reviewableUrl(operation.value))) return false
                beforeCommit()
                connection.commitText(operation.value, 1, null)
            }
            is CuaOperation.NodeGesture -> {
                val expected = navigationImeAction(operation.kind, editor.imeOptions, editor.actionId, editor.actionLabel != null)
                    ?: return false
                beforeCommit()
                connection.performEditorAction(expected)
            }
            else -> return false
        }
        return true
    }

    internal fun canUseGestureCoordinates(): Boolean =
        getSystemService(AccessibilityManager::class.java)?.isTouchExplorationEnabled == false && runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                val config = magnificationController.magnificationConfig
                magnificationAllowsCoordinates(config?.scale, if (Build.VERSION.SDK_INT >= 34) config?.isActivated else null)
            } else magnificationAllowsCoordinates(magnificationController.scale, null)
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

// Android 14+ can omit accessibilityDataSensitive subtrees before this service can inspect them.
internal fun canAccountForHiddenSensitivity(sdk: Int, receivesSensitiveNodes: Boolean = false): Boolean =
    sdk < 34 || receivesSensitiveNodes

@Suppress("DEPRECATION")
internal fun AccessibilityNodeInfo.release() { if (Build.VERSION.SDK_INT < 33) recycle() }

@Suppress("DEPRECATION")
private fun AccessibilityWindowInfo.release() { if (Build.VERSION.SDK_INT < 33) recycle() }

/** Never reinterpret a search, submit, custom action or unknown value as local field navigation. */
internal fun navigationImeAction(kind: CuaNodeGesture, options: Int, customId: Int, customLabel: Boolean): Int? {
    val expected = when (kind) {
        CuaNodeGesture.ImeNext -> android.view.inputmethod.EditorInfo.IME_ACTION_NEXT
        CuaNodeGesture.ImePrevious -> android.view.inputmethod.EditorInfo.IME_ACTION_PREVIOUS
        else -> return null
    }
    return expected.takeIf { customId == 0 && !customLabel && options and android.view.inputmethod.EditorInfo.IME_MASK_ACTION == it }
}
