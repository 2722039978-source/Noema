package dev.noema.cua

import dev.noema.skills.CuaActionClass
import dev.noema.skills.SessionScope
import dev.noema.skills.TurnRef
import org.junit.Assert.*
import org.junit.Test

class CuaDispatchBoundaryTest {
    private val owner = SessionScope.Persistent(TurnRef("conversation", "turn", "run"))
    private val task = CuaTaskAuthorization("page", "conversation", owner)
    private var callerActive = true
    private val request = CuaStepRequest("snapshot", "node", CuaStepKey("session", "run", "call", "step", "a".repeat(64)),
        CuaActionClass.Scroll, true, owner, 4L, callerActive = { callerActive })
    private val snapshot = UiTreeSnapshot("snapshot", "session", 4L, "sample.app", 7, 11L, emptyList(), false)
    private val candidate = LocalWindow.Candidate(listOf(0), "node-fingerprint", "滚动区域", true, false, null)
    private val current = CuaSessionView(CuaPhase.AwaitingApproval, "session", "sample.app", 0, 4L)
    private val target = CuaDispatchTarget(request, snapshot, candidate)

    @Test fun approvalReturnAndDispatchRequireTheOriginalLiveRunSessionAndWindowGeneration() {
        fun matches(state: CuaSessionView = current, binding: CuaTaskAuthorization? = task,
            window: Int = 7, generation: Long = 11L) =
            target.matches(state, binding, CuaPhase.AwaitingApproval, window, generation)

        assertTrue(matches())
        assertFalse(matches(binding = null))
        assertFalse(matches(binding = task.copy(owner = owner.copy(turn = owner.turn.copy(runId = "other")))))
        assertFalse(matches(state = current.copy(sessionId = "other")))
        assertFalse(matches(state = current.copy(epoch = 5L)))
        assertFalse(matches(state = current.copy(phase = CuaPhase.Observing)))
        assertFalse(matches(state = current.copy(phase = CuaPhase.Stopped)))
        assertFalse(matches(state = current.copy(targetPackage = "other.app")))
        assertFalse(matches(window = 8))
        assertFalse(matches(generation = 12L))
        callerActive = false
        assertFalse(matches())
    }

    @Test fun obscurationOtherDisplaysAndChangedNodesCannotPassTheFinalTargetCheck() {
        assertTrue(target.matchesWindow("sample.app", 7, 0, 0, unobscured = true))
        assertFalse(target.matchesWindow("sample.app", 7, 0, 0, unobscured = false))
        assertFalse(target.matchesWindow("sample.app", 7, 1, 0, unobscured = true))
        assertFalse(target.matchesWindow("sample.app", 8, 0, 0, unobscured = true))
        assertFalse(target.matchesWindow("other.app", 7, 0, 0, unobscured = true))
        assertTrue(target.matchesCandidate(candidate))
        assertFalse(target.matchesCandidate(candidate.copy(fingerprint = "changed")))
        assertFalse(target.matchesCandidate(candidate.copy(canForward = false)))
        assertFalse(target.matchesCandidate(candidate.copy(hazard = CuaActionClass.Pay)))
    }
}
