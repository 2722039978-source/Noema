package dev.noema.cua

import dev.noema.skills.CuaActionClass

/** The fingerprint binds app, window, target, recipient/value and current UI generation. */
data class CuaTarget(val packageName: String, val windowId: Int, val nodeRef: String, val fingerprint: String, val epoch: Long) {
    init { require(packageName.isNotBlank() && nodeRef.isNotBlank() && fingerprint.isNotBlank() && epoch >= 0) }
}

enum class HumanFinalStep(val effectiveClass: CuaActionClass) {
    Pay(CuaActionClass.Pay), Transfer(CuaActionClass.Transfer), GrantSensitivePermission(CuaActionClass.GrantSensitivePermission),
    SensitiveInput(CuaActionClass.Handoff),
}

data class CuaStepKey(val sessionId: String, val runId: String, val callId: String, val stepId: String, val argsDigest: String) {
    init { require(argsDigest.matches(Regex("[0-9a-f]{64}"))) }
}
/** Only the full module's local collector can construct the fresh effective action. */
@ConsistentCopyVisibility
data class ObservedCuaTarget internal constructor(val target: CuaTarget, val effectiveClass: CuaActionClass, val step: CuaStepKey)
sealed interface CuaAction {
    val target: CuaTarget
    sealed interface Automatable : CuaAction { val effect: CuaActionClass }

    data class Observe(override val target: CuaTarget) : Automatable { override val effect get() = CuaActionClass.Observe }
    data class Scroll(override val target: CuaTarget, val forward: Boolean) : Automatable { override val effect get() = CuaActionClass.Scroll }
    data class Select(override val target: CuaTarget) : Automatable { override val effect get() = CuaActionClass.Select }
    data class Edit(override val target: CuaTarget, val textRef: String) : Automatable { override val effect get() = CuaActionClass.Edit }
    data class Send(override val target: CuaTarget) : Automatable { override val effect get() = CuaActionClass.Send }
    data class Delete(override val target: CuaTarget) : Automatable { override val effect get() = CuaActionClass.Delete }
    data class Handoff(override val target: CuaTarget, val step: HumanFinalStep) : CuaAction
}

enum class LocalDecision { Allow, Ask, Deny }
enum class CuaBlockReason { TargetChanged, UnknownEffect, PolicyDenied, InvalidApproval, TargetNotVisible, NeedsManual, SelectorNotFound }
data class CuaApprovalClaim(val id: String, val step: CuaStepKey, val target: CuaTarget, val effect: CuaActionClass)

/** The trusted local ledger verifies issuance, current epoch, expiry and atomically consumes the one-use approval.
 * Called under the same final dispatch gate as emergency stop. An unissued/faked claim always returns false. */
fun interface CuaApprovalConsumer { fun consumeIfCurrent(claim: CuaApprovalClaim): Boolean }

sealed interface CuaDisposition {
    data class Blocked(val reason: CuaBlockReason) : CuaDisposition
    data class HumanOnly(val target: CuaTarget, val step: HumanFinalStep) : CuaDisposition
    data class Ask(val action: CuaAction.Automatable) : CuaDisposition
    @ConsistentCopyVisibility
    data class Eligible internal constructor(val action: CuaAction.Automatable) : CuaDisposition
    @ConsistentCopyVisibility
    data class Approved internal constructor(val action: CuaAction.Automatable, val approvalId: String) : CuaDisposition
}

/** Call intercept at the final gate, including after a local approval. The injected policy may only tighten it.
 * HumanOnly can open a trusted handoff preview; it carries no action the dispatcher can execute.
 * Ask still requires a consumed, context-bound receipt. Eligible is a classification, not an OS execution ticket. */
fun interface CuaSafetyInterceptor {
    fun localPolicy(action: CuaAction, observed: ObservedCuaTarget): LocalDecision

    companion object {
        fun intercept(
            action: CuaAction, observed: ObservedCuaTarget, policy: CuaSafetyInterceptor,
            approval: CuaApprovalClaim? = null, consumer: CuaApprovalConsumer? = null,
        ): CuaDisposition {
            if (action.target != observed.target) return CuaDisposition.Blocked(CuaBlockReason.TargetChanged)
            val decision = policy.localPolicy(action, observed)
            if (decision == LocalDecision.Deny) return CuaDisposition.Blocked(CuaBlockReason.PolicyDenied)
            val humanStep = HumanFinalStep.entries.firstOrNull { it.effectiveClass == observed.effectiveClass }
            if (humanStep != null) return CuaDisposition.HumanOnly(action.target, humanStep)
            val executable = when (action) {
                is CuaAction.Automatable -> action
                is CuaAction.Handoff -> return CuaDisposition.HumanOnly(action.target, action.step)
            }
            if (executable.effect != observed.effectiveClass) return CuaDisposition.Blocked(CuaBlockReason.UnknownEffect)
            val needsApproval = decision == LocalDecision.Ask || executable is CuaAction.Send || executable is CuaAction.Delete
            if (!needsApproval) return CuaDisposition.Eligible(executable)
            if (approval == null) return CuaDisposition.Ask(executable)
            if (approval.step != observed.step || approval.target != observed.target || approval.effect != executable.effect) {
                return CuaDisposition.Blocked(CuaBlockReason.InvalidApproval)
            }
            return if (consumer?.consumeIfCurrent(approval) == true) CuaDisposition.Approved(executable, approval.id)
                else CuaDisposition.Blocked(CuaBlockReason.InvalidApproval)
        }
    }
}
