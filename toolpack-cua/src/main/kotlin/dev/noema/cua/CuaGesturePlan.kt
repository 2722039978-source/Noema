package dev.noema.cua

import dev.noema.skills.CuaActionClass

internal data class CuaGesturePlan(val start: CuaPoint, val end: CuaPoint) {
    fun hits(area: NodeBounds): Boolean =
        minOf(start.x, end.x) < area.right && maxOf(start.x, end.x) >= area.left &&
            minOf(start.y, end.y) < area.bottom && maxOf(start.y, end.y) >= area.top
}

internal data class CuaMaskedRegion(val bounds: NodeBounds, val path: List<Int>, val sensitive: Boolean)

internal data class CuaActionTarget(
    val effect: CuaActionClass,
    val candidate: LocalWindow.Candidate? = null,
    val gesture: CuaGesturePlan? = null,
) {
    val label: String get() = candidate?.label?.takeIf(String::isNotBlank) ?: when (effect) {
        CuaActionClass.Handoff -> "敏感控件"
        else -> "当前窗口"
    }

    fun matches(other: CuaActionTarget): Boolean =
        effect == other.effect && gesture == other.gesture && candidate?.fingerprint == other.candidate?.fingerprint
}

/** Resolves only single-hit gestures against bounds, paths and semantics observed by the Android host. */
internal object CuaGesturePolicy {
    private val unknown = CuaActionTarget(CuaActionClass.Unknown)
    private val manual = CuaActionTarget(CuaActionClass.Handoff)

    fun evaluate(
        operation: CuaOperation, observed: LocalWindow.Collection, obstructions: List<NodeBounds>,
    ): CuaActionTarget {
        if (!observed.proofComplete) return unknown
        val candidates = observed.hitCandidates
        val screenHazard = observed.screenHazard
        return when (operation) {
            is CuaOperation.Tap -> {
                val named = operation.nodeRef?.let { observed.candidates[it] ?: return unknown }
                val point = operation.point ?: named?.bounds?.center ?: return unknown
                val target = tap(point, named, candidates, observed.masked, obstructions)
                if (target.effect == CuaActionClass.Select && screenHazard != null) target.copy(effect = screenHazard)
                else target
            }
            is CuaOperation.InputText -> {
                val field = observed.candidates[operation.nodeRef] ?: return unknown
                val center = field.bounds?.center ?: return unknown
                val target = tap(center, field, candidates, observed.masked, obstructions)
                when {
                    target.effect != CuaActionClass.Select -> target
                    screenHazard != null -> target.copy(effect = screenHazard)
                    field.editable && CuaNodePolicy.ordinaryText(operation.value) ->
                        CuaActionTarget(CuaActionClass.Edit, field)
                    field.editable -> manual
                    else -> unknown
                }
            }
            is CuaOperation.Swipe -> {
                // A gesture may trigger handlers on a transaction screen even when the intended action is scrolling.
                if (screenHazard != null) return CuaActionTarget(screenHazard)
                val named = operation.nodeRef?.let { listOf(observed.candidates[it] ?: return unknown) }
                (named ?: candidates).mapNotNull { area ->
                    swipe(operation.direction, area, candidates, observed.masked, obstructions)
                }.singleOrNull() ?: unknown
            }
            is CuaOperation.SystemAction -> {
                if (screenHazard != null) CuaActionTarget(screenHazard) else CuaActionTarget(CuaActionClass.Select)
            }
            CuaOperation.Observe, CuaOperation.LaunchTarget -> CuaActionTarget(CuaActionClass.Observe)
        }
    }

    private fun tap(
        point: CuaPoint, named: LocalWindow.Candidate?, candidates: List<LocalWindow.Candidate>,
        masked: List<CuaMaskedRegion>, obstructions: List<NodeBounds>,
    ): CuaActionTarget {
        if (obstructions.any { it.contains(point) }) return unknown
        val maskedHits = masked.filter { it.bounds.contains(point) }
        if (maskedHits.isNotEmpty()) return if (maskedHits.any(CuaMaskedRegion::sensitive)) manual else unknown
        val hits = candidates.filter { it.bounds?.contains(point) == true }
        val actionHits = hits.filter { it.clickable || it.editable }
        val hit = actionHits.maxByOrNull { it.path.size } ?: return unknown
        val forwardedHazard = candidates.firstNotNullOfOrNull { node ->
            node.hazard.takeIf {
                node.bounds?.contains(point) == true || hit.path.isAncestorOf(node.path)
            }
        }
        if (forwardedHazard != null) return CuaActionTarget(forwardedHazard, hit)
        if (masked.any { hit.path.isAncestorOf(it.path) }) return unknown
        if (hits.any { !it.path.isInSameBranchAs(hit.path) }) return unknown
        if (named != null && named.fingerprint != hit.fingerprint) return unknown
        val identified = identify(hit, candidates) ?: return unknown
        return CuaActionTarget(CuaActionClass.Select, identified, CuaGesturePlan(point, point))
    }

    private fun swipe(
        direction: CuaSwipeDirection, area: LocalWindow.Candidate, candidates: List<LocalWindow.Candidate>,
        masked: List<CuaMaskedRegion>, obstructions: List<NodeBounds>,
    ): CuaActionTarget? {
        val bounds = area.bounds ?: return null
        if (direction !in area.scrollDirections || area.hazard != null) return null
        val vertical = direction == CuaSwipeDirection.Up || direction == CuaSwipeDirection.Down
        val width = bounds.right - bounds.left
        val height = bounds.bottom - bounds.top
        if ((if (vertical) height else width) < MIN_SCROLL_SPAN) return null
        val reverse = direction == CuaSwipeDirection.Up || direction == CuaSwipeDirection.Left
        for (fraction in listOf(50, 25, 75)) {
            val a = if (vertical) CuaPoint(bounds.left + width * fraction / 100, bounds.top + height / 4)
                else CuaPoint(bounds.left + width / 4, bounds.top + height * fraction / 100)
            val b = if (vertical) a.copy(y = bounds.bottom - height / 4)
                else a.copy(x = bounds.right - width / 4)
            val gesture = if (reverse) CuaGesturePlan(b, a) else CuaGesturePlan(a, b)
            if (obstructions.any(gesture::hits) || masked.any { gesture.hits(it.bounds) }) continue
            val unsafe = candidates.any { node ->
                node !== area && node.bounds?.let(gesture::hits) == true &&
                    (node.hazard != null || node.editable || (node.clickable && identify(node, candidates) == null) ||
                        (node.scrollDirections.isNotEmpty() && !node.path.isAncestorOf(area.path)) ||
                        !node.path.isInSameBranchAs(area.path))
            }
            if (!unsafe) return CuaActionTarget(CuaActionClass.Scroll, area, gesture)
        }
        return null
    }

    private fun List<Int>.isAncestorOf(other: List<Int>) = size < other.size && other.subList(0, size) == this

    private fun List<Int>.isInSameBranchAs(other: List<Int>) =
        this == other || isAncestorOf(other) || other.isAncestorOf(this)

    private fun identify(node: LocalWindow.Candidate, candidates: List<LocalWindow.Candidate>): LocalWindow.Candidate? {
        if (CuaNodePolicy.identified(node.label)) return node
        if (node.editable || node.label.isNotBlank()) return null
        val area = node.bounds ?: return null
        val label = candidates.singleOrNull {
            node.path.isAncestorOf(it.path) && it.role == CuaNodeRole.Text && it.hazard == null &&
                it.bounds?.let(area::overlaps) == true && CuaNodePolicy.identified(it.label)
        } ?: return null
        return node.copy(label = label.label, fingerprint = node.fingerprint + ":" + label.fingerprint)
    }

    private const val MIN_SCROLL_SPAN = 80
}
