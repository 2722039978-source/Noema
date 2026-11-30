package dev.noema.cua

import java.util.Collections

data class NodeSensitivity(
    val isPassword: Boolean = false, val sensitiveInput: Boolean = false,
    val accessibilityDataSensitive: Boolean = false, val editable: Boolean = false,
    val unsafeAncestor: Boolean = false, val knownPublic: Boolean = false,
    val ordinaryEditable: Boolean = false,
) {
    internal val redacted get() = isPassword || sensitiveInput || accessibilityDataSensitive ||
        unsafeAncestor || !knownPublic || (editable && !ordinaryEditable)
}

/** Screen pixels, with exclusive right and bottom edges. */
data class NodeBounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    init { require(left < right && top < bottom) }
    internal val width get() = right - left
    internal val height get() = bottom - top
    internal val center get() = CuaPoint(left + width / 2, top + height / 2)
    internal fun contains(point: CuaPoint) = point.x in left until right && point.y in top until bottom
    internal fun overlaps(other: NodeBounds) = left < other.right && right > other.left && top < other.bottom && bottom > other.top
    internal fun intersection(other: NodeBounds): NodeBounds? = if (!overlaps(other)) null else
        NodeBounds(maxOf(left, other.left), maxOf(top, other.top), minOf(right, other.right), minOf(bottom, other.bottom))

    internal fun pixel(point: CuaPoint): CuaPoint? {
        if (!point.normalized) return null
        // Round to the nearest pixel and map 1000 to the last pixel inside the display.
        return CuaPoint(
            left + ((point.x.toLong() * (width - 1) + 500) / 1000).toInt(),
            top + ((point.y.toLong() * (height - 1) + 500) / 1000).toInt(),
        )
    }
}

data class PublicNodeFields(
    val nodeRef: String, val role: String, val safeLabel: String,
    val bounds: NodeBounds? = null, val clickable: Boolean = false, val scrollable: Boolean = false,
    val editable: Boolean = false, val manual: Boolean = false,
    val text: String? = null, val contentDesc: String? = null, val resourceId: String? = null,
) {
    init { require(nodeRef.isNotBlank() && safeLabel.codePointCount(0, safeLabel.length) <= 80) }
}

/** Only the local collector supplies flags. Read password/input metadata before constructing any text or child nodes. */
sealed interface UiNodeSnapshot {
    data object Redacted : UiNodeSnapshot
    @ConsistentCopyVisibility
    data class Visible internal constructor(val fields: PublicNodeFields, val children: List<UiNodeSnapshot>) : UiNodeSnapshot

    companion object {
        internal fun project(
            sensitivity: NodeSensitivity,
            publicFields: () -> PublicNodeFields,
            children: () -> List<UiNodeSnapshot>,
        ): UiNodeSnapshot {
            if (sensitivity.redacted) return Redacted
            return Visible(publicFields(), Collections.unmodifiableList(children().toList()))
        }
    }
}

data class UiTreeSnapshot(
    val snapshotId: String, val sessionId: String, val epoch: Long, val packageName: String,
    val windowId: Int, val windowVersion: Long, val roots: List<UiNodeSnapshot>, val truncated: Boolean,
    val displayBounds: NodeBounds? = null,
    val windowBounds: NodeBounds? = displayBounds,
)
