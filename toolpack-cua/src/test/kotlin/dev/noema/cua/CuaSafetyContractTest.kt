package dev.noema.cua

import dev.noema.skills.CuaActionClass
import org.junit.Assert.*
import org.junit.Test

class CuaSafetyContractTest {
    private val target = CuaTarget("pkg", 1, "node", "fingerprint", 2)

    private val step = CuaStepKey("session", "run", "call", "step", "a".repeat(64))
    private fun observe(effect: CuaActionClass) = ObservedCuaTarget(target, effect, step)

    @Test fun validatedApprovalCanBeConsumedOnlyForItsActualStep() {
        val action = CuaAction.Send(target)
        val seen = observe(action.effect)
        val permit = CuaApprovalClaim("one-use", step, target, action.effect)
        val policy = CuaSafetyInterceptor { _, _ -> LocalDecision.Allow }
        var available = true
        val journal = CuaApprovalConsumer { available.also { available = false } }
        assertTrue(CuaSafetyInterceptor.intercept(action, seen, policy, permit.copy(step = step.copy(callId = "other")), journal) is CuaDisposition.Blocked)
        assertTrue(available)
        assertTrue(CuaSafetyInterceptor.intercept(action, seen, policy, permit, journal) is CuaDisposition.Approved)
        assertTrue(CuaSafetyInterceptor.intercept(action, seen, policy, permit, journal) is CuaDisposition.Blocked)
    }

    @Test fun stoppedSessionCannotOpenEvenAHandoffPreview() {
        val deny = CuaSafetyInterceptor { _, _ -> LocalDecision.Deny }
        assertTrue(CuaSafetyInterceptor.intercept(CuaAction.Handoff(target, HumanFinalStep.Transfer),
            observe(CuaActionClass.Transfer), deny) is CuaDisposition.Blocked)
    }

    @Test fun sensitiveSubtreesArePrunedBeforeReadingFields() {
        val flags = listOf(NodeSensitivity(isPassword = true), NodeSensitivity(sensitiveInput = true),
            NodeSensitivity(accessibilityDataSensitive = true), NodeSensitivity(editable = true, knownPublic = true),
            NodeSensitivity(unsafeAncestor = true, knownPublic = true), NodeSensitivity())
        for (flag in flags) {
            val node = UiNodeSnapshot.project(flag, publicFields = { error("read private fields") },
                children = { error("visited private children") })
            assertEquals(UiNodeSnapshot.Redacted, node)
        }
    }

    @Test fun knownPublicNodesCanProduceAnActualPreview() {
        val fields = PublicNodeFields("node", "button", "列表")
        val result = UiNodeSnapshot.project(NodeSensitivity(knownPublic = true), { fields }, { emptyList() })
        assertEquals(fields, (result as UiNodeSnapshot.Visible).fields)
    }

    @Test fun terminalActionsCannotBecomeDispatchableThroughAnAliasOrAnAllowPolicy() {
        val allow = CuaSafetyInterceptor { _, _ -> LocalDecision.Allow }
        for (step in HumanFinalStep.entries) {
            val disguised = CuaAction.Select(target)
            val actual = observe(step.effectiveClass)
            assertTrue(CuaSafetyInterceptor.intercept(disguised, actual, allow) is CuaDisposition.HumanOnly)
            assertTrue(CuaSafetyInterceptor.intercept(CuaAction.Handoff(target, step),
                observe(CuaActionClass.Select), allow) is CuaDisposition.HumanOnly)
        }
        assertTrue(CuaSafetyInterceptor.intercept(CuaAction.Select(target),
            observe(CuaActionClass.Unknown), allow) is CuaDisposition.Blocked)
    }

    @Test fun sendAndDeleteCannotSkipApprovalAndPolicyMayStillDeny() {
        for (action in listOf(CuaAction.Send(target), CuaAction.Delete(target))) {
            val observed = observe(action.effect)
            assertTrue(CuaSafetyInterceptor.intercept(action, observed,
                CuaSafetyInterceptor { _, _ -> LocalDecision.Allow }) is CuaDisposition.Ask)
            assertTrue(CuaSafetyInterceptor.intercept(action, observed,
                CuaSafetyInterceptor { _, _ -> LocalDecision.Deny }) is CuaDisposition.Blocked)
        }
    }
}
