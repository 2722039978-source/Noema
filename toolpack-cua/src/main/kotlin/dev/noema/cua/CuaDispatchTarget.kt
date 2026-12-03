package dev.noema.cua

/** The window remains bound to the current turn. Node references are additionally scoped to a delivered tree. */
internal data class CuaDispatchTarget(
    val request: CuaStepRequest,
    val snapshot: UiTreeSnapshot,
    val destination: LocalWindow.Candidate? = null,
) {
    fun matches(
        current: CuaSessionView, task: CuaTaskAuthorization?, phase: CuaPhase,
        windowId: Int?,
    ): Boolean = request.isCurrent(current, task, phase) &&
        snapshot.sessionId == request.step.sessionId && snapshot.epoch == request.epoch &&
        current.targetPackage == snapshot.packageName && snapshot.windowId == windowId &&
        (request.operation.nodeRef == null || request.snapshotId == null || snapshot.snapshotId == request.snapshotId)
}

internal fun CuaStepRequest.isCurrent(current: CuaSessionView, task: CuaTaskAuthorization?, phase: CuaPhase): Boolean =
    current.phase == phase && current.sessionId == step.sessionId && current.epoch == epoch &&
        task?.let { it.owns(owner) && it.modelBinding == modelBinding } == true && step.runId == owner.turn.runId && callerActive()
