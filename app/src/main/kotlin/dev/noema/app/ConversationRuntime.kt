package dev.noema.app

import dev.noema.agent.AgentEvent
import dev.noema.agent.AgentTurnState
import dev.noema.agent.CancelReason
import dev.noema.agent.ContextGroup
import dev.noema.agent.EffortTier
import dev.noema.agent.EffectiveReasoning
import dev.noema.agent.ExecutionStep
import dev.noema.agent.JournalUpdate
import dev.noema.agent.LlmProtocol
import dev.noema.agent.LocalPermissionEngine
import dev.noema.agent.ModelAttachment
import dev.noema.agent.ModelAttachmentReader
import dev.noema.agent.ModelCapabilities
import dev.noema.agent.ModelCredentialProvider
import dev.noema.agent.ModelDestinationPolicy
import dev.noema.agent.ModelDisclosure
import dev.noema.agent.ModelDisclosureScope
import dev.noema.agent.ModelEgressGate
import dev.noema.agent.ModelPreparation
import dev.noema.agent.PermissionFactsProvider
import dev.noema.agent.ModelMessage
import dev.noema.agent.ModelProfile
import dev.noema.agent.ModelRequestEncoder
import dev.noema.agent.ModelTurnPreparer
import dev.noema.agent.OkHttpLlmProviderClient
import dev.noema.agent.PauseReason
import dev.noema.agent.ProviderCall
import dev.noema.agent.ProviderTool
import dev.noema.agent.ReasoningEffort
import dev.noema.agent.ResumeStage
import dev.noema.agent.RunCheckpoint
import dev.noema.agent.RunCoordinator
import dev.noema.agent.RunFailure
import dev.noema.agent.RunJournal
import dev.noema.agent.RunResumePoint
import dev.noema.agent.ScopedEvent
import dev.noema.agent.ToolPreparation
import dev.noema.agent.TurnDriver
import dev.noema.agent.TurnPrompt
import dev.noema.agent.httpsOrigin
import dev.noema.agent.safeModelMessage
import dev.noema.skills.CardEnvelope
import dev.noema.skills.CardReadResult
import dev.noema.skills.CuaEffectState
import dev.noema.skills.DeepLinkTarget
import dev.noema.skills.DiffStatus
import dev.noema.skills.SessionScope
import dev.noema.skills.SkillFailureCode
import dev.noema.skills.SkillResult
import dev.noema.skills.SkillUiPayload
import dev.noema.skills.ToolEffectState
import dev.noema.skills.ToolWorkspaceAccess
import dev.noema.skills.TurnRef
import dev.noema.skills.WorkspaceContentSource
import dev.noema.skills.WorkspaceFileRef
import dev.noema.skills.workspaceRootSource
import dev.noema.storage.MemorySessionStore
import dev.noema.storage.MemoryBlockEntity
import dev.noema.storage.MaxTurnImages
import dev.noema.storage.PersistentTurnInput
import dev.noema.storage.PausedTurnReview
import dev.noema.storage.RamTurnJournal
import dev.noema.storage.RoomPersistentSessionStore
import dev.noema.storage.StoredConversation
import dev.noema.storage.StoredJournalEntry
import dev.noema.storage.StoredTurn
import dev.noema.storage.TurnImageInput
import dev.noema.storage.WorkspaceEntity
import dev.noema.storage.WorkspaceEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.util.UUID

internal class ConversationModelConnection(
    val capabilities: ModelCapabilities,
    val credentials: ModelCredentialProvider,
    val destinationPolicy: ModelDestinationPolicy = ModelDestinationPolicy(),
    val networkClient: OkHttpClient? = null,
    val isCurrent: suspend () -> Boolean = { true },
)

internal data class ConversationModelChoice(val profileId: String, val title: String, val capabilities: ModelCapabilities)
internal data class ConfiguredConversationModel(
    val title: String, val selected: Boolean, val connection: ConversationModelConnection,
)

internal data class ConversationHistoryItem(val conversationId: String, val title: String, val lastActiveAt: Long = 0)
internal data class ConversationStep(val labelRes: Int, val argument: String? = null, val elapsedMs: Long? = null)

internal sealed interface ConversationSubmission {
    data class Accepted(val conversationId: String?) : ConversationSubmission
    data class Rejected(@param:androidx.annotation.StringRes val message: Int, val limit: Int? = null) : ConversationSubmission
}

internal data class ConversationTurn(
    val turnId: String,
    val input: String,
    val effort: ReasoningEffort,
    val modelId: String? = null,
    val effectiveReasoning: EffectiveReasoning? = null,
    val state: AgentTurnState = AgentTurnState.Input,
    val assistantText: String = "",
    val streamingAnswer: StateFlow<String>? = null,
    val steering: List<AgentEvent.UserSteering> = emptyList(),
    val publicSummaries: List<String> = emptyList(),
    val steps: List<ConversationStep> = emptyList(),
    val elapsedMs: Long? = null,
    val cards: List<CardEnvelope> = emptyList(),
    val unavailableCards: List<DeepLinkTarget.TurnAudit> = emptyList(),
    val failureMessage: String? = null,
    internal val modelProfile: ModelProfile? = null,
    internal val registeredTurn: TurnRef? = null,
    internal val workspace: WorkspaceEntity? = null,
    internal val storedWorkspaceId: String? = null,
    val resumeMessage: String? = null,
    @param:androidx.annotation.StringRes val resumeLabel: Int? = null,
    val attachments: List<ModelAttachment> = emptyList(),
    val localBranchAnswer: Boolean = false,
    val usageByAttempt: Map<Int, dev.noema.agent.ModelUsage> = emptyMap(),
    internal val enteredTools: Boolean = false,
    internal val toolsDisabled: Boolean = false,
    internal val managedBinding: ManagedWorkspaceBinding? = null,
    internal val memorySnapshotId: String? = null,
    internal val toolHistory: Map<String, ConversationToolRecap> = emptyMap(),
) {
    val busy: Boolean get() = !state.isSettled()
    val modelOrigin: String? get() = modelProfile?.endpoint?.let { dev.noema.agent.modelOrigin(it) }
    val canRetry: Boolean get() = modelProfile != null && workspace == null && storedWorkspaceId == null && !enteredTools &&
        cards.isEmpty() && unavailableCards.isEmpty() &&
        (state is AgentTurnState.Delivered || state is AgentTurnState.Failed || state is AgentTurnState.Cancelled)
}

internal data class ConversationToolRecap(
    val skillId: String = "工具", val result: String = "已开始核对", val verified: Boolean = false,
    val untrustedResult: Boolean? = null, val failed: Boolean = false,
)

internal fun ConversationTurn.restoreUntrustedSources(disclosure: ModelDisclosureScope): Boolean {
    var found = false
    fun restore(source: String?) {
        if (source == null) return
        disclosure.rememberUntrusted(source, currentTurn = false)
        found = true
    }
    for ((callId, recap) in toolHistory) {
        if (recap.untrustedResult == false || !(recap.verified || recap.failed || recap.untrustedResult == true)) continue
        restore(untrustedToolSource(recap.skillId, "$turnId:$callId"))
    }
    for (card in cards) {
        if (toolHistory[card.callId]?.untrustedResult != false) restore(untrustedToolSource(card.skillId, "$turnId:${card.callId}"))
    }
    for (audit in unavailableCards) {
        val recap = toolHistory[audit.focusCallId]
        if (recap?.untrustedResult != false) {
            val source = recap?.let { untrustedToolSource(it.skillId, "$turnId:${audit.focusCallId}") }
            if (recap == null || source != null) restore(source ?: "untrusted-history:$turnId:${audit.focusCallId}")
        }
    }
    return found
}

internal data class ConversationTranscript(
    val conversationId: String,
    val title: String,
    val turns: List<ConversationTurn>,
    internal val effort: ReasoningEffort,
    internal val lastActiveAt: Long,
) {
    val busy: Boolean get() = turns.lastOrNull()?.busy == true
}

internal data class ConversationSessionState(
    val temporary: Boolean,
    val model: ModelCapabilities? = null,
    val modelChoices: List<ConversationModelChoice> = emptyList(),
    @param:androidx.annotation.StringRes val modelError: Int? = null,
    val loadingHistory: Boolean = false,
    val historyIndex: List<ConversationHistoryItem> = emptyList(),
    val moreHistory: Boolean = false,
    @param:androidx.annotation.StringRes val historyError: Int? = null,
    internal val transcripts: Map<String, ConversationTranscript> = emptyMap(),
    internal val temporaryConversationId: String? = null,
    internal val draftEffort: ReasoningEffort = ReasoningEffort(),
) {
    val history: List<ConversationHistoryItem> get() = if (temporary) emptyList() else {
        (transcripts.values.map { ConversationHistoryItem(it.conversationId, it.title, it.lastActiveAt) } + historyIndex)
            .distinctBy { it.conversationId }
            .sortedWith(compareByDescending<ConversationHistoryItem> { it.lastActiveAt }.thenBy { it.conversationId })
    }

    fun conversation(id: String?): ConversationTranscript? = if (temporary) {
        if (id == null) temporaryConversationId?.let(transcripts::get) else null
    } else id?.let(transcripts::get)

    fun effortFor(id: String?): ReasoningEffort = conversation(id)?.effort ?: draftEffort
}

/** The host owns one instance per mode and calls these actions on the main thread. */
internal class ConversationRuntime(
    val temporary: Boolean,
    parent: CoroutineScope = CoroutineScope(Dispatchers.Main.immediate),
    private val persistentStore: RoomPersistentSessionStore? = null,
    private val localTools: AppSkillRuntime? = null,
    private val foreground: TaskForegroundHost? = null,
    private val workspaceRoot: suspend (String) -> WorkspaceEntity? = { null },
    private val workspaceSession: (SessionScope.Persistent, WorkspaceEntity, () -> Boolean) -> ToolWorkspaceAccess<*>? =
        { _, _, _ -> null },
    private val workspaceAuthorization: WorkspaceTurnAuthorization = WorkspaceTurnAuthorization(),
    private val readMemory: suspend () -> List<MemoryBlockEntity> = { emptyList() },
    private val verifyWorkspaceSource: suspend (SessionScope.Persistent, WorkspaceEntity, WorkspaceContentSource) -> Boolean =
        { _, _, _ -> false },
    private val describeWorkspaceFile: suspend (SessionScope.Persistent, WorkspaceFileRef) -> WorkspaceEntry? =
        { _, _ -> null },
    private val onVisibleTurnRegistered: (VisibleConversationPage, SessionScope.Persistent, ModelProfile?) -> Unit = { _, _, _ -> },
    private val pdfPages: (ByteArray) -> Int? = { null },
    private val ownsInteractiveTurn: (SessionScope.Persistent) -> Boolean = { false },
    private val onConversationRemoved: (String) -> Unit = {},
    private val chatLabel: ((Int) -> String)? = null,
) {
    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
    private val submissions = Mutex()
    private val active = mutableMapOf<String, RunCoordinator<*>>()
    private val workers = mutableMapOf<String, Job>()
    private val observers = mutableMapOf<String, Job>()
    private val ramImages = mutableMapOf<TurnRef, List<TurnImageInput>>()
    private var temporaryStore = if (temporary) MemorySessionStore() else null
    private var model: ConversationModelConnection? = null
    private var configuredModels = emptyList<ConfiguredConversationModel>()
    private var temporarySelection: ModelProfile? = null
    private var closed = false
    private val mutableState = MutableStateFlow(ConversationSessionState(temporary, loadingHistory = persistentStore != null))
    val state: StateFlow<ConversationSessionState> = mutableState.asStateFlow()

    init { require(!temporary || persistentStore == null) }

    private var historyCursor: dev.noema.storage.ConversationEntity? = null

    private suspend fun readHistoryPage(store: RoomPersistentSessionStore) {
        val page = store.conversationPage(historyCursor)
        historyCursor = page.lastOrNull() ?: historyCursor
        val items = page.map { ConversationHistoryItem(it.conversationId, it.title, it.lastActiveAt) }
        mutableState.value = state.value.copy(
            historyIndex = (state.value.historyIndex + items).distinctBy { it.conversationId },
            moreHistory = items.size == 32, loadingHistory = false,
        )
    }

    fun loadMoreHistory() {
        scope.launch {
            submissions.withLock {
                if (historyReady?.await() == true && state.value.moreHistory && !closed) {
                    readHistoryPage(requireNotNull(persistentStore))
                }
            }
        }
    }

    private val historyReady = persistentStore?.let { store -> scope.async {
        try {
            store.recoverInterruptedRuns()
            workspaceAuthorization.load()
            readHistoryPage(store)
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            mutableState.value = state.value.copy(loadingHistory = false, historyError = R.string.chat_history_read)
            false
        }
    } }

    fun followModels(source: Flow<List<ConfiguredConversationModel>>) = followModels(source) { it }

    fun <T> followModels(source: Flow<T>, read: suspend (T) -> List<ConfiguredConversationModel>) {
        scope.launch {
            source.catch {
                reportModelError()
            }.collect { change ->
                if (!closed) {
                    try {
                        configuredModels = read(change).filter {
                            it.connection.destinationPolicy.allowsIn(it.connection.capabilities.profile, temporary)
                        }
                        publishModelSelection()
                        mutableState.value = state.value.copy(modelError = null)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        reportModelError()
                    }
                }
            }
        }
    }

    private fun reportModelError() {
        configuredModels = emptyList()
        publishModelSelection()
        mutableState.value = state.value.copy(modelError = R.string.chat_model_read)
    }

    fun selectTemporaryModel(id: String) {
        if (closed || !temporary) return
        val choice = configuredModels.firstOrNull { it.connection.capabilities.profile.profileId == id } ?: return
        temporarySelection = choice.connection.capabilities.profile
        publishModelSelection()
    }

    private fun publishModelSelection() {
        val selection = temporarySelection
        model = if (temporary && selection != null) {
            configuredModels.firstOrNull { it.connection.capabilities.profile == selection }?.connection
        } else configuredModels.firstOrNull { it.selected }?.connection
        mutableState.value = state.value.copy(
            model = model?.capabilities,
            modelChoices = configuredModels.map {
                val caps = it.connection.capabilities
                ConversationModelChoice(caps.profile.profileId, it.title, caps)
            },
        )
    }

    fun setEffort(conversationId: String?, value: ReasoningEffort) {
        if (closed) return
        val current = state.value
        val conversation = current.conversation(conversationId)
        if (conversation == null) {
            if (conversationId == null) mutableState.value = current.copy(draftEffort = value)
        } else replaceConversation(conversation.copy(effort = value))
    }

    fun reset() {
        if (closed) return
        retainWorkspacePage(null)
        if (!temporary) workspaceAuthorization.resetDraft()
        if (temporary) {
            active.values.forEach { it.stop(CancelReason.User) }
            active.clear()
            observers.values.forEach { it.cancel() }
            observers.clear()
            forgetRamImages()
            val retired = temporaryStore
            temporaryStore = MemorySessionStore()
            scope.launch { retired?.clear() }
            mutableState.value = ConversationSessionState(temporary = true, model = model?.capabilities,
                modelChoices = state.value.modelChoices, modelError = state.value.modelError)
        } else mutableState.value = state.value.copy(draftEffort = ReasoningEffort())
    }

    suspend fun restore(conversationId: String) = submissions.withLock { restoreKnown(conversationId) }

    private suspend fun restoreKnown(conversationId: String) {
        if (closed || temporary || historyReady?.await() != true || state.value.conversation(conversationId) != null) return
        val stored = persistentStore?.conversation(conversationId) ?: return
        val transcript = stored.toTranscript()
        val last = transcript.turns.lastOrNull()
        val binding = workspaceAuthorization.managedBindings.value[conversationId]
        val root = last?.storedWorkspaceId?.takeIf { it == binding?.workspaceId }?.let { workspaceRoot(it) }
        val restored = if (last != null && binding != null && root?.grantState == "Granted" &&
            (root.backendKind == "Managed" && binding.safGeneration == null ||
                root.backendKind == "SAF" && root.lastCheckedAt == binding.safGeneration)) {
            transcript.copy(turns = transcript.turns.dropLast(1) + last.copy(workspace = root, managedBinding = binding))
        } else transcript
        if (!closed && state.value.conversation(conversationId) == null) replaceConversation(restored)
    }

    suspend fun branchConversation(conversationId: String, turnId: String, title: String): String? = submissions.withLock {
        if (closed || temporary || historyReady?.await() != true) return@withLock null
        persistentStore?.branchThrough(conversationId, turnId, title.take(160))?.also { restoreKnown(it) }
    }

    suspend fun renameConversation(conversationId: String, newTitle: String): Boolean = submissions.withLock {
        if (closed || temporary || historyReady?.await() != true) return@withLock false
        if (persistentStore?.renameConversation(conversationId, newTitle) != true) return@withLock false
        showSavedTitle(conversationId, newTitle.trim())
        true
    }

    fun showSavedTitle(conversationId: String, title: String) {
        mutableState.value = state.value.copy(historyIndex = state.value.historyIndex.map {
            if (it.conversationId == conversationId) it.copy(title = title) else it
        })
        state.value.conversation(conversationId)?.let { replaceConversation(it.copy(title = title)) }
    }

    suspend fun deleteConversation(conversationId: String): Boolean = submissions.withLock {
        if (closed || temporary || historyReady?.await() != true) return@withLock false
        val store = persistentStore ?: return@withLock false
        withContext(NonCancellable) {
            val run = active[conversationId]
            run?.stop(CancelReason.User)
            workers[conversationId]?.join()
            if (!store.deleteConversation(conversationId)) return@withContext false
            onConversationRemoved(conversationId)
            observers.remove(conversationId)?.cancel()
            active.remove(conversationId)
            workspaceAuthorization.forget(conversationId)
            foreground?.forgetConversation(conversationId)
            mutableState.value = state.value.copy(transcripts = state.value.transcripts - conversationId,
                historyIndex = state.value.historyIndex.filterNot { it.conversationId == conversationId })
            true
        }
    }

    suspend fun turnAudit(turnId: String): StoredTurn? {
        if (closed || temporary || historyReady?.await() != true) return null
        return persistentStore?.turnAudit(turnId)
    }

    suspend fun authorizeNextWorkspace(page: VisibleConversationPage, root: WorkspaceEntity) {
        if (closed || temporary) return
        if (root.backendKind == "Managed") workspaceAuthorization.bindManaged(page, root)
        else workspaceAuthorization.grant(page, root)
    }

    fun retainWorkspacePage(pageId: String?) = workspaceAuthorization.retainPage(pageId)

    suspend fun submit(conversationId: String?, text: String, page: VisibleConversationPage? = null): String? =
        (submitWithImages(conversationId, text, emptyList(), page) as? ConversationSubmission.Accepted)?.conversationId

    suspend fun submitWithImages(conversationId: String?, text: String, images: List<ConversationImage>, page: VisibleConversationPage?):
        ConversationSubmission =
        submissions.withLock {
            submitTurn(conversationId, text, fromVisibleInput = true, page = page, images = images)
        }

    suspend fun retryVisible(conversationId: String?, turnId: String, page: VisibleConversationPage): ConversationSubmission =
        submissions.withLock {
            val turn = state.value.conversation(conversationId)?.turns?.lastOrNull()
                ?.takeIf { it.turnId == turnId && it.canRetry }
                ?: return@withLock ConversationSubmission.Rejected(R.string.chat_retry_unavailable)
            val expected = requireNotNull(turn.modelProfile)
            if (model?.capabilities?.profile != expected) {
                return@withLock ConversationSubmission.Rejected(R.string.chat_retry_original)
            }
            val owner = turn.registeredTurn ?: return@withLock ConversationSubmission.Rejected(R.string.chat_input_missing)
            val images = turn.attachments.map { attachment ->
                val bytes = readImage(owner, attachment) ?: return@withLock ConversationSubmission.Rejected(R.string.chat_image_missing)
                ConversationImage(attachment.mime, bytes)
            }
            submitTurn(conversationId, turn.input, fromVisibleInput = true, page = page, images = images, retryProfile = expected)
        }

    suspend fun submitNotificationInput(conversationId: String, text: String, expected: ModelProfile) {
        submissions.withLock {
            if (!temporary && model?.capabilities?.profile == expected) {
                submitTurn(conversationId, text, fromVisibleInput = false)
            }
        }
    }

    private suspend fun submitTurn(
        conversationId: String?, text: String, fromVisibleInput: Boolean, page: VisibleConversationPage? = null,
        images: List<ConversationImage> = emptyList(), retryProfile: ModelProfile? = null,
    ): ConversationSubmission {
        val memory = temporaryStore
        if (closed || (temporary && conversationId != null)) return ConversationSubmission.Rejected(R.string.chat_closed)
        if (text.length > MaxInputChars || (text.isBlank() && images.isEmpty())) {
            return ConversationSubmission.Rejected(R.string.chat_input_limit, MaxInputChars)
        }
        if (images.size > MaxTurnImages || images.any { !it.isValid }) {
            return ConversationSubmission.Rejected(R.string.chat_attachment_limit, MaxTurnImages)
        }
        if (historyReady?.await() == false) return ConversationSubmission.Rejected(R.string.chat_history_read)
        if (conversationId != null && state.value.conversation(conversationId) == null) restoreKnown(conversationId)
        if (closed || (page != null && (page.conversationId != conversationId || !page.isVisible()))) {
            return ConversationSubmission.Rejected(R.string.chat_return_to_chat)
        }
        val current = state.value
        val existing = current.conversation(conversationId)
        if (existing?.busy == true && fromVisibleInput && page?.isVisible() == true && images.isEmpty() &&
            retryProfile == null && activeRun(conversationId)?.steer(text) == true) {
            return ConversationSubmission.Accepted(conversationId)
        }
        if ((conversationId != null && existing == null) || existing?.busy == true) {
            return ConversationSubmission.Rejected(R.string.chat_busy)
        }
        val effort = current.effortFor(conversationId)
        val connection = model?.takeIf {
            it.destinationPolicy.allowsIn(it.capabilities.profile, temporary) && it.isCurrent()
        }
        if (closed || memory !== temporaryStore || (page != null && !page.isVisible())) {
            return ConversationSubmission.Rejected(R.string.chat_return_to_chat)
        }
        val retry = retryProfile != null
        if (retry && connection?.capabilities?.profile != retryProfile) {
            return ConversationSubmission.Rejected(R.string.chat_retry_original)
        }
        if (images.any { !supportsUserAttachment(it.mime, connection?.capabilities) }) {
            return ConversationSubmission.Rejected(if (images.all { it.mime.startsWith("image/") })
                R.string.chat_no_image_input else R.string.chat_unsupported_attachment)
        }
        val title = existing?.title ?: text.trim().lineSequence().first().take(64).trimEnd { it.isHighSurrogate() }.ifBlank {
            val label = if (images.all { it.mime.startsWith("image/") }) R.string.chat_title_image else R.string.chat_title_attachment
            chatLabel?.invoke(label) ?: images.firstOrNull()?.mime ?: "Noema"
        }
        val store = persistentStore
        val workspaceSelection = if (retry) null else workspaceAuthorization.pendingFor(page)
        val managedSelection = if (!retry && !temporary && workspaceSelection == null) workspaceAuthorization.managedFor(page) else null
        val safBinding = if (!retry && !temporary && workspaceSelection == null) workspaceAuthorization.boundFor(page)
            ?.takeIf { it.safGeneration != null } else null
        val incoming = images.map { TurnImageInput(newId(), it.mime, it.bytes) }
        val liveWorkspace = (workspaceSelection?.root?.workspaceId ?: managedSelection?.workspaceId ?: safBinding?.workspaceId)?.let { selected ->
            try {
                workspaceRoot(selected)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        }
        if (closed || memory !== temporaryStore || (page != null && !page.isVisible())) {
            return ConversationSubmission.Rejected(R.string.chat_return_to_chat)
        }
        val owner = try {
            when {
                memory != null -> memory.open(existing?.conversationId)
                store != null -> store.openTurn(PersistentTurnInput(existing?.conversationId, title, text, effort,
                    connection?.capabilities?.profile, incoming, toolsDisabled = retry))
                else -> SessionScope.Persistent(TurnRef(existing?.conversationId ?: newId(), newId(), newId()))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return ConversationSubmission.Rejected(R.string.chat_could_not_save)
        }
        if (closed || (memory != null && memory !== temporaryStore)) return ConversationSubmission.Rejected(R.string.chat_closed)
        val ref = owner.turn
        if (store == null && incoming.isNotEmpty()) ramImages[ref] = incoming
        val history = existing
        val turn = ConversationTurn(
            ref.turnId, text, effort,
            modelId = connection?.capabilities?.profile?.modelId,
            effectiveReasoning = connection?.capabilities?.effective(effort),
            modelProfile = connection?.capabilities?.profile,
            registeredTurn = ref,
            attachments = incoming.map(TurnImageInput::attachment),
            toolsDisabled = retry,
        )
        val transcript = ConversationTranscript(
            ref.conversationId, title, existing?.turns.orEmpty() + turn,
            effort, System.currentTimeMillis(),
        )
        if (owner is SessionScope.Ephemeral) {
            check(memory != null)
            mutableState.value = state.value.copy(
                transcripts = mapOf(ref.conversationId to transcript), temporaryConversationId = ref.conversationId,
            )
            run(owner, turn, connection, history, memory, memory.observeTimed(owner), fromVisibleInput, null,
                imageBytes = incoming.map(TurnImageInput::bytes))
            return ConversationSubmission.Accepted(null)
        }
        owner as SessionScope.Persistent
        val managedBinding = if (managedSelection != null && page != null) {
            workspaceAuthorization.attachManaged(page, owner, managedSelection, liveWorkspace)
        } else null
        val workspace = if (workspaceSelection != null && page != null) {
            workspaceAuthorization.consume(page, owner, workspaceSelection, liveWorkspace)
        } else liveWorkspace?.takeIf { root -> managedBinding != null ||
            (safBinding != null && page?.isVisible() == true && root.backendKind == "SAF" && root.grantState == "Granted" &&
                root.lastCheckedAt == safBinding.safGeneration && workspaceAuthorization.isCurrent(ref.conversationId, safBinding)) }
        val bound = managedBinding ?: workspace?.takeIf { it.backendKind == "SAF" }?.let {
            workspaceAuthorization.managedBindings.value[ref.conversationId]
        }
        if (!retry && page != null && page.isVisible()) onVisibleTurnRegistered(page, owner, turn.modelProfile)
        if (workspace != null) store?.bindWorkspace(owner, workspace.workspaceId)
        val registeredTurn = turn.copy(workspace = workspace, managedBinding = bound)
        replaceConversation(transcript.copy(turns = transcript.turns.dropLast(1) + registeredTurn))
        if (store != null) run(owner, registeredTurn, connection, history, store, store.observeTimed(owner), fromVisibleInput, workspace,
            imageBytes = incoming.map(TurnImageInput::bytes))
        else {
            val journal = RamTurnJournal(owner)
            run(owner, registeredTurn, connection, history, journal, journal.observeTimed(owner), fromVisibleInput, workspace,
                imageBytes = incoming.map(TurnImageInput::bytes))
        }
        return ConversationSubmission.Accepted(ref.conversationId)
    }

    suspend fun readImage(owner: TurnRef, attachment: ModelAttachment): ByteArray? {
        if (closed) return null
        if (temporary || persistentStore == null) {
            return ramImages[owner]?.firstOrNull { it.attachment == attachment }?.bytes?.copyOf()
        }
        return persistentStore.readTurnImage(SessionScope.Persistent(owner), attachment)
    }

    private fun forgetRamImages() {
        ramImages.values.flatten().forEach { it.bytes.fill(0) }
        ramImages.clear()
    }

    suspend fun resumeVisible(conversationId: String?, turnId: String, page: VisibleConversationPage) = submissions.withLock {
        if (closed || page.conversationId != conversationId || !page.isVisible()) return@withLock
        val conversation = state.value.conversation(conversationId) ?: return@withLock
        val turn = conversation.turns.lastOrNull()?.takeIf { it.turnId == turnId && it.state is AgentTurnState.Paused }
            ?: return@withLock
        val ref = turn.registeredTurn ?: return@withLock
        if (active[ref.conversationId]?.isActive == true) return@withLock
        val history = conversation.copy(turns = conversation.turns.dropLast(1))
        val connection = model

        fun show(@androidx.annotation.StringRes label: Int) {
            val current = state.value.conversation(conversationId) ?: return
            if (current.turns.lastOrNull()?.registeredTurn == ref) {
                replaceConversation(current.copy(turns = current.turns.dropLast(1) + current.turns.last().copy(resumeMessage = null, resumeLabel = label)))
            }
        }

        suspend fun connectionForRestart(): ConversationModelConnection? {
            if (connection == null || !connection.isCurrent()) {
                show(R.string.chat_resume_setup)
                return null
            }
            if (turn.modelProfile != null && turn.modelProfile != connection.capabilities.profile) {
                show(R.string.chat_resume_model)
                return null
            }
            return connection.takeIf { !closed && page.isVisible() }
        }

        if (temporary) {
            val memory = temporaryStore ?: return@withLock
            val owner = SessionScope.Ephemeral(ref)
            val point = memory.reviewPaused(owner)
            if (point == null) {
                show(R.string.chat_resume_restart)
                return@withLock
            }
            val ready = connectionForRestart() ?: return@withLock
            if (memory !== temporaryStore) return@withLock
            run(owner, turn, ready, history, memory, memory.observeTimed(owner, point.lastSeq), true, null, point)
            return@withLock
        }

        val store = persistentStore ?: return@withLock
        when (val review = store.reviewPaused(ref)) {
            is PausedTurnReview.Restart -> {
                val ready = connectionForRestart() ?: return@withLock
                if (!store.bindResumeProfile(review.point, ready.capabilities.profile) || closed || !page.isVisible()) return@withLock
                val owner = review.point.scope
                val workspace = turn.workspace?.takeIf { root ->
                    workspaceRoot(root.workspaceId) == root && turn.managedBinding?.let {
                        workspaceAuthorization.isCurrent(ref.conversationId, it)
                    } == true
                }
                run(owner, turn, ready, history, store, store.observeTimed(owner, review.point.lastSeq),
                    true, workspace, review.point)
            }
            is PausedTurnReview.Reconciled -> store.conversation(ref.conversationId)?.let {
                if (!closed) replaceConversation(it.toTranscript())
            }
            PausedTurnReview.NeedsReview -> show(R.string.chat_resume_audit)
            PausedTurnReview.Unavailable -> show(R.string.chat_resume_changed)
        }
    }

    fun stop(conversationId: String?): Boolean {
        retainWorkspacePage(null)
        return activeRun(conversationId)?.stop(CancelReason.User) ?: false
    }

    fun stopOwnedTurn(owner: SessionScope.Persistent): Boolean {
        val id = owner.turn.conversationId
        if (state.value.conversation(id)?.turns?.lastOrNull()?.registeredTurn != owner.turn) return false
        return active[id]?.stop(CancelReason.EmergencyStop) ?: false
    }

    /** The app must call this only through its own local, unobscured confirmation surface. */
    fun resolveLocalApproval(conversationId: String?, id: String, approved: Boolean): Boolean {
        val run = activeRun(conversationId) ?: return false
        val accepted = run.resolveLocalApproval(id, approved)
        if (accepted) foreground?.trustedConfirmationHandled(run)
        return accepted
    }

    fun close() {
        if (closed) return
        closed = true
        retainWorkspacePage(null)
        active.values.forEach { it.stop(CancelReason.User) }
        active.clear()
        observers.clear()
        forgetRamImages()
        model = null
        configuredModels = emptyList()
        temporarySelection = null
        val memory = temporaryStore
        temporaryStore = null
        if (memory != null) scope.launch(start = CoroutineStart.UNDISPATCHED) {
            withContext(NonCancellable) { memory.clear() }
        }
        mutableState.value = ConversationSessionState(temporary)
        scope.cancel()
    }

    private fun activeRun(conversationId: String?): RunCoordinator<*>? =
        state.value.conversation(conversationId)?.conversationId?.let(active::get)

    private suspend fun <S : SessionScope> run(
        owner: S,
        turn: ConversationTurn,
        connection: ConversationModelConnection?,
        history: ConversationTranscript?,
        journal: RunJournal<S>,
        events: Flow<StoredJournalEntry>,
        fromVisibleInput: Boolean,
        workspace: WorkspaceEntity?,
        resume: RunResumePoint<S>? = null,
        imageBytes: List<ByteArray>? = null,
    ) {
        val effort = if (owner is SessionScope.Persistent && !turn.toolsDisabled && connection?.capabilities?.supportsTools == true &&
            turn.effort.tier in setOf(EffortTier.Standard, EffortTier.High) && ownsInteractiveTurn(owner)
        ) ReasoningEffort(EffortTier.Light.anchor) else turn.effort
        if (connection != null && (resume != null || effort != turn.effort)) {
            state.value.transcripts[owner.turn.conversationId]?.let { transcript ->
                val configured = turn.copy(modelProfile = connection.capabilities.profile,
                    modelId = connection.capabilities.profile.modelId,
                    effectiveReasoning = connection.capabilities.effective(effort))
                replaceConversation(transcript.copy(turns = transcript.turns.dropLast(1) + configured))
            }
        }
        observe(owner, events)
        if (connection == null) {
            val paused = AgentTurnState.Paused(PauseReason.MissingCredential, ResumeStage.Input, null)
            journal.append(JournalUpdate(owner, 0, listOf(
                ScopedEvent(owner, AgentEvent.StateChanged(AgentTurnState.Input)),
                ScopedEvent(owner, AgentEvent.StateChanged(paused)),
            ), RunCheckpoint(owner, paused, null)))
            return
        }

        val images = if (imageBytes != null && imageBytes.size == turn.attachments.size) {
            turn.attachments.zip(imageBytes).toMap()
        } else {
            buildMap {
                for (attachment in turn.attachments) {
                    readImage(owner.turn, attachment)?.let { put(attachment, it) }
                }
            }
        }
        if (turn.attachments.size != images.size || images.keys.any { !supportsUserAttachment(it.mime, connection.capabilities) }) {
            val failure = AgentTurnState.Failed(RunFailure.InvalidInput, "chat.attachment_unavailable")
            journal.append(JournalUpdate(owner, resume?.lastSeq ?: 0, listOf(ScopedEvent(owner, AgentEvent.StateChanged(failure))),
                RunCheckpoint(owner, failure, null)))
            return
        }

        val profile = connection.capabilities.profile
        val memory = try {
            loadMemoryTurnContext(owner, connection.capabilities.windowTokens, connection.capabilities.maxOutputTokens, readMemory)
                .also { snapshot ->
                    if (owner is SessionScope.Persistent && turn.memorySnapshotId != snapshot?.snapshotId) {
                        persistentStore?.rememberMemorySnapshot(owner, snapshot?.snapshotId)
                    }
                }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            val failure = AgentTurnState.Failed(RunFailure.Verification, "chat.memory_unavailable")
            journal.append(JournalUpdate(owner, resume?.lastSeq ?: 0, listOf(ScopedEvent(owner, AgentEvent.StateChanged(failure))),
                RunCheckpoint(owner, failure, null)))
            return
        }
        if (closed) return
        state.value.transcripts[owner.turn.conversationId]?.let { transcript ->
            val current = transcript.turns.lastOrNull()?.takeIf { it.registeredTurn == owner.turn }
            if (current != null && current.memorySnapshotId != memory?.snapshotId) {
                replaceConversation(transcript.copy(turns = transcript.turns.dropLast(1) + current.copy(memorySnapshotId = memory?.snapshotId)))
            }
        }
        val protocolSession = newId()
        val attachments = TurnAttachmentBuffer(owner, images, pdfPages)
        withContext(Dispatchers.IO) {
            images.keys.filter { it.mime == "application/pdf" }.forEach { attachments.tokens(owner, it) }
        }
        val encoder = ModelRequestEncoder(ModelAttachmentReader(attachments::read))
        lateinit var coordinator: RunCoordinator<S>
        var skillSession: AppSkillSession? = null
        val workspaceSource = workspace?.workspaceId?.let(::workspaceRootSource)
        val managed = turn.managedBinding.takeIf { workspace?.backendKind == "Managed" }
        val workspacePermissionCurrent = {
            turn.managedBinding?.let { workspaceAuthorization.isCurrent(owner.turn.conversationId, it) } ?: (workspace == null)
        }
        val disclosure = ModelDisclosureScope(owner, profile, sourceIsCurrent = { ref ->
            (ref != workspaceSource || (workspacePermissionCurrent() && workspaceRoot(requireNotNull(workspace).workspaceId) == workspace)) &&
                (skillSession?.isSourceCurrent(ref) != false)
        }) {
            coordinator.epoch.takeIf { coordinator.isActive }
        }
        val userSource = userSource(turn.turnId)
        disclosure.register(userSource, ModelDisclosure.AlreadyAuthorized)
        attachments.registerInputs(disclosure)
        val selectedRoots = workspace?.workspaceId?.let(::setOf).orEmpty()
        val workspaceAccess = if (owner is SessionScope.Persistent && workspace != null) {
            workspaceSession(owner, workspace) { workspacePermissionCurrent() && coordinator.isActive }
        } else null
        val visionOcr = if (owner is SessionScope.Persistent && !turn.toolsDisabled && localTools != null &&
            connection.capabilities.supportsTools && (images.isNotEmpty() || workspaceAccess != null)) {
            val ocrConnection = (listOf(connection) + configuredModels.map { it.connection }).distinct().firstOrNull { candidate ->
                val ocrProfile = candidate.capabilities.profile
                ocrProfile.protocol == LlmProtocol.DeepSeekChat && candidate.destinationPolicy.allowsOfficial(ocrProfile) &&
                    candidate.isCurrent() && candidate.credentials.credentialFor(ocrProfile)?.isCurrent?.invoke() == true
            }
            val vlm = connection.takeIf { it.capabilities.supportsImages && it.destinationPolicy.allows(it.capabilities.profile) }
            (ocrConnection ?: vlm)?.let {
                VisionOcrTurn(owner, it, profile.endpoint, turn.attachments, ModelAttachmentReader(attachments::read),
                    workspaceAccess, selectedRoots, localTools.toolStrings()) { file -> describeWorkspaceFile(owner, file) }.apply { visionModel = vlm }
            }
        } else null
        val tools = localTools?.takeIf { !turn.toolsDisabled && connection.capabilities.supportsTools && owner is SessionScope.Persistent }
            ?.session(owner, turn.input, disclosure, selectedRoots, workspaceAccess, currentModel = connection.isCurrent,
                workspaceIsManaged = managed != null, workspaceUsesAutomaticApproval = managed?.autoApprove == true,
                workspacePermissionCurrent = workspacePermissionCurrent,
                memoryEnabled = owner is SessionScope.Persistent,
                visionOcr = visionOcr,
                verifyWorkspaceSource = { source ->
                    if (owner !is SessionScope.Persistent || workspace == null || !workspacePermissionCurrent()) false
                    else try {
                        verifyWorkspaceSource(owner, workspace, source)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        false
                    }
                }) {
                coordinator.epoch.takeIf { coordinator.isActive }
            }
        skillSession = tools
        if (resume != null) turn.restoreUntrustedSources(disclosure)
        val receiptContext = resume?.verified?.takeIf { it.isNotEmpty() }?.let { verified ->
            val ref = "verified-resume:${owner.turn.runId}:${resume.lastSeq}"
            disclosure.register(ref, ModelDisclosure.ConfirmForRequest, permitsOtherDestinations = false)
            val details = kotlinx.serialization.json.buildJsonArray {
                for (item in verified) add(kotlinx.serialization.json.buildJsonObject {
                    put("call", kotlinx.serialization.json.JsonPrimitive(item.callId))
                    put("receipt", kotlinx.serialization.json.JsonPrimitive(item.receiptRef))
                    item.summary?.let { put("summary", kotlinx.serialization.json.JsonPrimitive(it)) }
                })
            }
            ContextGroup(listOf(ModelMessage.User("本机已验证以下工具回执。请根据回执回答，标明未完成的事项。\n$details",
                setOf(ref))), essential = true)
        }
        val memoryMessage = memory?.register(disclosure)
        val prior = listOfNotNull(tools?.systemMessage(), memoryMessage).map { ContextGroup(listOf(it), essential = true) } +
            textHistory(history, disclosure)
        val permission = LocalPermissionEngine(PermissionFactsProvider { request ->
            visionOcr?.permissionFacts(request) ?: disclosure.current(request) ?: tools?.permissionFacts(request)
        })
        visionOcr?.bindPermissions(permission)
        val preparer = ModelTurnPreparer(connection.capabilities, encoder, connection.destinationPolicy, permission, protocolSession,
            attachmentTokens = attachments::tokens,
            revalidateSources = disclosure::revalidateSources)
        val egress = ModelEgressGate { request, digest ->
            disclosure.revalidateSources(request.requiredSourceRefs) && connection.isCurrent() && permission.consume(request, digest)
        }
        val provider = OkHttpLlmProviderClient(profile.protocol, encoder, egress, connection.credentials,
            connection.destinationPolicy, connection.networkClient)
        val driver = object : TurnDriver<S> {
            override suspend fun prepare(prompt: TurnPrompt<S>, approvalId: String?): ModelPreparation {
                if (!connection.isCurrent()) return ModelPreparation.Pause(PauseReason.MissingGrant)
                val current = prompt.copy(messages = attachments.withCurrentScreens(prompt.messages))
                return preparer.prepare(current, approvalId, tools = if (receiptContext == null) tools?.tools().orEmpty() else emptyList(), history = prior + listOfNotNull(receiptContext))
            }

            override suspend fun resolve(call: ProviderCall, tool: ProviderTool, scope: S, epoch: Long) =
                tools?.resolve(call, tool, scope, epoch) ?: ToolPreparation.Invalid(SkillResult.Failure(
                    SkillFailureCode.Unavailable, "此技能尚未装配", ToolEffectState.NotDispatched, modelSafe = true,
                ))

            override fun toolFollowUp(callId: String, result: SkillResult.Success): ModelMessage.User? {
                if (!connection.capabilities.supportsImages) return null
                val isScreen = result.cards.any { it.payload is SkillUiPayload.CuaStepPreview }
                if (!isScreen && result.modelResult.jpegImage == null) return null
                return attachments.replaceScreen(callId, result.modelResult, isScreen)
            }

            override fun close(scope: S) {
                tools?.close()
                encoder.discardContinuations(scope, protocolSession)
                attachments.clear()
            }
        }
        coordinator = RunCoordinator(owner, scope, journal, provider, permission, driver, resume = resume)
        state.value.transcripts[owner.turn.conversationId]?.let { transcript ->
            val latest = transcript.turns.lastOrNull()?.takeIf { it.registeredTurn == owner.turn }
            if (latest != null) replaceConversation(transcript.copy(turns = transcript.turns.dropLast(1) +
                latest.copy(streamingAnswer = coordinator.streamingAnswer)))
        }
        active[owner.turn.conversationId] = coordinator
        val worker = coordinator.start(ModelMessage.User(turn.input, setOf(userSource), turn.attachments), effort)
        if (worker != null) {
            tools?.bindRun(worker)
            val id = owner.turn.conversationId
            workers[id] = worker
            scope.launch {
                worker.join()
                if (workers[id] === worker) {
                    workers.remove(id)
                    showJournalFailure(owner, coordinator)
                }
            }
            foreground?.track(owner, coordinator, this, profile, fromVisibleInput)
        }
    }

    private fun showJournalFailure(owner: SessionScope, coordinator: RunCoordinator<*>) {
        val status = coordinator.status.value
        val message = status.journalFailure ?: return
        val id = owner.turn.conversationId
        val conversation = state.value.transcripts[id] ?: return
        val turn = conversation.turns.lastOrNull()?.takeIf { it.registeredTurn == owner.turn } ?: return
        if (active[id] !== coordinator) return
        observers.remove(id)?.cancel()
        active.remove(id)
        replaceConversation(conversation.copy(turns = conversation.turns.dropLast(1) + turn.copy(
            state = status.state, failureMessage = null, resumeLabel = null, resumeMessage = message.takeIf { status.state is AgentTurnState.Paused },
        )))
        foreground?.transcriptSettled()
    }

    internal fun textHistory(
        conversation: ConversationTranscript?,
        disclosure: ModelDisclosureScope,
    ): List<ContextGroup> = conversation?.turns.orEmpty().map { previous ->
        val untrustedHistory = previous.restoreUntrustedSources(disclosure)
        val source = userSource(previous.turnId)
        disclosure.register(source, ModelDisclosure.AlreadyAuthorized)
        val privateAnswer = previous.attachments.isNotEmpty() || previous.memorySnapshotId != null ||
            previous.enteredTools || previous.toolHistory.isNotEmpty() || previous.cards.isNotEmpty() ||
            previous.unavailableCards.isNotEmpty() || previous.workspace != null
        val answerSource = "history-answer:${previous.turnId}"
        val confirmNewDestination = untrustedHistory && !disclosure.isSelectedProfile(previous.modelProfile)
        disclosure.derive(answerSource, setOf(source), if (confirmNewDestination) ModelDisclosure.ConfirmForRequest else null,
            permitsOtherDestinations = !privateAnswer)
        val input = buildString {
            append(previous.input)
            previous.steering.forEach { appendLine(); append(it.text) }
            if (previous.attachments.isNotEmpty()) {
                if (isNotEmpty()) append('\n')
                val unit = if (previous.attachments.all { it.mime.startsWith("image/") }) "张图片" else "个附件"
                append("[此轮附带 ${previous.attachments.size} $unit]")
            }
        }
        ContextGroup(listOf(
            ModelMessage.User(input.ifEmpty { "[此轮无文字输入]" }, setOf(source)),
            ModelMessage.Assistant(if (previous.localBranchAnswer) "[Private response retained in the original conversation]" else previous.historyAnswer(), emptyList(), setOf(answerSource)),
        ), essential = false)
    }

    private fun observe(owner: SessionScope, events: Flow<StoredJournalEntry>) {
        val id = owner.turn.conversationId
        observers[id]?.cancel()
        observers[id] = scope.launch {
            val projection = TurnProjection()
            events.batchAssistantText().takeWhile { item ->
                val conversation = state.value.transcripts[id] ?: return@takeWhile false
                val previous = conversation.turns.lastOrNull()?.takeIf { it.turnId == owner.turn.turnId }
                    ?: return@takeWhile false
                val updated = projection.apply(previous, item)
                replaceConversation(conversation.copy(turns = conversation.turns.dropLast(1) + updated))
                updated.busy
            }.collect { }
            active.remove(id)
            observers.remove(id)
            foreground?.transcriptSettled()
        }
    }

    private fun replaceConversation(conversation: ConversationTranscript) {
        val current = state.value
        mutableState.value = current.copy(transcripts = current.transcripts + (conversation.conversationId to conversation))
    }

    companion object {
        const val MaxInputChars = 32_768

        private fun newId(): String = UUID.randomUUID().toString()
        private fun userSource(turnId: String) = "user:$turnId"
    }
}

internal fun StoredConversation.toTranscript(): ConversationTranscript {
    val shown = turns.map { saved ->
        val original = ConversationTurn(
            saved.scope.turn.turnId, saved.input, saved.effort,
            modelId = saved.modelProfile?.modelId, modelProfile = saved.modelProfile,
            registeredTurn = saved.scope.turn, attachments = saved.attachments, toolsDisabled = saved.toolsDisabled,
            memorySnapshotId = saved.memorySnapshotId, storedWorkspaceId = saved.workspaceId, localBranchAnswer = saved.localBranchAnswer,
        )
        val projection = TurnProjection()
        val replayed = saved.events.fold(original, projection::apply)
        replayed.copy(
            state = saved.checkpoint.state,
            assistantText = saved.assistantText ?: replayed.assistantText,
            failureMessage = replayed.failureMessage.takeUnless { saved.checkpoint.state is AgentTurnState.Delivered },
            cards = saved.cards.filterIsInstance<CardReadResult.Available>().map { it.card },
            unavailableCards = saved.cards.filterIsInstance<CardReadResult.Unavailable>().map { it.audit },
        )
    }
    return ConversationTranscript(conversationId, title, shown, shown.lastOrNull()?.effort ?: ReasoningEffort(), lastActiveAt)
}

private class TurnProjection {
    private var phaseStartedAt: Long? = null
    private var reasoningMs: Long? = null
    private var currentTool: String? = null

    fun apply(turn: ConversationTurn, item: StoredJournalEntry): ConversationTurn = when (val event = item.entry.event) {
        is AgentEvent.StateChanged -> phaseChanged(turn, event.state, item.monotonicMs)
        is AgentEvent.AssistantText -> turn.copy(assistantText = turn.assistantText + event.delta)
        is AgentEvent.UserSteering -> turn.copy(steering = turn.steering + event)
        is AgentEvent.PublicSummary -> turn.copy(publicSummaries = turn.publicSummaries + event.summary)
        is AgentEvent.CardUpsert -> {
            val previous = turn.cards.firstOrNull { it.cardId == event.card.cardId }
            if (previous != null && previous.revision >= event.card.revision) turn else {
                val cards = if (previous == null) turn.cards + event.card else turn.cards.map {
                    if (it.cardId == event.card.cardId) event.card else it
                }
                turn.copy(cards = cards, failureMessage = null)
            }
        }
        is AgentEvent.Usage -> turn.copy(usageByAttempt = turn.usageByAttempt + (event.attempt to event.tokens))
        is AgentEvent.ToolTiming -> {
            val provenance = turn.withRecap(event.callId, untrustedResult = event.untrustedResult)
            val timed = if (turn.steps.isEmpty()) provenance else provenance.copy(
                steps = turn.steps.dropLast(1) + turn.steps.last().copy(elapsedMs = event.elapsedMs),
            )
            event.summary?.let { timed.copy(failureMessage = null).withRecap(event.callId, result = it) } ?: timed
        }
        is AgentEvent.ToolFailed -> turn.copy(failureMessage = event.failure.userMessage)
            .withRecap(event.callId, event.skillId, "失败：${event.failure.safeModelMessage()}", verified = false, failed = true)
        is AgentEvent.EffectRecorded -> turn.withRecap(event.callId, verified = true,
            result = "已登记回执".takeIf { turn.toolHistory[event.callId]?.result == "已开始核对" })
        is AgentEvent.ApprovalResolved -> turn
    }

    private fun phaseChanged(turn: ConversationTurn, state: AgentTurnState, now: Long?): ConversationTurn {
        if (state == AgentTurnState.Input && turn.state is AgentTurnState.Paused) {
            reasoningMs = null
            phaseStartedAt = null
            return turn.copy(state = state, assistantText = "", steering = emptyList(), publicSummaries = emptyList(), steps = emptyList(),
                elapsedMs = null, failureMessage = null, resumeMessage = null, resumeLabel = null, toolHistory = turn.toolHistory.filterValues { it.verified || it.failed || it.untrustedResult == true })
        }
        val measured = phaseStartedAt?.let { started -> now?.let { (it - started).coerceAtLeast(0) } }
        if (turn.state is AgentTurnState.Reasoning && measured != null) reasoningMs = (reasoningMs ?: 0) + measured
        var steps = turn.steps
        if (measured != null && steps.lastOrNull()?.elapsedMs == null && steps.isNotEmpty()) {
            steps = steps.dropLast(1) + steps.last().copy(elapsedMs = measured)
        }
        val currentStep = when (state) {
            is AgentTurnState.Reasoning -> ConversationStep(R.string.sys_step_model, state.attempt.toString())
            is AgentTurnState.Tooling -> ConversationStep(R.string.sys_step_review, state.skill.skillId).also { currentTool = state.skill.skillId }
            is AgentTurnState.Executing -> when (val step = state.step) {
                is ExecutionStep.Tool -> ConversationStep(R.string.sys_step_run, currentTool ?: step.callId)
                is ExecutionStep.Delivery -> ConversationStep(R.string.sys_step_deliver)
            }
            is AgentTurnState.AwaitingApproval -> ConversationStep(R.string.sys_state_approval)
            else -> null
        }
        if (currentStep != null) steps = steps + currentStep
        phaseStartedAt = now?.takeIf { currentStep != null }
        val updated = turn.copy(state = state, steps = steps, elapsedMs = reasoningMs,
            failureMessage = turn.failureMessage.takeUnless { state is AgentTurnState.Delivered },
            enteredTools = turn.enteredTools || state is AgentTurnState.Tooling ||
                (state is AgentTurnState.Executing && (state.step as? ExecutionStep.Delivery)?.opIds?.isEmpty() != true))
        return if (state is AgentTurnState.Tooling) updated.withRecap(state.callId, state.skill.skillId) else updated
    }
}

private fun ConversationTurn.withRecap(callId: String, skillId: String? = null, result: String? = null, verified: Boolean? = null, untrustedResult: Boolean? = null, failed: Boolean = false): ConversationTurn {
    val previous = toolHistory[callId] ?: ConversationToolRecap()
    return copy(toolHistory = toolHistory + (callId to ConversationToolRecap(skillId ?: previous.skillId, result ?: previous.result, verified ?: previous.verified, untrustedResult ?: previous.untrustedResult, failed || previous.failed)))
}

private fun ConversationTurn.historyAnswer(): String {
    val byCall = cards.groupBy(CardEnvelope::callId)
    val recaps = (toolHistory.keys + byCall.keys + unavailableCards.mapNotNull { it.focusCallId }).map { callId ->
        val recap = toolHistory[callId]
        val card = byCall[callId]?.firstOrNull()
        val id = recap?.skillId ?: card?.skillId ?: "工具"
        val outcome = recap?.result?.takeUnless { it == "已开始核对" || it == "已登记回执" }
            ?: card?.historyOutcome() ?: recap?.result ?: "历史回执不可读取"
        "$id(${outcome.take(160).trimEnd { it.isHighSurrogate() }})"
    }
    val end = when (val final = state) {
        is AgentTurnState.Paused -> "本轮暂停：${final.reason.historyLabel()}"
        is AgentTurnState.Failed -> "本轮失败：${final.safeMessage.take(160).trimEnd { it.isHighSurrogate() }}"
        is AgentTurnState.Cancelled -> if (final.reason == CancelReason.EmergencyStop) "本轮已急停" else "本轮已取消"
        AgentTurnState.Input -> "本轮尚未执行"
        else -> null
    }
    val details = listOfNotNull(recaps.takeIf { it.isNotEmpty() }?.joinToString("、", prefix = "本轮执行："), end)
    return listOfNotNull(assistantText.takeIf(String::isNotEmpty),
        details.takeIf { it.isNotEmpty() }?.joinToString("；", prefix = "[", postfix = "]"))
        .joinToString("\n").ifEmpty { "[本轮无助手正文]" }
}

private fun CardEnvelope.historyOutcome(): String = when (val value = payload) {
    is SkillUiPayload.CuaStepPreview -> {
        val label = if (skillId == "cua.launch_target") value.targetAppLabel else value.safeTargetLabel
        val status = when (value.effectState) {
            CuaEffectState.Verified -> if (skillId == "cua.launch_target") "已打开" else "已核验"
            CuaEffectState.Dispatched -> "已送达"
            CuaEffectState.HandedToUser -> "已交还用户"
            CuaEffectState.EffectUnknown -> "回执未知"
            else -> "未执行"
        }
        "${label.take(80)}: $status"
    }
    is SkillUiPayload.CodeDiffSummary -> when (value.status) {
        DiffStatus.AppliedVerified -> "已写入并核验"
        DiffStatus.Draft -> "已暂存草稿"
        DiffStatus.Undone -> "已撤销"
        DiffStatus.EffectUnknown -> "回执未知"
        else -> "未完成写入"
    }
    else -> "已登记回执"
}

private fun PauseReason.historyLabel(): String = when (this) {
    PauseReason.User -> "用户暂停"
    PauseReason.MissingCredential -> "缺少模型凭据"
    PauseReason.MissingGrant -> "授权失效或缺失"
    PauseReason.ApprovalExpired -> "确认超时"
    PauseReason.Budget -> "达到执行或上下文预算"
    PauseReason.Conflict -> "资源发生变化"
    PauseReason.EffectUnknown -> "本轮效果需要核对"
    PauseReason.ProcessDeath -> "应用进程中断"
    PauseReason.BackgroundRestricted -> "后台运行受限"
    PauseReason.ModelRequestEncoding -> "[REQUEST-ENCODE] 无法编码模型请求"
    PauseReason.ModelContinuationUnavailable -> "模型续传不可用"
}

private fun AgentTurnState.isSettled(): Boolean = when (this) {
    is AgentTurnState.Delivered, is AgentTurnState.Paused, is AgentTurnState.Failed, is AgentTurnState.Cancelled -> true
    else -> false
}
