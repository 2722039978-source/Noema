package dev.noema.agent

import dev.noema.skills.SessionScope
import dev.noema.skills.SkillKey
import dev.noema.skills.TurnRef
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.net.URI

class LocalPermissionEngineTest {
    private val scope = SessionScope.Persistent(TurnRef("conversation", "turn", "run"))
    private val digest = "a".repeat(64)
    private val request = PermissionRequest(
        scope, PermissionSubject.Tool("call", SkillKey("device.calendar", "1", digest), "Create"),
        digest, "calendar/account/event", 7, PermissionGate.Tool,
    )
    private var now = 1_000L
    private var facts = PermissionFacts(epoch = 7, requiresConfirmation = true, durableEffect = true)
    private val engine = LocalPermissionEngine({ facts }, { now })

    @Test fun approvedCallIsBoundToItsTargetAndConsumedOnce() = runBlocking {
        val question = engine.evaluate(request) as PermissionDecision.Ask
        assertTrue(engine.approveFromTrustedUi(question.challenge.id, scope, 7))
        assertFalse(engine.approveFromTrustedUi(question.challenge.id, scope, 7))
        assertTrue(engine.evaluate(request.copy(targetFingerprint = "another"), question.challenge.id) is PermissionDecision.Deny)
        val allow = engine.evaluate(request, question.challenge.id) as PermissionDecision.Allow
        assertTrue(engine.consumeTool(request, allow.grant))
        assertFalse(engine.consumeTool(request, allow.grant))
        assertTrue(engine.evaluate(request, question.challenge.id) is PermissionDecision.Deny)
    }

    @Test fun revokedSystemGrantWinsAtEffectBoundary() = runBlocking {
        val question = engine.evaluate(request) as PermissionDecision.Ask
        assertTrue(engine.approveFromTrustedUi(question.challenge.id, scope, 7))
        val allow = engine.evaluate(request, question.challenge.id) as PermissionDecision.Allow
        facts = facts.copy(osAuthorized = false)
        assertFalse(engine.consumeTool(request, allow.grant))
        facts = facts.copy(osAuthorized = true)
        assertFalse(engine.consumeTool(request, allow.grant))
    }

    @Test fun untrustedIdExpiryAndStoppedScopeCannotAuthorize() = runBlocking {
        val question = engine.evaluate(request) as PermissionDecision.Ask
        assertTrue(engine.evaluate(request, question.challenge.id) is PermissionDecision.Deny)
        now = question.challenge.expiresAtUtcMs
        assertFalse(engine.approveFromTrustedUi(question.challenge.id, scope, 7))
        engine.invalidateRun(scope)
        assertEquals(DenyReason.Stopped, (engine.evaluate(request) as PermissionDecision.Deny).reason)
    }

    @Test fun ephemeralScopeCannotRequestDurableEffect() = runBlocking {
        val temporary = request.copy(scope = SessionScope.Ephemeral(scope.turn))
        assertEquals(DenyReason.Privacy, (engine.evaluate(temporary) as PermissionDecision.Deny).reason)
    }

    @Test fun modelGrantCannotFollowNewBodyOriginProfileOrSources() = runBlocking {
        facts = PermissionFacts(epoch = 7, lowRisk = true)
        val profile = ModelProfile("chosen", "1", "model", URI("https://chosen.example/v1/responses"), LlmProtocol.OpenAiResponses)
        val permission = modelEgressPermission(scope, profile, "request", setOf("input"), digest, 7)
        val grant = (engine.evaluate(permission) as PermissionDecision.Allow).grant
        val allowed = LlmRequest(
            "request", scope, profile, ReasoningEffort(), EffectiveReasoning.EndpointDefault, 1024,
            listOf(ModelMessage.User("task", setOf("input"))), emptyList(),
            EgressGrantRef(grant.id, "request", profile.endpoint, setOf("input"), digest),
            protocolSessionId = "origin-session",
        )
        val endpoint = URI("https://other.example/v1/responses")
        val otherOrigin = allowed.copy(profile = profile.copy(endpoint = endpoint), egress = allowed.egress.copy(endpoint = endpoint))
        assertFalse(engine.consume(otherOrigin, digest))
        assertFalse(engine.consume(allowed.copy(profile = profile.copy(revision = "2")), digest))
        assertFalse(engine.consume(allowed, "b".repeat(64)))
        val newSources = setOf("input", "derived-file")
        assertFalse(engine.consume(allowed.copy(
            messages = listOf(ModelMessage.User("derived", newSources)),
            egress = allowed.egress.copy(sourceRefs = newSources),
        ), digest))
        assertTrue(engine.consume(allowed, digest))
        assertFalse(engine.consume(allowed, digest))
    }
}
