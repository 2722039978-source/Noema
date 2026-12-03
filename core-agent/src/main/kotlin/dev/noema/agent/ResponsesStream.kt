package dev.noema.agent

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

internal class ResponsesStream(
    request: LlmRequest,
    retain: (JsonArray, List<ProviderCall>) -> ContinuationRef?,
) : ProviderDecoder(request, retain) {
    private class Call(val index: Int, val id: String, val alias: String) {
        val arguments = BoundedProviderText(MAX_TOOL_ARGUMENT_BYTES)
        var finalArguments: String? = null
        var completed: ProviderCall? = null
    }

    private val official = request.profile.endpoint.host.equals("api.openai.com", ignoreCase = true)
    private val calls = mutableMapOf<String, Call>()
    private val reasoning = sortedMapOf<Int, JsonObject>()
    private var responseId: String? = null
    private var refused = false

    override fun accept(frame: SseFrame): LlmStreamEvent? {
        val (type, event) = typedFrame(frame)
        return when (type) {
            "response.created", "response.in_progress" -> {
                checkResponseIdentity(event.requireObject("response"))
                null
            }
            "response.output_text.delta" -> LlmStreamEvent.TextDelta(event.requireText("delta"))
            "response.reasoning_summary_text.delta" -> LlmStreamEvent.PublicSummary(event.requireText("delta"))
            "response.refusal.delta", "response.refusal.done" -> {
                refused = true
                null
            }
            "response.output_item.added", "response.output_item.done" -> {
                if (type.endsWith("added")) beginItem(event) else completeItem(event)
                null
            }
            "response.function_call_arguments.delta", "response.function_call_arguments.done" -> {
                updateArguments(event, done = type.endsWith("done"))
                null
            }
            "response.completed" -> finish(event.requireObject("response"))
            "response.incomplete" -> {
                val response = event.requireObject("response")
                checkResponseIdentity(response)
                val reason = response.objectValue("incomplete_details")?.text("reason")
                LlmStreamEvent.Failed(if (reason == "content_filter") StreamFailure.Filtered else StreamFailure.Truncated)
            }
            "response.failed" -> {
                val response = event.requireObject("response")
                checkResponseIdentity(response)
                providerError(response.objectValue("error"))
            }
            "error" -> providerError(event.objectValue("error") ?: event)
            else -> null
        }
    }

    private fun checkResponseIdentity(response: JsonObject) {
        response.text("id")?.let {
            checkProviderId(it)
            if (responseId != null && responseId != it) malformed()
            responseId = it
        }
    }

    private fun beginItem(event: JsonObject) {
        val item = event.requireObject("item")
        if (item.requireText("type") != "function_call") return
        val index = requireIndex(event.number("output_index"))
        val itemId = item.requireText("id")
        val call = Call(index, item.requireText("call_id"), item.requireText("name"))
        checkProviderId(itemId)
        checkCallIdentity(call.id, call.alias)
        item.text("arguments")?.let(call.arguments::append)
        if (calls.size >= MAX_PROVIDER_CALLS || itemId in calls || calls.values.any { it.index == index }) malformed()
        calls[itemId] = call
    }

    private fun completeItem(event: JsonObject) {
        val item = event.requireObject("item")
        val index = requireIndex(event.number("output_index"))
        when (item.requireText("type")) {
            "reasoning" -> {
                accountContinuation(item.toString())
                if (reasoning.put(index, item) != null) malformed()
            }
            "function_call" -> {
                val call = calls[item.requireText("id")] ?: malformed()
                if (call.index != index || call.completed != null) malformed()
                call.completed = validateFinalCall(call, item)
            }
        }
    }

    private fun validateFinalCall(call: Call, item: JsonObject): ProviderCall {
        if (call.id != item.requireText("call_id") || call.alias != item.requireText("name")) malformed()
        item.text("status")?.let { if (it != "completed") throw ProviderStreamException(StreamFailure.Truncated) }
        val args = item.requireText("arguments")
        if (call.finalArguments != null && call.finalArguments != args) malformed()
        if (call.arguments.hasContent() && call.arguments.toString() != args) malformed()
        return makeCall(call.id, call.alias, parseProviderArguments(args))
    }

    private fun updateArguments(event: JsonObject, done: Boolean) {
        val call = calls[event.requireText("item_id")] ?: malformed()
        if (call.index != event.number("output_index") || call.completed != null || call.finalArguments != null) malformed()
        if (done) {
            val args = event.requireText("arguments")
            checkArgumentsSize(args)
            if (call.arguments.hasContent() && call.arguments.toString() != args) malformed()
            call.finalArguments = args
        } else {
            call.arguments.append(event.requireText("delta"))
        }
    }

    private fun finish(response: JsonObject): LlmStreamEvent {
        checkResponseIdentity(response)
        observeUsage(response.objectValue("usage"))
        if (response.requireText("status") != "completed") malformed()
        if (refused) return LlmStreamEvent.Failed(StreamFailure.Filtered)
        val output = response.arrayValue("output") ?: malformed()
        if (output.size > MAX_PROVIDER_BLOCKS) malformed()
        val finalized = mutableListOf<ProviderCall>()
        val continuation = mutableListOf<JsonObject>()
        for ((index, value) in output.withIndex()) {
            val item = value as? JsonObject ?: malformed()
            when (item.requireText("type")) {
                "function_call" -> {
                    val call = calls[item.requireText("id")] ?: malformed()
                    if (call.index != index || call.completed != validateFinalCall(call, item)) malformed()
                    finalized += call.completed ?: malformed()
                }
                "reasoning" -> {
                    val block = reasoning[index] ?: item
                    if (block.requireText("id") != item.requireText("id")) malformed()
                    if (block.text("encrypted_content").isNullOrEmpty()) {
                        if (calls.isNotEmpty() && official) throw ProviderStreamException(StreamFailure.Truncated)
                    } else {
                        continuation += block
                    }
                }
                "message" -> {
                    if (item.arrayValue("content").orEmpty().any { (it as? JsonObject)?.text("type") == "refusal" }) {
                        return LlmStreamEvent.Failed(StreamFailure.Filtered)
                    }
                }
            }
        }
        if (finalized.size != calls.size) malformed()
        return complete(finalized, continuation)
    }
}
