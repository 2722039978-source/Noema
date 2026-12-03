package dev.noema.agent

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import java.io.InputStream

internal const val MAX_PROVIDER_CALLS = MAX_RUN_TOOL_CALLS
internal const val MAX_PROVIDER_BLOCKS = 128
internal const val MAX_CONTINUATION_BYTES = 1024 * 1024

internal suspend fun decodeProviderStream(
    input: InputStream,
    request: LlmRequest,
    retainContinuation: (JsonArray, List<ProviderCall>) -> ContinuationRef? = { _, _ -> null },
    emit: suspend (LlmStreamEvent) -> Unit,
) {
    val reader = SseFrameReader(input)
    val decoder = when (request.profile.protocol) {
        LlmProtocol.OpenAiResponses -> ResponsesStream(request, retainContinuation)
        LlmProtocol.OpenAiChat -> ChatStream(request, retainContinuation)
        LlmProtocol.DeepSeekChat -> ChatStream(request, retainContinuation)
        LlmProtocol.GeminiGenerateContent -> GeminiStream(request, retainContinuation)
        LlmProtocol.AnthropicMessages -> AnthropicStream(request, retainContinuation)
    }
    while (true) {
        currentCoroutineContext().ensureActive()
        val event = try {
            decoder.takePending() ?: decoder.accept(reader.next() ?: throw ProviderStreamException(StreamFailure.Truncated))
        } catch (invalid: ProviderStreamException) {
            LlmStreamEvent.Failed(invalid.failure)
        }
        if (event != null) emit(event)
        if (event is LlmStreamEvent.Completed || event is LlmStreamEvent.Failed) return
    }
}

internal abstract class ProviderDecoder(
    private val request: LlmRequest,
    private val retainContinuation: (JsonArray, List<ProviderCall>) -> ContinuationRef?,
) {
    private val aliases = request.tools.mapTo(mutableSetOf()) { it.wireName }
    private var retainedBytes = 0
    private var usage: ModelUsage? = null

    protected fun observeUsage(value: JsonObject?) {
        if (value != null) usage = (usage ?: ModelUsage()).update(value)
    }

    protected var pending: LlmStreamEvent? = null
    fun takePending(): LlmStreamEvent? = pending.also { pending = null }

    abstract fun accept(frame: SseFrame): LlmStreamEvent?

    protected fun makeCall(id: String, alias: String, arguments: JsonObject): ProviderCall {
        checkCallIdentity(id, alias)
        checkArgumentsSize(arguments.toString())
        return ProviderCall(id, alias, arguments, request.requiredSourceRefs)
    }

    protected fun checkCallIdentity(id: String, alias: String) {
        checkProviderId(id)
        if (alias !in aliases) malformed()
    }

    protected fun checkProviderId(id: String) {
        if (id.isBlank() || id.length > 256 || id.any(Char::isISOControl)) malformed()
    }

    protected fun complete(
        calls: List<ProviderCall>,
        continuation: List<JsonElement> = emptyList(),
    ): LlmStreamEvent.Completed {
        if (calls.size > MAX_PROVIDER_CALLS || calls.distinctBy { it.callId }.size != calls.size) malformed()
        val continuationRef = if (continuation.isEmpty()) null else {
            val payload = JsonArray(continuation)
            if (payload.toString().encodeToByteArray().size > MAX_CONTINUATION_BYTES) malformed()
            retainContinuation(payload, calls)?.also {
                if (it.profile != request.profile || it.scope != request.scope ||
                    it.protocolSessionId != request.protocolSessionId
                ) malformed()
            }
        }
        return LlmStreamEvent.Completed(calls, continuationRef, usage?.priced(request.profile))
    }

    protected fun typedFrame(frame: SseFrame): Pair<String, JsonObject> {
        val value = providerJsonObject(frame.data)
        val type = value.requireText("type")
        if (frame.event != null && frame.event != "message" && frame.event != type) malformed()
        return type to value
    }

    protected fun providerError(value: JsonObject?): LlmStreamEvent.Failed {
        val reason = when (value?.text("code") ?: value?.text("type")) {
            "rate_limit_exceeded", "rate_limit_error", "overloaded_error" -> StreamFailure.RateLimited
            "authentication_error", "invalid_api_key", "permission_error" -> StreamFailure.Authentication
            "content_filter", "refusal" -> StreamFailure.Filtered
            else -> StreamFailure.Provider
        }
        return LlmStreamEvent.Failed(reason)
    }

    protected fun requireIndex(index: Int): Int = index.also { if (it !in 0 until MAX_PROVIDER_BLOCKS) malformed() }

    protected fun accountContinuation(text: String): String {
        if (text.length > MAX_CONTINUATION_BYTES - retainedBytes) malformed()
        retainedBytes += text.encodeToByteArray().size
        if (retainedBytes > MAX_CONTINUATION_BYTES) malformed()
        return text
    }
}

internal class BoundedProviderText(private val limit: Int, private val countCharacters: Boolean = false) {
    private val content = StringBuilder()
    private var size = 0

    fun append(text: String) {
        if (text.length > limit - size) malformed()
        size += if (countCharacters) text.length else text.encodeToByteArray().size
        if (size > limit) malformed()
        content.append(text)
    }

    fun hasContent() = size != 0
    override fun toString() = content.toString()
}

internal const val MAX_TOOL_ARGUMENT_BYTES = 128 * 1024

internal fun checkArgumentsSize(text: String) {
    if (text.length > MAX_TOOL_ARGUMENT_BYTES || text.encodeToByteArray().size > MAX_TOOL_ARGUMENT_BYTES) malformed()
}

internal fun parseProviderArguments(text: String): JsonObject {
    checkArgumentsSize(text)
    return providerJsonObject(text)
}

internal fun JsonObject.text(key: String): String? = when (val value = get(key)) {
    null, JsonNull -> null
    is JsonPrimitive -> if (value.isString) value.content else malformed()
    else -> malformed()
}

internal fun JsonObject.requireText(key: String): String = text(key) ?: malformed()

internal fun JsonObject.number(key: String): Int {
    val value = get(key) as? JsonPrimitive ?: malformed()
    if (value.isString) malformed()
    return value.intOrNull ?: malformed()
}

internal fun JsonObject.objectValue(key: String): JsonObject? = when (val value = get(key)) {
    null, JsonNull -> null
    is JsonObject -> value
    else -> malformed()
}

internal fun JsonObject.requireObject(key: String) = objectValue(key) ?: malformed()

internal fun JsonObject.arrayValue(key: String): JsonArray? = when (val value = get(key)) {
    null, JsonNull -> null
    is JsonArray -> value
    else -> malformed()
}

private class ChatStream(
    request: LlmRequest,
    retain: (JsonArray, List<ProviderCall>) -> ContinuationRef?,
) : ProviderDecoder(request, retain) {
    private class Call {
        var id: String? = null
        val alias = BoundedProviderText(64)
        val arguments = BoundedProviderText(MAX_TOOL_ARGUMENT_BYTES)
    }

    private val calls = sortedMapOf<Int, Call>()
    private val reasoning = BoundedProviderText(MAX_CONTINUATION_BYTES)
    private var responseId: String? = null
    private var finish: String? = null
    private var refused = false

    override fun accept(frame: SseFrame): LlmStreamEvent? {
        if (frame.data == "[DONE]") return finish()
        val value = providerJsonObject(frame.data)
        if (value["error"] != null || frame.event == "error") return providerError(value.objectValue("error"))
        value.text("id")?.let {
            checkProviderId(it)
            if (responseId != null && responseId != it) malformed()
            responseId = it
        }
        val usage = value.objectValue("usage")
        observeUsage(usage)
        val choices = value.arrayValue("choices") ?: if (usage != null && finish != null) return null else malformed()
        if (choices.isEmpty()) return null
        val choice = choices.singleOrNull() as? JsonObject ?: malformed()
        if (finish != null || choice.number("index") != 0) malformed()
        val delta = choice.requireObject("delta")
        delta.text("reasoning_content")?.let(reasoning::append)
        if (!delta.text("refusal").isNullOrEmpty()) refused = true
        delta.arrayValue("tool_calls")?.forEach { parseCall(it as? JsonObject ?: malformed()) }
        finish = choice.text("finish_reason")
        return delta.text("content")?.takeIf(String::isNotEmpty)?.let { LlmStreamEvent.TextDelta(it) }
    }

    private fun parseCall(chunk: JsonObject) {
        val index = chunk.number("index")
        if (index !in 0 until MAX_PROVIDER_CALLS) malformed()
        val call = calls.getOrPut(index) { Call() }
        chunk.text("type")?.let { if (it != "function") malformed() }
        chunk.text("id")?.let {
            checkProviderId(it)
            if (call.id != null && call.id != it) malformed()
            call.id = it
        }
        chunk.objectValue("function")?.let { function ->
            function.text("name")?.let(call.alias::append)
            function.text("arguments")?.let(call.arguments::append)
        }
    }

    private fun finish(): LlmStreamEvent = if (refused) LlmStreamEvent.Failed(StreamFailure.Filtered) else when (finish) {
        null, "length" -> LlmStreamEvent.Failed(StreamFailure.Truncated)
        "content_filter" -> LlmStreamEvent.Failed(StreamFailure.Filtered)
        "stop", "tool_calls" -> {
            if ((finish == "tool_calls") != calls.isNotEmpty() || calls.keys.toList() != (0 until calls.size).toList()) malformed()
            complete(
                calls.values.map { call ->
                    makeCall(call.id ?: malformed(), call.alias.toString(), parseProviderArguments(call.arguments.toString()))
                },
                if (calls.isNotEmpty() && reasoning.hasContent()) listOf(JsonPrimitive(reasoning.toString())) else emptyList(),
            )
        }
        else -> LlmStreamEvent.Failed(StreamFailure.Provider)
    }
}
