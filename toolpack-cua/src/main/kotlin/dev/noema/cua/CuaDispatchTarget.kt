package dev.noema.cua

/** The observed target window is usable only in the same task and generation. */
internal data class CuaDispatchTarget(
    val request: CuaStepRequest,
    val snapshot: UiTreeSnapshot,
) {
    fun matches(
        current: CuaSessionView, task: CuaTaskAuthorization?, phase: CuaPhase,
        windowId: Int?, windowVersion: Long,
    ): Boolean = current.phase == phase && current.sessionId == request.step.sessionId &&
        snapshot.sessionId == request.step.sessionId && current.epoch == request.epoch && snapshot.epoch == request.epoch &&
        current.targetPackage == snapshot.packageName && snapshot.windowId == windowId &&
        snapshot.snapshotId == request.snapshotId && snapshot.windowVersion == windowVersion &&
        task?.owns(request.owner) == true && request.step.runId == request.owner.turn.runId && request.callerActive()

}
