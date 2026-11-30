package dev.noema.cua

import dev.noema.skills.CuaActionClass
import dev.noema.skills.CuaEffectState
import dev.noema.skills.CuaRisk
import dev.noema.skills.DecisionKind
import dev.noema.skills.SessionScope

enum class CuaPhase { Idle, Arming, Observing, Executing, HandedOff, Completed, Paused, Stopped }

data class CuaSessionView(
    val phase: CuaPhase = CuaPhase.Idle,
    val sessionId: String? = null,
    val targetPackage: String? = null,
    val displayId: Int = 0,
    val epoch: Long = 0,
    val stopReason: StopReason? = null,
    val stepLabel: String? = null,
)

data class CuaReadiness(
    val accessibilityConnected: Boolean,
    val overlayAllowed: Boolean,
    val notificationsAvailable: Boolean,
    val unlocked: Boolean,
    val volumeKeyObserved: Boolean,
)

data class CuaEligibleTarget(val packageName: String, val label: String)

/** Process-only association from an explicitly armed composer page to its first visible turn. */
internal data class CuaTaskAuthorization(
    val pageId: String,
    val conversationId: String?,
    val owner: SessionScope.Persistent? = null,
    val modelBinding: String? = null,
) {
    fun bind(pageId: String, conversationId: String?, turn: SessionScope.Persistent, modelBinding: String? = null): CuaTaskAuthorization? =
        if (owner == null && pageId == this.pageId && conversationId == this.conversationId &&
            (conversationId == null || conversationId == turn.turn.conversationId) && modelBinding == this.modelBinding
        ) copy(owner = turn) else null

    fun owns(scope: SessionScope): Boolean = owner == scope
}

data class CuaPoint(val x: Int, val y: Int)
enum class CuaSwipeDirection { Up, Down, Left, Right }
enum class CuaSystemAction { Back, Home }

sealed interface CuaOperation {
    data object LaunchTarget : CuaOperation
    data object Observe : CuaOperation
    data class Tap(val nodeRef: String?, val point: CuaPoint?) : CuaOperation {
        init { require((nodeRef == null) != (point == null)) }
    }
    data class Swipe(val direction: CuaSwipeDirection, val nodeRef: String?) : CuaOperation
    class InputText(val nodeRef: String, val value: String) : CuaOperation
    data class SystemAction(val action: CuaSystemAction) : CuaOperation
}

data class CuaStepRequest(
    val snapshotId: String?,
    val step: CuaStepKey,
    val operation: CuaOperation,
    val owner: SessionScope.Persistent,
    val epoch: Long,
    val callerActive: () -> Boolean,
)

data class CuaStepResult(
    val snapshotId: String?,
    val step: CuaStepKey,
    val effectiveClass: CuaActionClass,
    val safeTargetLabel: String,
    val risk: CuaRisk,
    val decision: DecisionKind,
    val effectState: CuaEffectState,
    val elapsedMs: Long,
    val reason: CuaBlockReason? = null,
)

data class CuaToolReceipt(val result: CuaStepResult, val record: CuaAuditRecord?)

data class CuaAuditRecord(
    val snapshotId: String,
    val targetPackage: String,
    val epoch: Long,
    val createdAtUtcMs: Long,
    val redactedNodeCount: Int,
    val snapshot: UiTreeSnapshot,
    val result: CuaStepResult? = null,
)

interface CuaOverlayControl {
    fun ready(sessionId: String): Boolean
    fun touchBounds(sessionId: String): NodeBounds?
    fun stop(sessionId: String)
    fun stopOwnedTurn(owner: SessionScope.Persistent)
}
