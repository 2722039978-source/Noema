package dev.noema.agent

import dev.noema.skills.SessionScope
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.util.Collections

/** An immutable request snapshot, before a local outbound grant has been issued. */
class ModelRequestDraft(
    val requestId: String,
    val scope: SessionScope,
    val profile: ModelProfile,
    val requested: ReasoningEffort,
    val effective: EffectiveReasoning,
    val maxOutputTokens: Int,
    messages: List<ModelMessage>,
    tools: List<ProviderTool>,
    val protocolSessionId: String,
    continuationRef: ContinuationRef? = null,
) {
    val messages = messages.map(ModelMessage::snapshot).readOnlyList()
    val tools = tools.map { it.copy(inputSchema = it.inputSchema.snapshot(), sourceRefs = it.sourceRefs.readOnlySet()) }.readOnlyList()
    val continuationRef = continuationRef?.copy(sourceRefs = continuationRef.sourceRefs.readOnlySet())
    val requiredSourceRefs = modelSourceRefs(this.messages, this.tools, this.continuationRef).readOnlySet()

    fun withGrant(egress: EgressGrantRef): LlmRequest = LlmRequest(
        requestId, scope, profile, requested, effective, maxOutputTokens, messages, tools,
        egress.copy(sourceRefs = egress.sourceRefs.readOnlySet()), protocolSessionId, continuationRef,
    )
}

internal fun LlmRequest.snapshotDraft() = ModelRequestDraft(
    requestId, scope, profile, requested, effective, maxOutputTokens, messages, tools, protocolSessionId, continuationRef,
)

private fun ModelMessage.snapshot(): ModelMessage {
    val sourceSnapshot = sourceRefs.readOnlySet()
    return when (this) {
        is ModelMessage.System -> copy(sourceRefs = sourceSnapshot)
        is ModelMessage.User -> copy(
            sourceRefs = sourceSnapshot,
            attachments = attachments.map { it.copy(sourceRefs = it.sourceRefs.readOnlySet()) }.readOnlyList(),
        )
        is ModelMessage.Assistant -> copy(
            sourceRefs = sourceSnapshot,
            calls = calls.map { it.copy(arguments = it.arguments.snapshot(), sourceRefs = it.sourceRefs.readOnlySet()) }.readOnlyList(),
        )
        is ModelMessage.ToolReply -> copy(sourceRefs = sourceSnapshot)
    }
}

private fun JsonObject.snapshot(): JsonObject =
    JsonObject(Collections.unmodifiableMap(mapValues { (_, value) -> value.snapshotElement() }))

private fun JsonElement.snapshotElement(): JsonElement = when (this) {
    is JsonObject -> snapshot()
    is JsonArray -> JsonArray(map(JsonElement::snapshotElement).readOnlyList())
    else -> this
}

private fun <T> Collection<T>.readOnlySet(): Set<T> = Collections.unmodifiableSet(LinkedHashSet(this))
private fun <T> List<T>.readOnlyList(): List<T> = Collections.unmodifiableList(this)
