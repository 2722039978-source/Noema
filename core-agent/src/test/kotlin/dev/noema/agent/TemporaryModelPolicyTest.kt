package dev.noema.agent

import dev.noema.skills.SessionScope
import dev.noema.skills.SkillKey
import dev.noema.skills.TurnRef
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI

class TemporaryModelPolicyTest {
    private val scope = SessionScope.Ephemeral(TurnRef("temporary", "turn", "run"))
    private val profile = ModelProfile("p", "version", "m", URI("https://compatible.example/chat/completions"), LlmProtocol.OpenAiChat)
    private val encoder = ModelRequestEncoder()
    private val caps = ModelCapabilities(profile, 16_384, 512, true, ReasoningSupport.Unsupported)
    private val messages = listOf(ModelMessage.User("A private input", setOf("input")))
    private val tools = listOf(ProviderTool("remote", SkillKey("mcp.remote", "1", "a".repeat(64)),
        "Remote tool", JsonObject(emptyMap()), setOf("remote-schema")))

    @Test
    fun consentEnablesOnlyTheExactCompatibilityProfileAndLeavesToolsUnavailable() = runBlocking {
        val ordinary = ModelDestinationPolicy(setOf(profile))
        val explicit = ModelDestinationPolicy(setOf(profile), setOf(profile))
        assertTrue(ordinary.allowsIn(profile, temporary = false))
        assertFalse(ordinary.allowsIn(profile, temporary = true))
        assertTrue(explicit.allowsIn(profile, temporary = true))
        assertFalse(explicit.allowsIn(profile.copy(revision = "new"), temporary = true))
        val permission = LocalPermissionEngine(PermissionFactsProvider { PermissionFacts(0, lowRisk = true) })
        val prompt = TurnPrompt(scope, 0, 1, ReasoningEffort(), messages, null)
        assertEquals(ModelPreparation.Pause(PauseReason.MissingGrant),
            ModelTurnPreparer(caps, encoder, ordinary, permission, "session").prepare(prompt, null))
        val preparer = ModelTurnPreparer(caps, encoder, explicit, permission, "session")
        assertTrue(preparer.prepare(prompt, null) is ModelPreparation.Ready)
        assertEquals(ModelPreparation.Pause(PauseReason.MissingGrant), preparer.prepare(prompt, null, tools))
    }

    @Test
    fun theHttpBoundaryRejectsUnapprovedOrToolBearingPrivateRequestsBeforeLookingUpSecrets() = runBlocking {
        var lookups = 0
        var consumption = 0
        val credentials = ModelCredentialProvider { lookups++; null }
        val egress = ModelEgressGate { _, _ -> consumption++; false }
        for ((policy, offeredTools) in listOf(ModelDestinationPolicy(setOf(profile)) to emptyList(),
            ModelDestinationPolicy(setOf(profile), setOf(profile)) to tools)) {
            val draft = ModelRequestDraft("req", scope, profile, ReasoningEffort(), EffectiveReasoning.EndpointDefault,
                512, messages, offeredTools, "session")
            val wire = draft.withGrant(EgressGrantRef("grant", "req", profile.endpoint, draft.requiredSourceRefs,
                encoder.bodyDigest(draft)))
            val client = OkHttpLlmProviderClient(profile.protocol, encoder, egress, credentials, policy)
            assertEquals(listOf(LlmStreamEvent.Failed(StreamFailure.Provider)), client.stream(wire).toList())
        }
        assertEquals(0, lookups)
        assertEquals(0, consumption)
    }
}
