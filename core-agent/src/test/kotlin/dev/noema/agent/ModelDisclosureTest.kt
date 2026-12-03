package dev.noema.agent

import dev.noema.skills.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.*
import org.junit.Test
import java.net.URI

class ModelDisclosureTest {
    @Test fun untrustedDerivedToolSourceForcesLocalApprovalForTheRestOfTheTurn() = runBlocking {
        val scope = SessionScope.Persistent(TurnRef("c","t","r"))
        val profile = ModelProfile("p","1","m",URI("https://model.example/v1/messages"),LlmProtocol.AnthropicMessages)
        val ledger = ModelDisclosureScope(scope, profile) { 2L }
        ledger.register("user", ModelDisclosure.AlreadyAuthorized)
        val engine = LocalPermissionEngine(ledger)
        val req = modelEgressPermission(scope, profile, "request", setOf("user"), "a".repeat(64), 2L)
        assertTrue(engine.evaluate(req) is PermissionDecision.Allow)
        ledger.derive("untrusted-web:https://news.example", setOf("user"))
        assertTrue(engine.evaluate(req) is PermissionDecision.Ask)
        assertTrue(ledger.hasUntrustedInput())
    }

    @Test fun restoredLinuxReceiptProtectsToolsAndPreservesOrdinaryModelEgress() = runBlocking {
        val owner = SessionScope.Persistent(TurnRef("c", "t", "r"))
        val profile = ModelProfile("p", "1", "m", URI("https://model.example/v1/messages"), LlmProtocol.AnthropicMessages)
        val ledger = ModelDisclosureScope(owner, profile) { 2L }
        ledger.rememberUntrusted("untrusted-linux:old", currentTurn = false)
        ledger.register("new-input", ModelDisclosure.AlreadyAuthorized)
        assertTrue(ledger.hasUntrustedInput())
        val request = modelEgressPermission(owner, profile, "next", setOf("new-input"), "b".repeat(64), 2L)
        assertTrue(LocalPermissionEngine(ledger).evaluate(request) is PermissionDecision.Allow)
    }

    @Test fun everyContentChannelAndToolSchemaContributesToTheEgressScope() {
        val scope = SessionScope.Persistent(TurnRef("c","t","r"))
        val profile = ModelProfile("p","1","m",URI("https://model.example/v1/messages"),LlmProtocol.AnthropicMessages)
        val call = ProviderCall("call","noema_t0001",JsonObject(emptyMap()),setOf("call-args"))
        val messages = listOf(ModelMessage.System("policy",setOf("rules")), ModelMessage.User("ask",setOf("input"),
            listOf(ModelAttachment("safe-frame","image/png",setOf("frame-source")))),
            ModelMessage.Assistant("summary",listOf(call),setOf("workspace")),
            ModelMessage.ToolReply("call","ok",setOf("tool-data")))
        val tool = ProviderTool("noema_t0001", SkillKey("mcp.tool","1","0".repeat(64)),
            "tool",JsonObject(emptyMap()),setOf("schema"))
        val all = setOf("rules","input","frame-source","call-args","workspace","tool-data","schema")
        val egress = EgressGrantRef("grant","req",profile.endpoint,all,"a".repeat(64))
        val req = LlmRequest("req",scope,profile,ReasoningEffort(),EffectiveReasoning.EndpointDefault,
            4096,messages,listOf(tool),egress,protocolSessionId = "protocol-1")
        assertEquals(all, req.requiredSourceRefs)
        assertThrows(IllegalArgumentException::class.java) { req.copy(egress = egress.copy(sourceRefs=setOf("input"))) }
        assertThrows(IllegalArgumentException::class.java) { req.copy(egress = egress.copy(endpoint=URI("https://other.example"))) }
    }

    @Test fun continuationCannotCrossTurnModeOrProtocolSession() {
        val scope = SessionScope.Persistent(TurnRef("c", "t", "r"))
        val profile = ModelProfile("p", "1", "m", URI("https://model.example/v1/messages"), LlmProtocol.AnthropicMessages)
        val sources = setOf("message", "signed-block")
        val continuation = ContinuationRef(profile, scope, "protocol-1", "opaque", setOf("signed-block"))
        val req = LlmRequest("req", scope, profile, ReasoningEffort(), EffectiveReasoning.EndpointDefault, 4096,
            listOf(ModelMessage.User("continue", setOf("message"))), emptyList(),
            EgressGrantRef("grant", "req", profile.endpoint, sources, "a".repeat(64)),
            protocolSessionId = "protocol-1", continuationRef = continuation)
        assertThrows(IllegalArgumentException::class.java) { req.copy(scope = SessionScope.Ephemeral(scope.turn)) }
        assertThrows(IllegalArgumentException::class.java) { req.copy(protocolSessionId = "protocol-2") }
        assertThrows(IllegalArgumentException::class.java) { req.copy(continuationRef = continuation.copy(
            scope = SessionScope.Persistent(scope.turn.copy(turnId = "other")))) }
    }

    @Test fun externalDisclosureRequiresLivePersistentProvenanceForEverySource() {
        val scope = SessionScope.Persistent(TurnRef("c", "t", "r"))
        val profile = ModelProfile("p", "1", "m", URI("https://api.openai.com/v1/responses"), LlmProtocol.OpenAiResponses)
        var epoch: Long? = 1
        val ledger = ModelDisclosureScope(scope, profile) { epoch }
        ledger.register("input", ModelDisclosure.AlreadyAuthorized)
        ledger.register("file", ModelDisclosure.ConfirmForRequest)
        ledger.derive("result", setOf("input", "file"))
        assertTrue(ledger.canRequestExternalDisclosure(setOf("result")))
        assertFalse(ledger.canRequestExternalDisclosure(setOf("result", "unregistered")))
        assertFalse(ledger.canRequestExternalDisclosure(emptySet()))
        ledger.withdraw("file")
        assertFalse(ledger.canRequestExternalDisclosure(setOf("result")))
        epoch = null
        assertFalse(ledger.canRequestExternalDisclosure(setOf("input")))
        val ephemeral = ModelDisclosureScope(SessionScope.Ephemeral(scope.turn), profile) { 1 }
        ephemeral.register("input", ModelDisclosure.AlreadyAuthorized)
        assertFalse(ephemeral.canRequestExternalDisclosure(setOf("input")))
        epoch = 2
        ledger.register("node", ModelDisclosure.ConfirmForRequest, permitsOtherDestinations = false)
        ledger.derive("node-derived", setOf("node", "input"))
        assertFalse(ledger.canRequestExternalDisclosure(setOf("node")))
        assertFalse(ledger.canRequestExternalDisclosure(setOf("node-derived")))
    }

    @Test fun aDerivedArtifactRevalidatesEveryRealParentAtTheOutboundBoundary() = runBlocking {
        val scope = SessionScope.Persistent(TurnRef("c", "t", "r"))
        val profile = ModelProfile("p", "1", "m", URI("https://api.openai.com/v1/responses"), LlmProtocol.OpenAiResponses)
        val checked = mutableSetOf<String>()
        var granted = true
        val ledger = ModelDisclosureScope(scope, profile, sourceIsCurrent = { ref ->
            checked += ref
            ref != "directory-grant" || granted
        }) { 42 }
        ledger.register("input", ModelDisclosure.AlreadyAuthorized)
        ledger.register("directory-grant", ModelDisclosure.ConfirmForRequest)
        ledger.derive("file-version", setOf("directory-grant"))
        ledger.derive("result", setOf("input", "file-version"))
        val request = modelEgressPermission(scope, profile, "req", setOf("result"), "a".repeat(64), 42)
        assertTrue(requireNotNull(ledger.current(request)).requiresConfirmation)
        assertTrue(ledger.revalidateSources(setOf("result")))
        assertEquals(setOf("input", "directory-grant", "file-version", "result"), checked)
        granted = false
        assertFalse(ledger.revalidateSources(setOf("result")))
        assertFalse(ledger.revalidateSources(setOf("missing-source")))
        ledger.withdraw("directory-grant")
        assertFalse(ledger.revalidateSources(setOf("result")))
        assertFalse(ledger.canRequestExternalDisclosure(setOf("result")))
    }

    @Test fun longToolChainsCheckUniqueAncestorsAndNeverRelaxTheirRestrictions(): Unit = runBlocking {
        val scope = SessionScope.Persistent(TurnRef("c", "t", "r"))
        val profile = ModelProfile("p", "1", "m", URI("https://api.openai.com/v1/responses"), LlmProtocol.OpenAiResponses)
        val checked = mutableListOf<String>()
        var versionMatches = true
        val ledger = ModelDisclosureScope(scope, profile, sourceIsCurrent = { ref ->
            checked += ref
            ref != "original" || versionMatches
        }) { 42 }
        ledger.register("original", ModelDisclosure.ConfirmForRequest, permitsOtherDestinations = false)
        ledger.register("user", ModelDisclosure.AlreadyAuthorized)
        var head = "original"
        repeat(80) { index ->
            val next = "step-$index"
            ledger.derive(next, setOf(head, "user"))
            head = next
        }
        val refs = setOf(head, "step-35")
        val request = modelEgressPermission(scope, profile, "req", refs, "a".repeat(64), 42)
        assertTrue(requireNotNull(ledger.current(request)).requiresConfirmation)
        assertFalse(ledger.canRequestExternalDisclosure(refs))
        assertTrue(ledger.revalidateSources(refs))
        assertEquals(82, checked.size)
        assertEquals(82, checked.toSet().size)
        versionMatches = false
        assertFalse(ledger.revalidateSources(refs))
        ledger.withdraw("step-0")
        assertFalse(requireNotNull(ledger.current(request)).privacyAllows)
        assertFalse(ledger.revalidateSources(refs))
        assertThrows(IllegalArgumentException::class.java) { ledger.derive("next", setOf("unknown")) }
        assertThrows(IllegalArgumentException::class.java) { ledger.derive("original", setOf(head)) }
    }

    @Test fun revocationDuringAsynchronousOwnerCheckInvalidatesTheSnapshot() = runBlocking {
        val scope = SessionScope.Persistent(TurnRef("c", "t", "r"))
        val profile = ModelProfile("p", "1", "m", URI("https://api.openai.com/v1/responses"), LlmProtocol.OpenAiResponses)
        lateinit var ledger: ModelDisclosureScope
        ledger = ModelDisclosureScope(scope, profile, sourceIsCurrent = {
            ledger.withdraw("original")
            true
        }) { 42 }
        ledger.register("original", ModelDisclosure.AlreadyAuthorized)
        ledger.derive("result", setOf("original"))
        assertFalse(ledger.revalidateSources(setOf("result")))
        assertFalse(ledger.canRequestExternalDisclosure(setOf("result")))
    }
}
