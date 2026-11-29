package dev.noema.cua

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.view.Display
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import dev.noema.skills.CuaActionClass
import java.security.MessageDigest
import java.util.Collections
import java.util.UUID

/** Android nodes, event sources and framework action calls stay on the accessibility service's main thread. */
class NoemaAccessibilityService : AccessibilityService() {
    override fun onServiceConnected() = CuaRuntime.onServiceConnected(this)

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, AccessibilityEvent.TYPE_WINDOWS_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, AccessibilityEvent.TYPE_VIEW_SCROLLED ->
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
            if (all.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }) return null
            val active = all.singleOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isActive && it.isFocused }
                ?: return null
            if (expectedId != null && expectedId != active.id) return null
            val display = if (Build.VERSION.SDK_INT >= 33) active.displayId else Display.DEFAULT_DISPLAY
            if (display != Display.DEFAULT_DISPLAY) return null
            if (all.any { it.id != active.id && it.layer > active.layer && it.isFocused }) return null
            val root = active.root ?: return null
            try {
                if (root.packageName?.toString() != packageName || root.windowId != active.id || !root.isVisibleToUser) return null
                val bounds = Rect().also(active::getBoundsInScreen)
                if (bounds.isEmpty) return null
                val unobscured = all.none { it.id != active.id && it.layer > active.layer &&
                    Rect.intersects(bounds, Rect().also(it::getBoundsInScreen)) && !knownControlOverlay(it) }
                return use(LocalWindow(root, packageName, active.id, display, bounds, unobscured))
            } finally {
                root.release()
            }
        } finally {
            all.forEach { it.release() }
        }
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

    internal fun verifiesScroll(event: AccessibilityEvent, target: LocalWindow.Candidate): Boolean {
        val packageName = event.packageName?.toString() ?: return false
        val source = event.source ?: return false
        try {
            return withCurrentWindow(packageName, event.windowId) { window ->
                window.unobscured && window.withFreshCandidate(target) { _, node, _ -> node == source } == true
            } == true
        } finally {
            source.release()
        }
    }
}

internal class LocalWindow(
    private val root: AccessibilityNodeInfo,
    val packageName: String,
    val windowId: Int,
    val displayId: Int,
    val bounds: Rect,
    val unobscured: Boolean,
) {
    data class Candidate(
        val path: List<Int>, val fingerprint: String, val label: String,
        val canForward: Boolean, val canBackward: Boolean,
        val hazard: CuaActionClass?,
    ) {
        fun effective(proposal: CuaActionClass, forward: Boolean): CuaActionClass = hazard ?: when {
            proposal == CuaActionClass.Observe -> CuaActionClass.Observe
            proposal == CuaActionClass.Scroll && (if (forward) canForward else canBackward) -> CuaActionClass.Scroll
            else -> CuaActionClass.Unknown
        }
    }

    data class Collection(val snapshot: UiTreeSnapshot, val candidates: Map<String, Candidate>, val redactedCount: Int)

    fun collect(sessionId: String, epoch: Long, windowVersion: Long, budgetMs: Long = COLLECTION_BUDGET_MS): Collection {
        val candidates = mutableMapOf<String, Candidate>()
        val seen = mutableSetOf<AccessibilityNodeInfo>()
        var nodes = 0
        var redacted = 0
        var truncated = false
        val deadline = SystemClock.uptimeMillis() + budgetMs

        fun visit(node: AccessibilityNodeInfo, path: List<Int>, inheritedHazard: CuaActionClass?): UiNodeSnapshot? {
            if (nodes >= MAX_NODES || path.size >= MAX_DEPTH) {
                truncated = true
                return null
            }
            if (!seen.add(node)) return null
            nodes++
            if (!hasOwner(node)) {
                redacted++
                return UiNodeSnapshot.Redacted
            }
            val metadata = node.metadata()
            val flags = CuaNodePolicy.sensitivity(metadata)
            val hazard = inheritedHazard ?: CuaNodePolicy.hazard(metadata.resourceName)
            val result = UiNodeSnapshot.project(flags, {
                val ref = UUID.randomUUID().toString()
                val candidate = candidate(node, path, metadata, hazard)
                candidates[ref] = candidate
                PublicNodeFields(ref, checkNotNull(CuaNodePolicy.role(metadata.className)).name, candidate.label,
                    node.normalizedBounds(bounds), buildSet {
                        add("Observe")
                        if (candidate.canForward && candidate.hazard == null) add("ScrollForward")
                        if (candidate.canBackward && candidate.hazard == null) add("ScrollBackward")
                    })
            }, {
                val count = node.childCount
                buildList {
                    for (i in 0 until count) {
                        if (nodes >= MAX_NODES || path.size + 1 >= MAX_DEPTH || SystemClock.uptimeMillis() >= deadline) {
                            truncated = true
                            break
                        }
                        val child = node.getChild(i) ?: continue
                        if (child in seen) {
                            child.release()
                            continue
                        }
                        visit(child, path + i, hazard)?.let(::add)
                    }
                }
            })
            if (result === UiNodeSnapshot.Redacted) redacted++
            return result
        }

        try {
            val roots = listOfNotNull(visit(root, emptyList(), null))
            return Collection(UiTreeSnapshot(UUID.randomUUID().toString(), sessionId, epoch, packageName, windowId,
                windowVersion, Collections.unmodifiableList(roots), truncated), candidates.toMap(), redacted)
        } finally {
            seen.filterNot { it === root }.forEach { it.release() }
        }
    }

    fun <T> withFreshCandidate(expected: Candidate, use: (Candidate, AccessibilityNodeInfo, (Boolean) -> Boolean) -> T): T? {
        fun visit(node: AccessibilityNodeInfo, depth: Int, parentHazard: CuaActionClass?): T? {
            if (!hasOwner(node) || !node.isVisibleToUser) return null
            val metadata = node.metadata()
            val hazard = parentHazard ?: CuaNodePolicy.hazard(metadata.resourceName)
            val flags = CuaNodePolicy.sensitivity(metadata)
            if (flags.isPassword || flags.sensitiveInput || flags.accessibilityDataSensitive || flags.editable ||
                !flags.knownPublic) return null
            if (depth == expected.path.size) {
                val fresh = candidate(node, expected.path, metadata, hazard)
                if (fresh.fingerprint != expected.fingerprint) return null
                return use(fresh, node) { forward ->
                    val allowedDirection = if (forward) fresh.canForward else fresh.canBackward
                    unobscured && allowedDirection && fresh.hazard == null &&
                        node.performAction(if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                            else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
                }
            }
            val index = expected.path[depth]
            if (index !in 0 until node.childCount) return null
            val child = node.getChild(index) ?: return null
            try {
                return visit(child, depth + 1, hazard)
            } finally {
                child.release()
            }
        }
        if (!root.refresh()) return null
        return visit(root, 0, null)
    }

    private fun candidate(node: AccessibilityNodeInfo, path: List<Int>, metadata: CuaNodeMetadata,
        hazard: CuaActionClass?): Candidate {
        val role = checkNotNull(CuaNodePolicy.role(metadata.className))
        val scroll = node.isEnabled && node.isVisibleToUser && node.isScrollable && role == CuaNodeRole.ScrollArea
        val actions = if (scroll) node.actionList.mapTo(mutableSetOf()) { it.id } else emptySet()
        val rectangle = Rect().also(node::getBoundsInScreen)
        val digest = MessageDigest.getInstance("SHA-256").digest(listOf(packageName, windowId,
            path, metadata.className, metadata.resourceName, rectangle, role, hazard).joinToString("\u001f")
            .toByteArray(Charsets.UTF_8))
        val fingerprint = buildString(digest.size * 2) {
            for (byte in digest) {
                val value = byte.toInt() and 0xff
                append(HEX[value ushr 4])
                append(HEX[value and 15])
            }
        }
        return Candidate(path, fingerprint, role.label, AccessibilityNodeInfo.ACTION_SCROLL_FORWARD in actions,
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD in actions, hazard)
    }

    private fun hasOwner(node: AccessibilityNodeInfo) = node.windowId == windowId && node.packageName?.toString() == packageName

    private fun AccessibilityNodeInfo.metadata() = CuaNodeMetadata(className?.toString(), viewIdResourceName,
        inputType, isPassword, Build.VERSION.SDK_INT >= 34 && isAccessibilityDataSensitive, isEditable)

    private fun AccessibilityNodeInfo.normalizedBounds(frame: Rect): NodeBounds? {
        val intersection = Rect().also(::getBoundsInScreen)
        if (!intersection.intersect(frame)) return null
        return NodeBounds((intersection.left - frame.left).toFloat() / frame.width(),
            (intersection.top - frame.top).toFloat() / frame.height(),
            (intersection.right - frame.left).toFloat() / frame.width(),
            (intersection.bottom - frame.top).toFloat() / frame.height())
    }

    private companion object {
        const val MAX_NODES = 200
        const val MAX_DEPTH = 12
        const val COLLECTION_BUDGET_MS = 65L
        const val HEX = "0123456789abcdef"
    }
}

@Suppress("DEPRECATION")
private fun AccessibilityNodeInfo.release() { if (Build.VERSION.SDK_INT < 33) recycle() }

@Suppress("DEPRECATION")
private fun AccessibilityWindowInfo.release() { if (Build.VERSION.SDK_INT < 33) recycle() }
