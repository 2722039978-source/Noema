package dev.noema.agent

import dev.noema.skills.SessionScope
import dev.noema.skills.SkillKey
import dev.noema.skills.TurnRef
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.URI

class ProviderStreamDecoderTest {
    @Test
    fun framesHandleBomMixedLineEndingsMultilineDataAndArbitraryByteSplits() {
        val bytes = "\uFEFF: keepalive\rid: first\revent: message\rdata: 汉\rdata: 字\r\r" +
            ": second\r\n\r\ndata: next\n\n"
        val reader = SseFrameReader(splitBytes(bytes))
        assertEquals(SseFrame("message", "first", "汉\n字"), reader.next())
        assertEquals(SseFrame(null, "first", "next"), reader.next())
        assertEquals(null, reader.next())
    }

    @Test
    fun responsesReportsOnlyPublicSummaryAndSealsMatchingItemAndCallId() {
        val input = events(
            """{"type":"response.reasoning_summary_text.delta","delta":"公开摘要"}""",
            """{"type":"response.reasoning_text.delta","delta":"private chain"}""",
            """{"type":"response.output_text.delta","delta":"准备读取"}""",
            """{"type":"response.output_item.added","output_index":0,"item":{"type":"function_call","id":"item-0","call_id":"call-0","name":"noema_t0001","arguments":""}}""",
            """{"type":"response.function_call_arguments.delta","item_id":"item-0","output_index":0,"delta":"{\"file\":"}""",
            """{"type":"response.function_call_arguments.delta","item_id":"item-0","output_index":0,"delta":"\"a\"}"}""",
            """{"type":"response.function_call_arguments.done","item_id":"item-0","output_index":0,"arguments":"{\"file\":\"a\"}"}""",
            """{"type":"response.output_item.done","output_index":0,"item":{"type":"function_call","status":"completed","id":"item-0","call_id":"call-0","name":"noema_t0001","arguments":"{\"file\":\"a\"}"}}""",
            """{"type":"response.completed","response":{"status":"completed","output":[{"type":"function_call","status":"completed","id":"item-0","call_id":"call-0","name":"noema_t0001","arguments":"{\"file\":\"a\"}"}]}}""",
        )
        val actual = decode(LlmProtocol.OpenAiResponses, input)
        assertEquals(LlmStreamEvent.PublicSummary("公开摘要"), actual[0])
        assertEquals(LlmStreamEvent.TextDelta("准备读取"), actual[1])
        val call = (actual[2] as LlmStreamEvent.Completed).sealedCalls.single()
        assertEquals("call-0", call.callId)
        assertEquals("noema_t0001", call.wireName)
        assertEquals(JsonPrimitive("a"), call.arguments["file"])
        assertEquals(setOf("user-input", "schema"), call.sourceRefs)
        assertFalse(actual.toString().contains("private chain"))
    }

    @Test
    fun responsesRejectsDifferentTerminalCallIdAndUsesOnlyCompletedContinuation() {
        val protocol = LlmProtocol.OpenAiResponses
        val begun = """{"type":"response.output_item.added","output_index":0,"item":{"type":"function_call","id":"item","call_id":"call-one","name":"noema_t0001","arguments":""}}"""
        val done = """{"type":"response.output_item.done","output_index":0,"item":{"type":"function_call","id":"item","call_id":"call-one","name":"noema_t0001","arguments":"{}"}}"""
        val mismatched = """{"type":"response.completed","response":{"status":"completed","output":[{"type":"function_call","id":"item","call_id":"call-two","name":"noema_t0001","arguments":"{}"}]}}"""
        assertEquals(listOf(LlmStreamEvent.Failed(StreamFailure.Malformed)), decode(protocol, events(begun, done, mismatched)))

        val partial = """{"type":"response.output_item.added","output_index":0,"item":{"type":"reasoning","id":"reasoning","summary":[],"encrypted_content":"partial"}}"""
        val encrypted = """{"type":"reasoning","id":"reasoning","summary":[],"encrypted_content":"complete"}"""
        val finalized = """{"type":"response.output_item.done","output_index":0,"item":$encrypted}"""
        val terminal = """{"type":"response.completed","response":{"status":"completed","output":[$encrypted]}}"""
        var retained: JsonArray? = null
        val result = decode(protocol, events(partial, finalized, terminal)) {
            retained = it
            null
        }
        assertEquals(JsonArray(listOf(providerJsonObject(encrypted))), retained)
        assertEquals(listOf(LlmStreamEvent.Completed(emptyList())), result)
    }

    @Test
    fun chatRequiresFinishThenDoneAndRejectsDuplicateEscapedKeys() {
        val start = """{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"call","type":"function","function":{"name":"noema_t0001","arguments":"{\"a\":1,\"\\u0061\":2}"}}]},"finish_reason":null}]}"""
        val finish = """{"choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}]}"""
        assertEquals(listOf(LlmStreamEvent.Failed(StreamFailure.Truncated)), decode(LlmProtocol.OpenAiChat, events(start, finish)))
        assertEquals(listOf(LlmStreamEvent.Failed(StreamFailure.Malformed)), decode(LlmProtocol.OpenAiChat, events(start, finish, "[DONE]")))
    }

    @Test
    fun deepSeekToolReasoningGoesOnlyToTheContinuationRetainer() {
        val request = request(LlmProtocol.DeepSeekChat)
        var retained = JsonArray(emptyList())
        val ref = ContinuationRef(request.profile, request.scope, request.protocolSessionId, "private-ref", setOf("new-source"))
        val actual = decode(LlmProtocol.DeepSeekChat, events(
            """{"choices":[{"index":0,"delta":{"reasoning_content":"private "},"finish_reason":null}]}""",
            """{"choices":[{"index":0,"delta":{"content":"继续","reasoning_content":"thinking","tool_calls":[{"index":0,"type":"function","id":"call","function":{"name":"noema_t0001","arguments":"{}"}}]},"finish_reason":"tool_calls"}]}""",
            "[DONE]",
        )) {
            retained = it
            ref
        }
        assertEquals(JsonArray(listOf(JsonPrimitive("private thinking"))), retained)
        assertEquals(LlmStreamEvent.TextDelta("继续"), actual[0])
        val terminal = actual[1] as LlmStreamEvent.Completed
        assertEquals("call", terminal.sealedCalls.single().callId)
        assertEquals(ref, terminal.continuationRef)
        assertFalse(actual.toString().contains("private thinking"))
    }

    @Test
    fun deepSeekFinalTextDoesNotRetainOrPublishPrivateReasoning() {
        var retained = false
        val actual = decode(LlmProtocol.DeepSeekChat, events(
            """{"choices":[{"index":0,"delta":{"reasoning_content":"private thinking"},"finish_reason":null}]}""",
            """{"choices":[{"index":0,"delta":{"content":"答复"},"finish_reason":"stop"}]}""",
            "[DONE]",
        )) {
            retained = true
            null
        }
        assertFalse(retained)
        assertEquals(listOf(LlmStreamEvent.TextDelta("答复"), LlmStreamEvent.Completed(emptyList())), actual)
    }

    @Test
    fun anthropicRebuildsTheSignedBlockAndSealsToolOnlyAfterMessageStop() {
        val input = events(
            """{"type":"message_start","message":{"content":[],"stop_reason":null}}""",
            """{"type":"content_block_start","index":0,"content_block":{"type":"thinking","thinking":"","signature":""}}""",
            """{"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"hidden"}}""",
            """{"type":"content_block_delta","index":0,"delta":{"type":"signature_delta","signature":"signed"}}""",
            """{"type":"content_block_stop","index":0}""",
            """{"type":"content_block_start","index":1,"content_block":{"type":"tool_use","id":"tool-1","name":"noema_t0001","input":{}}}""",
            """{"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"{\"file\":\""}}""",
            """{"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"a\"}"}}""",
            """{"type":"content_block_stop","index":1}""",
            """{"type":"message_delta","delta":{"stop_reason":"tool_use"}}""",
        )
        assertEquals(listOf(LlmStreamEvent.Failed(StreamFailure.Truncated)), decode(LlmProtocol.AnthropicMessages, input))
        var retained = JsonArray(emptyList())
        val actual = decode(LlmProtocol.AnthropicMessages, input + events("""{"type":"message_stop"}""")) {
            retained = it
            null
        }
        assertEquals(JsonArray(listOf(buildJsonObject {
            put("type", "thinking")
            put("thinking", "hidden")
            put("signature", "signed")
        })), retained)
        assertEquals("tool-1", (actual.single() as LlmStreamEvent.Completed).sealedCalls.single().callId)
        assertFalse(actual.toString().contains("hidden"))
    }

    @Test
    fun failedOrIncompleteResponsesNeverCompleteCallsOrRetainPrivateState() {
        var retained = false
        val filtered = decode(LlmProtocol.OpenAiResponses, events(
            """{"type":"response.incomplete","response":{"incomplete_details":{"reason":"content_filter"}}}""",
        )) { retained = true; null }
        assertFalse(retained)
        assertEquals(listOf(LlmStreamEvent.Failed(StreamFailure.Filtered)), filtered)
        val truncated = decode(LlmProtocol.OpenAiChat, events(
            """{"choices":[{"index":0,"delta":{"content":"partial"},"finish_reason":"length"}]}""",
            "[DONE]",
        ))
        assertEquals(listOf(LlmStreamEvent.TextDelta("partial"), LlmStreamEvent.Failed(StreamFailure.Truncated)), truncated)
    }

    @Test
    fun filteredAndIncompleteAnthropicResponsesNeverReachSuccess() {
        val protocol = LlmProtocol.AnthropicMessages
        val begun = """{"type":"message_start","message":{"content":[],"stop_reason":null}}"""
        val truncated = """{"type":"message_delta","delta":{"stop_reason":"max_tokens"}}"""
        val stopped = """{"type":"message_stop"}"""
        assertEquals(listOf(LlmStreamEvent.Failed(StreamFailure.Truncated)), decode(protocol, events(begun, truncated, stopped)))
        val inconsistent = "event: message_stop\ndata: $begun\n\n"
        assertEquals(listOf(LlmStreamEvent.Failed(StreamFailure.Malformed)), decode(protocol, inconsistent))
        val refused = """{"choices":[{"index":0,"delta":{"refusal":"blocked"},"finish_reason":"stop"}]}"""
        assertEquals(listOf(LlmStreamEvent.Failed(StreamFailure.Filtered)), decode(LlmProtocol.OpenAiChat, events(refused, "[DONE]")))
    }

    @Test
    fun rejectsFrameOverflowBadUtf8AndUndisclosedOrOversizedCalls() {
        val protocol = LlmProtocol.OpenAiChat
        val malformed = listOf(LlmStreamEvent.Failed(StreamFailure.Malformed))
        assertEquals(malformed, decode(protocol, "data: " + "x".repeat(1024 * 1024) + "\n\n"))
        val badUtf8 = "data: ".toByteArray() + byteArrayOf(0xC3.toByte(), 0x28) + "\n\n".toByteArray()
        assertEquals(malformed, runBlocking {
            buildList {
                decodeProviderStream(ByteArrayInputStream(badUtf8), request(protocol)) { add(it) }
            }
        })
        assertEquals(malformed, decode(protocol, events(
            """{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"type":"function","id":"1","function":{"name":"unknown","arguments":"{}"}}]},"finish_reason":"tool_calls"}]}""",
            "[DONE]",
        )))
        assertEquals(malformed, decode(protocol, events(
            """{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"type":"function","id":"1","function":{"name":"noema_t0001","arguments":"{\"x\":\"${"码".repeat(44000)}\"}"}}]},"finish_reason":"tool_calls"}]}""",
            "[DONE]",
        )))
        assertTrue(decode(protocol, "data: {\"choices\": []}\n").single() is LlmStreamEvent.Failed)
    }

    @Test
    fun chatSealsFortyCallsInOneResponseAndRejectsTheFortyFirst() {
        fun stream(callCount: Int): String {
            val calls = (0 until callCount).joinToString(",") { index ->
                """{"index":$index,"type":"function","id":"call-$index","function":{"name":"noema_t0001","arguments":"{}"}}"""
            }
            return events("""{"choices":[{"index":0,"delta":{"tool_calls":[$calls]},"finish_reason":"tool_calls"}]}""", "[DONE]")
        }

        val maximum = decode(LlmProtocol.OpenAiChat, stream(40)).single() as LlmStreamEvent.Completed

        assertEquals((0 until 40).map { "call-$it" }, maximum.sealedCalls.map(ProviderCall::callId))
        assertEquals(LlmStreamEvent.Failed(StreamFailure.Malformed), decode(LlmProtocol.OpenAiChat, stream(41)).single())
    }

    @Test fun geminiDeliversLastFrameTextAndUsageAndRejectsBlockedInput() {
        val protocol = LlmProtocol.GeminiGenerateContent
        val stream = events("""{"candidates":[{"content":{"parts":[{"text":"private","thought":true},{"text":"answer"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":23,"candidatesTokenCount":4,"thoughtsTokenCount":7,"cachedContentTokenCount":8}}""")
        assertEquals(listOf(LlmStreamEvent.TextDelta("answer"), LlmStreamEvent.Completed(emptyList(), usage = ModelUsage(23,4,8,7))),
            decode(protocol, stream))
        assertEquals(listOf(LlmStreamEvent.Failed(StreamFailure.Filtered)), decode(protocol, events(
            """{"promptFeedback":{"blockReason":"SAFETY"}}""")))
    }

    @Test fun chatTrailingUsageAcceptsMissingChoicesOnlyAfterFinish() {
        val usage = """{"usage":{"prompt_tokens":100,"completion_tokens":20,"prompt_tokens_details":{"cached_tokens":30},"completion_tokens_details":{"reasoning_tokens":5}}}"""
        val protocol = LlmProtocol.OpenAiChat
        val good = events("""{"choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}""", usage, "[DONE]")
        assertEquals(listOf(LlmStreamEvent.Completed(emptyList(), usage = ModelUsage(100,20,30,5))), decode(protocol, good))
        assertEquals(listOf(LlmStreamEvent.Failed(StreamFailure.Malformed)), decode(protocol, events(usage)))
    }

    @Test fun anthropicPauseTurnRetainsVerifiedServerBlocksWithoutDispatchingALocalTool() {
        val result = """{"type":"web_search_tool_result","tool_use_id":"srvtoolu-1","content":[]}"""
        val received = mutableListOf<JsonArray>()
        val frames = events(
            """{"type":"message_start","message":{"content":[],"usage":{"input_tokens":10,"output_tokens":1}}}""",
            """{"type":"content_block_start","index":0,"content_block":$result}""",
            """{"type":"content_block_stop","index":0}""",
            """{"type":"message_delta","delta":{"stop_reason":"pause_turn"},"usage":{"output_tokens":6}}""",
            """{"type":"message_stop"}""",
        )
        val done = decode(LlmProtocol.AnthropicMessages, frames) { received.add(it); null }.single() as LlmStreamEvent.Completed
        assertTrue(done.pausedByProvider)
        assertTrue(done.sealedCalls.isEmpty())
        assertEquals(ModelUsage(10, 6), done.usage)
        assertEquals(result, received.single().single().toString())
    }

    @Test fun geminiReplaysSignedThoughtAndPublicTextInOrder() {
        val frames = events("""{"candidates":[{"content":{"parts":[{"thought":true,"text":"private","thoughtSignature":"s"},{"text":"public"},{"text":"body","thoughtSignature":"s2"},{"functionCall":{"name":"noema_t0001","args":{}}}]},"finishReason":"STOP"}]}""")
        val retained = mutableListOf<JsonArray>()
        val events = decode(LlmProtocol.GeminiGenerateContent, frames) { retained.add(it); null }
        assertEquals(LlmStreamEvent.TextDelta("publicbody"), events.first())
        assertEquals(listOf("private", "public", "body"), retained.single().mapNotNull { (it as JsonObject)["text"]?.toString()?.trim('"') })
    }

    @Test fun anthropicEndTurnWithSignedThoughtAndMultibyteTextCompletesWithoutPause() {
        val chunk = "界".repeat(90_000)
        val frames = listOf(
            """{"type":"message_start","message":{"content":[]}}""",
            """{"type":"content_block_start","index":0,"content_block":{"type":"thinking","thinking":"private","signature":"s"}}""",
            """{"type":"content_block_stop","index":0}""",
            """{"type":"content_block_start","index":1,"content_block":{"type":"text","text":""}}""",
        ) + List(4) { """{"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":"$chunk"}}""" } + listOf(
            """{"type":"content_block_stop","index":1}""",
            """{"type":"message_delta","delta":{"stop_reason":"end_turn"}}""",
            """{"type":"message_stop"}""",
        )
        val events = runBlocking {
            buildList {
                decodeProviderStream(ByteArrayInputStream(events(*frames.toTypedArray()).encodeToByteArray()),
                    request(LlmProtocol.AnthropicMessages), { _, _ -> error("end_turn retained pause state") }) { add(it) }
            }
        }
        assertEquals(360_000, events.filterIsInstance<LlmStreamEvent.TextDelta>().sumOf { it.text.length })
        assertEquals(LlmStreamEvent.Completed(emptyList()), events.last())
    }

    private fun decode(
        protocol: LlmProtocol,
        wire: String,
        retain: (JsonArray) -> ContinuationRef? = { null },
    ): List<LlmStreamEvent> = runBlocking {
        val received = mutableListOf<LlmStreamEvent>()
        decodeProviderStream(splitBytes(wire), request(protocol), { items, _ -> retain(items) }) { received += it }
        received
    }

    private fun events(vararg data: String) = data.joinToString("") { "data: $it\n\n" }

    private fun splitBytes(value: String): InputStream = object : ByteArrayInputStream(value.encodeToByteArray()) {
        override fun read(bytes: ByteArray, offset: Int, length: Int) = super.read(bytes, offset, minOf(length, 1))
    }

    private fun request(protocol: LlmProtocol): LlmRequest {
        val profile = ModelProfile("provider", "1", "model", URI("https://model.example/api"), protocol)
        val scope = SessionScope.Persistent(TurnRef("conversation", "turn", "run"))
        val tool = ProviderTool("noema_t0001", SkillKey("workspace.read", "1", "a".repeat(64)), "Read",
            buildJsonObject { put("type", "object") }, setOf("schema"))
        val messages = listOf(ModelMessage.User("Ask", setOf("user-input")))
        return LlmRequest("request", scope, profile, ReasoningEffort(), EffectiveReasoning.EndpointDefault, 4096,
            messages, listOf(tool), EgressGrantRef("grant", "request", profile.endpoint,
                setOf("user-input", "schema"), "a".repeat(64)), "session")
    }
}
