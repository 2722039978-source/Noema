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
    val stepLabel: CuaOverlayText? = null,
    val userPaused: Boolean = false,
    val stepNumber: Int = 0,
    val allowedPackages: Set<String> = emptySet(),
    val recentsHandoff: Boolean = false,
)

data class CuaReadiness(
    val accessibilityConnected: Boolean,
    val overlayAllowed: Boolean,
    val notificationsAvailable: Boolean,
    val unlocked: Boolean,
    val volumeKeyObserved: Boolean,
)

data class CuaEligibleTarget(val packageName: String, val label: String)

/** Process-only authorization. Only a fresh, visible registration can replace the current turn binding. */
internal data class CuaTaskAuthorization(
    val pageId: String,
    val conversationId: String?,
    val owner: SessionScope.Persistent? = null,
    val modelBinding: String? = null,
    private val previousRuns: Set<String> = emptySet(),
) {
    fun bind(
        pageId: String, conversationId: String?, turn: SessionScope.Persistent, modelBinding: String? = null,
    ): CuaTaskAuthorization? {
        if (pageId.isBlank() || modelBinding?.isBlank() == true) return null
        val turnConversation = turn.turn.conversationId
        if (owner == null) {
            if (pageId != this.pageId || conversationId != this.conversationId || modelBinding != this.modelBinding ||
                (conversationId != null && conversationId != turnConversation)
            ) return null
            return copy(conversationId = turnConversation, owner = turn)
        }
        if (conversationId != this.conversationId || turnConversation != this.conversationId ||
            turn.turn.runId == owner.turn.runId || turn.turn.runId in previousRuns
        ) return null
        return copy(pageId = pageId, owner = turn, modelBinding = modelBinding, previousRuns = previousRuns + owner.turn.runId)
    }

    fun owns(scope: SessionScope): Boolean = owner == scope
}

data class CuaPoint(val x: Int, val y: Int)
internal val CuaPoint.normalized get() = x in 0..1000 && y in 0..1000
enum class CuaSwipeDirection { Up, Down, Left, Right }
enum class CuaSystemAction { Back, Home }
enum class CuaNodeGesture { LongPress, DoubleTap, DragDrop, ImeAction, ImeNext, ImePrevious }

sealed interface CuaOperation {
    data object Recents : CuaOperation
    data class NodeGesture(val kind: CuaNodeGesture, val nodeRef: String, val destination: String? = null) : CuaOperation {
        init {
            require(nodeRef.matches(Regex("n[1-9][0-9]{0,2}")))
            require((destination != null) == (kind == CuaNodeGesture.DragDrop))
            require(destination == null || destination != nodeRef && destination.matches(Regex("n[1-9][0-9]{0,2}")))
        }
    }
    data class SwitchApp(val packageName: String) : CuaOperation
    data object LaunchTarget : CuaOperation
    data object Observe : CuaOperation
    data class Tap(
        val nodeRef: String?, val point: CuaPoint?, val selector: ElementSelector? = null,
    ) : CuaOperation {
        init { require(listOfNotNull(nodeRef, point, selector).size == 1 && point?.normalized != false) }
    }
    data class Swipe(
        val direction: CuaSwipeDirection? = null, val nodeRef: String? = null,
        val start: CuaPoint? = null, val end: CuaPoint? = null,
        val point: CuaPoint? = null, val selector: ElementSelector? = null,
    ) : CuaOperation {
        init {
            require(if (direction != null) start == null && end == null && point?.normalized != false &&
                listOfNotNull(nodeRef, point, selector).size <= 1
                else nodeRef == null && point == null && selector == null &&
                    start?.normalized == true && end?.normalized == true && start != end)
        }
    }
    class InputText(
        val nodeRef: String?, val value: String, val point: CuaPoint? = null, val selector: ElementSelector? = null,
    ) : CuaOperation {
        init { require(listOfNotNull(nodeRef, point, selector).size == 1 && point?.normalized != false) }
    }
    data class SystemAction(val action: CuaSystemAction) : CuaOperation
}

internal val CuaOperation.nodeRef: String? get() = when (this) {
    is CuaOperation.NodeGesture -> nodeRef
    is CuaOperation.Tap -> nodeRef
    is CuaOperation.Swipe -> nodeRef
    is CuaOperation.InputText -> nodeRef
    else -> null
}

internal val CuaOperation.selector: ElementSelector? get() = when (this) {
    is CuaOperation.Tap -> selector
    is CuaOperation.Swipe -> selector
    is CuaOperation.InputText -> selector
    else -> null
}

data class CuaStepRequest(
    val snapshotId: String?,
    val step: CuaStepKey,
    val operation: CuaOperation,
    val owner: SessionScope.Persistent,
    val epoch: Long,
    val modelBinding: String? = null,
    val captureImage: Boolean = true,
    val scriptId: String? = null,
    val condition: CuaScriptTarget? = null,
    val scriptIndex: Int? = null,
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

/** JPEG bytes belong only to the in-memory tool invocation. Audit records contain the sanitized tree. */
data class CuaToolReceipt(
    val result: CuaStepResult, val record: CuaAuditRecord?, val screenshotJpeg: ByteArray? = null,
    val conditionMatched: Boolean? = null,
)

data class CuaAuditRecord(
    val snapshotId: String,
    val targetPackage: String,
    val epoch: Long,
    val createdAtUtcMs: Long,
    val redactedNodeCount: Int,
    val snapshot: UiTreeSnapshot,
    val result: CuaStepResult? = null,
)

data class CuaOverlayText(@param:androidx.annotation.StringRes val resource: Int, val argument: String? = null) {
    fun resolve(resources: android.content.res.Resources): String =
        if (argument == null) resources.getString(resource) else resources.getString(resource, argument)
}

internal fun CuaNodeGesture.overlayText() = CuaOverlayText(when (this) {
    CuaNodeGesture.LongPress -> R.string.cua_overlay_long_press
    CuaNodeGesture.DoubleTap -> R.string.cua_overlay_double_tap
    CuaNodeGesture.DragDrop -> R.string.cua_overlay_drag_drop
    CuaNodeGesture.ImeAction -> R.string.cua_overlay_ime_action
    CuaNodeGesture.ImeNext -> R.string.cua_overlay_ime_next
    CuaNodeGesture.ImePrevious -> R.string.cua_overlay_ime_previous
})

data class CuaOverlayReview(val id: String, val packageName: String, val actionLabel: CuaOverlayText, val entityLabel: String)

interface CuaOverlayControl {
    fun review(sessionId: String, review: CuaOverlayReview, decide: (Boolean) -> Unit): Boolean = false
    fun clearReview(sessionId: String, reviewId: String) = Unit
    fun ownsWindow(sessionId: String, windowId: Int): Boolean = false
    fun ready(sessionId: String): Boolean
    fun touchBounds(sessionId: String): NodeBounds?
    fun stop(sessionId: String)
    fun stopOwnedTurn(owner: SessionScope.Persistent)
}
