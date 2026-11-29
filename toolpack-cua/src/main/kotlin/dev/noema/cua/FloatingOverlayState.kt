package dev.noema.cua

/** Coordinates are fractions of the usable display after insets, independent of rotation and pixel density. */
data class OverlayPosition(val x: Float, val y: Float) {
    init { require(x in 0f..1f && y in 0f..1f) }
}

sealed interface FloatingOverlayState {
    data object Hidden : FloatingOverlayState
    data class Collapsed(val sessionId: String, val position: OverlayPosition) : FloatingOverlayState
    data class Expanded(val sessionId: String, val position: OverlayPosition, val status: OverlayStatus) : FloatingOverlayState
    data class HiddenForApproval(val sessionId: String, val approvalId: String) : FloatingOverlayState
    data class Stopped(val sessionId: String, val reason: StopReason) : FloatingOverlayState
}

enum class OverlayStatus { Observing, AwaitingApproval, ExecutingStep, Paused }
enum class StopReason { User, Notification, VolumeKey, ProjectionRevoked, PermissionLost, Locked, HostCancelled }
