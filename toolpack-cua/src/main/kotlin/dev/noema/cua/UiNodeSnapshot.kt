package dev.noema.cua

import java.util.Collections

data class NodeSensitivity(
    val isPassword: Boolean = false, val sensitiveInput: Boolean = false,
    val accessibilityDataSensitive: Boolean = false, val editable: Boolean = false,
    val unsafeAncestor: Boolean = false, val knownPublic: Boolean = false,
)

data class NodeBounds(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    init {
        require(left in 0f..1f && top in 0f..1f && right in left..1f && bottom in top..1f)
    }
}

data class PublicNodeFields(
    val nodeRef: String, val role: String, val safeLabel: String,
    val bounds: NodeBounds? = null, val actionRoles: Set<String> = emptySet(),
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
            with(sensitivity) {
                if (isPassword || sensitiveInput || accessibilityDataSensitive || editable || unsafeAncestor || !knownPublic) {
                    return Redacted
                }
            }
            return Visible(publicFields(), Collections.unmodifiableList(children().toList()))
        }
    }
}

data class UiTreeSnapshot(
    val snapshotId: String, val sessionId: String, val epoch: Long, val packageName: String,
    val windowId: Int, val windowVersion: Long, val roots: List<UiNodeSnapshot>, val truncated: Boolean,
)
