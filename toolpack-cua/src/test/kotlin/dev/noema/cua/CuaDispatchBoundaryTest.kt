package dev.noema.cua

import dev.noema.skills.CuaActionClass
import dev.noema.skills.SessionScope
import dev.noema.skills.TurnRef
import org.junit.Assert.*
import org.junit.Test

class CuaDispatchBoundaryTest {
    private val owner = SessionScope.Persistent(TurnRef("conversation", "turn", "run"))
    private val task = CuaTaskAuthorization("page", "conversation", owner, "active-model")
    private var callerActive = true
    private val request = CuaStepRequest("snapshot", CuaStepKey("session", "run", "call", "step", "a".repeat(64)),
        CuaOperation.Tap("n1", null), owner, 4L, modelBinding = "active-model", callerActive = { callerActive })
    private val snapshot = UiTreeSnapshot("snapshot", "session", 4L, "sample.app", 7, 11L, emptyList(), false)
    private val current = CuaSessionView(CuaPhase.Observing, "session", "sample.app", 0, 4L)
    private val target = CuaDispatchTarget(request, snapshot)

    @Test fun dispatchRequiresTheLiveRunSessionWindowAndModel() {
        fun matches(state: CuaSessionView = current, binding: CuaTaskAuthorization? = task,
            window: Int = 7) = target.matches(state, binding, CuaPhase.Observing, window)

        assertTrue(matches())
        assertFalse(matches(binding = null))
        assertFalse(matches(binding = task.copy(owner = owner.copy(turn = owner.turn.copy(runId = "other")))))
        assertFalse(matches(binding = task.copy(modelBinding = "changed-origin")))
        assertFalse(matches(state = current.copy(sessionId = "other")))
        assertFalse(matches(state = current.copy(epoch = 5L)))
        assertFalse(matches(state = current.copy(phase = CuaPhase.Executing)))
        assertFalse(matches(state = current.copy(phase = CuaPhase.HandedOff)))
        assertFalse(matches(state = current.copy(phase = CuaPhase.Stopped)))
        assertFalse(matches(state = current.copy(targetPackage = "other.app")))
        assertFalse(matches(window = 8))
        callerActive = false
        assertFalse(matches())
    }

    @Test fun snapshotsAreOptionalButAProvidedNodeSnapshotMustMatch() {
        assertTrue(CuaDispatchTarget(request.copy(snapshotId = null), snapshot)
            .matches(current, task, CuaPhase.Observing, 7))
        assertFalse(CuaDispatchTarget(request.copy(snapshotId = "expired"), snapshot)
            .matches(current, task, CuaPhase.Observing, 7))
        val coordinate = request.copy(snapshotId = "expired", operation = CuaOperation.Tap(null, CuaPoint(700, 400)))
        assertTrue(CuaDispatchTarget(coordinate, snapshot.copy(windowVersion = 12L))
            .matches(current, task, CuaPhase.Observing, 7))
    }

    @Test fun changedHitOnTheSamePathCannotPassTheFinalTargetCheck() {
        val button = candidate(listOf(0), "n1", NodeBounds(10, 10, 80, 60), "Open details")
        val plan = CuaGesturePlan(CuaPoint(45, 35), CuaPoint(45, 35))
        val first = CuaActionTarget(CuaActionClass.Select, button, plan)
        assertTrue(first.matches(first))
        assertFalse(first.matches(first.copy(gesture = CuaGesturePlan(CuaPoint(46, 36), CuaPoint(46, 36)))))
        assertFalse(first.matches(first.copy(candidate = button.copy(fingerprint = "changed"))))
        assertFalse(first.matches(first.copy(effect = CuaActionClass.Pay)))
    }
}

internal fun candidate(
    path: List<Int>, identity: String, bounds: NodeBounds, label: String,
    clickable: Boolean = true, editable: Boolean = false, focused: Boolean = false,
    scrollDirections: Set<CuaSwipeDirection> = emptySet(), hazard: CuaActionClass? = null,
    role: CuaNodeRole = CuaNodeRole.Action,
) = LocalWindow.Candidate(path, identity, identity + "-semantic", identity + "-fingerprint", label, role,
    bounds, clickable, editable, focused, scrollDirections, hazard)
