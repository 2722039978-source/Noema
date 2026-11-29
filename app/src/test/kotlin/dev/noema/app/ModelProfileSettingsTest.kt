package dev.noema.app

import dev.noema.agent.EffectiveReasoning
import dev.noema.agent.LlmProtocol
import dev.noema.agent.ReasoningEffort
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI

class ModelProfileSettingsTest {
    @Test
    fun officialProvidersUseFixedDestinationsAndModelSpecificEffort() {
        val openAi = profile(ModelProfileDraft(ModelProvider.OpenAi, "gpt-6.2-sol"))
        assertEquals("https://api.openai.com/v1/responses", openAi.endpoint)
        assertEquals(1_050_000, openAi.windowTokens)
        assertTrue(openAi.supportsTools)
        assertEquals(EffectiveReasoning.OpenAiEffort("xhigh"),
            openAi.capabilities()?.effective(ReasoningEffort(1f)))
        assertNull(openAi.copy(endpoint = "https://other.example/v1/responses", origin = "https://other.example").capabilities())
        assertNull(openAi.copy(reasoningMode = ModelReasoningMode.AnthropicAdaptive.name).capabilities())

        val deepSeek = profile(ModelProfileDraft(ModelProvider.DeepSeek, "deepseek-flash"))
        assertEquals("https://api.deepseek.com/chat/completions", deepSeek.endpoint)
        assertEquals(EffectiveReasoning.DeepSeekThinking(true, "max"),
            deepSeek.capabilities()?.effective(ReasoningEffort(1f)))

        val claude = profile(ModelProfileDraft(ModelProvider.Anthropic, "claude-sonnet-5-5"))
        assertEquals("https://api.anthropic.com/v1/messages", claude.endpoint)
        assertEquals(EffectiveReasoning.AnthropicAdaptive("max"),
            claude.capabilities()?.effective(ReasoningEffort(1f)))
    }

    @Test
    fun compatibilityRequiresExplicitHttpsAndUsesEndpointReasoningDefaults() {
        val draft = ModelProfileDraft(
            ModelProvider.CompatibleChat, "private-model", apiBase = "https://Gateway.Example:443/v1/",
            window = "32768", output = "2048",
        )
        val row = profile(draft)
        assertEquals("https://gateway.example/v1/chat/completions", row.endpoint)
        assertEquals("https://gateway.example", row.origin)
        assertFalse(row.supportsTools)
        assertEquals(LlmProtocol.OpenAiChat, row.capabilities()?.profile?.protocol)
        assertEquals(EffectiveReasoning.EndpointDefault, row.capabilities()?.effective(ReasoningEffort(1f)))
        assertNull(row.copy(origin = "https://impostor.example").capabilities())
        for (unsafe in listOf("http://gateway.example/v1", "https://name:secret@gateway.example/v1",
            "https://gateway.example/v1?key=value", "https://gateway.example/v1#x",
            "https://api.openai.com/v1", "https://gateway.example/route/../v1")) {
            assertTrue(draft.copy(apiBase = unsafe).validated() is ModelDraftValidation.Invalid)
        }
    }

    @Test
    fun deepSeekNormalizesOnlyExactOfficialLegacyPathsAndExplainsRetiredIds() {
        val draft = ModelProfileDraft(ModelProvider.DeepSeek)
        for (path in listOf("", "/", "/v1", "/v1/chat/completions", "/chat/completions")) {
            val row = profile(draft.copy(apiBase = "https://API.deepseek.com:443$path"))
            assertEquals("https://api.deepseek.com/chat/completions", row.endpoint)
        }
        for (url in listOf("https://api.deepseek.com.evil.example/v1", "https://api.deepseek.com:444/v1",
            "https://api.deepseek.com/v1/?query=1", "https://api.deepseek.com/%76%31",
            "https://api.deepseek.com/control/../v1", "http://api.deepseek.com/v1")) {
            assertTrue(draft.copy(apiBase = url).validated() is ModelDraftValidation.Invalid)
        }
        for (id in listOf("deepseek-chat", "deepseek-reasoner")) {
            val invalid = draft.copy(modelId = id).validated() as ModelDraftValidation.Invalid
            assertTrue(invalid.message.contains("deepseek-flash") && invalid.message.contains("deepseek-v4-pro"))
        }
    }

    @Test
    fun temporaryApprovalIsBoundToTheExactConfiguredVersionOriginPathAndProtocol() {
        val draft = ModelProfileDraft(ModelProvider.CompatibleChat, "model", apiBase = "https://gateway.example/v1",
            window = "32768", output = "2048")
        val row = profile(draft)
        val exact = requireNotNull(row.capabilities()).profile
        assertFalse(row.hasTemporaryApproval(exact))
        val consented = row.copy(temporaryApproval = temporaryApprovalFingerprint(exact))
        assertTrue(consented.hasTemporaryApproval(exact))
        assertFalse(consented.copy(enabled = false).hasTemporaryApproval(exact))
        assertFalse(consented.copy(revision = "next").hasTemporaryApproval(exact.copy(revision = "next")))
        assertFalse(consented.copy(temporaryApproval = null).hasTemporaryApproval(exact))
        for (other in listOf(exact.copy(protocol = LlmProtocol.OpenAiResponses),
            exact.copy(endpoint = URI("https://gateway.example/other/chat/completions")),
            exact.copy(endpoint = URI("https://other.example/v1/chat/completions")))) {
            assertFalse(consented.hasTemporaryApproval(other))
        }
        assertNull(profile(draft.copy(title = "Edited")).temporaryApproval)
    }

    @Test
    fun legacyAnthropicManualBudgetAndUnknownModelHaveDistinctCapabilities() {
        val manual = ModelProfileDraft(
            ModelProvider.Anthropic, "claude-sonnet-4-6", output = "8192", manualThinking = true,
        )
        val known = profile(manual)
        assertEquals(EffectiveReasoning.AnthropicBudget(4096), known.capabilities()?.effective(ReasoningEffort(.5f)))
        assertTrue(manual.copy(output = "2047").validated() is ModelDraftValidation.Invalid)
        assertTrue(manual.copy(output = "128001").validated() is ModelDraftValidation.Invalid)

        val unknown = ModelProfileDraft(ModelProvider.OpenAi, "model-not-pinned", window = "65536")
        assertEquals(EffectiveReasoning.EndpointDefault, profile(unknown).capabilities()?.effective(ReasoningEffort(1f)))
        assertTrue(unknown.copy(window = "", output = "4000").validated() is ModelDraftValidation.Invalid)
    }

    private fun profile(draft: ModelProfileDraft) =
        (draft.validated(profileId = "profile-1", revision = "revision-1", updatedAt = 1) as ModelDraftValidation.Valid).profile
}
