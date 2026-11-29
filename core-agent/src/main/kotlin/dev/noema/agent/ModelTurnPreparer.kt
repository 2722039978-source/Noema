package dev.noema.agent

import dev.noema.skills.SessionScope

/** Builds the same immutable wire payload before and after a trusted approval. */
class ModelTurnPreparer(
    private val capabilities: ModelCapabilities,
    private val encoder: ModelRequestEncoder,
    private val destination: ModelDestinationPolicy,
    private val permission: PermissionEngine,
    private val protocolSessionId: String,
    private val outputTokens: Int = capabilities.maxOutputTokens,
    private val attachmentTokens: (SessionScope, ModelAttachment) -> Long? = { _, _ -> null },
    private val revalidateSources: suspend (Set<String>) -> Boolean = { true },
) {
    init { require(protocolSessionId.isNotBlank() && outputTokens in 1..capabilities.maxOutputTokens) }

    suspend fun prepare(
        prompt: TurnPrompt<*>,
        approvalId: String?,
        tools: List<ProviderTool> = emptyList(),
        history: List<ContextGroup> = emptyList(),
    ): ModelPreparation {
        val profile = capabilities.profile
        val temporary = prompt.scope is SessionScope.Ephemeral
        if (!destination.allowsIn(profile, temporary) ||
            (tools.isNotEmpty() && (temporary || !capabilities.supportsTools))) {
            return ModelPreparation.Pause(PauseReason.MissingGrant)
        }
        val effective = capabilities.effective(prompt.effort, outputTokens)
            ?: return ModelPreparation.Pause(PauseReason.Budget)
        val groups = history + currentGroups(prompt)
        for (message in groups.flatMap { it.messages }.filterIsInstance<ModelMessage.User>()) {
            if (message.attachments.any { attachmentTokens(prompt.scope, it)?.let { tokens -> tokens < 0 } != false }) {
                return ModelPreparation.Pause(PauseReason.Budget)
            }
        }
        val incomingTokens = tools.sumOf { estimate(it.wireName) + estimate(it.description) + estimate(it.inputSchema.toString()) }
        val fitted = ContextBudget(capabilities.windowTokens, outputTokens).fit(groups) { messages ->
            incomingTokens + messages.sumOf { estimateMessage(prompt.scope, it) }
        } as? ContextFit.Ready ?: return ModelPreparation.Pause(PauseReason.Budget)

        val draft = ModelRequestDraft(
            requestId = "$protocolSessionId/${prompt.epoch}/${prompt.attempt}",
            scope = prompt.scope,
            profile = profile,
            requested = prompt.effort,
            effective = effective,
            maxOutputTokens = outputTokens,
            messages = fitted.messages,
            tools = tools,
            protocolSessionId = protocolSessionId,
            continuationRef = prompt.continuation,
        )
        if (!revalidateSources(draft.requiredSourceRefs)) return ModelPreparation.Pause(PauseReason.MissingGrant)
        val digest = try {
            encoder.bodyDigest(draft)
        } catch (_: IllegalArgumentException) {
            return ModelPreparation.Pause(PauseReason.MissingGrant)
        }
        val egress = modelEgressPermission(prompt.scope, profile, draft.requestId, draft.requiredSourceRefs, digest, prompt.epoch)
        return when (val result = permission.evaluate(egress, approvalId)) {
            is PermissionDecision.Allow -> ModelPreparation.Ready(draft.withGrant(EgressGrantRef(
                result.grant.id, draft.requestId, profile.endpoint, draft.requiredSourceRefs, digest,
            )))
            is PermissionDecision.Ask -> ModelPreparation.Ask(result.challenge)
            is PermissionDecision.Deny -> ModelPreparation.Pause(PauseReason.MissingGrant)
        }
    }

    private fun currentGroups(prompt: TurnPrompt<*>): List<ContextGroup> {
        val result = mutableListOf<MutableList<ModelMessage>>()
        for (message in prompt.messages) {
            if (message is ModelMessage.ToolReply && result.lastOrNull()?.firstOrNull() is ModelMessage.Assistant) {
                result.last().add(message)
            } else {
                result.add(mutableListOf(message))
            }
        }
        return result.mapIndexed { index, messages ->
            val essential = prompt.continuation != null || index == result.lastIndex ||
                messages.first() is ModelMessage.User || messages.first() is ModelMessage.System
            ContextGroup(messages.toList(), essential)
        }
    }

    private fun estimateMessage(scope: SessionScope, message: ModelMessage): Long = 8 + when (message) {
        is ModelMessage.System -> estimate(message.text)
        is ModelMessage.User -> estimate(message.text) + message.attachments.sumOf {
            attachmentTokens(scope, it) ?: Int.MAX_VALUE.toLong()
        }
        is ModelMessage.Assistant -> estimate(message.text.orEmpty()) + message.calls.sumOf {
            estimate(it.wireName) + estimate(it.callId) + estimate(it.arguments.toString())
        }
        is ModelMessage.ToolReply -> estimate(message.callId) + estimate(message.result)
    }

    private fun estimate(text: String): Long = (text.toByteArray(Charsets.UTF_8).size.toLong() + 1) / 2
}
