package dev.noema.storage

import dev.noema.agent.AgentEvent
import dev.noema.agent.AgentTurnState
import dev.noema.agent.ApprovalChallenge
import dev.noema.agent.CancelReason
import dev.noema.agent.DeliveryOutcome
import dev.noema.agent.ExecutionStep
import dev.noema.agent.LlmProtocol
import dev.noema.agent.ModelProfile
import dev.noema.agent.PauseReason
import dev.noema.agent.PermissionGate
import dev.noema.agent.PermissionRequest
import dev.noema.agent.PermissionSubject
import dev.noema.agent.ReasoningEffort
import dev.noema.agent.ResumeStage
import dev.noema.agent.RunFailure
import dev.noema.skills.CardEnvelope
import dev.noema.skills.CardIdentity
import dev.noema.skills.CardReadResult
import dev.noema.skills.DeepLinkTarget
import dev.noema.skills.SessionScope
import dev.noema.skills.SkillFailureCode
import dev.noema.skills.SkillKey
import dev.noema.skills.SkillResult
import dev.noema.skills.ToolEffectState
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import java.net.URI

internal object SessionJournalCodec {
    private val json = Json { ignoreUnknownKeys = true }

    data class Encoded(val kind: String, val data: String, val callId: String? = null, val cardId: String? = null)

    fun state(value: AgentTurnState): String = json.encodeToString(StateWire.serializer(), stateWire(value))
    fun state(value: String, scope: SessionScope.Persistent): AgentTurnState =
        json.decodeFromString(StateWire.serializer(), value).decode(scope)

    fun model(value: ModelProfile): String = json.encodeToString(ModelWire.serializer(), ModelWire(
        value.profileId, value.revision, value.modelId, value.endpoint.toASCIIString(), value.protocol.name, value.allowLocalLoopback,
    ))

    fun model(value: String): ModelProfile = json.decodeFromString(ModelWire.serializer(), value).let {
        ModelProfile(it.id, it.revision, it.model, URI.create(it.endpoint), LlmProtocol.valueOf(it.protocol), it.loopback)
    }

    fun event(value: AgentEvent): Encoded = when (value) {
        is AgentEvent.StateChanged -> Encoded("StateChanged", state(value.state), value.state.callId())
        is AgentEvent.AssistantText -> wire("AssistantText", EventWire(text = value.delta))
        is AgentEvent.UserSteering -> wire("UserSteering", EventWire(text = value.text, answerOffset = value.answerOffset))
        is AgentEvent.PublicSummary -> wire("PublicSummary", EventWire(text = value.summary))
        is AgentEvent.Usage -> wire("Usage", EventWire(attempt = value.attempt, tokens = value.tokens))
        is AgentEvent.ToolTiming -> wire("ToolTiming", EventWire(elapsedMs = value.elapsedMs, text = value.summary, untrustedResult = value.untrustedResult), value.callId)
        is AgentEvent.CardUpsert -> Encoded("CardUpsert", json.encodeToString(CardEnvelope.serializer(), value.card),
            value.card.callId, value.card.cardId)
        is AgentEvent.ApprovalResolved -> wire("ApprovalResolved", EventWire(text = value.approvalId, approved = value.accepted))
        is AgentEvent.EffectRecorded -> wire("EffectRecorded", EventWire(receipt = value.receiptRef), value.callId)
        is AgentEvent.ToolFailed -> wire("ToolFailed", EventWire(
            text = value.failure.userMessage, receipt = value.failure.receiptRef, reason = value.failure.code.name,
            effect = value.failure.effectState.name, recovery = value.failure.recoveryAction,
            skillId = value.skillId, modelSafe = value.failure.modelSafe,
        ), value.callId)
    }

    fun event(row: RunEventEntity, scope: SessionScope.Persistent): AgentEvent? = try {
        when (row.kind) {
            "StateChanged" -> AgentEvent.StateChanged(state(row.safeDataJson, scope))
            "CardUpsert" -> (card(row.safeDataJson, CardIdentity(requireNotNull(row.cardId), scope.turn.turnId,
                scope.turn.runId, requireNotNull(row.callId))) as? CardReadResult.Available)?.let { AgentEvent.CardUpsert(it.card) }
            else -> json.decodeFromString(EventWire.serializer(), row.safeDataJson).decode(row)
        }
    } catch (_: IllegalArgumentException) { null }

    fun card(value: String, owner: CardIdentity): CardReadResult = try {
        CardReadResult.fromWire(json.parseToJsonElement(value).jsonObject, owner)
    } catch (_: IllegalArgumentException) {
        CardReadResult.Unavailable(dev.noema.skills.CardReadError.InvalidCard, DeepLinkTarget.TurnAudit(owner.turnId, owner.callId))
    }

    private fun wire(kind: String, value: EventWire, callId: String? = null) =
        Encoded(kind, json.encodeToString(EventWire.serializer(), value), callId)

    fun name(value: AgentTurnState): String = when (value) {
        AgentTurnState.Input -> "Input"
        is AgentTurnState.Reasoning -> "Reasoning"
        is AgentTurnState.Tooling -> "Tooling"
        is AgentTurnState.Executing -> "Executing"
        is AgentTurnState.Delivered -> "Delivered"
        is AgentTurnState.AwaitingApproval -> "AwaitingApproval"
        is AgentTurnState.Paused -> "Paused"
        is AgentTurnState.Failed -> "Failed"
        is AgentTurnState.Cancelled -> "Cancelled"
    }

    private fun AgentTurnState.callId(): String? = when (this) {
        is AgentTurnState.Tooling -> callId
        is AgentTurnState.Executing -> (step as? ExecutionStep.Tool)?.callId
        is AgentTurnState.AwaitingApproval -> (challenge.request.subject as? PermissionSubject.Tool)?.callId
        else -> null
    }

    private fun stateWire(value: AgentTurnState): StateWire {
        val kind = name(value)
        return when (value) {
            AgentTurnState.Input -> StateWire(kind)
            is AgentTurnState.Reasoning -> StateWire(kind, attempt = value.attempt, effort = value.requested.permille)
            is AgentTurnState.Tooling -> StateWire(kind, callId = value.callId, skill = SkillWire(value.skill))
            is AgentTurnState.Executing -> when (val step = value.step) {
                is ExecutionStep.Tool -> StateWire(kind, callId = step.callId)
                is ExecutionStep.Delivery -> StateWire(kind, refs = step.opIds)
            }
            is AgentTurnState.Delivered -> StateWire(kind, reason = value.outcome.name, refs = value.receiptRefs)
            is AgentTurnState.AwaitingApproval -> StateWire(kind, approval = ApprovalWire(value.challenge))
            is AgentTurnState.Paused -> StateWire(kind, reason = value.reason.name, resume = value.resumeStage.name,
                text = value.checkpointRef)
            is AgentTurnState.Failed -> StateWire(kind, reason = value.reason.name, text = value.safeMessage)
            is AgentTurnState.Cancelled -> StateWire(kind, reason = value.reason.name, refs = value.receiptRefs)
        }
    }

    @Serializable
    private data class StateWire(
        val kind: String,
        val attempt: Int = 0,
        val effort: Int = 420,
        val callId: String? = null,
        val skill: SkillWire? = null,
        val approval: ApprovalWire? = null,
        val refs: List<String> = emptyList(),
        val reason: String? = null,
        val resume: String? = null,
        val text: String? = null,
        val version: Int = 1,
    ) {
        fun decode(scope: SessionScope.Persistent): AgentTurnState {
            require(version == 1)
            return when (kind) {
                "Input" -> AgentTurnState.Input
                "Reasoning" -> AgentTurnState.Reasoning(attempt, ReasoningEffort(effort / 1000f))
                "Tooling" -> AgentTurnState.Tooling(requireNotNull(callId), requireNotNull(skill).decode())
                "Executing" -> AgentTurnState.Executing(callId?.let { ExecutionStep.Tool(it) } ?: ExecutionStep.Delivery(refs))
                "Delivered" -> AgentTurnState.Delivered(DeliveryOutcome.valueOf(requireNotNull(reason)), refs)
                "AwaitingApproval" -> AgentTurnState.AwaitingApproval(requireNotNull(approval).decode(scope))
                "Paused" -> AgentTurnState.Paused(PauseReason.valueOf(requireNotNull(reason)), ResumeStage.valueOf(requireNotNull(resume)), text)
                "Failed" -> AgentTurnState.Failed(RunFailure.valueOf(requireNotNull(reason)), requireNotNull(text))
                "Cancelled" -> AgentTurnState.Cancelled(CancelReason.valueOf(requireNotNull(reason)), refs)
                else -> throw IllegalArgumentException("Unrecognized journal state")
            }
        }
    }

    @Serializable
    private data class EventWire(
        val attempt: Int? = null,
        val answerOffset: Int? = null,
        val tokens: dev.noema.agent.ModelUsage? = null,
        val text: String? = null,
        val approved: Boolean? = null,
        val elapsedMs: Long? = null,
        val untrustedResult: Boolean? = null,
        val receipt: String? = null,
        val reason: String? = null,
        val effect: String? = null,
        val recovery: DeepLinkTarget? = null,
        val skillId: String? = null,
        val modelSafe: Boolean = false,
        val version: Int = 1,
    ) {
        fun decode(row: RunEventEntity): AgentEvent? {
            require(version == 1)
            return when (row.kind) {
                "AssistantText" -> AgentEvent.AssistantText(requireNotNull(text))
                "UserSteering" -> AgentEvent.UserSteering(requireNotNull(text), requireNotNull(answerOffset).also { require(it >= 0) })
                "PublicSummary" -> AgentEvent.PublicSummary(requireNotNull(text))
                "Usage" -> AgentEvent.Usage(requireNotNull(attempt), requireNotNull(tokens))
                "ToolTiming" -> AgentEvent.ToolTiming(requireNotNull(row.callId), requireNotNull(elapsedMs).also { require(it >= 0) }, text, untrustedResult)
                "ApprovalResolved" -> AgentEvent.ApprovalResolved(requireNotNull(text), requireNotNull(approved))
                "EffectRecorded" -> AgentEvent.EffectRecorded(requireNotNull(row.callId), requireNotNull(receipt))
                "ToolFailed" -> AgentEvent.ToolFailed(requireNotNull(row.callId), SkillResult.Failure(
                    SkillFailureCode.valueOf(requireNotNull(reason)), requireNotNull(text),
                    ToolEffectState.valueOf(requireNotNull(effect)), recovery, receipt, modelSafe,
                ), skillId)
                else -> null
            }
        }
    }

    @Serializable
    private data class SkillWire(val id: String, val revision: String, val digest: String) {
        constructor(key: SkillKey) : this(key.skillId, key.revision, key.manifestDigest)
        fun decode() = SkillKey(id, revision, digest)
    }

    /** Stores what the user was shown. No execution grant is serializable. */
    @Serializable
    private data class ApprovalWire(
        val id: String,
        val gate: String,
        val argsDigest: String,
        val target: String,
        val epoch: Long,
        val summary: String,
        val expires: Long,
        val callId: String? = null,
        val skill: SkillWire? = null,
        val action: String? = null,
        val requestId: String? = null,
        val origin: String? = null,
        val sources: List<String> = emptyList(),
        val bodyDigest: String? = null,
    ) {
        constructor(challenge: ApprovalChallenge) : this(
            id = challenge.id, gate = challenge.request.gate.name, argsDigest = challenge.request.argsDigest,
            target = challenge.request.targetFingerprint, epoch = challenge.request.epoch, summary = challenge.humanSummary,
            expires = challenge.expiresAtUtcMs,
            callId = when (val subject = challenge.request.subject) {
                is PermissionSubject.Tool -> subject.callId
                is PermissionSubject.Egress -> subject.toolCallId
            },
            skill = (challenge.request.subject as? PermissionSubject.Tool)?.key?.let(::SkillWire),
            action = (challenge.request.subject as? PermissionSubject.Tool)?.actionClass,
            requestId = (challenge.request.subject as? PermissionSubject.Egress)?.requestId,
            origin = (challenge.request.subject as? PermissionSubject.Egress)?.origin,
            sources = (challenge.request.subject as? PermissionSubject.Egress)?.orderedSourceRefs.orEmpty(),
            bodyDigest = (challenge.request.subject as? PermissionSubject.Egress)?.bodyDigest,
        )

        fun decode(scope: SessionScope.Persistent): ApprovalChallenge {
            val kind = PermissionGate.valueOf(gate)
            val subject = if (kind == PermissionGate.Tool) {
                PermissionSubject.Tool(requireNotNull(callId), requireNotNull(skill).decode(), requireNotNull(action))
            } else PermissionSubject.Egress(requireNotNull(requestId), requireNotNull(origin), sources, requireNotNull(bodyDigest), callId)
            return ApprovalChallenge(id, PermissionRequest(scope, subject, argsDigest, target, epoch, kind), summary, expires)
        }
    }

    @Serializable
    private data class ModelWire(val id: String, val revision: String, val model: String, val endpoint: String, val protocol: String, val loopback: Boolean = false)
}
