package dev.noema.app

import dev.noema.agent.*
import dev.noema.storage.QuickConversationExcerpt
import kotlinx.coroutines.withTimeout
import java.util.UUID

internal enum class QuickTextKind(@param:androidx.annotation.StringRes val instruction: Int) {
    Title(R.string.quick_title_prompt),
    Summary(R.string.quick_summary_prompt),
}

internal class QuickTextRequest(
    val kind: QuickTextKind,
    val excerpt: QuickConversationExcerpt,
    val destination: ModelProfile,
    val preview: String,
    val challenge: ApprovalChallenge,
    val generate: suspend () -> String,
    val cancel: () -> Unit,
)

internal class QuickTextActions(private val app: NoemaApplication) {
    suspend fun prepare(id: String, kind: QuickTextKind) = app.prepareQuickText(id, kind)
    suspend fun saved(id: String) = app.persistentSessions.savedSummary(id)
    suspend fun apply(request: QuickTextRequest, result: String): Boolean {
        val source = request.excerpt
        val summary = request.kind == QuickTextKind.Summary
        if (app.persistentSessions.quickExcerpt(source.scope.turn.conversationId) != source ||
            !app.persistentSessions.applyQuickResult(source.scope, source.title, source.lastSeq, summary, result)) return false
        if (!summary) app.conversations.showSavedTitle(source.scope.turn.conversationId, result)
        return true
    }
}

private suspend fun NoemaApplication.prepareQuickText(id: String, kind: QuickTextKind): QuickTextRequest {
    val labels = inAppLocale()
    val row = models.quickModel() ?: error(labels.getString(R.string.quick_choose_model))
    val connection = row.toConnection(credentials, models::isCurrent) ?: error(labels.getString(R.string.quick_model_unavailable))
    val excerpt = persistentSessions.quickExcerpt(id) ?: error(labels.getString(R.string.quick_wait))
    return prepareQuickText(connection, excerpt, kind, labels::getString) {
        models.quickModel() == row && connection.isCurrent() && persistentSessions.quickExcerpt(id) == excerpt
    }
}

internal suspend fun prepareQuickText(
    connection: ConversationModelConnection, excerpt: QuickConversationExcerpt, kind: QuickTextKind,
    label: (Int) -> String, sourceCurrent: suspend () -> Boolean,
): QuickTextRequest {
    val content = excerpt.rows.filter { it.body.isNotBlank() }
    require(content.isNotEmpty()) { label(R.string.quick_empty) }
    val preview = content.joinToString("\n") { (if (it.role == "User") label(R.string.quick_user) else label(R.string.quick_assistant)) + " · " + it.body }
    val refs = content.mapTo(linkedSetOf()) { (if (it.role == "User") "user:" else "history-answer:") + it.turnId }
    val caps = connection.capabilities
    val profile = caps.profile
    val owner = excerpt.scope
    val active = java.util.concurrent.atomic.AtomicBoolean(true)
    suspend fun current() = active.get() && sourceCurrent()
    val ledger = ModelDisclosureScope(owner, profile) { 0L.takeIf { active.get() } }
    refs.forEach { ledger.register(it, ModelDisclosure.ConfirmForRequest) }
    val permission = LocalPermissionEngine(ledger)
    val encoder = ModelRequestEncoder()
    val session = UUID.randomUUID().toString()
    val close = {
        active.set(false)
        permission.invalidateRun(owner)
        encoder.discardContinuations(owner, session)
    }
    val preparer = ModelTurnPreparer(caps, encoder, connection.destinationPolicy, permission, session,
        outputTokens = minOf(caps.maxOutputTokens, if (kind == QuickTextKind.Title) 256 else 1024),
        revalidateSources = { current() && ledger.revalidateSources(it) })
    val prompt = TurnPrompt(owner, 0, 1, ReasoningEffort(EffortTier.Light.anchor), listOf(
        ModelMessage.System(label(kind.instruction) + " " + label(R.string.quick_untrusted), emptySet()),
        ModelMessage.User(preview, refs),
    ), null)
    val ask = preparer.prepare(prompt, null) as? ModelPreparation.Ask ?: error(label(R.string.quick_failed))
    return QuickTextRequest(kind, excerpt, profile, preview, ask.challenge, generate = {
        try {
            check(current() && permission.approveFromTrustedUi(ask.challenge.id, owner, 0)) { label(R.string.quick_expired) }
            val request = (preparer.prepare(prompt, ask.challenge.id) as? ModelPreparation.Ready)?.request
                ?: error(label(R.string.quick_changed))
            val gate = ModelEgressGate { outbound, digest -> current() && ledger.revalidateSources(outbound.requiredSourceRefs) &&
                permission.consume(outbound, digest) }
            val model = OkHttpLlmProviderClient(profile.protocol, encoder, gate, connection.credentials,
                connection.destinationPolicy, connection.networkClient)
            val text = StringBuilder()
            var complete = false
            withTimeout(120_000L) {
                model.stream(request).collect { event ->
                    check(!complete)
                    when (event) {
                        is LlmStreamEvent.TextDelta -> {
                            require(text.length + event.text.length <= 8192) { label(R.string.quick_too_long) }
                            text.append(event.text)
                        }
                        is LlmStreamEvent.Completed -> { check(event.sealedCalls.isEmpty()); complete = true }
                        is LlmStreamEvent.Failed -> error(event.userMessage())
                        is LlmStreamEvent.PublicSummary -> Unit
                    }
                }
            }
            check(complete && current())
            val result = text.toString().trim()
            require(result.none { it.isISOControl() && (kind == QuickTextKind.Title || it !in "\r\n\t") })
            require(result.isNotBlank() && result.length <= if (kind == QuickTextKind.Title) 160 else 2400)
            result
        } finally { close() }
    }, cancel = close)
}
