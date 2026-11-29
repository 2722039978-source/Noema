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
import org.junit.Assert.assertThrows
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

    private fun draft(
        protocol: LlmProtocol,
        effective: EffectiveReasoning,
        messages: List<ModelMessage> = listOf(input),
        continuation: ContinuationRef? = null,
    ): ModelRequestDraft {
        val endpoint = when (protocol) {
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

    private fun wire(draft: ModelRequestDraft) =
        Json.parseToJsonElement(encoder.encode(draft).toString(Charsets.UTF_8)).jsonObject

    private fun ModelRequestDraft.granted(): LlmRequest = withGrant(
        EgressGrantRef("grant", requestId, profile.endpoint, requiredSourceRefs, encoder.bodyDigest(this)),
    )
}
