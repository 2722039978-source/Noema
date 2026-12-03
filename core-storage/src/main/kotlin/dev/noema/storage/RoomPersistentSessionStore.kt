package dev.noema.storage

import androidx.room.withTransaction
import dev.noema.agent.AgentEvent
import dev.noema.agent.AgentTurnState
import dev.noema.agent.AppendResult
import dev.noema.agent.DeliveryOutcome
import dev.noema.agent.ExecutionStep
import dev.noema.agent.JournalEntry
import dev.noema.agent.JournalUpdate
import dev.noema.agent.ModelAttachment
import dev.noema.agent.ModelProfile
import dev.noema.agent.PauseReason
import dev.noema.agent.PermissionSubject
import dev.noema.agent.ReasoningEffort
import dev.noema.agent.ResumeStage
import dev.noema.agent.RunCheckpoint
import dev.noema.agent.RunFailure
import dev.noema.agent.RunResumePoint
import dev.noema.agent.canContinueWithReceipts
import dev.noema.agent.VerifiedToolReceipt
import dev.noema.agent.canRestartBeforeExecution
import dev.noema.skills.CardIdentity
import dev.noema.skills.CardReadResult
import dev.noema.skills.SessionScope
import dev.noema.skills.ToolEffectState
import dev.noema.skills.TurnRef
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import java.util.UUID

data class PersistentTurnInput(
    val conversationId: String?,
    val title: String,
    val input: String,
    val effort: ReasoningEffort,
    val modelProfile: ModelProfile?,
    val images: List<TurnImageInput> = emptyList(),
    val toolsDisabled: Boolean = false,
) {
    init {
        require(title.isNotBlank() && title.length <= 160 && input.length <= 32_768)
        require(modelProfile == null || modelProfile.endpoint.rawQuery == null)
        require(images.size <= MaxTurnImages && images.distinctBy(TurnImageInput::attachmentId).size == images.size)
    }
}

data class StoredJournalEntry(val entry: JournalEntry, val monotonicMs: Long?)

data class StoredTurn(
    val scope: SessionScope.Persistent,
    val input: String,
    val effort: ReasoningEffort,
    val modelProfile: ModelProfile?,
    val checkpoint: RunCheckpoint<SessionScope.Persistent>,
    val events: List<StoredJournalEntry>,
    val cards: List<CardReadResult>,
    val attachments: List<ModelAttachment> = emptyList(),
    val toolsDisabled: Boolean = false,
    val memorySnapshotId: String? = null,
    val assistantText: String? = null,
    val workspaceId: String? = null,
    val localBranchAnswer: Boolean = false,
)

data class StoredConversation(
    val conversationId: String,
    val title: String,
    val lastActiveAt: Long,
    val turns: List<StoredTurn>,
)

data class QuickConversationExcerpt(
    val scope: SessionScope.Persistent, val title: String, val rows: List<QuickSourceRow>, val lastSeq: Long,
)

sealed interface PausedTurnReview {
    data class Restart(val point: RunResumePoint<SessionScope.Persistent>) : PausedTurnReview
    data class Reconciled(val receipts: List<String>) : PausedTurnReview
    data object NeedsReview : PausedTurnReview
    data object Unavailable : PausedTurnReview
}

/** Only registered ordinary scopes can reach this adapter or its draft port. */
class RoomPersistentSessionStore(
    private val database: NoemaDatabase,
    override val drafts: DraftWorkspacePort,
    private val wallClock: () -> Long = System::currentTimeMillis,
    private val monotonicClock: () -> Long = { System.nanoTime() / 1_000_000L },
) : SessionStore.Persistent {
    private val dao = database.sessionDao()
    private val blobs by lazy { WorkspaceBlobs(requireNotNull(database.privateFiles), database.workspaceDao()) }

    override suspend fun open(conversationId: String?): SessionScope.Persistent =
        openTurn(PersistentTurnInput(conversationId, "本地任务", "", ReasoningEffort(), null))

    suspend fun openTurn(input: PersistentTurnInput): SessionScope.Persistent = database.fileTransaction {
        val now = wallClock()
        val conversationId = input.conversationId ?: id()
        val conversation = if (input.conversationId != null) requireNotNull(dao.conversation(conversationId)) { "Unknown conversation" }
        else ConversationEntity(conversationId, now, now, input.title).also { dao.insert(it) }
        val ref = TurnRef(conversation.conversationId, id(), id())
        val intent = id()
        val ordinal = dao.lastOrdinal(conversationId) + 1
        val profile = input.modelProfile
        dao.insert(TurnEntity(ref.turnId, conversationId, ordinal, now, intent, profile?.profileId, profile?.revision,
            profile?.let { SessionJournalCodec.model(it) }, input.effort.permille, input.toolsDisabled))
        dao.insert(MessageEntity(intent, ref.turnId, 0, "User", input.input, "Complete"))
        for ((position, image) in input.images.withIndex()) {
            val hash = blobs.save(image.bytes.copyOf())
            dao.insertImageBlob(TurnImageBlobEntity(image.attachmentId, ref.turnId, position, image.mime, hash.hex))
        }
        dao.insert(RunEntity(ref.runId, ref.turnId, "Input", null, null, 0, 0, 0,
            SessionJournalCodec.state(AgentTurnState.Input), null, now, null))
        dao.touch(conversationId, now)
        SessionScope.Persistent(ref)
    }

    /** Snapshot the visible conversation prefix. Executions, grants, attachments and effects stay with their original turn. */
    suspend fun branchThrough(conversationId: String, throughTurnId: String, title: String): String? = database.withTransaction {
        val end = dao.turn(throughTurnId)?.takeIf { it.conversationId == conversationId } ?: return@withTransaction null
        val rows = dao.turns(conversationId).filter { it.ordinal <= end.ordinal }
        require(title.isNotBlank() && title.length <= 160)
        val now = wallClock()
        val branch = id()
        dao.insert(ConversationEntity(branch, now, now, title))
        var localAnswers = false
        for (original in rows) {
            val sourceRun = requireNotNull(dao.runForTurn(original.turnId))
            val sourceUser = requireNotNull(dao.input(original.userIntentRef, original.turnId))
            val answer = dao.assistant(original.turnId)
            // The new conversation has no authority over the original resources. Keep derived answers local.
            localAnswers = localAnswers || original.userIntentRef.startsWith(LocalBranchPrefix) ||
                original.memorySnapshotId != null || original.workspaceId != null ||
                dao.invocationCount(sourceRun.runId) > 0 || dao.images(original.turnId).isNotEmpty() ||
                dao.cards(original.turnId).isNotEmpty() || database.workspaceDao().turnOps(original.turnId).isNotEmpty()
            val newTurn = id()
            val inputId = (if (localAnswers) LocalBranchPrefix else "branch-") + original.turnId + "-" + id()
            dao.insert(TurnEntity(newTurn, branch, original.ordinal, now, inputId, null, null, null, original.effortPermille, true))
            dao.insert(sourceUser.copy(messageId = inputId, turnId = newTurn))
            if (answer != null) dao.insert(answer.copy(messageId = id(), turnId = newTurn,
                completionState = if (localAnswers) "BranchLocal" else answer.completionState))
            val archived = AgentTurnState.Delivered(DeliveryOutcome.Completed, emptyList())
            dao.insert(RunEntity(id(), newTurn, "Delivered", null, null, 0, 0, 0, SessionJournalCodec.state(archived), null, now, now))
        }
        branch
    }

    suspend fun readTurnImage(scope: SessionScope.Persistent, attachment: ModelAttachment): ByteArray? =
        database.withTransaction {
            if (!owns(scope)) return@withTransaction null
            val turnId = scope.turn.turnId
            val image = dao.images(turnId).singleOrNull { it.attachmentId == attachment.artifactId }
                ?: return@withTransaction null
            if (attachment != turnImageAttachment(image.attachmentId, image.mime) || image.byteCount !in 1..MaxTurnImageBytes) {
                return@withTransaction null
            }
            dao.imageHash(turnId, image.attachmentId)?.let { hash ->
                return@withTransaction blobs.read(Sha256(hash)).takeIf { it.size == image.byteCount }
            }
            // CursorWindow can be smaller than an allowed image on Android API 26.
            val bytes = ByteArray(image.byteCount)
            for (offset in bytes.indices step 512 * 1024) {
                val count = minOf(512 * 1024, bytes.size - offset)
                val slice = dao.imageSlice(turnId, image.attachmentId, offset + 1, count)
                if (slice?.size != count) return@withTransaction null
                slice.copyInto(bytes, offset)
            }
            bytes
        }

    override suspend fun resume(turn: TurnRef): SessionScope.Persistent? =
        SessionScope.Persistent(turn).takeIf { owns(it) }

    /** Review one paused run using its existing IDs, without re-entering any tool or provider. */
    suspend fun reviewPaused(turn: TurnRef): PausedTurnReview = database.withTransaction {
        val scope = SessionScope.Persistent(turn)
        val current = run(scope) ?: return@withTransaction PausedTurnReview.Unavailable
        val paused = decodeCheckpoint(current, scope).state as? AgentTurnState.Paused
            ?: return@withTransaction PausedTurnReview.Unavailable
        val saved = dao.turn(turn.turnId)?.let { readTurn(it) }?.takeIf { it.scope == scope }
            ?: return@withTransaction PausedTurnReview.Unavailable
        val operations = database.workspaceDao().turnOps(turn.turnId)
        val events = saved.events.map { it.entry.event }
        val steps = events.filterIsInstance<AgentEvent.StateChanged>().mapNotNull {
            (it.state as? AgentTurnState.Executing)?.step
        }
        val receipts = dao.receipts(turn.runId)
        if (paused.canRestartBeforeExecution() && operations.isEmpty() && steps.isEmpty() && receipts.isEmpty() &&
            dao.invocationCount(turn.runId) == 0) {
            return@withTransaction PausedTurnReview.Restart(RunResumePoint(scope, paused, current.lastSeq, current.epoch, current.attempt))
        }
        if (steps.isEmpty() || operations.any {
                it.commitState in UncertainWorkspaceStates || it.undoState in UncertainWorkspaceStates
            }) return@withTransaction PausedTurnReview.NeedsReview

        val verifiedCalls = receipts.filter {
            it.kind == "Tool" && it.effectState == ToolEffectState.Verified.name && !it.externalRef.isNullOrBlank()
        }.associateBy { it.callId }
        val failedCalls = events.filterIsInstance<AgentEvent.ToolFailed>().associateBy { it.callId }
        val knownOperations = operations.filter { it.commitState == "AppliedVerified" }.associateBy { it.opId }
        val reconciled = linkedSetOf<String>()
        for (step in steps) when (step) {
            is ExecutionStep.Tool -> {
                val verified = verifiedCalls[step.callId]?.externalRef
                val failure = failedCalls[step.callId]?.failure
                if (verified != null) reconciled.add(verified)
                else if (failure?.receiptRef in knownOperations) reconciled.add(requireNotNull(failure?.receiptRef))
                else if (failure?.effectState !in setOf(ToolEffectState.NotDispatched, ToolEffectState.HandedToUser)) {
                    return@withTransaction PausedTurnReview.NeedsReview
                }
            }
            is ExecutionStep.Delivery -> {
                if (step.opIds.any { it !in knownOperations }) return@withTransaction PausedTurnReview.NeedsReview
                reconciled.addAll(step.opIds)
            }
        }
        if (reconciled.isEmpty()) return@withTransaction PausedTurnReview.NeedsReview
        val completedTools = steps.filterIsInstance<ExecutionStep.Tool>().distinctBy { it.callId }
        val recorded = events.filterIsInstance<AgentEvent.EffectRecorded>().associateBy { it.callId }
        if (paused.canContinueWithReceipts() && completedTools.size in 1..40 && completedTools.size == steps.size &&
            failedCalls.isEmpty() && operations.all { it.commitState == "AppliedVerified" } &&
            completedTools.all { verifiedCalls[it.callId]?.externalRef != null &&
                verifiedCalls[it.callId]?.externalRef == recorded[it.callId]?.receiptRef }) {
            val outcomes = events.filterIsInstance<AgentEvent.ToolTiming>().associateBy { it.callId }
            val verified = completedTools.map {
                VerifiedToolReceipt(it.callId, requireNotNull(verifiedCalls.getValue(it.callId).externalRef), outcomes[it.callId]?.summary)
            }
            return@withTransaction PausedTurnReview.Restart(
                RunResumePoint(scope, paused, current.lastSeq, current.epoch, current.attempt, verified))
        }
        val delivered = AgentTurnState.Delivered(DeliveryOutcome.Partial, reconciled.toList())
        appendEvents(scope, current, listOf(AgentEvent.StateChanged(delivered)), RunCheckpoint(scope, delivered, null),
            wallClock(), monotonicClock())
        PausedTurnReview.Reconciled(reconciled.toList())
    }

    suspend fun bindResumeProfile(point: RunResumePoint<SessionScope.Persistent>, profile: ModelProfile): Boolean =
        database.withTransaction {
            val current = run(point.scope) ?: return@withTransaction false
            if (current.lastSeq != point.lastSeq || current.epoch != point.epoch || current.state != "Paused") {
                return@withTransaction false
            }
            val turnId = point.scope.turn.turnId
            val saved = dao.turn(turnId) ?: return@withTransaction false
            val savedProfile = saved.modelProfileJson
            if (savedProfile != null) {
                return@withTransaction runCatching { SessionJournalCodec.model(savedProfile) == profile }.getOrDefault(false)
            }
            dao.bindResumeProfile(turnId, profile.profileId, profile.revision, SessionJournalCodec.model(profile)) == 1
        }

    suspend fun owns(scope: SessionScope.Persistent): Boolean = database.ownsPersistentTurn(scope)

    override suspend fun append(update: JournalUpdate<SessionScope.Persistent>): AppendResult = database.withTransaction {
        val scope = update.scope
        require(update.checkpoint.scope == scope && update.events.isNotEmpty())
        val events = update.events.toList().map { event ->
            require(event.scope == scope)
            ScopedStateValidator.check(scope, event.event)
            event.event
        }
        val current = requireNotNull(run(scope)) { "Unknown turn scope" }
        if (current.lastSeq != update.expectedLastSeq) return@withTransaction AppendResult.Stale(current.lastSeq)
        val lastState = events.filterIsInstance<AgentEvent.StateChanged>().lastOrNull()?.state
        val expectedState = lastState?.let { SessionJournalCodec.state(it) } ?: current.checkpointJson
        require(expectedState == SessionJournalCodec.state(update.checkpoint.state))
        val latest = appendEvents(scope, current, events, update.checkpoint, wallClock(), monotonicClock())
        AppendResult.Stored(latest)
    }

    override suspend fun checkpoint(scope: SessionScope.Persistent): RunCheckpoint<SessionScope.Persistent>? =
        run(scope)?.let { decodeCheckpoint(it, scope) }

    override fun observe(scope: SessionScope.Persistent, afterSeq: Long): Flow<JournalEntry> =
        observeTimed(scope, afterSeq).map { it.entry }

    fun observeTimed(scope: SessionScope.Persistent, afterSeq: Long = 0): Flow<StoredJournalEntry> = flow {
        require(afterSeq >= 0)
        val owner = scope.turn
        var cursor = afterSeq
        dao.watermark(owner.conversationId, owner.turnId, owner.runId).collect { initial ->
            var latest = initial ?: return@collect
            while (cursor < latest) {
                val batch = dao.events(owner.runId, cursor, PAGE_SIZE)
                check(batch.isNotEmpty()) { "Run has no event for its committed watermark" }
                for (row in batch) {
                    require(row.seq == cursor + 1)
                    decodeEvent(scope, row)?.let { emit(it) }
                    cursor = row.seq
                }
                latest = run(scope)?.lastSeq ?: return@collect
            }
        }
    }

    /** Call once when the ordinary host opens. It revokes pending approvals and never replays an action. */
    suspend fun recoverInterruptedRuns() = database.withTransaction {
        val now = wallClock()
        for (previous in dao.interrupted()) {
            val turn = requireNotNull(dao.turn(previous.turnId))
            val scope = SessionScope.Persistent(TurnRef(turn.conversationId, turn.turnId, previous.runId))
            val stage = when (previous.state) {
                "Input" -> ResumeStage.Input
                "Tooling" -> ResumeStage.Tooling
                "Executing" -> ResumeStage.Executing
                "AwaitingApproval" -> if (previous.resumePhase == ResumeStage.Tooling.name) ResumeStage.Tooling else ResumeStage.Reasoning
                else -> ResumeStage.Reasoning
            }
            val reason = if (stage == ResumeStage.Executing) PauseReason.EffectUnknown else PauseReason.ProcessDeath
            val paused = AgentTurnState.Paused(reason, stage, previous.safeResumeRef)
            val checkpoint = RunCheckpoint(scope, paused, previous.safeResumeRef)
            dao.expireApprovals(previous.runId, now)
            appendEvents(scope, previous, listOf(AgentEvent.StateChanged(paused)), checkpoint, now, null)
        }
    }

    suspend fun conversationPage(before: ConversationEntity?, limit: Int = 32): List<ConversationEntity> {
        require(limit in 1..128)
        return if (before == null) dao.recent(limit, 0) else dao.before(before.lastActiveAt, before.conversationId, limit)
    }

    suspend fun bindWorkspace(scope: SessionScope.Persistent, workspaceId: String) = database.withTransaction {
        require(owns(scope) && database.workspaceDao().root(workspaceId)?.grantState == "Granted")
        dao.bindWorkspace(scope.turn.turnId, workspaceId)
    }

    suspend fun history(limit: Int = 32, offset: Int = 0): List<StoredConversation> = database.withTransaction {
        require(limit in 1..128 && offset >= 0)
        dao.recent(limit, offset).map { readConversation(it) }
    }

    suspend fun conversation(id: String): StoredConversation? = database.withTransaction {
        dao.conversation(id)?.let { readConversation(it) }
    }

    suspend fun quickExcerpt(id: String): QuickConversationExcerpt? = database.withTransaction {
        val chat = dao.conversation(id) ?: return@withTransaction null
        val turn = dao.lastTurn(id) ?: return@withTransaction null
        val run = dao.runForTurn(turn.turnId) ?: return@withTransaction null
        if (run.state !in setOf("Delivered", "Cancelled", "Paused", "Failed")) return@withTransaction null
        QuickConversationExcerpt(SessionScope.Persistent(TurnRef(id, turn.turnId, run.runId)),
            chat.title, dao.quickSources(id), run.lastSeq)
    }

    suspend fun applyQuickResult(scope: SessionScope.Persistent, previousTitle: String, expectedSeq: Long, summary: Boolean, result: String): Boolean =
        database.withTransaction {
            val id = scope.turn.conversationId
            if (dao.conversation(id)?.title != previousTitle || dao.lastTurn(id)?.turnId != scope.turn.turnId ||
                run(scope)?.lastSeq != expectedSeq || result.isBlank()) return@withTransaction false
            if (summary) result.length <= 2400 && dao.updateSummary(id, result) == 1
            else result.length <= 160 && dao.renameConversation(id, result) == 1
        }

    suspend fun savedSummary(id: String): String? = dao.conversation(id)?.quickSummary

    suspend fun renameConversation(id: String, newTitle: String): Boolean {
        val trimmed = newTitle.trim()
        return trimmed.isNotEmpty() && trimmed.length <= 160 && dao.renameConversation(id, trimmed) == 1
    }

    suspend fun deleteConversation(id: String): Boolean {
        val deleted = database.workspaceGate.withLock { deleteConversationRows(id) }
        if (deleted) StorageGc(database).collect()
        return deleted
    }

    private suspend fun deleteConversationRows(id: String): Boolean = database.withTransaction {
        if (dao.conversation(id) == null || dao.hasInFlightWorkspaceEffect(id)) return@withTransaction false
        // Remove audit and turn resources in dependency order. The workspace's current files
        // have their own identities and remain available independently of chat history.
        dao.deleteRunEvents(id)
        dao.deleteSummaries(id)
        dao.deleteInvocations(id)
        dao.deleteApprovals(id)
        dao.deleteEffectReceipts(id)
        dao.deleteRuns(id)
        dao.deleteMessages(id)
        dao.deleteCards(id)
        dao.deleteArtifacts(id)
        dao.deleteCuaAudits(id)
        dao.deleteWorkspaceBatchItems(id)
        dao.deleteWorkspaceBatches(id)
        dao.deleteWorkspaceBackups(id)
        dao.deleteProviderReceipts(id)
        dao.deleteWorkspaceOperations(id)
        dao.deleteTurns(id)
        dao.deleteConversation(id) == 1
    }

    suspend fun rememberMemorySnapshot(scope: SessionScope.Persistent, snapshotId: String?) = database.withTransaction {
        if (owns(scope)) dao.setMemorySnapshot(scope.turn.turnId, snapshotId)
    }

    suspend fun turnAudit(turnId: String): StoredTurn? = database.withTransaction {
        dao.turn(turnId)?.let { readTurn(it) }
    }

    private suspend fun run(scope: SessionScope.Persistent) = scope.turn.let {
        dao.ownedRun(it.conversationId, it.turnId, it.runId)
    }

    private fun decodeCheckpoint(run: RunEntity, scope: SessionScope.Persistent): RunCheckpoint<SessionScope.Persistent> {
        val state = try { SessionJournalCodec.state(run.checkpointJson, scope) }
        catch (_: IllegalArgumentException) { AgentTurnState.Failed(RunFailure.Verification, "历史状态无法读取") }
        return RunCheckpoint(scope, state, run.safeResumeRef)
    }

    private fun decodeEvent(scope: SessionScope.Persistent, row: RunEventEntity): StoredJournalEntry? {
        val event = SessionJournalCodec.event(row, scope) ?: return null
        return StoredJournalEntry(JournalEntry(scope.turn, row.seq, row.occurredAt, event), row.observedMonotonicMs)
    }

    private suspend fun appendEvents(
        scope: SessionScope.Persistent,
        current: RunEntity,
        events: List<AgentEvent>,
        checkpoint: RunCheckpoint<SessionScope.Persistent>,
        now: Long,
        monotonic: Long?,
    ): Long {
        val state = checkpoint.state
        val name = SessionJournalCodec.name(state)
        if (state == AgentTurnState.Input && current.state == "Paused") dao.clearInterruptedAssistant(scope.turn.turnId)
        val latest = current.lastSeq + events.size
        val rows = events.mapIndexed { index, event ->
            val data = SessionJournalCodec.event(event)
            RunEventEntity(current.runId, current.lastSeq + index + 1L, data.kind, now, monotonic,
                data.data, data.callId, data.cardId)
        }
        val failures = events.filterIsInstance<AgentEvent.ToolFailed>().associateBy { it.callId }
        for ((index, event) in events.withIndex()) {
            project(scope, current, event, rows[index], failures)
        }
        val approval = (state as? AgentTurnState.AwaitingApproval)?.challenge?.request
        val reason = when (state) {
            is AgentTurnState.Paused -> state.reason.name
            is AgentTurnState.Failed -> state.reason.name
            is AgentTurnState.Cancelled -> state.reason.name
            else -> null
        }
        val resume = if (approval != null) {
            if (approval.subject is PermissionSubject.Tool) ResumeStage.Tooling.name else ResumeStage.Reasoning.name
        } else (state as? AgentTurnState.Paused)?.resumeStage?.name
        val terminal = state is AgentTurnState.Delivered || state is AgentTurnState.Cancelled || state is AgentTurnState.Failed
        if (terminal || state is AgentTurnState.Paused) {
            dao.settleAssistant(scope.turn.turnId, if (state is AgentTurnState.Delivered) "Complete" else "Interrupted")
            dao.expireApprovals(current.runId, now)
        }
        dao.insert(rows)
        dao.update(current.copy(
            state = name, reason = reason, resumePhase = resume,
            attempt = (state as? AgentTurnState.Reasoning)?.attempt ?: current.attempt,
            epoch = when (state) {
                is AgentTurnState.Cancelled -> current.epoch + 1
                is AgentTurnState.Paused -> if (current.state == name) current.epoch else current.epoch + 1
                else -> approval?.epoch ?: current.epoch
            },
            lastSeq = latest, checkpointJson = SessionJournalCodec.state(state), safeResumeRef = checkpoint.safeResumeRef,
            endedAt = if (terminal) now else null,
        ))
        return latest
    }

    private suspend fun project(
        scope: SessionScope.Persistent,
        current: RunEntity,
        event: AgentEvent,
        row: RunEventEntity,
        failures: Map<String, AgentEvent.ToolFailed>,
    ) {
        val turn = scope.turn
        when (event) {
            is AgentEvent.AssistantText -> {
                if (dao.appendAssistantText(turn.turnId, event.delta) == 0) dao.insert(MessageEntity(id(), turn.turnId, 1, "Assistant", event.delta, "Streaming"))
            }
            is AgentEvent.PublicSummary -> dao.insert(ContextSummaryEntity(id(), turn.runId,
                "${row.seq}", event.summary, "provider-public"))
            is AgentEvent.CardUpsert -> {
                val card = event.card
                require(row.safeDataJson.toByteArray(Charsets.UTF_8).size <= 64 * 1024)
                val latest = dao.card(card.cardId)
                require(latest == null || (latest.turnId == turn.turnId && latest.callId == card.callId))
                if (latest == null || card.revision > latest.revision) dao.insert(CardEntity(
                    card.cardId, card.revision, card.turnId, card.callId, card.major, card.minor, card.kind.name, row.safeDataJson,
                ))
            }
            is AgentEvent.ApprovalResolved -> dao.resolveApproval(turn.runId, event.approvalId,
                if (event.accepted) "Approved" else "Denied", row.occurredAt)
            is AgentEvent.EffectRecorded -> dao.upsert(EffectReceiptEntity(
                "${turn.runId}/${event.callId}/tool", turn.runId, event.callId, null, "Tool",
                failures[event.callId]?.failure?.effectState?.name ?: "Verified", event.receiptRef,
                row.safeDataJson, row.occurredAt,
            ))
            is AgentEvent.ToolFailed -> dao.invocation(turn.runId, event.callId)?.let { invocation ->
                dao.upsert(invocation.copy(state = event.failure.effectState.name))
            }
            is AgentEvent.StateChanged -> projectState(current, event.state, row)
            is AgentEvent.ToolTiming, is AgentEvent.Usage, is AgentEvent.UserSteering -> Unit
        }
    }

    private suspend fun projectState(current: RunEntity, state: AgentTurnState, row: RunEventEntity) {
        when (state) {
            is AgentTurnState.Tooling -> {
                val previous = dao.invocation(current.runId, state.callId)
                dao.upsert(InvocationEntity(state.callId, current.runId, state.skill.skillId, state.skill.revision,
                    state.skill.manifestDigest, previous?.argsDigest, previous?.sanitizedPlan, previous?.effectClass, "Tooling", current.attempt))
            }
            is AgentTurnState.AwaitingApproval -> {
                val challenge = state.challenge
                val request = challenge.request
                val tool = request.subject as? PermissionSubject.Tool
                val egress = request.subject as? PermissionSubject.Egress
                dao.upsert(ApprovalEntity(challenge.id, current.runId, request.gate.name, tool?.callId ?: egress?.toolCallId,
                    egress?.requestId, egress?.origin, egress?.orderedSourceRefs?.let { JsonArray(it.map(::JsonPrimitive)).toString() }, egress?.bodyDigest,
                    request.targetFingerprint, request.epoch, "Pending", null, row.occurredAt, challenge.expiresAtUtcMs, null))
                tool?.let { dao.invocation(current.runId, it.callId) }?.let { invocation ->
                    dao.upsert(invocation.copy(argsDigest = request.argsDigest, sanitizedPlan = challenge.humanSummary,
                        effectClass = tool.actionClass, state = "AwaitingApproval"))
                }
            }
            else -> Unit
        }
    }

    private suspend fun readConversation(entity: ConversationEntity): StoredConversation = StoredConversation(
        entity.conversationId, entity.title, entity.lastActiveAt,
        dao.turns(entity.conversationId).mapNotNull { readTurn(it, projectTranscript = true) },
    )

    private suspend fun readTurn(entity: TurnEntity, projectTranscript: Boolean = false): StoredTurn? {
        val run = dao.runForTurn(entity.turnId) ?: return null
        val scope = SessionScope.Persistent(TurnRef(entity.conversationId, entity.turnId, run.runId))
        val input = dao.input(entity.userIntentRef, entity.turnId)?.visibleBody ?: return null
        val events = if (projectTranscript) dao.transcriptMetadata(run.runId).mapNotNull { decodeEvent(scope, it) }
        else buildList {
            var cursor = 0L
            while (cursor < run.lastSeq) {
                val batch = dao.events(run.runId, cursor, PAGE_SIZE)
                if (batch.isEmpty()) break
                batch.mapNotNullTo(this) { decodeEvent(scope, it) }
                cursor = batch.last().seq
            }
        }
        val cards = dao.cards(entity.turnId).map { card ->
            SessionJournalCodec.card(card.payloadJson, CardIdentity(card.cardId, card.turnId, run.runId, card.callId))
        }
        val profile = entity.modelProfileJson?.let { stored -> runCatching { SessionJournalCodec.model(stored) }.getOrNull() }
        val attachments = dao.images(entity.turnId).map { turnImageAttachment(it.attachmentId, it.mime) }
        return StoredTurn(scope, input, ReasoningEffort(entity.effortPermille / 1000f), profile,
            decodeCheckpoint(run, scope), events, cards, attachments, entity.toolsDisabled, entity.memorySnapshotId,
            if (projectTranscript) dao.assistant(entity.turnId)?.visibleBody.orEmpty() else null, entity.workspaceId,
            entity.userIntentRef.startsWith(LocalBranchPrefix))
    }

    fun cardsOfKinds(vararg kinds: dev.noema.skills.PayloadKind): Flow<List<Pair<String, CardReadResult.Available>>> = dao.cardsOfKinds(kinds.map { it.name }).map { rows ->
        rows.mapNotNull { row ->
            val identity = CardIdentity(row.cardId, row.turnId, row.runId, row.callId)
            (SessionJournalCodec.card(row.payloadJson, identity) as? CardReadResult.Available)?.let { row.title to it }
        }
    }

    suspend fun latestCard(id: String): dev.noema.skills.CardReadResult? {
        val row = dao.card(id) ?: return null
        val run = dao.runForTurn(row.turnId) ?: return null
        return SessionJournalCodec.card(row.payloadJson, CardIdentity(row.cardId, row.turnId, run.runId, row.callId))
    }

    private companion object {
        const val LocalBranchPrefix = "branch-local-"
        const val PAGE_SIZE = 64
        val UncertainWorkspaceStates = setOf("Applying", "Undoing", "EffectUnknown")
        fun id(): String = UUID.randomUUID().toString()
    }
}

private object ScopedStateValidator {
    fun check(scope: SessionScope.Persistent, event: AgentEvent) {
        when (event) {
            is AgentEvent.StateChanged -> if (event.state is AgentTurnState.AwaitingApproval) {
                require((event.state as AgentTurnState.AwaitingApproval).challenge.request.scope == scope)
            }
            is AgentEvent.CardUpsert -> require(event.card.turnId == scope.turn.turnId && event.card.runId == scope.turn.runId)
            else -> Unit
        }
    }
}
