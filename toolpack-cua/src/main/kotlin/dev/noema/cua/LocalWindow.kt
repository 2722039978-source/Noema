package dev.noema.cua

import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import dev.noema.skills.CuaActionClass
import java.security.MessageDigest
import java.util.Collections
import java.util.UUID

internal class LocalWindow(
    private val root: AccessibilityNodeInfo,
    val packageName: String,
    val windowId: Int,
    val displayId: Int,
    val bounds: Rect,
    val unobscured: Boolean,
    val coverage: List<NodeBounds> = emptyList(),
    val displayBounds: NodeBounds? = bounds.toNodeBounds(),
    val screenshotViewport: List<NodeBounds> = emptyList(),
    val rotation: Int = 0,
    val screenshotOcclusions: List<NodeBounds> = coverage,
    val coordinateWindowProven: Boolean = false,
) {
    data class Candidate(
        val path: List<Int>,
        val identity: String,
        val semanticKey: String,
        val fingerprint: String,
        val label: String,
        val role: CuaNodeRole,
        val bounds: NodeBounds?,
        val clickable: Boolean,
        val editable: Boolean,
        val focused: Boolean,
        val scrollDirections: Set<CuaSwipeDirection>,
        val hazard: CuaActionClass?,
        val isLeaf: Boolean = true,
        val text: String? = null,
        val contentDesc: String? = null,
        val resourceId: String? = null,
        val publicPixelBounds: NodeBounds? = null,
        val longClickable: Boolean = false,
        val canIme: Boolean = false,
        val canDrag: Boolean = false,
        val canDrop: Boolean = false,
        val ordinaryField: Boolean = false,
        val canBindEditor: Boolean = false,
        val addressField: Boolean = false,
    )

    data class Collection(
        val snapshot: UiTreeSnapshot,
        val candidates: Map<String, Candidate>,
        val hitCandidates: List<Candidate>,
        val masked: List<CuaMaskedRegion>,
        val redactedCount: Int,
        val proofComplete: Boolean,
        val screenHazard: CuaActionClass?,
        val hasSensitiveContent: Boolean = false,
        val hasPassword: Boolean = false,
        val pixelOnlyMasks: Set<NodeBounds> = emptySet(),
        val coordinateWindowProven: Boolean = false,
    ) {
        val screenshotAllowed get() = !hasSensitiveContent && !hasPassword && screenHazard == null

        fun rebound(expected: Candidate): String? {
            val node = hitCandidates.singleOrNull { it.semanticKey == expected.semanticKey } ?: return null
            return candidates.entries.firstOrNull { it.value === node }?.key
        }
    }

    fun collect(sessionId: String, epoch: Long, windowVersion: Long, budgetMs: Long = COLLECTION_BUDGET_MS): Collection {
        val candidates = linkedMapOf<String, Candidate>()
        val hitCandidates = mutableListOf<Candidate>()
        val masked = mutableListOf<CuaMaskedRegion>()
        val pixelOnlyMasks = mutableSetOf<NodeBounds>()
        val seen = mutableSetOf<AccessibilityNodeInfo>()
        var visibleRows = 0
        var redacted = 0
        var complete = true
        var truncated = false
        var screenHazard: CuaActionClass? = null
        var sensitiveContent = false
        var hasPassword = false
        val deadline = SystemClock.uptimeMillis() + budgetMs

        fun omitPixels(ancestor: NodeBounds) {
            complete = false
            pixelOnlyMasks.add(ancestor)
        }

        fun redacted(rectangle: NodeBounds?, ancestor: NodeBounds, path: List<Int>, sensitive: Boolean, emit: Boolean): UiNodeSnapshot? {
            redacted++
            if (sensitive) sensitiveContent = true
            if (rectangle != null) masked.add(CuaMaskedRegion(rectangle, path, sensitive))
            else omitPixels(ancestor)
            return if (emit) UiNodeSnapshot.Redacted else null
        }

        fun visit(
            node: AccessibilityNodeInfo, path: List<Int>, parents: String, parentHazard: CuaActionClass?,
            ancestor: NodeBounds,
        ): UiNodeSnapshot? {
            if (!seen.add(node)) return null
            if (!node.isVisibleToUser) return null
            val emit = visibleRows < MAX_PUBLIC_ROWS
            if (emit) visibleRows++ else truncated = true
            val rectangle = node.clippedBounds()
            val safeBounds = rectangle ?: ancestor
            if (!hasOwner(node)) return redacted(rectangle, ancestor, path, true, emit)
            val metadata = node.metadata()
            val resource = metadata.resourceName?.substringAfterLast('/')
            val metadataHazard = CuaNodePolicy.hazard(resource, metadata.className)
            fun rememberScreenHazard(hazard: CuaActionClass?) {
                if (CuaNodePolicy.isScreenHazard(hazard, metadata, path.isEmpty(),
                        Build.VERSION.SDK_INT >= 28 && node.isHeading)) screenHazard = CuaNodePolicy.strongest(listOf(screenHazard, hazard))
            }
            rememberScreenHazard(metadataHazard)
            val sensitivity = CuaNodePolicy.sensitivity(metadata)
            if (sensitivity.redacted) {
                if (sensitivity.isPassword) hasPassword = true
                val private = sensitivity.isPassword || sensitivity.sensitiveInput || sensitivity.accessibilityDataSensitive
                return redacted(rectangle, ancestor, path, private, emit)
            }
            val target = candidate(node, path, parents, metadata, rectangle, parentHazard, ::rememberScreenHazard)
                ?: return redacted(rectangle, ancestor, path, true, emit)
            if (metadata.clickable || metadata.scrollable || metadata.editable || metadata.checkable) {
                if (rectangle == null) omitPixels(ancestor)
                else if (!node.isEnabled) masked.add(CuaMaskedRegion(rectangle, path, false))
            }
            hitCandidates.add(target)
            val fields = if (emit) {
                val ref = "n" + (candidates.size + 1)
                candidates[ref] = target
                PublicNodeFields(ref, target.role.name, target.label, rectangle, target.clickable,
                    target.scrollDirections.isNotEmpty(), target.editable, target.hazard != null,
                    target.text, target.contentDesc, target.resourceId)
            } else null
            val children = buildList {
                val count = node.childCount
                for (i in 0 until count) {
                    if (seen.size >= MAX_SCAN_NODES || path.size + 1 >= MAX_DEPTH || SystemClock.uptimeMillis() >= deadline) {
                        omitPixels(safeBounds)
                        break
                    }
                    val child = node.getChild(i)
                    if (child == null) {
                        omitPixels(safeBounds)
                        continue
                    }
                    if (child in seen) {
                        child.release()
                        continue
                    }
                    visit(child, path + i, target.identity, target.hazard, safeBounds)?.let(::add)
                }
            }
            return fields?.let { UiNodeSnapshot.Visible(it, Collections.unmodifiableList(children)) }
        }

        try {
            val roots = listOfNotNull(visit(root, emptyList(), "", null, checkNotNull(bounds.toNodeBounds())))
            val snapshot = UiTreeSnapshot(UUID.randomUUID().toString(), sessionId, epoch, packageName, windowId,
                windowVersion, Collections.unmodifiableList(roots), truncated || !complete, displayBounds, bounds.toNodeBounds())
            return Collection(snapshot, candidates.toMap(), hitCandidates.toList(), masked.toList(), redacted, complete,
                screenHazard, sensitiveContent, hasPassword, pixelOnlyMasks.toSet(), coordinateWindowProven)
        } finally {
            seen.filterNot { it === root }.forEach { it.release() }
        }
    }

    fun click(expected: Candidate, approvedEffect: CuaActionClass? = null): Boolean = withFreshCandidate(expected,
        approvedEffect?.takeIf { it == CuaActionClass.Send || it == CuaActionClass.Delete }) { target, node ->
        target.clickable && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    fun nodeGesture(expected: Candidate, kind: CuaNodeGesture, drop: Boolean = false): Boolean =
        withFreshCandidate(expected) { current, node ->
            when (kind) {
                CuaNodeGesture.LongPress -> current.longClickable && node.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)
                CuaNodeGesture.ImeAction -> Build.VERSION.SDK_INT >= 30 && current.ordinaryField && current.focused && current.canIme &&
                    node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                CuaNodeGesture.DragDrop -> Build.VERSION.SDK_INT >= 32 && if (drop) current.canDrop &&
                    node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_DRAG_DROP.id)
                    else current.canDrag && node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_DRAG_START.id)
                CuaNodeGesture.DoubleTap, CuaNodeGesture.ImeNext, CuaNodeGesture.ImePrevious -> false
            }
        }

    fun setText(expected: Candidate, text: String): Boolean = withFreshCandidate(expected) { target, node ->
        target.editable && target.focused && node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        })
    }

    private fun withFreshCandidate(expected: Candidate, approvedEffect: CuaActionClass? = null, use: (Candidate, AccessibilityNodeInfo) -> Boolean): Boolean {
        fun visit(node: AccessibilityNodeInfo, depth: Int, parents: String, parentHazard: CuaActionClass?): Boolean {
            if (!hasOwner(node) || !node.isVisibleToUser) return false
            val metadata = node.metadata()
            if (CuaNodePolicy.sensitivity(metadata).redacted) return false
            val current = candidate(node, expected.path.take(depth), parents, metadata, node.clippedBounds(), parentHazard)
                ?: return false
            if (depth == expected.path.size) {
                return current.fingerprint == expected.fingerprint && current.hazard == approvedEffect && use(current, node)
            }
            val index = expected.path[depth]
            if (index !in 0 until node.childCount) return false
            val child = node.getChild(index) ?: return false
            try {
                return visit(child, depth + 1, current.identity, current.hazard)
            } finally {
                child.release()
            }
        }
        return root.refresh() && visit(root, 0, "", null)
    }

    private fun candidate(
        node: AccessibilityNodeInfo, path: List<Int>, parents: String, metadata: CuaNodeMetadata,
        rectangle: NodeBounds?, parentHazard: CuaActionClass?,
        inspectHazard: (CuaActionClass?) -> Unit = {},
    ): Candidate? {
        val role = CuaNodePolicy.role(metadata) ?: return null
        // Editable values stay private. Structural nodes do not contribute merged text.
        val rawHint = if (metadata.editable) node.hintText else null
        val rawDescription = if (!metadata.editable && !metadata.hasChildren) node.contentDescription else null
        val rawText = if (!metadata.hasChildren && role !in setOf(CuaNodeRole.Container, CuaNodeRole.ScrollArea, CuaNodeRole.Input))
            node.text else null
        val resource = metadata.resourceName?.substringAfterLast('/')
        val customActions = if (!metadata.hasChildren && (role == CuaNodeRole.Action || metadata.editable || metadata.scrollable))
            node.actionList.mapNotNull { CuaNodePolicy.boundedText(it.label) } else emptyList()
        val containerDescription = if (metadata.hasChildren && metadata.clickable && !metadata.editable)
            CuaNodePolicy.boundedText(node.contentDescription) else null
        val ownHazard = CuaNodePolicy.hazard(resource, metadata.className, containerDescription, CuaNodePolicy.boundedText(rawDescription),
            CuaNodePolicy.boundedText(rawText), CuaNodePolicy.boundedText(rawHint), *customActions.toTypedArray())
        inspectHazard(ownHazard)
        val hazard = ownHazard ?: parentHazard
        val hint = CuaNodePolicy.label(rawHint) ?: return null
        val description = CuaNodePolicy.label(rawDescription, resource) ?: return null
        val text = CuaNodePolicy.label(rawText, resource) ?: return null
        val label = listOf(hint, description, text).firstOrNull(String::isNotBlank)
            ?: if (metadata.editable) CuaNodePolicy.fieldLabel(resource)?.let(CuaRuntime::text).orEmpty() else ""
        if (customActions.any(CuaNodePolicy::isCredential)) return null
        val identity = hash(parents, node.hashCode(), path, metadata.className, resource)
        val semanticKey = hash(identity, role, hint, label, hazard, metadata.inputType)
        val enabled = rectangle != null && node.isEnabled
        val directions = if (enabled && metadata.scrollable) node.scrollDirections() else emptySet()
        val editable = enabled && metadata.editable && metadata.canSetText
        val fingerprint = hash(semanticKey, rectangle, description, text, enabled,
            metadata.clickable, editable, directions)
        val publicPixels = rectangle.takeIf {
            !metadata.hasChildren && !metadata.editable && metadata.className?.startsWith("android.widget.") == true &&
                !CuaNodePolicy.structural(metadata) && role in pixelLeafRoles && label.isNotBlank() && hazard == null
        }
        return Candidate(path, identity, semanticKey, fingerprint, label, role, rectangle, enabled && metadata.clickable,
            editable, node.isFocused, directions, hazard, !metadata.hasChildren,
            (if (editable) label else text).takeIf(String::isNotBlank), description.takeIf(String::isNotBlank),
            metadata.resourceName?.takeIf(safeResourceId::matches), publicPixels,
            enabled && node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_LONG_CLICK },
            enabled && Build.VERSION.SDK_INT >= 30 && AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER in node.actionList,
            enabled && Build.VERSION.SDK_INT >= 32 && AccessibilityNodeInfo.AccessibilityAction.ACTION_DRAG_START in node.actionList,
            enabled && Build.VERSION.SDK_INT >= 32 && AccessibilityNodeInfo.AccessibilityAction.ACTION_DRAG_DROP in node.actionList,
            enabled && CuaNodePolicy.sensitivity(metadata).ordinaryEditable,
            enabled && Build.VERSION.SDK_INT >= 33 && metadata.inputType != 0 &&
                metadata.resourceName?.startsWith(packageName + ":id/") == true, CuaNodePolicy.isAddressField(metadata))
    }

    private fun hasOwner(node: AccessibilityNodeInfo) =
        node.windowId == windowId && node.packageName?.toString() == packageName

    private fun AccessibilityNodeInfo.metadata(): CuaNodeMetadata {
        val password = isPassword
        val sensitive = Build.VERSION.SDK_INT >= 34 && isAccessibilityDataSensitive
        val actionIds = actionList.mapTo(mutableSetOf()) { it.id }
        val editable = isEditable || AccessibilityNodeInfo.ACTION_SET_TEXT in actionIds
        return CuaNodeMetadata(
            className?.toString(), viewIdResourceName, inputType, password, sensitive, editable,
            isVisibleToUser, isClickable || AccessibilityNodeInfo.ACTION_CLICK in actionIds,
            isScrollable, isCheckable, movementGranularities != 0 || (Build.VERSION.SDK_INT >= 28 && isHeading),
            AccessibilityNodeInfo.ACTION_SET_TEXT in actionIds, childCount != 0,
        )
    }

    private fun AccessibilityNodeInfo.clippedBounds(): NodeBounds? {
        val rectangle = Rect().also(::getBoundsInScreen)
        return if (rectangle.intersect(bounds)) rectangle.toNodeBounds() else null
    }

    private fun AccessibilityNodeInfo.scrollDirections(): Set<CuaSwipeDirection> = buildSet {
        val actionIds = actionList.mapTo(mutableSetOf()) { it.id }
        val vertical = AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id in actionIds ||
            AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id in actionIds
        val horizontal = AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id in actionIds ||
            AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id in actionIds ||
            className?.toString()?.contains("Horizontal") == true
        val forward = AccessibilityNodeInfo.ACTION_SCROLL_FORWARD in actionIds
        val backward = AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD in actionIds
        if (AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id in actionIds || (forward && !horizontal)) add(CuaSwipeDirection.Up)
        if (AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id in actionIds || (backward && !horizontal)) add(CuaSwipeDirection.Down)
        if (AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id in actionIds || (forward && horizontal && !vertical)) add(CuaSwipeDirection.Left)
        if (AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id in actionIds || (backward && horizontal && !vertical)) add(CuaSwipeDirection.Right)
    }

    private fun hash(vararg fields: Any?): String {
        val digest = MessageDigest.getInstance("SHA-256")
        for (field in fields) {
            val value = field.toString()
            digest.update(value.length.toString().toByteArray(Charsets.UTF_8))
            digest.update(0)
            digest.update(value.toByteArray(Charsets.UTF_8))
        }
        val bytes = digest.digest()
        return buildString(bytes.size * 2) {
            for (byte in bytes) {
                val value = byte.toInt() and 0xff
                append(HEX[value ushr 4])
                append(HEX[value and 15])
            }
        }
    }

    private companion object {
        const val MAX_PUBLIC_ROWS = 120
        const val MAX_SCAN_NODES = 320
        const val MAX_DEPTH = 24
        const val COLLECTION_BUDGET_MS = 120L
        const val HEX = "0123456789abcdef"
        val safeResourceId = Regex("[A-Za-z0-9_.:$/-]{1,240}")
        val pixelLeafRoles = setOf(CuaNodeRole.Text, CuaNodeRole.Image, CuaNodeRole.Action, CuaNodeRole.Choice)

    }
}
