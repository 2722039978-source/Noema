package dev.noema.agent

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal class AnthropicStream(
    request: LlmRequest,
    retain: (JsonArray, List<ProviderCall>) -> ContinuationRef?,
) : ProviderDecoder(request, retain) {
    private class Block(val type: String, val original: JsonObject?) {
        var stopped = false
        val contents = BoundedProviderText(
            if (type == "tool_use") MAX_TOOL_ARGUMENT_BYTES else MAX_CONTINUATION_BYTES,
            countCharacters = type == "text",
        )
        val signature = BoundedProviderText(MAX_CONTINUATION_BYTES)
    }

    private val blocks = sortedMapOf<Int, Block>()
    private var started = false
    private var stopReason: String? = null
    private var toolCount = 0

    override fun accept(frame: SseFrame): LlmStreamEvent? {
        val (type, event) = typedFrame(frame)
        when (type) {
            "message_start" -> {
                if (started) malformed()
                val message = event.requireObject("message")
                if (message.arrayValue("content")?.isNotEmpty() == true || message.text("stop_reason") != null) malformed()
                observeUsage(message.objectValue("usage"))
                started = true
            }
            "content_block_start" -> return beginBlock(event)
            "content_block_delta" -> return updateBlock(event)
            "content_block_stop" -> activeBlock(event).stopped = true
            "message_delta" -> {
                if (!started || blocks.values.any { !it.stopped }) malformed()
                observeUsage(event.objectValue("usage"))
                event.requireObject("delta").text("stop_reason")?.let {
                    if (stopReason != null && stopReason != it) malformed()
                    stopReason = it
                }
            }
            "message_stop" -> return finish()
            "error" -> return providerError(event.objectValue("error"))
        }
        return null
    }

    private fun beginBlock(event: JsonObject): LlmStreamEvent? {
        val index = requireIndex(event.number("index"))
        if (!started || stopReason != null || blocks.containsKey(index)) malformed()
        val original = event.requireObject("content_block")
        val type = original.requireText("type")
        val retained = when (type) {
            "tool_use" -> {
                if (++toolCount > MAX_PROVIDER_CALLS) malformed()
                val input = original.requireObject("input")
                val id = original.requireText("id")
                val name = original.requireText("name")
                checkCallIdentity(id, name)
                checkArgumentsSize(input.toString())
                buildJsonObject {
                    put("id", id)
                    put("name", name)
                    put("input", input)
                }
            }
            "thinking", "redacted_thinking", "server_tool_use", "web_search_tool_result", "web_fetch_tool_result" -> {
                accountContinuation(original.toString())
                original
            }
            else -> null
        }
        val block = Block(type, retained)
        blocks[index] = block
        if (type == "text") original.text("text")?.let(block.contents::append)
        if (type == "thinking") {
            original.text("thinking")?.let(block.contents::append)
            original.text("signature")?.let(block.signature::append)
        }
        return if (type == "text") {
            original.text("text")?.takeIf(String::isNotEmpty)?.let { LlmStreamEvent.TextDelta(it) }
        } else {
            null
        }
    }

    private fun activeBlock(event: JsonObject): Block {
        val block = blocks[event.number("index")] ?: malformed()
        if (block.stopped || stopReason != null) malformed()
        return block
    }

    private fun updateBlock(event: JsonObject): LlmStreamEvent? {
        val block = activeBlock(event)
        val delta = event.requireObject("delta")
        when (delta.requireText("type")) {
            "text_delta" -> {
                if (block.type != "text") malformed()
                val text = delta.requireText("text")
                block.contents.append(text)
                return LlmStreamEvent.TextDelta(text)
            }
            "input_json_delta" -> {
                if (block.type !in setOf("tool_use", "server_tool_use")) malformed()
                block.contents.append(delta.requireText("partial_json"))
            }
            "thinking_delta" -> {
                if (block.type != "thinking" || block.signature.hasContent()) malformed()
                block.contents.append(accountContinuation(delta.requireText("thinking")))
            }
            "signature_delta" -> {
                if (block.type != "thinking") malformed()
                block.signature.append(accountContinuation(delta.requireText("signature")))
            }
        }
        return null
    }

    private fun finish(): LlmStreamEvent {
        if (!started || blocks.values.any { !it.stopped }) throw ProviderStreamException(StreamFailure.Truncated)
        when (stopReason) {
            null, "max_tokens", "model_context_window_exceeded" -> return LlmStreamEvent.Failed(StreamFailure.Truncated)
            "refusal" -> return LlmStreamEvent.Failed(StreamFailure.Filtered)
            "pause_turn", "end_turn", "stop_sequence", "tool_use" -> Unit
            else -> return LlmStreamEvent.Failed(StreamFailure.Provider)
        }
        val calls = mutableListOf<ProviderCall>()
        val continuation = mutableListOf<JsonObject>()
        for (block in blocks.values) {
            when (block.type) {
                "text" -> if (stopReason == "pause_turn") continuation += buildJsonObject {
                    put("type", "text")
                    put("text", block.contents.toString())
                }
                "server_tool_use", "web_search_tool_result", "web_fetch_tool_result" -> if (stopReason == "pause_turn") {
                    val source = requireNotNull(block.original)
                    continuation += buildJsonObject {
                        source.forEach { (key, value) -> put(key, value) }
                        if (block.contents.hasContent()) put("input", parseProviderArguments(block.contents.toString()))
                    }
                }
                "tool_use" -> {
                    val original = block.original ?: malformed()
                    val initial = original.requireObject("input")
                    val arguments = if (block.contents.hasContent()) {
                        if (initial.isNotEmpty()) malformed()
                        parseProviderArguments(block.contents.toString())
                    } else {
                        initial
                    }
                    calls += makeCall(original.requireText("id"), original.requireText("name"), arguments)
                }
                "thinking" -> {
                    if (!block.signature.hasContent()) throw ProviderStreamException(StreamFailure.Truncated)
                    continuation += buildJsonObject {
                        (block.original ?: malformed()).forEach { (key, value) -> put(key, value) }
                        put("thinking", block.contents.toString())
                        put("signature", block.signature.toString())
                    }
                }
                "redacted_thinking" -> {
                    val original = block.original ?: malformed()
                    if (original.requireText("data").isEmpty()) malformed()
                    continuation += original
                }
            }
        }
        if ((stopReason == "tool_use") != calls.isNotEmpty()) malformed()
        if (stopReason == "pause_turn") {
            if (blocks.values.any { it.type !in setOf("text", "thinking", "redacted_thinking", "server_tool_use",
                    "web_search_tool_result", "web_fetch_tool_result") } || continuation.isEmpty()) malformed()
            return complete(emptyList(), continuation).copy(pausedByProvider = true)
        }
        return complete(calls, continuation.takeIf { calls.isNotEmpty() }.orEmpty())
    }
}
