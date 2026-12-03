package dev.noema.cua

import dev.noema.skills.CuaActionClass

internal data class CuaGesturePlan(val start: CuaPoint, val end: CuaPoint) {
    fun hits(area: NodeBounds): Boolean {
        var enter = 0.0
        var exit = 1.0

        fun clip(from: Int, to: Int, low: Int, high: Int): Boolean {
            if (from == to) return from in low until high
            val delta = to.toDouble() - from
            val a = (low.toDouble() - from) / delta
            val b = (Math.nextDown(high.toDouble()) - from) / delta
            enter = maxOf(enter, minOf(a, b))
            exit = minOf(exit, maxOf(a, b))
            return enter <= exit
        }

        return clip(start.x, end.x, area.left, area.right) && clip(start.y, end.y, area.top, area.bottom)
    }
}

internal data class CuaMaskedRegion(val bounds: NodeBounds, val path: List<Int>, val sensitive: Boolean)

internal data class CuaActionTarget(
    val effect: CuaActionClass,
    val candidate: LocalWindow.Candidate? = null,
    val gesture: CuaGesturePlan? = null,
    val nodeClick: Boolean = false,
    val destination: LocalWindow.Candidate? = null,
    val boundEditor: Boolean = false,
) {
    val label: String get() = destination?.let { candidate?.label.orEmpty() + " → " + it.label } ?: candidate?.label?.takeIf(String::isNotBlank) ?: ""

    val needsUrlApproval get() = effect == CuaActionClass.Edit && candidate?.addressField == true

    fun matches(other: CuaActionTarget): Boolean =
        effect == other.effect && boundEditor == other.boundEditor && gesture == other.gesture && nodeClick == other.nodeClick &&
            candidate?.fingerprint == other.candidate?.fingerprint && destination?.fingerprint == other.destination?.fingerprint
}

internal object CuaGesturePolicy {
    private val unknown = CuaActionTarget(CuaActionClass.Unknown)
    private val manual = CuaActionTarget(CuaActionClass.Handoff)

    fun evaluate(
        operation: CuaOperation, observed: LocalWindow.Collection, obstructions: List<NodeBounds>, continuingDrag: Boolean = false,
    ): CuaActionTarget {
        val named = operation.nodeRef?.let { observed.candidates[it] ?: return unknown }
        return when (operation) {
            CuaOperation.Recents -> manual
            is CuaOperation.NodeGesture -> nodeGesture(operation, named, observed, obstructions, continuingDrag)
            is CuaOperation.Tap -> {
                val point = operation.point?.let { observed.snapshot.displayBounds?.pixel(it) }
                    ?: named?.bounds?.center ?: return unknown
                tap(point, named, observed, obstructions)
            }
            is CuaOperation.InputText -> {
                val point = operation.point?.let { observed.snapshot.displayBounds?.pixel(it) }
                    ?: named?.bounds?.center ?: return unknown
                val field = named ?: observed.hitCandidates.filter { it.editable && it.bounds?.contains(point) == true }
                    .maxByOrNull { it.path.size }
                if (field?.addressField == true && !CuaNodePolicy.reviewableUrl(operation.value)) return manual
                if (field?.ordinaryField == true && !field.editable) {
                    if (named == null || !field.focused || !field.canBindEditor || !observed.proofComplete ||
                        observed.hasSensitiveContent || observed.screenHazard != null || field.label.isBlank() ||
                        !CuaNodePolicy.ordinaryText(operation.value, field.resourceId)) return manual
                    val checked = tap(point, field, observed, obstructions, forText = true)
                    if (checked.effect != CuaActionClass.Select) return manual
                    return CuaActionTarget(CuaActionClass.Edit, field, nodeClick = true, boundEditor = true)
                }
                val target = tap(point, field, observed, obstructions, forText = true)
                when {
                    target.effect != CuaActionClass.Select -> target
                    field?.editable != true -> unknown
                    CuaNodePolicy.ordinaryText(operation.value, listOfNotNull(field.resourceId, field.label).joinToString(" ")) -> target.copy(effect = CuaActionClass.Edit)
                    else -> manual
                }
            }
            is CuaOperation.Swipe -> swipe(operation, named, observed, obstructions)
            is CuaOperation.SystemAction -> CuaActionTarget(observed.screenHazard ?: CuaActionClass.Select)
            CuaOperation.Observe, CuaOperation.LaunchTarget, is CuaOperation.SwitchApp -> CuaActionTarget(CuaActionClass.Observe)
        }
    }

    private fun nodeGesture(
        operation: CuaOperation.NodeGesture, node: LocalWindow.Candidate?, tree: LocalWindow.Collection, covers: List<NodeBounds>, continuingDrag: Boolean,
    ): CuaActionTarget {
        if (node == null || node.label.isBlank() || !node.isLeaf || !tree.proofComplete) return unknown
        if (tree.hasSensitiveContent || tree.screenHazard != null) return manual
        val center = node.bounds?.center ?: return unknown
        val current = tap(center, node, tree, covers, forText = operation.kind in setOf(CuaNodeGesture.ImeAction, CuaNodeGesture.ImeNext, CuaNodeGesture.ImePrevious))
        if (current.effect != CuaActionClass.Select) return manual
        return when (operation.kind) {
            CuaNodeGesture.LongPress -> if (node.longClickable && !node.ordinaryField)
                CuaActionTarget(CuaActionClass.Select, node, nodeClick = true) else manual
            CuaNodeGesture.ImeNext, CuaNodeGesture.ImePrevious -> if (node.focused && node.ordinaryField && node.canBindEditor)
                CuaActionTarget(CuaActionClass.Edit, node, nodeClick = true, boundEditor = true) else manual
            CuaNodeGesture.ImeAction -> if (node.focused && node.ordinaryField && node.canIme)
                CuaActionTarget(CuaActionClass.Send, node, nodeClick = true) else manual
            CuaNodeGesture.DoubleTap -> {
                if (!node.clickable || node.publicPixelBounds?.contains(center) != true || !tree.coordinateWindowProven ||
                    tree.pixelOnlyMasks.any { it.contains(center) } || tree.hitCandidates.any {
                        it !== node && it.isLeaf && it.bounds?.contains(center) == true
                    }) manual
                else CuaActionTarget(CuaActionClass.Select, node, CuaGesturePlan(center, center))
            }
            CuaNodeGesture.DragDrop -> {
                val dest = tree.candidates[operation.destination] ?: return unknown
                val end = dest.bounds?.center ?: return unknown
                val receiver = tap(end, dest, tree, covers)
                if ((!continuingDrag && !node.canDrag) || (continuingDrag && !dest.canDrop) || node.ordinaryField || dest.ordinaryField || dest.label.isBlank() || !dest.isLeaf ||
                    receiver.effect != CuaActionClass.Select || center == end) manual
                else CuaActionTarget(CuaActionClass.Select, node, nodeClick = true, destination = dest)
            }
        }
    }

    private fun tap(
        point: CuaPoint, named: LocalWindow.Candidate?, observed: LocalWindow.Collection, obstructions: List<NodeBounds>,
        forText: Boolean = false,
    ): CuaActionTarget {
        if (observed.snapshot.windowBounds?.contains(point) != true || obstructions.any { it.contains(point) }) return unknown
        val maskedHits = observed.masked.filter { it.bounds.contains(point) }
        if (maskedHits.any(CuaMaskedRegion::sensitive)) return manual
        val hits = observed.hitCandidates.filter { it.bounds?.contains(point) == true }
        val knownControl = hits.any {
                it.clickable || it.editable ||
                    (it.isLeaf && it.role != CuaNodeRole.Container && it.role != CuaNodeRole.ScrollArea)
            }
        val hit = named ?: hits.filter { it.clickable || it.editable }.maxByOrNull { it.path.size }
        val possibleEffects = observed.hitCandidates.mapNotNull { node ->
            node.hazard?.takeIf { node.bounds?.contains(point) == true || hit?.path?.isAncestorOf(node.path) == true }
        }
        val hazard = CuaNodePolicy.strongest(possibleEffects + observed.screenHazard)
        if (hazard != null) return CuaActionTarget(hazard, hit)
        if (observed.masked.any { it.sensitive && hit?.path?.isAncestorOf(it.path) == true }) return manual
        if (maskedHits.isNotEmpty()) return unknown
        val omitted = observed.pixelOnlyMasks.any { it.contains(point) }
        if (!knownControl && (named != null || forText || !observed.coordinateWindowProven ||
                !observed.proofComplete || observed.hasSensitiveContent || omitted)
        ) return unknown
        val nodeClick = !forText && hit?.clickable == true && (named != null || (omitted && hits.none {
            it.clickable && it.path != hit.path && !it.path.isAncestorOf(hit.path) && !hit.path.isAncestorOf(it.path)
        }))
        val focusedEdit = forText && hit != null && (hit.editable || hit.ordinaryField) && hit.focused
        if (omitted && !nodeClick && !focusedEdit) return unknown
        val gesture = if (nodeClick || focusedEdit) null else CuaGesturePlan(point, point)
        return CuaActionTarget(CuaActionClass.Select, hit, gesture, nodeClick)
    }

    private fun swipe(
        operation: CuaOperation.Swipe, named: LocalWindow.Candidate?, observed: LocalWindow.Collection,
        obstructions: List<NodeBounds>,
    ): CuaActionTarget {
        val window = observed.snapshot.windowBounds ?: return unknown
        observed.screenHazard?.let { return CuaActionTarget(it) }
        val direction = operation.direction
        if (direction == null) {
            val display = observed.snapshot.displayBounds ?: return unknown
            val start = operation.start?.let(display::pixel) ?: return unknown
            val end = operation.end?.let(display::pixel) ?: return unknown
            if (!window.contains(start) || !window.contains(end) || start == end) return unknown
            return checkSwipe(CuaGesturePlan(start, end), null, observed, obstructions)
        }
        if (named != null) {
            val bounds = named.bounds?.intersection(window) ?: return unknown
            return directionalSwipe(direction, bounds, named, observed, obstructions)
        }
        if (operation.point != null) {
            val start = observed.snapshot.displayBounds?.pixel(operation.point) ?: return unknown
            if (!window.contains(start) || !observed.coordinateWindowProven) return unknown
            val end = when (direction) {
                CuaSwipeDirection.Up -> start.copy(y = maxOf(window.top, start.y - window.height / 3))
                CuaSwipeDirection.Down -> start.copy(y = minOf(window.bottom - 1, start.y + window.height / 3))
                CuaSwipeDirection.Left -> start.copy(x = maxOf(window.left, start.x - window.width / 3))
                CuaSwipeDirection.Right -> start.copy(x = minOf(window.right - 1, start.x + window.width / 3))
            }
            if (maxOf(kotlin.math.abs(end.x - start.x), kotlin.math.abs(end.y - start.y)) < MIN_SCROLL_SPAN) return unknown
            return checkSwipe(CuaGesturePlan(start, end), null, observed, obstructions)
        }
        val scrollAreas = observed.hitCandidates.filter { direction in it.scrollDirections && it.bounds != null }
            .sortedByDescending { it.bounds!!.width.toLong() * it.bounds.height }
        if (scrollAreas.isEmpty()) return directionalSwipe(direction, window, null, observed, obstructions)
        return scrollAreas.firstNotNullOfOrNull { area ->
            val bounds = area.bounds?.intersection(window) ?: return@firstNotNullOfOrNull null
            directionalSwipe(direction, bounds, area, observed, obstructions).takeUnless { it.effect == CuaActionClass.Unknown }
        } ?: unknown
    }

    private fun directionalSwipe(
        direction: CuaSwipeDirection, bounds: NodeBounds, area: LocalWindow.Candidate?,
        observed: LocalWindow.Collection, obstructions: List<NodeBounds>,
    ): CuaActionTarget {
        val vertical = direction == CuaSwipeDirection.Up || direction == CuaSwipeDirection.Down
        if ((if (vertical) bounds.height else bounds.width) < MIN_SCROLL_SPAN) return unknown
        val reverse = direction == CuaSwipeDirection.Up || direction == CuaSwipeDirection.Left
        var blocked = unknown
        for (fraction in listOf(50, 25, 75)) {
            val a = if (vertical) CuaPoint(bounds.left + bounds.width * fraction / 100, bounds.top + bounds.height / 4)
                else CuaPoint(bounds.left + bounds.width / 4, bounds.top + bounds.height * fraction / 100)
            val b = if (vertical) a.copy(y = bounds.bottom - bounds.height / 4)
                else a.copy(x = bounds.right - bounds.width / 4)
            val gesture = if (reverse) CuaGesturePlan(b, a) else CuaGesturePlan(a, b)
            val result = checkSwipe(gesture, area, observed, obstructions)
            if (result.effect == CuaActionClass.Scroll) return result
            if (result.effect != CuaActionClass.Unknown) blocked = result
        }
        return blocked
    }

    private fun checkSwipe(
        gesture: CuaGesturePlan, area: LocalWindow.Candidate?, observed: LocalWindow.Collection,
        obstructions: List<NodeBounds>,
    ): CuaActionTarget {
        if (obstructions.any(gesture::hits)) return unknown
        val maskedHits = observed.masked.filter { gesture.hits(it.bounds) }
        if (maskedHits.any(CuaMaskedRegion::sensitive)) return manual
        if (observed.pixelOnlyMasks.any(gesture::hits)) return unknown
        val hits = observed.hitCandidates.filter { it.bounds?.let(gesture::hits) == true }
        val hazard = CuaNodePolicy.strongest(hits.map { it.hazard } + area?.hazard)
        if (hazard != null) return CuaActionTarget(hazard, area)
        if (maskedHits.isNotEmpty() || hits.any { it.editable && it.bounds?.contains(gesture.start) == true }) return unknown
        return CuaActionTarget(CuaActionClass.Scroll, area, gesture)
    }

    private fun List<Int>.isAncestorOf(other: List<Int>) = size < other.size && other.subList(0, size) == this

    private const val MIN_SCROLL_SPAN = 80
}
