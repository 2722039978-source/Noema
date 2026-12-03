package dev.noema.agent

import dev.noema.skills.ExecutionGrantRef
import dev.noema.skills.SessionScope
import java.net.URI
import java.util.Locale
import java.util.UUID

fun interface ModelEgressGate {
    suspend fun consume(request: LlmRequest, serializedBodySha256: String): Boolean
}

/** Facts come from local resource owners. A missing record means the effect is unverified. */
fun interface PermissionFactsProvider {
    fun current(request: PermissionRequest): PermissionFacts?
}

data class PermissionFacts(
    val epoch: Long,
    val available: Boolean = true,
    val insideSelectedScope: Boolean = true,
    val osAuthorized: Boolean = true,
    val privacyAllows: Boolean = true,
    val durableEffect: Boolean = false,
    val requiresConfirmation: Boolean = false,
    val lowRisk: Boolean = false,
    val humanSummary: String = "[CONFIRM-ACTION]",
)

class LocalPermissionEngine(
    private val facts: PermissionFactsProvider,
    private val nowUtcMs: () -> Long = System::currentTimeMillis,
) : RunPermissionBoundary, ModelEgressGate {
    private data class Pending(val challenge: ApprovalChallenge, var approved: Boolean = false)
    private data class Ticket(
        val request: PermissionRequest,
        val grant: ExecutionGrantRef,
        val approvalId: String?,
        val expiresAt: Long,
    )
    private data class EffectIdentity(val scope: SessionScope, val gate: PermissionGate, val callId: String)

    private val lock = Any()
    private val approvals = mutableMapOf<String, Pending>()
    private val tickets = mutableMapOf<String, Ticket>()
    private val dispatched = mutableSetOf<EffectIdentity>()
    private val rejected = mutableSetOf<PermissionRequest>()
    private val stopped = mutableSetOf<SessionScope>()

    override suspend fun evaluate(request: PermissionRequest, approvalId: String?): PermissionDecision = synchronized(lock) {
        val now = nowUtcMs()
        expire(now)
        val bound = request.frozen()
        val local = facts.current(bound)
        val denied = hardDenial(bound, local)
        if (denied != null) return@synchronized denied
        checkNotNull(local)
        if (approvalId != null) {
            val pending = approvals[approvalId]
            if (pending?.approved != true || pending.challenge.request != bound) {
                return@synchronized deny(DenyReason.Stale, "[APPROVAL-STALE]")
            }
            return@synchronized allow(bound, approvalId, pending.challenge.expiresAtUtcMs)
        }
        if (needsConfirmation(bound, local)) {
            val existing = approvals.values.firstOrNull { it.challenge.request == bound }
            if (existing != null) return@synchronized PermissionDecision.Ask(existing.challenge)
            val expiresAt = now + if (isCua(bound)) 30_000 else 120_000
            val challenge = ApprovalChallenge(UUID.randomUUID().toString(), bound, local.humanSummary, expiresAt)
            approvals[challenge.id] = Pending(challenge)
            return@synchronized PermissionDecision.Ask(challenge)
        }
        allow(bound, null, now + 120_000)
    }

    override fun approveFromTrustedUi(approvalId: String, scope: SessionScope, epoch: Long): Boolean = synchronized(lock) {
        expire(nowUtcMs())
        val pending = approvals[approvalId] ?: return@synchronized false
        val request = pending.challenge.request
        if (pending.approved || request.scope != scope || request.epoch != epoch ||
            hardDenial(request, facts.current(request)) != null
        ) return@synchronized false
        pending.approved = true
        true
    }

    override fun denyFromTrustedUi(approvalId: String, scope: SessionScope, epoch: Long): Boolean = synchronized(lock) {
        expire(nowUtcMs())
        val request = approvals[approvalId]?.challenge?.request ?: return@synchronized false
        if (request.scope != scope || request.epoch != epoch) return@synchronized false
        approvals.remove(approvalId)
        tickets.values.removeAll { it.approvalId == approvalId }
        rejected.add(request)
        true
    }

    override fun consumeTool(request: PermissionRequest, grant: ExecutionGrantRef): Boolean = synchronized(lock) {
        request.gate == PermissionGate.Tool && consumeTicket(request, grant)
    }

    fun consumeToolEgress(request: PermissionRequest, grant: ExecutionGrantRef): Boolean = synchronized(lock) {
        request.gate == PermissionGate.ToolEgress && consumeTicket(request, grant)
    }

    override suspend fun consume(request: LlmRequest, serializedBodySha256: String): Boolean = synchronized(lock) {
        val egress = request.egress
        val ticket = tickets[egress.grantId] ?: return@synchronized false
        val bound = modelEgressPermission(
            request.scope, request.profile, request.requestId, request.requiredSourceRefs,
            serializedBodySha256, ticket.request.epoch,
        )
        if (egress.bodyDigest != serializedBodySha256 || egress.endpoint != request.profile.endpoint ||
            egress.requestId != request.requestId || egress.sourceRefs != request.requiredSourceRefs
        ) return@synchronized false
        bound == ticket.request && consumeTicket(bound, ticket.grant)
    }

    override fun invalidateRun(scope: SessionScope) {
        synchronized(lock) {
            stopped.add(scope)
            tickets.values.removeAll { it.request.scope == scope }
            approvals.values.removeAll { it.challenge.request.scope == scope }
            rejected.removeAll { it.scope == scope }
            dispatched.removeAll { it.scope == scope }
        }
    }

    private fun consumeTicket(request: PermissionRequest, grant: ExecutionGrantRef): Boolean {
        expire(nowUtcMs())
        val ticket = tickets[grant.id] ?: return false
        if (ticket.grant != grant || ticket.request != request) return false
        tickets.remove(grant.id)
        val approved = ticket.approvalId?.let { approvals.remove(it)?.approved } == true
        val current = facts.current(request)
        if (hardDenial(request, current) != null) return false
        if (needsConfirmation(request, checkNotNull(current)) && !approved) return false
        return dispatched.add(request.effectIdentity())
    }

    private fun allow(request: PermissionRequest, approvalId: String?, expiresAt: Long): PermissionDecision.Allow {
        val existing = tickets.values.firstOrNull { it.request == request && it.approvalId == approvalId }
        if (existing != null) return PermissionDecision.Allow(existing.grant)
        val grant = ExecutionGrantRef(UUID.randomUUID().toString(), request.effectIdentity().callId, request.epoch)
        tickets[grant.id] = Ticket(request, grant, approvalId, expiresAt)
        return PermissionDecision.Allow(grant)
    }

    private fun hardDenial(request: PermissionRequest, local: PermissionFacts?): PermissionDecision.Deny? = when {
        request.scope in stopped -> deny(DenyReason.Stopped, "[RUN-STOPPED]")
        !request.isValid() || local == null -> deny(DenyReason.InvalidTarget, "[TARGET-INVALID]")
        request.epoch != local.epoch || request.effectIdentity() in dispatched -> deny(DenyReason.Stale, "[ACTION-STALE]")
        !local.available -> deny(DenyReason.Unavailable, "[CAPABILITY-UNAVAILABLE]")
        !local.insideSelectedScope -> deny(DenyReason.OutsideScope, "[TARGET-SCOPE]")
        !local.privacyAllows || (request.scope is SessionScope.Ephemeral && local.durableEffect) ->
            deny(DenyReason.Privacy, "[SESSION-PRIVACY]")
        !local.osAuthorized -> deny(DenyReason.MissingOsGrant, "[OS-PERMISSION]")
        request in rejected -> deny(DenyReason.UserRejected, "[USER-REJECTED]")
        else -> null
    }

    private fun expire(now: Long) {
        approvals.values.removeAll { it.challenge.expiresAtUtcMs <= now }
        tickets.values.removeAll { it.expiresAt <= now }
    }

    private fun needsConfirmation(request: PermissionRequest, local: PermissionFacts): Boolean =
        local.requiresConfirmation || !local.lowRisk || (request.subject as? PermissionSubject.Tool)?.let {
            it.actionClass.lowercase(Locale.ROOT) in forcedConfirmation
        } == true

    private fun isCua(request: PermissionRequest): Boolean =
        (request.subject as? PermissionSubject.Tool)?.key?.skillId?.startsWith("cua.") == true

    private fun PermissionRequest.isValid(): Boolean {
        if (!sha256.matches(argsDigest)) return false
        return when (val action = subject) {
            is PermissionSubject.Tool -> action.callId.isNotBlank() && action.actionClass.isNotBlank()
            is PermissionSubject.Egress -> action.requestId.isNotBlank() &&
                action.bodyDigest == argsDigest &&
                action.orderedSourceRefs.all(String::isNotBlank) &&
                action.orderedSourceRefs == action.orderedSourceRefs.distinct().sorted() &&
                runCatching { (if (gate == PermissionGate.ModelEgress) modelOrigin(URI(action.origin)) else httpsOrigin(URI(action.origin))) == action.origin }.getOrDefault(false)
        }
    }

    private fun PermissionRequest.effectIdentity(): EffectIdentity = EffectIdentity(
        scope, gate, when (val action = subject) {
            is PermissionSubject.Tool -> action.callId
            is PermissionSubject.Egress -> action.requestId
        },
    )

    private fun PermissionRequest.frozen(): PermissionRequest =
        if (subject is PermissionSubject.Egress) copy(subject = subject.copy(orderedSourceRefs = subject.orderedSourceRefs.toList()))
        else this

    private fun deny(reason: DenyReason, message: String) = PermissionDecision.Deny(reason, message)

    private companion object {
        val sha256 = Regex("[0-9a-f]{64}")
        val forcedConfirmation = setOf(
            "send", "delete", "pay", "transfer", "grantsensitivepermission",
            "publish", "undo", "calendarwrite", "clipboardread", "clipboardwrite", "share",
        )
    }
}

fun modelEgressPermission(
    scope: SessionScope, profile: ModelProfile, requestId: String, sourceRefs: Set<String>,
    bodyDigest: String, epoch: Long,
): PermissionRequest = PermissionRequest(
    scope = scope,
    subject = PermissionSubject.Egress(requestId, modelOrigin(profile.endpoint), sourceRefs.sorted(), bodyDigest),
    argsDigest = bodyDigest,
    targetFingerprint = listOf(
        profile.profileId, profile.revision, profile.protocol.name, profile.modelId, profile.endpoint.toASCIIString(),
    ).joinToString(separator = "") { "${it.length}:$it" },
    epoch = epoch,
    gate = PermissionGate.ModelEgress,
)

internal fun URI.isModelLoopback(): Boolean = scheme == "http" && host == "127.0.0.1" &&
    userInfo == null && port in -1..65535 && port != 0

fun modelOrigin(uri: URI): String = if (uri.isModelLoopback()) {
    URI("http", null, "127.0.0.1", if (uri.port == 80) -1 else uri.port, null, null, null).toASCIIString()
} else httpsOrigin(uri)

fun httpsOrigin(uri: URI): String {
    require(uri.scheme.equals("https", ignoreCase = true) && uri.userInfo == null)
    val host = requireNotNull(uri.host).lowercase(Locale.ROOT)
    val port = uri.port.takeUnless { it == 443 } ?: -1
    return URI("https", null, host, port, null, null, null).toASCIIString()
}
