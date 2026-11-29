package dev.noema.app

import dev.noema.agent.AgentEvent
import dev.noema.agent.AgentTurnState
import dev.noema.agent.CancelReason
import dev.noema.agent.ContextGroup
import dev.noema.agent.EffectiveReasoning
import dev.noema.agent.ExecutionStep
import dev.noema.agent.JournalUpdate
import dev.noema.agent.LocalPermissionEngine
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
import dev.noema.agent.RunJournal
import dev.noema.agent.RunResumePoint
import dev.noema.agent.ScopedEvent
import dev.noema.agent.ToolPreparation
import dev.noema.agent.TurnDriver
import dev.noema.agent.TurnPrompt
import dev.noema.skills.CardEnvelope
import dev.noema.skills.CardReadResult
import dev.noema.skills.DeepLinkTarget
import dev.noema.skills.SessionScope
import dev.noema.skills.SkillFailureCode
import dev.noema.skills.SkillResult
import dev.noema.skills.ToolEffectState
import dev.noema.skills.ToolWorkspaceAccess
import dev.noema.skills.TurnRef
import dev.noema.skills.WorkspaceContentSource
import dev.noema.skills.workspaceRootSource
import dev.noema.storage.MemorySessionStore
import dev.noema.storage.PersistentTurnInput
import dev.noema.storage.PausedTurnReview
import dev.noema.storage.RamTurnJournal
import dev.noema.storage.RoomPersistentSessionStore
import dev.noema.storage.StoredConversation
import dev.noema.storage.StoredJournalEntry
import dev.noema.storage.StoredTurn
import dev.noema.storage.WorkspaceEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID

internal class ConversationModelConnection(
    val capabilities: ModelCapabilities,
    val credentials: ModelCredentialProvider,
    val destinationPolicy: ModelDestinationPolicy = ModelDestinationPolicy(),
    val isCurrent: suspend () -> Boolean = { true },
)

internal data class ConversationModelChoice(val profileId: String, val title: String, val capabilities: ModelCapabilities)
internal data class ConfiguredConversationModel(
    val title: String, val selected: Boolean, val connection: ConversationModelConnection,
)

internal data class ConversationHistoryItem(val conversationId: String, val title: String)
internal data class ConversationStep(val label: String, val elapsedMs: Long?)

internal data class ConversationTurn(
    val turnId: String,
    val input: String,
    val effort: ReasoningEffort,
    val modelId: String? = null,
    val effectiveReasoning: EffectiveReasoning? = null,
    val state: AgentTurnState = AgentTurnState.Input,
    val assistantText: String = "",
    val publicSummaries: List<String> = emptyList(),
    val steps: List<ConversationStep> = emptyList(),
    val elapsedMs: Long? = null,
    val cards: List<CardEnvelope> = emptyList(),
    val unavailableCards: List<DeepLinkTarget.TurnAudit> = emptyList(),
    val failureMessage: String? = null,
    internal val modelProfile: ModelProfile? = null,
    internal val registeredTurn: TurnRef? = null,
    internal val workspace: WorkspaceEntity? = null,
    val resumeMessage: String? = null,
) {
    val busy: Boolean get() = !state.isSettled()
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
    val loadingHistory: Boolean = false,
    val historyError: String? = null,
    internal val transcripts: Map<String, ConversationTranscript> = emptyMap(),
    internal val temporaryConversationId: String? = null,
    internal val draftEffort: ReasoningEffort = ReasoningEffort(),
) {
    val history: List<ConversationHistoryItem> get() = if (temporary) emptyList() else {
        transcripts.values.sortedByDescending(ConversationTranscript::lastActiveAt).map {
            ConversationHistoryItem(it.conversationId, it.title)
        }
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
    private val workspaceSession: (SessionScope.Persistent, WorkspaceEntity) -> ToolWorkspaceAccess<*>? =
        { _, _ -> null },
    private val verifyWorkspaceSource: suspend (SessionScope.Persistent, WorkspaceEntity, WorkspaceContentSource) -> Boolean =
        { _, _, _ -> false },
    private val onVisibleTurnRegistered: (VisibleConversationPage, SessionScope.Persistent) -> Unit = { _, _ -> },
    private val onPersistentTurnSettled: (SessionScope.Persistent) -> Unit = {},
) {
    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
    private val submissions = Mutex()
    private val workspaceAuthorization = WorkspaceTurnAuthorization()
    private val active = mutableMapOf<String, RunCoordinator<*>>()
    private val observers = mutableMapOf<String, Job>()
    private var temporaryStore = if (temporary) MemorySessionStore() else null
    private var model: ConversationModelConnection? = null
    private var configuredModels = emptyList<ConfiguredConversationModel>()
    private var temporarySelection: ModelProfile? = null
    private var closed = false
    private val mutableState = MutableStateFlow(ConversationSessionState(temporary, loadingHistory = persistentStore != null))
    val state: StateFlow<ConversationSessionState> = mutableState.asStateFlow()

    init { require(!temporary || persistentStore == null) }

    private val historyReady = persistentStore?.let { store -> scope.async {
        try {
            store.recoverInterruptedRuns()
            val restored = store.history().associate { it.conversationId to it.toTranscript() }
            mutableState.value = state.value.copy(transcripts = restored, loadingHistory = false)
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            mutableState.value = state.value.copy(loadingHistory = false, historyError = "无法读取普通对话历史")
            false
        }
    } }

    fun followModels(source: Flow<List<ConfiguredConversationModel>>) {
        scope.launch {
            source.collect { offered ->
                if (!closed) {
                    configuredModels = offered.filter {
                        it.connection.destinationPolicy.allowsIn(it.connection.capabilities.profile, temporary)
                    }
                    publishModelSelection()
                }
            }
        }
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
        if (temporary) {
            active.values.forEach { it.stop(CancelReason.User) }
            active.clear()
            observers.values.forEach { it.cancel() }
            observers.clear()
            val retired = temporaryStore
            temporaryStore = MemorySessionStore()
            scope.launch { retired?.clear() }
            mutableState.value = ConversationSessionState(temporary = true, model = model?.capabilities, modelChoices = state.value.modelChoices)
        } else mutableState.value = state.value.copy(draftEffort = ReasoningEffort())
    }

    suspend fun restore(conversationId: String) {
        if (closed || temporary || historyReady?.await() != true || state.value.conversation(conversationId) != null) return
        val stored = persistentStore?.conversation(conversationId) ?: return
        if (!closed && state.value.conversation(conversationId) == null) replaceConversation(stored.toTranscript())
    }

    suspend fun turnAudit(turnId: String): StoredTurn? {
        if (closed || temporary || historyReady?.await() != true) return null
        return persistentStore?.turnAudit(turnId)
    }

    fun authorizeNextWorkspace(page: VisibleConversationPage, root: WorkspaceEntity) {
        if (!closed && !temporary) workspaceAuthorization.grant(page, root)
    }

    fun retainWorkspacePage(pageId: String?) = workspaceAuthorization.retainPage(pageId)

    suspend fun submit(conversationId: String?, text: String, page: VisibleConversationPage? = null): String? =
        submissions.withLock {
            submitTurn(conversationId, text, fromVisibleInput = true, page = page)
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
    ): String? {
        if (closed || !validText(text) || (temporary && conversationId != null)) return null
        if (historyReady?.await() == false) return null
        if (conversationId != null && state.value.conversation(conversationId) == null) restore(conversationId)
        if (closed) return null
        if (page != null && (page.conversationId != conversationId || !page.isVisible())) return null
        val current = state.value
        val existing = current.conversation(conversationId)
        if ((conversationId != null && existing == null) || existing?.busy == true) return null
        val effort = current.effortFor(conversationId)
        val connection = model?.takeIf {
            it.destinationPolicy.allowsIn(it.capabilities.profile, temporary) && it.isCurrent()
        }
        if (closed || (page != null && !page.isVisible())) return null
        val title = existing?.title ?: title(text)
        val memory = temporaryStore
        val store = persistentStore
        val workspaceSelection = workspaceAuthorization.pendingFor(page)
        val liveWorkspace = workspaceSelection?.let { selected ->
            try {
                workspaceRoot(selected.root.workspaceId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        }
        if (closed || (page != null && !page.isVisible())) return null
        val owner = try {
            when {
                memory != null -> memory.open(existing?.conversationId)
                store != null -> store.openTurn(PersistentTurnInput(existing?.conversationId, title, text, effort, connection?.capabilities?.profile))
                else -> SessionScope.Persistent(TurnRef(existing?.conversationId ?: newId(), newId(), newId()))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            mutableState.value = state.value.copy(historyError = "无法保存本次普通对话")
            return null
        }
        if (closed) return null
        val ref = owner.turn
        val turn = ConversationTurn(
            ref.turnId, text, effort,
            modelId = connection?.capabilities?.profile?.modelId,
            effectiveReasoning = connection?.capabilities?.effective(effort),
            modelProfile = connection?.capabilities?.profile,
            registeredTurn = ref,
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
            run(owner, turn, connection, existing, memory, memory.observeTimed(owner), fromVisibleInput, null)
            return null
        }
        owner as SessionScope.Persistent
        val workspace = if (workspaceSelection != null && page != null) {
            workspaceAuthorization.consume(page, owner, workspaceSelection, liveWorkspace)
        } else null
        if (page != null && page.isVisible()) onVisibleTurnRegistered(page, owner)
        val registeredTurn = turn.copy(workspace = workspace)
        replaceConversation(transcript.copy(turns = transcript.turns.dropLast(1) + registeredTurn))
        if (store != null) run(owner, registeredTurn, connection, existing, store, store.observeTimed(owner), fromVisibleInput, workspace)
        else {
            val journal = RamTurnJournal(owner)
            run(owner, registeredTurn, connection, existing, journal, journal.observeTimed(owner), fromVisibleInput, workspace)
        }
        return ref.conversationId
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

        fun show(message: String) {
            val current = state.value.conversation(conversationId) ?: return
            if (current.turns.lastOrNull()?.registeredTurn == ref) {
                replaceConversation(current.copy(turns = current.turns.dropLast(1) + current.turns.last().copy(resumeMessage = message)))
            }
        }

        suspend fun connectionForRestart(): ConversationModelConnection? {
            if (connection == null || !connection.isCurrent()) {
                show("请先配置可用模型与密钥")
                return null
            }
            if (turn.modelProfile != null && turn.modelProfile != connection.capabilities.profile) {
                show("请选择此轮原先使用的模型配置")
                return null
            }
            return connection.takeIf { !closed && page.isVisible() }
        }

        if (temporary) {
            val memory = temporaryStore ?: return@withLock
            val owner = SessionScope.Ephemeral(ref)
            val point = memory.reviewPaused(owner)
            if (point == null) {
                show("当前状态无法继续，请重新发起请求")
                return@withLock
            }
            val ready = connectionForRestart() ?: return@withLock
            run(owner, turn, ready, history, memory, memory.observeTimed(owner, point.lastSeq), true, null, point)
            return@withLock
        }

        val store = persistentStore ?: return@withLock
        when (val review = store.reviewPaused(ref)) {
            is PausedTurnReview.Restart -> {
                val ready = connectionForRestart() ?: return@withLock
                if (!store.bindResumeProfile(review.point, ready.capabilities.profile) || closed || !page.isVisible()) return@withLock
                val owner = review.point.scope
                run(owner, turn, ready, history, store, store.observeTimed(owner, review.point.lastSeq),
                    true, turn.workspace, review.point)
            }
            is PausedTurnReview.Reconciled -> store.conversation(ref.conversationId)?.let {
                if (!closed) replaceConversation(it.toTranscript())
            }
            PausedTurnReview.NeedsReview -> show("请在本轮审计中核对结果")
            PausedTurnReview.Unavailable -> show("此轮状态已更新，请重新打开对话")
        }
    }

    fun stop(conversationId: String?): Boolean {
        retainWorkspacePage(null)
        return activeRun(conversationId)?.stop(CancelReason.User) ?: false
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
    ) {
        if (resume != null && connection != null) {
            state.value.transcripts[owner.turn.conversationId]?.let { transcript ->
                val configured = turn.copy(modelProfile = connection.capabilities.profile,
                    modelId = connection.capabilities.profile.modelId,
                    effectiveReasoning = connection.capabilities.effective(turn.effort))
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

        val profile = connection.capabilities.profile
        val protocolSession = newId()
        val encoder = ModelRequestEncoder()
        lateinit var coordinator: RunCoordinator<S>
        var skillSession: AppSkillSession? = null
        val workspaceSource = workspace?.workspaceId?.let(::workspaceRootSource)
        val disclosure = ModelDisclosureScope(owner, profile, sourceIsCurrent = { ref ->
            (ref != workspaceSource || workspaceRoot(requireNotNull(workspace).workspaceId) == workspace) &&
                (skillSession?.isSourceCurrent(ref) != false)
        }) {
            coordinator.epoch.takeIf { coordinator.isActive }
        }
        val userSource = userSource(turn.turnId)
        disclosure.register(userSource, ModelDisclosure.AlreadyAuthorized)
        val selectedRoots = workspace?.workspaceId?.let(::setOf).orEmpty()
        val workspaceAccess = if (owner is SessionScope.Persistent && workspace != null) workspaceSession(owner, workspace) else null
        val tools = localTools?.takeIf { connection.capabilities.supportsTools && owner is SessionScope.Persistent }
            ?.session(owner, turn.input, disclosure, selectedRoots, workspaceAccess, currentModel = connection.isCurrent,
                verifyWorkspaceSource = { source ->
                    if (owner !is SessionScope.Persistent || workspace == null) false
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
        val prior = listOfNotNull(tools?.systemMessage()?.let { ContextGroup(listOf(it), essential = true) }) +
            textHistory(history, profile, disclosure)
        val permission = LocalPermissionEngine(PermissionFactsProvider { request ->
            disclosure.current(request) ?: tools?.permissionFacts(request)
        })
        val preparer = ModelTurnPreparer(connection.capabilities, encoder, connection.destinationPolicy, permission, protocolSession,
            revalidateSources = disclosure::revalidateSources)
        val egress = ModelEgressGate { request, digest ->
            disclosure.revalidateSources(request.requiredSourceRefs) && connection.isCurrent() && permission.consume(request, digest)
        }
        val provider = OkHttpLlmProviderClient(profile.protocol, encoder, egress, connection.credentials, connection.destinationPolicy)
        val driver = object : TurnDriver<S> {
            override suspend fun prepare(prompt: TurnPrompt<S>, approvalId: String?): ModelPreparation {
                if (!connection.isCurrent()) return ModelPreparation.Pause(PauseReason.MissingGrant)
                return preparer.prepare(prompt, approvalId, tools = tools?.tools().orEmpty(), history = prior)
            }

            override suspend fun resolve(call: ProviderCall, tool: ProviderTool, scope: S, epoch: Long) =
                tools?.resolve(call, tool, scope, epoch) ?: ToolPreparation.Invalid(SkillResult.Failure(
                    SkillFailureCode.Unavailable, "此技能尚未装配", ToolEffectState.NotDispatched,
                ))

            override fun close(scope: S) {
                encoder.discardContinuations(scope, protocolSession)
                if (scope is SessionScope.Persistent) onPersistentTurnSettled(scope)
            }
        }
        coordinator = RunCoordinator(owner, scope, journal, provider, permission, driver, resume = resume)
        active[owner.turn.conversationId] = coordinator
        if (coordinator.start(ModelMessage.User(turn.input, setOf(userSource)), turn.effort) != null) {
            foreground?.track(owner, coordinator, this, profile, fromVisibleInput)
        }
    }

    private fun textHistory(
        conversation: ConversationTranscript?,
        profile: ModelProfile,
        disclosure: ModelDisclosureScope,
    ): List<ContextGroup> = conversation?.turns.orEmpty().mapNotNull { previous ->
        if (previous.modelProfile != profile || previous.state !is AgentTurnState.Delivered ||
            previous.cards.isNotEmpty() || previous.unavailableCards.isNotEmpty() ||
            previous.workspace != null || previous.assistantText.isEmpty()) return@mapNotNull null
        val source = userSource(previous.turnId)
        disclosure.register(source, ModelDisclosure.AlreadyAuthorized)
        ContextGroup(listOf(
            ModelMessage.User(previous.input, setOf(source)),
            ModelMessage.Assistant(previous.assistantText, emptyList(), setOf(source)),
        ), essential = false)
    }

    private fun observe(owner: SessionScope, events: Flow<StoredJournalEntry>) {
        val id = owner.turn.conversationId
        observers[id]?.cancel()
        observers[id] = scope.launch {
            val projection = TurnProjection()
            events.takeWhile { item ->
                val conversation = state.value.transcripts[id] ?: return@takeWhile false
                val previous = conversation.turns.lastOrNull()?.takeIf { it.turnId == owner.turn.turnId }
                    ?: return@takeWhile false
                val updated = projection.apply(previous, item)
                replaceConversation(conversation.copy(turns = conversation.turns.dropLast(1) + updated))
                updated.busy
            }.collect { }
            if (owner is SessionScope.Persistent) onPersistentTurnSettled(owner)
            active.remove(id)
            observers.remove(id)
            foreground?.transcriptSettled()
        }
    }

    private fun replaceConversation(conversation: ConversationTranscript) {
        val current = state.value
        mutableState.value = current.copy(transcripts = current.transcripts + (conversation.conversationId to conversation))
    }

    private fun StoredConversation.toTranscript(): ConversationTranscript {
        val shown = turns.map { saved ->
            var turn = ConversationTurn(
                saved.scope.turn.turnId, saved.input, saved.effort,
                modelId = saved.modelProfile?.modelId, modelProfile = saved.modelProfile,
                registeredTurn = saved.scope.turn,
            )
            val projection = TurnProjection()
            for (event in saved.events) turn = projection.apply(turn, event)
            turn.copy(
                state = saved.checkpoint.state,
                cards = saved.cards.filterIsInstance<CardReadResult.Available>().map { it.card },
                unavailableCards = saved.cards.filterIsInstance<CardReadResult.Unavailable>().map { it.audit },
            )
        }
        return ConversationTranscript(conversationId, title, shown, shown.lastOrNull()?.effort ?: ReasoningEffort(), lastActiveAt)
    }

    companion object {
        const val MaxInputChars = 32_768

        private fun newId(): String = UUID.randomUUID().toString()
        private fun userSource(turnId: String) = "user:$turnId"
        private fun validText(text: String) = text.length <= MaxInputChars && text.isNotBlank()
        private fun title(text: String): String {
            val line = text.trim().lineSequence().first()
            return line.take(64).trimEnd { it.isHighSurrogate() }
        }
    }
}

private class TurnProjection {
    private var phaseStartedAt: Long? = null
    private var reasoningMs: Long? = null
    private var currentTool: String? = null

    fun apply(turn: ConversationTurn, item: StoredJournalEntry): ConversationTurn = when (val event = item.entry.event) {
        is AgentEvent.StateChanged -> phaseChanged(turn, event.state, item.monotonicMs)
        is AgentEvent.AssistantText -> turn.copy(assistantText = turn.assistantText + event.delta)
        is AgentEvent.PublicSummary -> turn.copy(publicSummaries = turn.publicSummaries + event.summary)
        is AgentEvent.CardUpsert -> {
            val previous = turn.cards.firstOrNull { it.cardId == event.card.cardId }
            if (previous != null && previous.revision >= event.card.revision) turn else {
                val cards = if (previous == null) turn.cards + event.card else turn.cards.map {
                    if (it.cardId == event.card.cardId) event.card else it
                }
                turn.copy(cards = cards)
            }
        }
        is AgentEvent.ToolTiming -> if (turn.steps.lastOrNull() != null) turn.copy(
            steps = turn.steps.dropLast(1) + turn.steps.last().copy(elapsedMs = event.elapsedMs),
        ) else turn
        is AgentEvent.ToolFailed -> turn.copy(failureMessage = event.failure.userMessage)
        is AgentEvent.ApprovalResolved, is AgentEvent.EffectRecorded -> turn
    }

    private fun phaseChanged(turn: ConversationTurn, state: AgentTurnState, now: Long?): ConversationTurn {
        if (state == AgentTurnState.Input && turn.state is AgentTurnState.Paused) {
            reasoningMs = null
            phaseStartedAt = null
            return turn.copy(state = state, assistantText = "", publicSummaries = emptyList(), steps = emptyList(),
                elapsedMs = null, failureMessage = null, resumeMessage = null)
        }
        val measured = phaseStartedAt?.let { started -> now?.let { (it - started).coerceAtLeast(0) } }
        if (turn.state is AgentTurnState.Reasoning && measured != null) reasoningMs = (reasoningMs ?: 0) + measured
        var steps = turn.steps
        if (measured != null && steps.lastOrNull()?.elapsedMs == null && steps.isNotEmpty()) {
            steps = steps.dropLast(1) + steps.last().copy(elapsedMs = measured)
        }
        val label = when (state) {
            is AgentTurnState.Reasoning -> "请求模型 · 第 ${state.attempt} 次"
            is AgentTurnState.Tooling -> "检查工具 · ${state.skill.skillId}".also { currentTool = state.skill.skillId }
            is AgentTurnState.Executing -> when (val step = state.step) {
                is ExecutionStep.Tool -> "执行工具 · ${currentTool ?: step.callId}"
                is ExecutionStep.Delivery -> "核验本轮交付"
            }
            is AgentTurnState.AwaitingApproval -> "等待本机确认"
            else -> null
        }
        if (label != null) steps = steps + ConversationStep(label, null)
        phaseStartedAt = now?.takeIf { label != null }
        return turn.copy(state = state, steps = steps, elapsedMs = reasoningMs)
    }
}

private fun AgentTurnState.isSettled(): Boolean = when (this) {
    is AgentTurnState.Delivered, is AgentTurnState.Paused, is AgentTurnState.Failed, is AgentTurnState.Cancelled -> true
    else -> false
}
