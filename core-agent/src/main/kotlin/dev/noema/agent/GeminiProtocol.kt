package dev.noema.agent

import kotlinx.serialization.json.*

internal fun encodeGemini(
    draft: ModelRequestDraft,
    retained: Map<Int, JsonArray>,
    attachment: (ModelAttachment) -> JsonObject,
): JsonObject = buildJsonObject {
    val system = draft.messages.filterIsInstance<ModelMessage.System>()
    if (system.isNotEmpty()) put("systemInstruction", buildJsonObject {
        put("parts", JsonArray(system.map { buildJsonObject { put("text", it.text) } }))
    })
    val contents = mutableListOf<Pair<String, MutableList<JsonElement>>>()
    val calls = mutableMapOf<String, ProviderCall>()
    for ((index, message) in draft.messages.withIndex()) {
        val role = if (message is ModelMessage.Assistant) "model" else "user"
        val parts = when (message) {
            is ModelMessage.System -> continue
            is ModelMessage.User -> buildJsonArray {
                if (message.text.isNotEmpty()) add(buildJsonObject { put("text", message.text) })
                message.attachments.forEach { add(attachment(it)) }
            }
            is ModelMessage.Assistant -> {
                for (call in message.calls) require(calls.put(call.callId, call) == null)
                retained[index] ?: buildJsonArray {
                    message.text?.let { add(buildJsonObject { put("text", it) }) }
                    message.calls.forEach { call -> add(buildJsonObject {
                        put("functionCall", buildJsonObject { put("name", call.wireName); put("args", call.arguments) })
                    }) }
                }
            }
            is ModelMessage.ToolReply -> {
                val call = requireNotNull(calls.remove(message.callId))
                buildJsonArray { add(buildJsonObject {
                    put("functionResponse", buildJsonObject {
                        put("name", call.wireName)
                        if (!call.callId.startsWith("noema-gemini-")) put("id", call.callId)
                        put("response", buildJsonObject { put("result", message.result) })
                    })
                }) }
            }
        }
        val last = contents.lastOrNull()
        if (last?.first == role) last.second.addAll(parts) else contents += role to parts.toMutableList()
    }
    require(contents.isNotEmpty())
    put("contents", JsonArray(contents.map { (role, parts) -> buildJsonObject {
        put("role", role)
        put("parts", JsonArray(parts))
    } }))
    if (draft.tools.isNotEmpty()) put("tools", buildJsonArray { add(buildJsonObject {
        put("functionDeclarations", JsonArray(draft.tools.map { tool -> buildJsonObject {
            put("name", tool.wireName)
            put("description", tool.description)
            put("parametersJsonSchema", tool.inputSchema)
        } }))
    }) })
    put("generationConfig", buildJsonObject {
        put("maxOutputTokens", draft.maxOutputTokens)
        (draft.effective as? EffectiveReasoning.GeminiThinking)?.let {
            put("thinkingConfig", buildJsonObject { put("thinkingBudget", it.tokens) })
        }
    })
}

internal class GeminiStream(
    request: LlmRequest,
    retain: (JsonArray, List<ProviderCall>) -> ContinuationRef?,
) : ProviderDecoder(request, retain) {
    private val prefix = "noema-gemini-" + hashModelBody(request.requestId.encodeToByteArray()).take(24)
    private val calls = mutableListOf<ProviderCall>()
    private val signed = mutableListOf<JsonObject>()
    private val pendingPublicText = StringBuilder()
    private var publicChars = 0

    private fun flushPublicText() {
        if (pendingPublicText.isEmpty()) return
        if (signed.size >= MAX_PROVIDER_BLOCKS) malformed()
        signed += buildJsonObject { put("text", pendingPublicText.toString()) }
        pendingPublicText.clear()
    }

    override fun accept(frame: SseFrame): LlmStreamEvent? {
        val value = providerJsonObject(frame.data)
        value.objectValue("error")?.let { return providerError(it) }
        observeUsage(value.objectValue("usageMetadata"))
        if (value.objectValue("promptFeedback")?.text("blockReason") != null) return LlmStreamEvent.Failed(StreamFailure.Filtered)
        val candidates = value.arrayValue("candidates") ?: return null
        val candidate = candidates.singleOrNull() as? JsonObject ?: malformed()
        if ("index" in candidate && candidate.number("index") != 0) malformed()
        val text = StringBuilder()
        for (raw in candidate.objectValue("content")?.arrayValue("parts").orEmpty()) {
            val part = raw as? JsonObject ?: malformed()
            val function = part.objectValue("functionCall")
            if (function != null) {
                if (calls.size >= MAX_PROVIDER_CALLS) malformed()
                calls += makeCall(function.text("id") ?: "$prefix-${calls.size}", function.requireText("name"),
                    function.objectValue("args") ?: JsonObject(emptyMap()))
            }
            val signature = part.text("thoughtSignature")
            val visible = part.text("text")?.takeUnless { (part["thought"] as? JsonPrimitive)?.booleanOrNull == true }
            if (visible != null) {
                if (visible.length > MAX_CONTINUATION_BYTES - publicChars) malformed()
                publicChars += visible.length
                text.append(visible)
            }
            if (function != null || signature != null) {
                flushPublicText()
                if (signed.size >= MAX_PROVIDER_BLOCKS) malformed()
                // Retain provider proof and its associated part only in this protocol session.
                accountContinuation(part.toString())
                signed += part
            } else if (visible != null) pendingPublicText.append(visible)
        }
        val terminal = when (candidate.text("finishReason")) {
            null, "FINISH_REASON_UNSPECIFIED" -> null
            "STOP" -> {
                val context = if (calls.isEmpty()) emptyList() else {
                    flushPublicText()
                    signed
                }
                complete(calls, context)
            }
            "MAX_TOKENS" -> LlmStreamEvent.Failed(StreamFailure.Truncated)
            "SAFETY", "RECITATION", "BLOCKLIST", "PROHIBITED_CONTENT", "SPII" -> LlmStreamEvent.Failed(StreamFailure.Filtered)
            else -> LlmStreamEvent.Failed(StreamFailure.Provider)
        }
        if (text.isEmpty()) return terminal
        pending = terminal
        return LlmStreamEvent.TextDelta(text.toString())
    }
}
