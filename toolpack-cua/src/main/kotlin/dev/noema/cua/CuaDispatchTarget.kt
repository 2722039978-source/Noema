package dev.noema.cua

/** The exact owner, window generation and node examined before requesting a local approval. */
internal data class CuaDispatchTarget(
    val request: CuaStepRequest,
    val snapshot: UiTreeSnapshot,
    val candidate: LocalWindow.Candidate,
) {
    fun matches(
        current: CuaSessionView, task: CuaTaskAuthorization?, phase: CuaPhase,
        windowId: Int?, windowVersion: Long,
    ): Boolean = current.phase == phase && current.sessionId == request.step.sessionId &&
        snapshot.sessionId == request.step.sessionId && current.epoch == request.epoch && snapshot.epoch == request.epoch &&
        current.targetPackage == snapshot.packageName && snapshot.windowId == windowId &&
        snapshot.snapshotId == request.snapshotId && snapshot.windowVersion == windowVersion &&
        task?.owns(request.owner) == true && request.step.runId == request.owner.turn.runId && request.callerActive()

    fun matchesWindow(packageName: String, windowId: Int, displayId: Int, expectedDisplay: Int, unobscured: Boolean): Boolean =
        unobscured && packageName == snapshot.packageName && windowId == snapshot.windowId && displayId == expectedDisplay

    fun matchesCandidate(fresh: LocalWindow.Candidate): Boolean = fresh.fingerprint == candidate.fingerprint &&
        fresh.effective(request.action, request.forward) == candidate.effective(request.action, request.forward)
}
