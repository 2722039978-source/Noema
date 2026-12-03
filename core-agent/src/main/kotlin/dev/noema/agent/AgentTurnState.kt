package dev.noema.agent

import dev.noema.skills.CardEnvelope
import dev.noema.skills.SkillKey
import dev.noema.skills.SkillFailureCode
import dev.noema.skills.SkillResult
import dev.noema.skills.TurnRef

enum class ResumeStage { Input, Reasoning, Tooling, Executing }
enum class PauseReason {
    User, MissingCredential, MissingGrant, ApprovalExpired, Budget, Conflict, EffectUnknown, ProcessDeath,
    BackgroundRestricted, ModelRequestEncoding, ModelContinuationUnavailable,
}
enum class DeliveryOutcome { Completed, Partial }
enum class CancelReason { User, EmergencyStop }
enum class RunFailure { Provider, Protocol, InvalidInput, Tool, Verification }

sealed interface AgentTurnState {
    data object Input : AgentTurnState
    data class Reasoning(val attempt: Int, val requested: ReasoningEffort) : AgentTurnState
    data class Tooling(val callId: String, val skill: SkillKey) : AgentTurnState
    data class Executing(val step: ExecutionStep) : AgentTurnState
    data class Delivered(val outcome: DeliveryOutcome, val receiptRefs: List<String>) : AgentTurnState
    data class AwaitingApproval(val challenge: ApprovalChallenge) : AgentTurnState
    data class Paused(val reason: PauseReason, val resumeStage: ResumeStage, val checkpointRef: String?) : AgentTurnState
    data class Failed(val reason: RunFailure, val safeMessage: String) : AgentTurnState
    data class Cancelled(val reason: CancelReason, val receiptRefs: List<String>) : AgentTurnState
}

sealed interface ExecutionStep {
    data class Tool(val callId: String) : ExecutionStep
    data class Delivery(val opIds: List<String>) : ExecutionStep
}

/** UI-visible events only. Raw provider reasoning and proof tokens never enter the Journal. */
sealed interface AgentEvent {
    data class Usage(val attempt: Int, val tokens: ModelUsage) : AgentEvent
    data class StateChanged(val state: AgentTurnState) : AgentEvent
    data class AssistantText(val delta: String) : AgentEvent
    data class UserSteering(val text: String, val answerOffset: Int) : AgentEvent
    data class PublicSummary(val summary: String) : AgentEvent
    data class ToolTiming(val callId: String, val elapsedMs: Long, val summary: String? = null, val untrustedResult: Boolean? = null) : AgentEvent
    data class CardUpsert(val card: CardEnvelope) : AgentEvent
    data class ApprovalResolved(val approvalId: String, val accepted: Boolean) : AgentEvent
    data class EffectRecorded(val callId: String, val receiptRef: String) : AgentEvent
    data class ToolFailed(val callId: String, val failure: SkillResult.Failure, val skillId: String? = null) : AgentEvent
}

data class JournalEntry(val turn: TurnRef, val seq: Long, val occurredAtUtcMs: Long, val event: AgentEvent) {
    init { require(seq > 0) }
}

/** Detail is available for locally authored failures. Other failures share only a typed outcome. */
fun SkillResult.Failure.safeModelMessage(): String =
    userMessage.takeIf { modelSafe }?.let(::boundedOutcomeText) ?: when (code) {
        SkillFailureCode.Denied -> "工具权限或目标未通过本机复核"
        SkillFailureCode.Unavailable -> "工具当前不可用"
        SkillFailureCode.InvalidArguments -> "工具参数无效，请核对已披露的参数结构"
        SkillFailureCode.LimitExceeded -> "工具操作超过本机限额"
        SkillFailureCode.VerificationFailed -> "工具结果未通过本机核验"
        SkillFailureCode.EffectUnknown -> "工具操作结果无法核验"
        SkillFailureCode.Cancelled -> "工具操作已取消"
    }

private val outcomeWhitespace = Regex("[\\p{Z}\\p{Cc}\\p{Cf}]+")

internal fun boundedOutcomeText(text: String): String? = text.replace(outcomeWhitespace, " ").trim()
    .take(160).trimEnd { it.isWhitespace() || it.isHighSurrogate() }.takeIf(String::isNotEmpty)
