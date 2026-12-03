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
    fun presetsFillVerifiedCapabilitiesAndConservativeEditableBudgets() {
        val examples = mapOf(
            ModelProvider.DeepSeek to mapOf("deepseek-flash" to true, "deepseek-v4-pro" to false),
            ModelProvider.OpenAi to mapOf("gpt-5.4-mini" to true, "gpt-5.4" to true, "gpt-6.2-sol" to true, "gpt-6.2-astra" to true),
        )
        for ((provider, models) in examples) {
            assertEquals(models.keys.toList(), provider.presetIds)
            for ((id, acceptsImages) in models) {
                val draft = provider.defaultDraft(id)
                val row = profile(draft)
                assertEquals(id, row.modelId)
                assertEquals(provider.officialEndpoint, row.endpoint)
                assertEquals(200_000, row.windowTokens)
                assertEquals(32_768, row.outputTokens)
                assertTrue(row.supportsTools)
                assertEquals(acceptsImages, row.supportsImages)
                assertEquals(acceptsImages, row.capabilities()?.supportsImages)
                val reduced = profile(draft.copy(window = "16384", output = "2048", supportsTools = false, supportsImages = false))
                assertEquals(16_384, reduced.windowTokens)
                assertEquals(2048, reduced.outputTokens)
                assertEquals(false, reduced.capabilities()?.supportsTools)
                assertEquals(false, reduced.capabilities()?.supportsImages)
                assertEquals(false, reduced.editDraft().supportsImages)
            }
        }
        assertEquals("deepseek-flash", ModelProvider.DeepSeek.defaultDraft().modelId)
        assertEquals("gpt-5.4-mini", ModelProvider.OpenAi.defaultDraft().modelId)
        val noVision = ModelProvider.DeepSeek.defaultDraft("deepseek-v4-pro").copy(supportsImages = true)
        assertTrue(noVision.validated() is ModelDraftValidation.Invalid)
        val beyondContext = ModelProvider.OpenAi.defaultDraft().copy(window = "400001")
        assertTrue(beyondContext.validated() is ModelDraftValidation.Invalid)
        val invalidNumber = ModelProvider.OpenAi.defaultDraft().copy(window = "no-budget")
        assertTrue(invalidNumber.validated() is ModelDraftValidation.Invalid)
        assertTrue(invalidNumber.copy(window = "").validated() is ModelDraftValidation.Invalid)
    }

    @Test
    fun officialModelLimitsRejectValuesPastTheirIndividualCatalogCeilings() {
        val models = listOf(
            CatalogExample(ModelProvider.DeepSeek, "deepseek-flash", 1_048_576, 393_216),
            CatalogExample(ModelProvider.DeepSeek, "deepseek-v4-pro", 1_048_576, 393_216),
            CatalogExample(ModelProvider.OpenAi, "gpt-5.4-mini", 400_000, 128_000),
            CatalogExample(ModelProvider.OpenAi, "gpt-5.4", 1_050_000, 128_000),
            CatalogExample(ModelProvider.OpenAi, "gpt-6.2-sol", 1_050_000, 128_000),
            CatalogExample(ModelProvider.OpenAi, "gpt-6.2-astra", 1_050_000, 128_000),
        )
        for ((provider, id, window, output) in models) {
            val draft = provider.defaultDraft(id).copy(window = window.toString(), output = output.toString())
            assertEquals(window, profile(draft).windowTokens)
            assertEquals(output, profile(draft).outputTokens)
            assertTrue(draft.copy(window = (window + 1).toString()).validated() is ModelDraftValidation.Invalid)
            assertTrue(draft.copy(output = (output + 1).toString()).validated() is ModelDraftValidation.Invalid)
        }
    }

    @Test
    fun officialAddressesNormalizeDocumentedBasesAndRejectNewOrigins() {
        val openAi = ModelProvider.OpenAi.defaultDraft()
        assertEquals("https://api.openai.com/v1/responses", profile(openAi.copy(apiBase = "https://API.openai.com:443/v1/")).endpoint)
        assertTrue(openAi.copy(apiBase = "https://relay.example/v1/responses").validated() is ModelDraftValidation.Invalid)
        assertTrue(openAi.copy(apiBase = "https://api.openai.com/other/responses").validated() is ModelDraftValidation.Invalid)
        assertTrue(ModelProvider.CompatibleChat.defaultDraft("a-model").copy(apiBase = "https://api.anthropic.com/v1").validated()
            is ModelDraftValidation.Invalid)
    }

    @Test
    fun loopbackAndAzureRequireExactHostAndWhitelistedQuery() {
        val local = ModelProvider.CompatibleChat.defaultDraft("local").copy(apiBase = "http://127.0.0.1:8020/v1")
        assertTrue(local.validated() is ModelDraftValidation.Invalid)
        val configured = profile(local.copy(allowLocalLoopback = true, compatibleReasoning = true))
        assertTrue(configured.editDraft().allowLocalLoopback)
        assertEquals("http://127.0.0.1:8020", configured.origin)
        assertEquals(EffectiveReasoning.OpenAiEffort("xhigh"), configured.capabilities()?.effective(ReasoningEffort(1f)))
        for (host in listOf("localhost", "127.0.0.2", "192.168.1.1", "127.0.0.1.example")) {
            assertTrue(local.copy(allowLocalLoopback = true, apiBase = "http://$host/v1").validated() is ModelDraftValidation.Invalid)
        }
        val azure = local.copy(apiBase = "https://org.openai.azure.com/openai/deployments/chat?api-version=2024-10-21")
        assertTrue(profile(azure).endpoint.endsWith("/chat/completions?api-version=2024-10-21"))
        assertTrue(azure.copy(apiBase = azure.apiBase + "&key=x").validated() is ModelDraftValidation.Invalid)
    }

    @Test
    fun geminiPresetPinsHostModelPathAndBudget() {
        val row = profile(ModelProvider.Gemini.defaultDraft())
        assertEquals("https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:streamGenerateContent?alt=sse", row.endpoint)
        assertEquals(EffectiveReasoning.GeminiThinking(24_576), row.capabilities()?.effective(ReasoningEffort(1f)))
        assertNull(row.copy(endpoint = row.endpoint.replace("gemini-2.5-flash", "other")).capabilities())
        assertNull(row.copy(endpoint = row.endpoint.replace("alt=sse", "key=other")).capabilities())
    }

    @Test
    fun compatiblePresetsUseDistinctProtocolsAndExplicitImageClaims() {
        val chat = ModelProvider.CompatibleChat.defaultDraft("remote-model").copy(apiBase = "https://gateway.example/v1")
        val responses = ModelProvider.CompatibleResponses.defaultDraft("remote-model").copy(apiBase = chat.apiBase)
        assertEquals("https://gateway.example/v1/chat/completions", profile(chat).endpoint)
        assertEquals("https://gateway.example/v1/responses", profile(responses).endpoint)
        for (draft in listOf(chat, responses)) {
            assertEquals(128_000, profile(draft).windowTokens)
            assertEquals(16_384, profile(draft).outputTokens)
        }
        assertFalse(profile(responses).supportsImages)
        assertFalse(profile(responses).supportsTools)
        assertEquals(true, profile(responses.copy(supportsImages = true)).capabilities()?.supportsImages)
        assertTrue(responses.copy(apiBase = profile(chat).endpoint).validated() is ModelDraftValidation.Invalid)
        assertTrue(chat.copy(apiBase = profile(responses).endpoint).validated() is ModelDraftValidation.Invalid)
        assertTrue(chat.copy(window = "1024", output = "972").validated() is ModelDraftValidation.Invalid)
        assertEquals(971, profile(chat.copy(window = "1024", output = "971")).outputTokens)
    }

    @Test
    fun modelDiscoveryAllowsAnEmptyModelIdButStillRequiresTheExactHttpsDestination() {
        for (provider in listOf(ModelProvider.DeepSeek, ModelProvider.OpenAi)) {
            assertEquals(provider.officialEndpoint, provider.defaultDraft().discoveryProfile()?.endpoint.toString())
        }
        val relay = ModelProvider.CompatibleChat.defaultDraft().copy(apiBase = "https://gateway.example/team/v1/")
        val discovery = requireNotNull(relay.discoveryProfile())
        assertEquals("https://gateway.example/team/v1/chat/completions", discovery.endpoint.toString())
        assertTrue(relay.validated() is ModelDraftValidation.Invalid)
        assertNull(relay.copy(apiBase = "https://gateway.example/v1?key=secret").discoveryProfile())
        assertNull(relay.copy(apiBase = "https://api.openai.com/v1").discoveryProfile())
        assertNull(relay.copy(apiBase = "https://gateway.example/team/../v1").discoveryProfile())
    }

    @Test
    fun savedSettingsKeepLegacyBudgetsAndNeverInferImageSupportForExistingRows() {
        val legacy = profile(ModelProfileDraft(ModelProvider.OpenAi, "gpt-6.2-sol", window = "1050000", output = "4096"))
            .copy(supportsImages = false)
        assertEquals(1_050_000, legacy.capabilities()?.windowTokens)
        assertEquals(4096, profile(legacy.editDraft()).outputTokens)
        assertFalse(legacy.editDraft().supportsImages)
        assertEquals(false, profile(legacy.editDraft()).capabilities()?.supportsImages)

        val previousMini = legacy.copy(modelId = "gpt-5.4-mini", windowTokens = 200_000,
            capabilityVersion = "configured-1", reasoningMode = "EndpointDefault", supportsTools = false)
        assertEquals(EffectiveReasoning.EndpointDefault, previousMini.capabilities()?.effective(ReasoningEffort(1f)))
        assertEquals(false, previousMini.capabilities()?.supportsImages)
        assertEquals(false, previousMini.capabilities()?.supportsTools)
        assertEquals(EffectiveReasoning.OpenAiEffort("xhigh"), profile(previousMini.editDraft()).capabilities()?.effective(ReasoningEffort(1f)))

        val unknownProvider = legacy.copy(provider = "UnknownProtocol", supportsTools = true, supportsImages = true)
        assertNull(unknownProvider.capabilities())
        val recovery = unknownProvider.editDraft()
        assertEquals("", recovery.apiBase)
        assertFalse(recovery.supportsTools)
        assertFalse(recovery.supportsImages)
    }

    @Test
    fun officialProvidersUseFixedDestinationsAndModelSpecificEffort() {
        val openAi = profile(ModelProfileDraft(ModelProvider.OpenAi, "gpt-6.2-sol"))
        assertEquals("https://api.openai.com/v1/responses", openAi.endpoint)
        assertEquals(200_000, openAi.windowTokens)
        assertTrue(openAi.supportsTools)
        assertEquals(EffectiveReasoning.OpenAiEffort("xhigh"),
            openAi.capabilities()?.effective(ReasoningEffort(1f)))
        assertNull(openAi.copy(endpoint = "https://other.example/v1/responses", origin = "https://other.example").capabilities())
        assertNull(openAi.copy(reasoningMode = "AnthropicAdaptive").capabilities())

        val deepSeek = profile(ModelProfileDraft(ModelProvider.DeepSeek, "deepseek-flash"))
        assertEquals("https://api.deepseek.com/chat/completions", deepSeek.endpoint)
        assertEquals(EffectiveReasoning.DeepSeekThinking(true, "max"),
            deepSeek.capabilities()?.effective(ReasoningEffort(1f)))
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
    fun onlyRecognizedGptModelsOnCompatibleResponsesDeclareReasoningForTheSetupProbe() {
        val relay = "https://gateway.example/v1"
        val model = ModelProvider.CompatibleResponses.defaultDraft("gpt-5.4-mini").copy(apiBase = relay)
        val caps = requireNotNull(profile(model).capabilities())
        assertEquals(EffectiveReasoning.EndpointDefault, caps.effective(ReasoningEffort(0f)))
        assertEquals(EffectiveReasoning.OpenAiEffort("low"), caps.forSetupProbe(model.provider).effective(ReasoningEffort(0f)))
        for (draft in listOf(model.copy(modelId = "other-model"), model.copy(provider = ModelProvider.CompatibleChat))) {
            val declared = requireNotNull(profile(draft).capabilities()).forSetupProbe(draft.provider)
            assertEquals(EffectiveReasoning.EndpointDefault, declared.effective(ReasoningEffort(0f)))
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
            assertEquals(id, profile(draft.copy(modelId = id)).modelId)
            for (provider in listOf(ModelProvider.CompatibleChat, ModelProvider.CompatibleResponses)) {
                val relay = provider.defaultDraft(id).copy(apiBase = "https://gateway.example/v1")
                assertEquals(id, profile(relay).modelId)
            }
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

        val prepared = (draft.prepareSave(row, temporaryConfirmed = true) as ModelDraftValidation.Valid).profile
        val approvedProfile = requireNotNull(prepared.capabilities()).profile
        assertTrue(prepared.hasTemporaryApproval(approvedProfile))
        assertFalse(prepared.hasTemporaryApproval(exact))
        val edited = (prepared.editDraft().copy(window = "32000").prepareSave(prepared) as ModelDraftValidation.Valid).profile
        assertNull(edited.temporaryApproval)
    }

    @Test
    fun aSavedAnthropicProfileCanBeReconfiguredWithoutRedirectingItsKey() {
        val legacy = profile(ModelProvider.OpenAi.defaultDraft()).copy(provider = "Anthropic",
            modelId = "claude-sonnet-4-6", endpoint = "https://api.anthropic.com/v1/messages",
            origin = "https://api.anthropic.com", reasoningMode = "AnthropicManual")
        assertNull(legacy.capabilities())
        val draft = legacy.editDraft()
        assertEquals(ModelProvider.Anthropic, draft.provider)
        assertEquals("https://api.anthropic.com/v1/messages", draft.apiBase)
        assertTrue(draft.validated() is ModelDraftValidation.Valid)
        val replacement = (draft.copy(provider = ModelProvider.CompatibleChat, apiBase = "https://gateway.example/v1").prepareSave(legacy) as ModelDraftValidation.Valid).profile
        assertFalse(legacy.profileId == replacement.profileId)
        assertEquals("https://gateway.example/v1/chat/completions", replacement.endpoint)
    }

    @Test
    fun manuallyConfiguredOfficialModelUsesEndpointReasoningDefault() {
        val unknown = ModelProfileDraft(ModelProvider.OpenAi, "model-not-pinned", window = "65536")
        assertEquals(EffectiveReasoning.EndpointDefault, profile(unknown).capabilities()?.effective(ReasoningEffort(1f)))
        assertTrue(unknown.copy(window = "", output = "4000").validated() is ModelDraftValidation.Invalid)
    }

    private fun profile(draft: ModelProfileDraft) =
        (draft.validated(profileId = "profile-1", revision = "revision-1", updatedAt = 1) as ModelDraftValidation.Valid).profile

    private data class CatalogExample(val provider: ModelProvider, val id: String, val window: Int, val output: Int)
}
