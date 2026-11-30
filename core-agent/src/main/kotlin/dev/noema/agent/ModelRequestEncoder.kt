package dev.noema.agent

import dev.noema.skills.SessionScope
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.Base64
import java.util.UUID

/** Return the approved local artifact bytes for this scope. No URL or Android storage handle crosses this port. */
fun interface ModelAttachmentReader {
    fun read(scope: SessionScope, attachment: ModelAttachment): ByteArray?
}

internal class ModelContinuationException(message: String) : IllegalArgumentException(message)

class ModelRequestEncoder(
    private val attachmentReader: ModelAttachmentReader = ModelAttachmentReader { _, _ -> null },
) {
    private val continuations = LinkedHashMap<String, StoredContinuation>()

    fun bodyDigest(draft: ModelRequestDraft): String = hashModelBody(encode(draft))
    fun bodyDigest(request: LlmRequest): String = bodyDigest(request.snapshotDraft())

    internal fun encode(draft: ModelRequestDraft): ByteArray {
        require(draft.maxOutputTokens > 0 && draft.messages.isNotEmpty())
        require(draft.tools.distinctBy { it.wireName }.size == draft.tools.size)
        require(draft.messages.filterIsInstance<ModelMessage.User>().sumOf { it.attachments.size } <= MAX_VISUAL_ATTACHMENTS)
        val groups = continuationGroups(draft)
        return buildJsonObject {
            put("model", draft.profile.modelId)
            put("stream", true)
            if (draft.tools.isNotEmpty()) {
                put("tools", JsonArray(draft.tools.map { definition(it, draft.profile.protocol) }))
            }
            when (draft.profile.protocol) {
                LlmProtocol.OpenAiResponses -> {
                    put("store", false)
                    put("max_output_tokens", draft.maxOutputTokens)
                    put("input", responsesInput(draft, groups))
                    if (draft.profile.endpoint.host.equals("api.openai.com", ignoreCase = true) &&
                        draft.effective is EffectiveReasoning.OpenAiEffort
                    ) {
                        put("include", JsonArray(listOf(JsonPrimitive("reasoning.encrypted_content"))))
                    }
                }
                LlmProtocol.AnthropicMessages -> {
                    put("max_tokens", draft.maxOutputTokens)
                    val system = draft.messages.filterIsInstance<ModelMessage.System>()
                    if (system.isNotEmpty()) put("system", system.joinToString("\n\n") { it.text })
                    put("messages", anthropicMessages(draft, groups))
                }
                LlmProtocol.OpenAiChat, LlmProtocol.DeepSeekChat -> {
                    val maxTokenField = if (draft.profile.endpoint.host.equals("api.openai.com", ignoreCase = true)) {
                        "max_completion_tokens"
                    } else {
                        "max_tokens"
                    }
                    put(maxTokenField, draft.maxOutputTokens)
                    put("messages", chatMessages(draft, groups))
                }
            }
            when (val effort = draft.effective) {
                EffectiveReasoning.EndpointDefault -> Unit
                is EffectiveReasoning.OpenAiEffort -> when (draft.profile.protocol) {
                    LlmProtocol.OpenAiResponses -> put("reasoning", buildJsonObject { put("effort", effort.value) })
                    LlmProtocol.OpenAiChat -> put("reasoning_effort", effort.value)
                    else -> throw IllegalArgumentException("Reasoning parameter does not match model protocol")
                }
                is EffectiveReasoning.DeepSeekThinking -> {
                    require(draft.profile.protocol == LlmProtocol.DeepSeekChat)
                    put("thinking", buildJsonObject { put("type", if (effort.enabled) "enabled" else "disabled") })
                    effort.effort?.takeIf { effort.enabled }?.let { put("reasoning_effort", it) }
                }
                is EffectiveReasoning.AnthropicBudget -> {
                    require(draft.profile.protocol == LlmProtocol.AnthropicMessages && effort.tokens < draft.maxOutputTokens)
                    put("thinking", buildJsonObject {
                        put("type", "enabled")
                        put("budget_tokens", effort.tokens)
                    })
                }
                is EffectiveReasoning.AnthropicAdaptive -> {
                    require(draft.profile.protocol == LlmProtocol.AnthropicMessages)
                    put("thinking", buildJsonObject { put("type", "adaptive") })
                    put("output_config", buildJsonObject { put("effort", effort.effort) })
                }
            }
        }.toString().toByteArray(Charsets.UTF_8)
    }

    private fun responsesInput(draft: ModelRequestDraft, retained: Map<Int, JsonArray>) = buildJsonArray {
        for ((index, message) in draft.messages.withIndex()) {
            when (message) {
                is ModelMessage.System -> add(role("system", JsonPrimitive(message.text)))
                is ModelMessage.User -> add(role("user", userContent(draft, message, "input_text")))
                is ModelMessage.Assistant -> {
                    retained[index]?.forEach(::add)
                    message.text?.let { add(role("assistant", JsonPrimitive(it))) }
                    for (call in message.calls) add(buildJsonObject {
                        put("type", "function_call")
                        put("call_id", call.callId)
                        put("name", call.wireName)
                        put("arguments", call.arguments.toString())
                    })
                }
                is ModelMessage.ToolReply -> add(buildJsonObject {
                    put("type", "function_call_output")
                    put("call_id", message.callId)
                    put("output", message.result)
                })
            }
        }
    }

    private fun chatMessages(draft: ModelRequestDraft, retained: Map<Int, JsonArray>) = buildJsonArray {
        val thinking = draft.effective as? EffectiveReasoning.DeepSeekThinking
        val replayReasoning = draft.profile.protocol == LlmProtocol.DeepSeekChat && draft.tools.isNotEmpty() && thinking?.enabled != false
        val latestUserIndex = lastUserIndex(draft.messages)
        for ((index, message) in draft.messages.withIndex()) add(when (message) {
            is ModelMessage.System -> role("system", JsonPrimitive(message.text))
            is ModelMessage.User -> role("user", userContent(draft, message, "text"))
            is ModelMessage.Assistant -> buildJsonObject {
                put("role", "assistant")
                put("content", message.text?.let(::JsonPrimitive) ?: JsonNull)
                if (replayReasoning && index > latestUserIndex && message.calls.isNotEmpty()) {
                    val value = (retained[index]?.singleOrNull() as? JsonPrimitive)?.takeIf { it.isString }?.content
                    if (thinking?.enabled == true && value.isNullOrEmpty()) {
                        throw ModelContinuationException("DeepSeek tool reasoning is unavailable in the current protocol session")
                    }
                    if (value != null) put("reasoning_content", value)
                }
                if (message.calls.isNotEmpty()) put("tool_calls", JsonArray(message.calls.map { call ->
                    buildJsonObject {
                        put("id", call.callId)
                        put("type", "function")
                        put("function", buildJsonObject {
                            put("name", call.wireName)
                            put("arguments", call.arguments.toString())
                        })
                    }
                }))
            }
            is ModelMessage.ToolReply -> buildJsonObject {
                put("role", "tool")
                put("tool_call_id", message.callId)
                put("content", message.result)
            }
        })
    }

    private fun anthropicMessages(draft: ModelRequestDraft, retained: Map<Int, JsonArray>): JsonArray {
        val messages = mutableListOf<Pair<String, MutableList<JsonElement>>>()
        for ((index, message) in draft.messages.withIndex()) {
            val (name, blocks) = when (message) {
                is ModelMessage.System -> continue
                is ModelMessage.User -> "user" to userContent(draft, message, "text", alwaysArray = true) as JsonArray
                is ModelMessage.Assistant -> "assistant" to buildJsonArray {
                    retained[index]?.forEach(::add)
                    message.text?.takeIf(String::isNotEmpty)?.let { add(text("text", it)) }
                    for (call in message.calls) add(buildJsonObject {
                        put("type", "tool_use")
                        put("id", call.callId)
                        put("name", call.wireName)
                        put("input", call.arguments)
                    })
                }
                is ModelMessage.ToolReply -> "user" to buildJsonArray {
                    add(buildJsonObject {
                        put("type", "tool_result")
                        put("tool_use_id", message.callId)
                        put("content", message.result)
                    })
                }
            }
            val previous = messages.lastOrNull()
            if (previous?.first == name) previous.second.addAll(blocks)
            else messages += name to blocks.toMutableList()
        }
        require(messages.isNotEmpty())
        return JsonArray(messages.map { (name, blocks) -> role(name, JsonArray(blocks)) })
    }

    private fun userContent(
        draft: ModelRequestDraft,
        message: ModelMessage.User,
        textType: String,
        alwaysArray: Boolean = false,
    ): JsonElement {
        if (message.attachments.isEmpty() && !alwaysArray) return JsonPrimitive(message.text)
        return buildJsonArray {
            if (message.text.isNotEmpty()) add(text(textType, message.text))
            message.attachments.forEach { add(image(draft, it)) }
        }
    }

    private fun image(draft: ModelRequestDraft, attachment: ModelAttachment): JsonObject {
        require(attachment.mime in setOf("image/png", "image/jpeg", "image/webp"))
        val bytes = requireNotNull(attachmentReader.read(draft.scope, attachment)) { "Model attachment unavailable" }
        require(bytes.isNotEmpty() && bytes.size <= 4 * 1024 * 1024) { "Model attachment exceeds its size limit" }
        val base64 = Base64.getEncoder().encodeToString(bytes)
        val dataUri = "data:${attachment.mime};base64,${base64}"
        return buildJsonObject {
            when (draft.profile.protocol) {
                LlmProtocol.OpenAiResponses -> {
                    put("type", "input_image")
                    put("detail", if (attachment.highDetail) "high" else "auto")
                    put("image_url", dataUri)
                }
                LlmProtocol.OpenAiChat, LlmProtocol.DeepSeekChat -> {
                    put("type", "image_url")
                    put("image_url", buildJsonObject {
                        put("url", dataUri)
                        if (attachment.highDetail) put("detail", "high")
                    })
                }
                LlmProtocol.AnthropicMessages -> {
                    put("type", "image")
                    put("source", buildJsonObject {
                        put("type", "base64")
                        put("media_type", attachment.mime)
                        put("data", base64)
                    })
                }
            }
        }
    }

    @Synchronized
    internal fun retainContinuation(
        request: LlmRequest, blocks: JsonArray, sealedCalls: List<ProviderCall>,
    ): ContinuationRef? {
        if (sealedCalls.isEmpty()) return null
        val deepSeek = request.profile.protocol == LlmProtocol.DeepSeekChat
        val activeCalls = if (deepSeek) assistantToolTurns(request.messages, lastUserIndex(request.messages)) else null
        val previous = request.continuationRef?.let { ref ->
            if (activeCalls?.isEmpty() == true) emptyList() else {
                val stored = continuations[ref.ref]?.takeIf { it.ref == ref } ?: return null
                stored.groups.filter { activeCalls == null || it.callIds in activeCalls }
            }
        }.orEmpty()
        val current = ContinuationGroup(
            sealedCalls.map { it.callId },
            blocks,
            blocks.toString().encodeToByteArray().size,
        )
        val groups = previous + current
        if (groups.size > MAX_CONTINUATION_GROUPS || groups.sumOf { it.bytes } > MAX_CONTINUATION_BYTES) return null
        val ref = ContinuationRef(
            request.profile, request.scope, request.protocolSessionId, UUID.randomUUID().toString(),
            request.requiredSourceRefs,
        )
        continuations[ref.ref] = StoredContinuation(ref, groups)
        while (continuations.size > 8) continuations.remove(continuations.keys.first())
        return ref
    }

    @Synchronized
    fun discardContinuations(scope: SessionScope, protocolSessionId: String) {
        continuations.entries.removeAll { (_, value) ->
            value.ref.scope == scope && value.ref.protocolSessionId == protocolSessionId
        }
    }

    @Synchronized
    private fun continuationGroups(draft: ModelRequestDraft): Map<Int, JsonArray> {
        val ref = draft.continuationRef ?: return emptyMap()
        if (ref.profile != draft.profile || ref.scope != draft.scope || ref.protocolSessionId != draft.protocolSessionId) {
            throw ModelContinuationException("Provider continuation does not match the current profile, scope, or session")
        }
        val deepSeek = draft.profile.protocol == LlmProtocol.DeepSeekChat
        val turns = assistantToolTurns(draft.messages, if (deepSeek) lastUserIndex(draft.messages) else -1)
        if (deepSeek && (turns.isEmpty() || draft.tools.isEmpty() ||
                (draft.effective as? EffectiveReasoning.DeepSeekThinking)?.enabled == false)) return emptyMap()
        val stored = continuations[ref.ref]?.takeIf { it.ref == ref }
            ?: throw ModelContinuationException("Provider continuation is unavailable in the current protocol session")
        return buildMap {
            var previous = -1
            for (group in stored.groups) {
                val index = turns[group.callIds]
                if (deepSeek && index == null) continue
                if (index == null || index <= previous) {
                    throw ModelContinuationException("Provider continuation does not match the assistant turn")
                }
                put(index, group.blocks)
                previous = index
            }
        }
    }

    private fun assistantToolTurns(messages: List<ModelMessage>, afterIndex: Int): Map<List<String>, Int> = buildMap {
        for (index in afterIndex + 1 until messages.size) {
            val message = messages[index] as? ModelMessage.Assistant ?: continue
            if (message.calls.isEmpty()) continue
            if (put(message.calls.map(ProviderCall::callId), index) != null) {
                throw ModelContinuationException("Assistant tool calls do not uniquely identify a continuation group")
            }
        }
    }

    private fun lastUserIndex(messages: List<ModelMessage>) = messages.indexOfLast { it is ModelMessage.User }

    private data class ContinuationGroup(
        val callIds: List<String>, val blocks: JsonArray, val bytes: Int,
    )
    private data class StoredContinuation(val ref: ContinuationRef, val groups: List<ContinuationGroup>)

    private companion object {
        const val MAX_CONTINUATION_GROUPS = 48
        const val MAX_VISUAL_ATTACHMENTS = 6
    }
}

private fun definition(tool: ProviderTool, protocol: LlmProtocol) = buildJsonObject {
    val fields = buildJsonObject {
        put("name", tool.wireName)
        put("description", tool.description)
        put(if (protocol == LlmProtocol.AnthropicMessages) "input_schema" else "parameters", tool.inputSchema)
    }
    when (protocol) {
        LlmProtocol.OpenAiResponses -> {
            put("type", "function")
            fields.forEach { (name, value) -> put(name, value) }
        }
        LlmProtocol.OpenAiChat, LlmProtocol.DeepSeekChat -> {
            put("type", "function")
            put("function", fields)
        }
        LlmProtocol.AnthropicMessages -> fields.forEach { (name, value) -> put(name, value) }
    }
}

private fun role(role: String, content: JsonElement) = buildJsonObject {
    put("role", role)
    put("content", content)
}

private fun text(type: String, content: String) = buildJsonObject {
    put("type", type)
    put("text", content)
}

internal fun hashModelBody(body: ByteArray): String = sha256Hex(body)
