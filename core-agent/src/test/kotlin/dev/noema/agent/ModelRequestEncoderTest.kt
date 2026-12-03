package dev.noema.agent

import dev.noema.skills.SessionScope
import dev.noema.skills.SkillKey
import dev.noema.skills.TurnRef
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI

class ModelRequestEncoderTest {
    private val encoder = ModelRequestEncoder()
    private val scope = SessionScope.Persistent(TurnRef("conversation", "turn", "run"))
    private val input = ModelMessage.User("Ask", setOf("user"))
    private val call = ProviderCall("call-1", "noema_t0001", JsonObject(emptyMap()), setOf("arguments"))
    private val tool = ProviderTool(
        call.wireName, SkillKey("workspace.read", "1", "a".repeat(64)),
        "Read allowed object", JsonObject(emptyMap()), setOf("schema"),
    )

    @Test fun vendorReasoningParametersAndToolsUseDistinctWireShapes() {
        val openAi = wire(draft(LlmProtocol.OpenAiResponses, EffectiveReasoning.OpenAiEffort("xhigh")))
        assertEquals(JsonPrimitive("xhigh"), openAi.getValue("reasoning").jsonObject["effort"])
        assertEquals(JsonPrimitive(false), openAi["store"])
        assertEquals(JsonPrimitive("function"), openAi.getValue("tools").jsonArray.single().jsonObject["type"])

        val chat = wire(draft(LlmProtocol.OpenAiChat, EffectiveReasoning.OpenAiEffort("high")))
        assertEquals(JsonPrimitive("high"), chat["reasoning_effort"])
        assertEquals(call.wireName, chat.getValue("tools").jsonArray.single().jsonObject
            .getValue("function").jsonObject.getValue("name").jsonPrimitive.content)

        val deepSeek = wire(draft(LlmProtocol.DeepSeekChat, EffectiveReasoning.DeepSeekThinking(true, "max")))
        assertEquals(JsonPrimitive("enabled"), deepSeek.getValue("thinking").jsonObject["type"])
        assertEquals(JsonPrimitive("max"), deepSeek["reasoning_effort"])

        val manualClaude = wire(draft(LlmProtocol.AnthropicMessages, EffectiveReasoning.AnthropicBudget(1792)))
        assertEquals(JsonPrimitive(1792), manualClaude.getValue("thinking").jsonObject["budget_tokens"])
        assertEquals(tool.inputSchema, manualClaude.getValue("tools").jsonArray.single().jsonObject["input_schema"])
        val adaptiveClaude = wire(draft(LlmProtocol.AnthropicMessages, EffectiveReasoning.AnthropicAdaptive("high")))
        assertEquals(JsonPrimitive("adaptive"), adaptiveClaude.getValue("thinking").jsonObject["type"])
        assertEquals(JsonPrimitive("high"), adaptiveClaude.getValue("output_config").jsonObject["effort"])

        val defaults = wire(draft(LlmProtocol.OpenAiResponses, EffectiveReasoning.EndpointDefault))
        assertFalse(defaults.containsKey("reasoning"))
        assertFalse(defaults.containsKey("include"))
    }

    @Test fun signedThinkingIsBoundToAssistantCallScopeAndProtocolSession() {
        val initial = draft(LlmProtocol.AnthropicMessages, EffectiveReasoning.AnthropicAdaptive("high"))
        val signedBlock = Json.parseToJsonElement(
            """{"type":"thinking","thinking":"private provider data","signature":"signed"}""",
        ).jsonObject
        val continuation = encoder.retainContinuation(initial.granted(), JsonArray(listOf(signedBlock)), listOf(call))!!
        val history = listOf(
            input, ModelMessage.Assistant(null, listOf(call), setOf("assistant")),
            ModelMessage.ToolReply(call.callId, "result", setOf("tool-result")),
        )
        val resumed = draft(LlmProtocol.AnthropicMessages, initial.effective, history, continuation)
        val messages = wire(resumed).getValue("messages").jsonArray
        assertEquals(signedBlock, messages[1].jsonObject.getValue("content").jsonArray.first())
        assertEquals(JsonPrimitive("tool_result"), messages[2].jsonObject.getValue("content").jsonArray
            .single().jsonObject["type"])
        assertThrows(IllegalArgumentException::class.java) {
            wire(draft(LlmProtocol.AnthropicMessages, initial.effective, history, continuation.copy(protocolSessionId = "old")))
        }
        assertThrows(IllegalArgumentException::class.java) {
            wire(draft(LlmProtocol.AnthropicMessages, initial.effective, history.map {
                if (it is ModelMessage.Assistant) it.copy(calls = listOf(call.copy(callId = "other"))) else it
            }, continuation))
        }
        encoder.discardContinuations(scope, initial.protocolSessionId)
        assertThrows(IllegalArgumentException::class.java) { wire(resumed) }
    }

    @Test fun deepSeekDoesNotRequireOrEncodeReasoningForCompletedAssistantText() {
        val finished = ModelMessage.Assistant("Public answer", emptyList(), setOf("assistant"))
        val messages = listOf(input, finished, input.copy(text = "Follow up"))
        val draft = draft(LlmProtocol.DeepSeekChat, EffectiveReasoning.DeepSeekThinking(true, "high"), messages)

        val reply = wire(draft).getValue("messages").jsonArray[1].jsonObject

        assertEquals(JsonPrimitive("assistant"), reply["role"])
        assertEquals(JsonPrimitive(finished.text), reply["content"])
        assertFalse("reasoning_content" in reply)
    }

    @Test fun deepSeekSerializesOnlyTheActiveToolTurnReasoningFromItsBoundReference() {
        val reasoning = EffectiveReasoning.DeepSeekThinking(true, "high")
        val completed = ModelMessage.Assistant("Public answer", emptyList(), setOf("assistant"))
        val firstRequest = listOf(input, completed, input.copy(text = "Use tool"))
        val initial = draft(LlmProtocol.DeepSeekChat, reasoning, firstRequest)
        val privateBlocks = JsonArray(listOf(JsonPrimitive("private continuation")))
        val ref = requireNotNull(encoder.retainContinuation(initial.granted(), privateBlocks, listOf(call)))
        val activeToolCall = ModelMessage.Assistant(null, listOf(call), setOf("assistant"))
        val result = ModelMessage.ToolReply(call.callId, "result", setOf("tool-result"))

        val continued = draft(LlmProtocol.DeepSeekChat, reasoning, firstRequest + activeToolCall + result, ref)
        val messages = wire(continued).getValue("messages").jsonArray

        assertFalse("reasoning_content" in messages[1].jsonObject)
        assertEquals(JsonPrimitive("private continuation"), messages[3].jsonObject["reasoning_content"])
        assertEquals(JsonPrimitive(call.callId), messages[4].jsonObject["tool_call_id"])
        encoder.discardContinuations(scope, initial.protocolSessionId)
        assertThrows(IllegalArgumentException::class.java) { wire(continued) }
    }

    @Test fun deepSeekStartsASeparateReasoningSubturnAfterImageUserMessage() {
        val reasoning = EffectiveReasoning.DeepSeekThinking(true, "high")
        val privateBlocks = JsonArray(listOf(JsonPrimitive("earlier reasoning")))
        val initial = draft(LlmProtocol.DeepSeekChat, reasoning)
        val ref = requireNotNull(encoder.retainContinuation(initial.granted(), privateBlocks, listOf(call)))
        val image = ModelAttachment("shot", "image/jpeg", setOf("shot-source"), highDetail = false)
        val imageEncoder = ModelRequestEncoder { owner, attachment ->
            byteArrayOf(1, 2, 3).takeIf { owner == scope && attachment == image }
        }
        val screenshot = ModelMessage.User("现场画面", setOf("shot-source"), listOf(image))
        val messages = listOf(input, assistant(call), reply(call), screenshot)
        val next = draft(LlmProtocol.DeepSeekChat, reasoning, messages, ref)

        val wire = wire(next, imageEncoder).getValue("messages").jsonArray.map { it.jsonObject }

        assertEquals(listOf("user", "assistant", "tool", "user"), wire.map { it.getValue("role").jsonPrimitive.content })
        assertFalse("reasoning_content" in wire[1])
        assertEquals(JsonPrimitive("result"), wire[2]["content"])
        val screenshotUrl = wire[3].getValue("content").jsonArray[1].jsonObject.getValue("image_url").jsonObject
        assertEquals(JsonPrimitive("data:image/jpeg;base64,AQID"), screenshotUrl["url"])
        assertNull(screenshotUrl["detail"])

        val active = call.copy(callId = "after-image")
        assertThrows(ModelContinuationException::class.java) {
            wire(draft(LlmProtocol.DeepSeekChat, reasoning, messages + assistant(active) + reply(active), ref), imageEncoder)
        }
    }

    @Test fun deepSeekFindsRetainedActiveReasoningAfterEarlierToolHistoryIsCompacted() {
        val reasoning = EffectiveReasoning.DeepSeekThinking(true, "high")
        val first = draft(LlmProtocol.DeepSeekChat, reasoning)
        val firstRef = requireNotNull(encoder.retainContinuation(first.granted(),
            JsonArray(listOf(JsonPrimitive("earlier"))), listOf(call)))
        val newerUser = input.copy(text = "现场画面")
        val second = draft(LlmProtocol.DeepSeekChat, reasoning, listOf(input, assistant(call), reply(call), newerUser), firstRef)
        val newest = call.copy(callId = "newest")
        val secondRef = requireNotNull(encoder.retainContinuation(second.granted(),
            JsonArray(listOf(JsonPrimitive("still active"))), listOf(newest)))
        val compacted = listOf(input.copy(text = "较早交互的摘录"), newerUser, assistant(newest), reply(newest))

        val messages = wire(draft(LlmProtocol.DeepSeekChat, reasoning, compacted, secondRef))
            .getValue("messages").jsonArray

        assertEquals(JsonPrimitive("still active"), messages.single { it.jsonObject["role"] == JsonPrimitive("assistant") }.jsonObject["reasoning_content"])
        val changed = compacted.toMutableList().apply { this[2] = assistant(newest.copy(callId = "tampered")) }
        assertThrows(ModelContinuationException::class.java) {
            wire(draft(LlmProtocol.DeepSeekChat, reasoning, changed, secondRef))
        }
    }

    @Test fun continuationRetainsFortyEightToolGroupsWithinOneSubturn() {
        val reasoning = EffectiveReasoning.DeepSeekThinking(true, "high")
        val messages = mutableListOf<ModelMessage>(input)
        var ref: ContinuationRef? = null
        repeat(48) { index ->
            val current = call.copy(callId = "call-$index")
            val request = draft(LlmProtocol.DeepSeekChat, reasoning, messages, ref).granted()
            ref = requireNotNull(encoder.retainContinuation(request,
                JsonArray(listOf(JsonPrimitive("reasoning-$index"))), listOf(current)))
            messages += assistant(current)
            messages += reply(current)
        }
        val request = draft(LlmProtocol.DeepSeekChat, reasoning, messages, ref)

        val assistants = wire(request).getValue("messages").jsonArray.map { it.jsonObject }
            .filter { it["role"] == JsonPrimitive("assistant") }

        assertEquals((0 until 48).map { "reasoning-$it" }, assistants.map { it.getValue("reasoning_content").jsonPrimitive.content })
        assertNull(encoder.retainContinuation(request.granted(),
            JsonArray(listOf(JsonPrimitive("overflow"))), listOf(call.copy(callId = "call-48"))))
    }

    @Test fun openAiFunctionOutputsStayTextBeforeAnImageUserItem() {
        val image = ModelAttachment("shot", "image/jpeg", setOf("shot-source"), highDetail = false)
        val imageEncoder = ModelRequestEncoder { _, attachment -> byteArrayOf(1, 2, 3).takeIf { attachment == image } }
        val second = call.copy(callId = "call-2")
        val messages = listOf(input, ModelMessage.Assistant(null, listOf(call, second), emptySet()),
            reply(call), reply(second), ModelMessage.User("现场画面", emptySet(), listOf(image)))

        val items = wire(draft(LlmProtocol.OpenAiResponses, EffectiveReasoning.EndpointDefault, messages), imageEncoder)
            .getValue("input").jsonArray.map { it.jsonObject }

        assertEquals(listOf("function_call", "function_call", "function_call_output", "function_call_output"),
            items.subList(1, 5).map { it.getValue("type").jsonPrimitive.content })
        assertEquals(listOf(call.callId, second.callId), items.subList(3, 5).map { it.getValue("call_id").jsonPrimitive.content })
        assertTrue(items.subList(3, 5).all { it["output"] == JsonPrimitive("result") })
        assertEquals(JsonPrimitive("user"), items[5]["role"])
        val imagePart = items[5].getValue("content").jsonArray[1].jsonObject
        assertEquals(JsonPrimitive("input_image"), imagePart["type"])
        assertEquals(JsonPrimitive("auto"), imagePart["detail"])
        assertEquals(JsonPrimitive("data:image/jpeg;base64,AQID"), imagePart["image_url"])
    }

    @Test fun userUploadsRequestHighDetailInAllOpenAiStyleWireFormats() {
        val photo = ModelAttachment("photo", "image/png", setOf("turn-image:photo"))
        val writer = ModelRequestEncoder { _, _ -> byteArrayOf(1, 2, 3) }
        val messages = listOf(input.copy(attachments = listOf(photo)))
        val protocols = listOf(LlmProtocol.OpenAiChat, LlmProtocol.DeepSeekChat, LlmProtocol.OpenAiResponses)

        for (protocol in protocols) {
            val body = wire(draft(protocol, EffectiveReasoning.EndpointDefault, messages), writer)
            val responses = protocol == LlmProtocol.OpenAiResponses
            val image = body.getValue(if (responses) "input" else "messages").jsonArray.single()
                .jsonObject.getValue("content").jsonArray.last().jsonObject
            val detail = if (responses) image["detail"] else image.getValue("image_url").jsonObject["detail"]
            assertEquals(protocol.name, JsonPrimitive("high"), detail)
        }
    }

    @Test fun fourInputImagesAndTwoScreenObservationsFitTheWireLimit() {
        val evidence = (0..6).map { ModelAttachment("image-$it", "image/jpeg", setOf("image-$it")) }
        val imageEncoder = ModelRequestEncoder { _, _ -> byteArrayOf(1, 2, 3) }
        val second = call.copy(callId = "second")
        val messages = listOf(input.copy(attachments = evidence.take(4)),
            assistant(call), reply(call), input.copy(attachments = listOf(evidence[4])),
            assistant(second), reply(second), input.copy(attachments = listOf(evidence[5])))
        val reasoning = EffectiveReasoning.EndpointDefault
        val protocol = LlmProtocol.OpenAiResponses

        val items = wire(draft(protocol, reasoning, messages), imageEncoder).getValue("input").jsonArray

        assertEquals(listOf(4, 1, 1), items.map { it.jsonObject }.filter { it["role"] == JsonPrimitive("user") }
            .map { it.getValue("content").jsonArray.map { part -> part.jsonObject }.count { it["type"] == JsonPrimitive("input_image") } })
        assertThrows(IllegalArgumentException::class.java) {
            wire(draft(protocol, reasoning, messages + input.copy(attachments = listOf(evidence[6]))), imageEncoder)
        }
    }

    @Test fun draftSnapshotsNestedArgumentsAndSourceReferencesBeforeApproval() {
        val values = mutableMapOf("name" to JsonPrimitive("first"))
        val refs = mutableSetOf("original")
        val assistant = ModelMessage.Assistant(
            null, listOf(call.copy(arguments = JsonObject(values), sourceRefs = refs)), emptySet(),
        )
        val draft = draft(LlmProtocol.OpenAiChat, EffectiveReasoning.EndpointDefault, listOf(input, assistant))
        val digest = encoder.bodyDigest(draft)
        values["name"] = JsonPrimitive("tampered")
        refs.clear()
        assertEquals(digest, encoder.bodyDigest(draft))
        assertEquals(setOf("user", "original", "schema"), draft.requiredSourceRefs)
    }

    @Test fun audioIsNativeToGeminiAndRejectedOnChatProtocols() {
        val audio = ModelAttachment("recording", "audio/wav", setOf("user-audio"))
        val messages = listOf(input.copy(attachments = listOf(audio)))
        val bytes = ModelRequestEncoder { _, _ -> byteArrayOf(1, 2, 3) }
        val body = wire(draft(LlmProtocol.GeminiGenerateContent, EffectiveReasoning.EndpointDefault, messages), bytes)
        val parts = body.getValue("contents").jsonArray.single().jsonObject.getValue("parts").jsonArray
        val data = parts.last().jsonObject.getValue("inlineData").jsonObject
        assertEquals(JsonPrimitive("audio/wav"), data["mimeType"])
        assertEquals(JsonPrimitive("AQID"), data["data"])
        assertThrows(IllegalArgumentException::class.java) {
            wire(draft(LlmProtocol.OpenAiChat, EffectiveReasoning.EndpointDefault, messages), bytes)
        }
    }

    @Test fun geminiUsesNativePartsAndNativeToolSchema() {
        val pdf = ModelAttachment("doc", "application/pdf", setOf("pdf"))
        val model = draft(LlmProtocol.GeminiGenerateContent, EffectiveReasoning.GeminiThinking(500),
            listOf(input.copy(attachments = listOf(pdf))))
        val body = wire(model, ModelRequestEncoder { _, _ -> byteArrayOf(1, 2, 3) })
        assertEquals(JsonPrimitive(500), body["generationConfig"]!!.jsonObject["thinkingConfig"]!!.jsonObject["thinkingBudget"])
        val contents = body["contents"]!!.jsonArray.single().jsonObject["parts"]!!.jsonArray
        assertEquals(JsonPrimitive("application/pdf"), contents.last().jsonObject["inlineData"]!!.jsonObject["mimeType"])
        assertTrue("functionDeclarations" in body["tools"]!!.jsonArray.single().jsonObject)
        assertFalse("model" in body)
    }

    @Test fun anthropicPauseRefRoundTripsExactOrderedBlocksAndRejectsAnotherTurn() {
        val initial = draft(LlmProtocol.AnthropicMessages, EffectiveReasoning.EndpointDefault)
        val blocks = Json.parseToJsonElement("""[{"type":"text","text":"partial"},{"type":"web_search_tool_result","tool_use_id":"server1","content":[]}]""").jsonArray
        val ref = requireNotNull(encoder.retainContinuation(initial.granted(), blocks, emptyList()))
        val paused = ModelMessage.Assistant(null, emptyList(), input.sourceRefs, pauseRef = ref.ref)
        val resumed = draft(LlmProtocol.AnthropicMessages, initial.effective, listOf(input, paused), ref)
        assertEquals(blocks, wire(resumed)["messages"]!!.jsonArray.last().jsonObject["content"])
        assertThrows(ModelContinuationException::class.java) {
            wire(draft(LlmProtocol.AnthropicMessages, initial.effective, listOf(input, paused.copy(pauseRef = "other")), ref))
        }
    }

    @Test fun azureAuthenticationAndStreamOptionsFollowTheSelectedApiVersion() {
        val base = draft(LlmProtocol.OpenAiChat, EffectiveReasoning.EndpointDefault)
        for ((host, version, options) in listOf(Triple("a.openai.azure.com", "2024-06-01", false),
                Triple("a.openai.azure.com", "2024-10-21", true), Triple("a.example", "", true))) {
            val url = "https://$host/openai/deployments/chat/chat/completions" +
                (if (version.isEmpty()) "" else "?api-version=$version")
            val profile = base.profile.copy(endpoint = URI(url))
            val request = ModelRequestDraft("request", scope, profile, base.requested, base.effective, base.maxOutputTokens,
                base.messages, base.tools, base.protocolSessionId)
            assertEquals(options, "stream_options" in wire(request))
            val headers = okhttp3.Request.Builder().url(url).modelAuthentication(profile, "test").build().headers
            assertEquals("test".takeIf { version.isNotEmpty() }, headers["api-key"])
            assertEquals("Bearer test".takeIf { version.isEmpty() }, headers["Authorization"])
        }
    }

    @Test fun compatibleChatCanCompactOldReasoningAfterANewUserTurn() {
        val first = draft(LlmProtocol.OpenAiChat, EffectiveReasoning.EndpointDefault)
        val ref = requireNotNull(encoder.retainContinuation(first.granted(), JsonArray(listOf(JsonPrimitive("old-private"))), listOf(call)))
        val next = draft(LlmProtocol.OpenAiChat, first.effective, listOf(input.copy(text = "new user")), ref)
        assertFalse(wire(next).toString().contains("old-private"))
    }

    private fun draft(
        protocol: LlmProtocol,
        effective: EffectiveReasoning,
        messages: List<ModelMessage> = listOf(input),
        continuation: ContinuationRef? = null,
    ): ModelRequestDraft {
        val endpoint = when (protocol) {
            LlmProtocol.GeminiGenerateContent -> "https://generativelanguage.googleapis.com/v1beta/models/model:streamGenerateContent?alt=sse"
            LlmProtocol.OpenAiResponses -> "https://api.openai.com/v1/responses"
            LlmProtocol.OpenAiChat -> "https://api.openai.com/v1/chat/completions"
            LlmProtocol.DeepSeekChat -> "https://api.deepseek.com/chat/completions"
            LlmProtocol.AnthropicMessages -> "https://api.anthropic.com/v1/messages"
        }
        return ModelRequestDraft(
            "request", scope, ModelProfile("profile", "1", "model", URI(endpoint), protocol),
            ReasoningEffort(), effective, 4096, messages, listOf(tool), "protocol-session", continuation,
        )
    }

    private fun assistant(call: ProviderCall) = ModelMessage.Assistant(null, listOf(call), setOf("assistant"))

    private fun reply(call: ProviderCall) = ModelMessage.ToolReply(call.callId, "result", setOf("tool-result"))

    private fun wire(draft: ModelRequestDraft, writer: ModelRequestEncoder = encoder) =
        Json.parseToJsonElement(writer.encode(draft).toString(Charsets.UTF_8)).jsonObject

    private fun ModelRequestDraft.granted(): LlmRequest = withGrant(
        EgressGrantRef("grant", requestId, profile.endpoint, requiredSourceRefs, encoder.bodyDigest(this)),
    )
}
