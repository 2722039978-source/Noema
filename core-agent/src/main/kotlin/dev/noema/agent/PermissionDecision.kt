package dev.noema.agent

import dev.noema.skills.ExecutionGrantRef
import dev.noema.skills.SessionScope
import dev.noema.skills.SkillKey

enum class PermissionGate { Tool, ModelEgress, ToolEgress }
enum class DenyReason { OutsideScope, Unavailable, MissingOsGrant, Privacy, Stale, Stopped, UserRejected, InvalidTarget }

sealed interface PermissionSubject {
    data class Tool(val callId: String, val key: SkillKey, val actionClass: String) : PermissionSubject
    data class Egress(
        val requestId: String, val origin: String, val orderedSourceRefs: List<String>,
        val bodyDigest: String, val toolCallId: String? = null,
    ) : PermissionSubject
}

data class PermissionRequest(
    val scope: SessionScope, val subject: PermissionSubject, val argsDigest: String, val targetFingerprint: String,
    val epoch: Long, val gate: PermissionGate,
) {
    init {
        require(epoch >= 0 && targetFingerprint.isNotBlank())
        require(when (subject) {
            is PermissionSubject.Tool -> gate == PermissionGate.Tool
            is PermissionSubject.Egress -> if (subject.toolCallId == null) gate == PermissionGate.ModelEgress else gate == PermissionGate.ToolEgress
        })
    }
}

data class ApprovalChallenge(
    val id: String, val request: PermissionRequest, val humanSummary: String, val expiresAtUtcMs: Long,
)

sealed interface PermissionDecision {
    data class Allow(val grant: ExecutionGrantRef) : PermissionDecision
    data class Ask(val challenge: ApprovalChallenge) : PermissionDecision
    data class Deny(val reason: DenyReason, val explanation: String) : PermissionDecision
}

/** Approval IDs are lookup references. The issuer rechecks scope, epoch, expiry and consumption at dispatch. */
interface PermissionEngine {
    suspend fun evaluate(request: PermissionRequest, approvalId: String? = null): PermissionDecision
}
