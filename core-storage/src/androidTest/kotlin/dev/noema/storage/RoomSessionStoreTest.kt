package dev.noema.storage

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.noema.agent.AgentEvent
import dev.noema.agent.AgentTurnState
import dev.noema.agent.AppendResult
import dev.noema.agent.ExecutionStep
import dev.noema.agent.JournalUpdate
import dev.noema.agent.PauseReason
import dev.noema.agent.ReasoningEffort
import dev.noema.agent.ResumeStage
import dev.noema.agent.RunCheckpoint
import dev.noema.agent.ScopedEvent
import dev.noema.agent.EffectiveReasoning
import dev.noema.agent.EgressGrantRef
import dev.noema.agent.LlmProtocol
import dev.noema.agent.LlmProviderClient
import dev.noema.agent.LlmRequest
import dev.noema.agent.LlmStreamEvent
import dev.noema.agent.LocalPermissionEngine
import dev.noema.agent.ModelMessage
import dev.noema.agent.ModelPreparation
import dev.noema.agent.ModelProfile
import dev.noema.agent.ProviderCall
import dev.noema.agent.ProviderTool
import dev.noema.agent.RunCoordinator
import dev.noema.agent.TurnDriver
import dev.noema.agent.TurnPrompt
import dev.noema.skills.SessionScope
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import java.lang.reflect.Proxy
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class RoomSessionStoreTest {
    @Test
    fun streamedTextUsesOneTimedMessageWriteAndOneTerminalWriteInRoom() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "stream-ledger-${UUID.randomUUID()}.db"
        try {
            withDatabase(context, name) { database ->
                val store = RoomPersistentSessionStore(database, AndroidWorkspaceStore(context, database))
                val owner = store.open(null)
                val profile = ModelProfile("test", "1", "test", java.net.URI("https://api.openai.com/v1/responses"), LlmProtocol.OpenAiResponses)
                val provider = object : LlmProviderClient {
                    override val protocol = profile.protocol
                    override fun stream(request: LlmRequest) = kotlinx.coroutines.flow.flow {
                        repeat(128) { emit(LlmStreamEvent.TextDelta("字")) }
                        withTimeout(10_000) {
                            while (database.sessionDao().assistant(owner.turn.turnId)?.visibleBody != "字".repeat(128)) {
                                kotlinx.coroutines.delay(25)
                            }
                        }
                        emit(LlmStreamEvent.TextDelta("。"))
                        emit(LlmStreamEvent.Completed(emptyList()))
                    }
                }
                val driver = object : TurnDriver<SessionScope.Persistent> {
                    override suspend fun prepare(prompt: TurnPrompt<SessionScope.Persistent>, approvalId: String?): ModelPreparation {
                        val sources = prompt.messages.flatMap { it.sourceRefs }.toSet()
                        val grant = EgressGrantRef("grant", "request", profile.endpoint, sources, "a".repeat(64))
                        return ModelPreparation.Ready(LlmRequest("request", owner, profile, prompt.effort,
                            EffectiveReasoning.EndpointDefault, 2048, prompt.messages, emptyList(), grant, "session", null))
                    }

                    override suspend fun resolve(call: ProviderCall, tool: ProviderTool, scope: SessionScope.Persistent, epoch: Long) =
                        error("No tools in this text stream")
                }
                val run = RunCoordinator(owner, this@runBlocking, store, provider, LocalPermissionEngine({ null }), driver)
                withTimeout(15_000) { requireNotNull(run.start(ModelMessage.User("任务", setOf("user:input")))).join() }
                val body = "字".repeat(128) + "。"
                assertEquals(body, database.sessionDao().assistant(owner.turn.turnId)?.visibleBody)
                val writes = database.openHelper.readableDatabase.query(
                    "SELECT COUNT(*) FROM run_event WHERE runId=? AND kind='AssistantText'", arrayOf(owner.turn.runId),
                ).use { cursor -> cursor.moveToFirst(); cursor.getInt(0) }
                assertEquals(2, writes)
                assertEquals(body, store.conversation(owner.turn.conversationId)?.turns?.single()?.assistantText)
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test
    fun largeImageSurvivesReopenAndCanOnlyBeReadByItsOwningTurn() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "turn-image-${UUID.randomUUID()}.db"
        val drafts = Proxy.newProxyInstance(DraftWorkspacePort::class.java.classLoader,
            arrayOf(DraftWorkspacePort::class.java)) { _, _, _ -> error("Draft workspace not used") } as DraftWorkspacePort
        val expected = ByteArray(3 * 1024 * 1024) { it.toByte() }
        val image = TurnImageInput(UUID.randomUUID().toString(), "image/jpeg", expected)
        try {
            val owner = withDatabase(context, name) { database ->
                RoomPersistentSessionStore(database, drafts).openTurn(
                    PersistentTurnInput(null, "附图", "", ReasoningEffort(), null, listOf(image)),
                )
            }
            withDatabase(context, name) { database ->
                val store = RoomPersistentSessionStore(database, drafts)
                val attached = requireNotNull(store.conversation(owner.turn.conversationId)).turns.single().attachments.single()
                assertEquals(image.attachment, attached)
                assertArrayEquals(expected, store.readTurnImage(owner, attached))
                val hash = requireNotNull(database.sessionDao().imageHash(owner.turn.turnId, attached.artifactId))
                val blob = requireNotNull(database.workspaceDao().blob(hash))
                val privateFile = java.io.File(requireNotNull(database.privateFiles), blob.relativeBlobKey)
                assertEquals(true, privateFile.isFile)
                assertNull(database.sessionDao().imageSlice(owner.turn.turnId, attached.artifactId, 1, 1))
                assertNull(store.readTurnImage(SessionScope.Persistent(owner.turn.copy(runId = "wrong")), attached))
                assertNull(store.readTurnImage(owner, attached.copy(mime = "image/png")))
                val other = store.openTurn(PersistentTurnInput(null, "其他", "", ReasoningEffort(), null,
                    listOf(TurnImageInput(UUID.randomUUID().toString(), "image/jpeg", expected))))
                assertEquals(true, store.deleteConversation(owner.turn.conversationId))
                assertEquals(true, privateFile.isFile)
                assertEquals(true, store.deleteConversation(other.turn.conversationId))
                assertNull(database.workspaceDao().blob(hash))
                assertEquals(false, privateFile.exists())
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test
    fun visibleResumeAdmissionRetainsTheOriginalScopeAndNeverReplaysAnUncertainCall() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "resume-test-${UUID.randomUUID()}.db"
        val drafts = Proxy.newProxyInstance(DraftWorkspacePort::class.java.classLoader,
            arrayOf(DraftWorkspacePort::class.java)) { _, _, _ -> error("Draft workspace not used") } as DraftWorkspacePort
        try {
            withDatabase(context, name) { database ->
                val store = RoomPersistentSessionStore(database, drafts)
                val safe = store.open()
                val waiting = AgentTurnState.Paused(PauseReason.BackgroundRestricted, ResumeStage.Reasoning, null)
                assertEquals(AppendResult.Stored(1), store.append(JournalUpdate(safe, 0,
                    listOf(ScopedEvent(safe, AgentEvent.StateChanged(waiting))), RunCheckpoint(safe, waiting, null))))
                val resume = store.reviewPaused(safe.turn) as PausedTurnReview.Restart
                assertEquals(safe, resume.point.scope)
                assertEquals(1L, resume.point.lastSeq)
                assertEquals(1L, resume.point.epoch)
                assertEquals(PausedTurnReview.Unavailable, store.reviewPaused(safe.turn.copy(conversationId = "wrong")))

                val uncertain = store.open()
                val sideEffect = AgentTurnState.Executing(ExecutionStep.Tool("original-call"))
                val blocked = AgentTurnState.Paused(PauseReason.EffectUnknown, ResumeStage.Executing, null)
                store.append(JournalUpdate(uncertain, 0, listOf(sideEffect, blocked).map {
                    ScopedEvent(uncertain, AgentEvent.StateChanged(it))
                }, RunCheckpoint(uncertain, blocked, null)))
                assertEquals(PausedTurnReview.NeedsReview, store.reviewPaused(uncertain.turn))
                assertEquals(blocked, store.checkpoint(uncertain)?.state)

                database.sessionDao().upsert(EffectReceiptEntity("original-receipt", uncertain.turn.runId, "original-call",
                    null, "Tool", "Verified", "checked-outcome", "{}", 1))
                val reconciled = store.reviewPaused(uncertain.turn) as PausedTurnReview.Reconciled
                assertEquals(listOf("checked-outcome"), reconciled.receipts)
                assertEquals(uncertain, store.resume(uncertain.turn))
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test
    fun persistsScopeAndFinalEventAcrossReopenAndReplaysWithoutGaps() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "session-test-${UUID.randomUUID()}.db"
        val drafts = Proxy.newProxyInstance(DraftWorkspacePort::class.java.classLoader,
            arrayOf(DraftWorkspacePort::class.java)) { _, _, _ -> error("Draft workspace not used") } as DraftWorkspacePort
        try {
            val owner = withDatabase(context, name) { database ->
                val store = RoomPersistentSessionStore(database, drafts)
                val scope = store.openTurn(PersistentTurnInput(null, "长期对话", "本机普通输入", ReasoningEffort(0.56f), null))
                val reasoning = AgentTurnState.Reasoning(1, ReasoningEffort(0.56f))
                assertEquals(AppendResult.Stored(1), store.append(JournalUpdate(scope, 0,
                    listOf(ScopedEvent(scope, AgentEvent.StateChanged(reasoning))), RunCheckpoint(scope, reasoning, null))))
                val observed = mutableListOf<Long>()
                withTimeout(5_000) {
                    store.observe(scope, 0).take(2).collect { entry ->
                        observed += entry.seq
                        if (entry.seq == 1L) {
                            assertEquals(AppendResult.Stored(2), store.append(JournalUpdate(scope, 1,
                                listOf(ScopedEvent(scope, AgentEvent.AssistantText("持久化回复"))), RunCheckpoint(scope, reasoning, null))))
                        }
                    }
                }
                assertEquals(listOf(1L, 2L), observed)
                assertEquals(AppendResult.Stale(2), store.append(JournalUpdate(scope, 1,
                    listOf(ScopedEvent(scope, AgentEvent.AssistantText("重复回复"))), RunCheckpoint(scope, reasoning, null))))
                scope
            }

            withDatabase(context, name) { database ->
                val store = RoomPersistentSessionStore(database, drafts)
                assertEquals(owner, store.resume(owner.turn))
                assertNotNull(store.turnAudit(owner.turn.turnId))
                assertEquals("本机普通输入", store.turnAudit(owner.turn.turnId)?.input)
                assertNull(store.resume(owner.turn.copy(runId = "unregistered")))
                assertFalse(database.ownsPersistentTurn(SessionScope.Persistent(owner.turn.copy(conversationId = "wrong"))))
                store.recoverInterruptedRuns()
                val checkpoint = store.checkpoint(owner)?.state as AgentTurnState.Paused
                assertEquals(PauseReason.ProcessDeath, checkpoint.reason)
                assertEquals(1L, database.sessionDao().runForTurn(owner.turn.turnId)?.epoch)
                store.recoverInterruptedRuns()
                assertEquals(1L, database.sessionDao().runForTurn(owner.turn.turnId)?.epoch)
                val replay = withTimeout(5_000) { store.observe(owner, 0).take(3).toList() }
                assertEquals(listOf(1L, 2L, 3L), replay.map { it.seq })
                assertEquals(AgentEvent.AssistantText("持久化回复"), replay[1].event)
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test
    fun committedBackgroundPauseAdvancesDurableEpochOnce() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "background-test-${UUID.randomUUID()}.db"
        val drafts = Proxy.newProxyInstance(DraftWorkspacePort::class.java.classLoader,
            arrayOf(DraftWorkspacePort::class.java)) { _, _, _ -> error("Draft workspace not used") } as DraftWorkspacePort
        try {
            val owner = withDatabase(context, name) { database ->
                val store = RoomPersistentSessionStore(database, drafts)
                val scope = store.openTurn(PersistentTurnInput(null, "后台验收", "普通输入", ReasoningEffort(), null))
                assertEquals(0L, database.sessionDao().runForTurn(scope.turn.turnId)?.epoch)
                val paused = AgentTurnState.Paused(PauseReason.BackgroundRestricted, ResumeStage.Input, null)
                assertEquals(AppendResult.Stored(1), store.append(JournalUpdate(scope, 0,
                    listOf(ScopedEvent(scope, AgentEvent.StateChanged(paused))), RunCheckpoint(scope, paused, null))))
                assertEquals(1L, database.sessionDao().runForTurn(scope.turn.turnId)?.epoch)
                assertEquals(AppendResult.Stored(2), store.append(JournalUpdate(scope, 1,
                    listOf(ScopedEvent(scope, AgentEvent.StateChanged(paused))), RunCheckpoint(scope, paused, null))))
                assertEquals(1L, database.sessionDao().runForTurn(scope.turn.turnId)?.epoch)
                scope
            }
            withDatabase(context, name) { database ->
                val store = RoomPersistentSessionStore(database, drafts)
                store.recoverInterruptedRuns()
                assertEquals(1L, database.sessionDao().runForTurn(owner.turn.turnId)?.epoch)
                assertEquals(AgentTurnState.Paused(PauseReason.BackgroundRestricted, ResumeStage.Input, null),
                    store.checkpoint(owner)?.state)
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test fun branchingKeepsOnlyTheSelectedPrefixAndCannotReplayPrivateResponsesOrWorkspaceGrants() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "branch-" + UUID.randomUUID() + ".db"
        try {
            withDatabase(context, name) { db ->
                val store = RoomPersistentSessionStore(db, AndroidWorkspaceStore(context, db))
                val first = store.openTurn(PersistentTurnInput(null, "Source", "a", ReasoningEffort(), null))
                val source = first.turn.conversationId
                db.sessionDao().insert(MessageEntity("answer-a", first.turn.turnId, 1, "Assistant", "first", "Complete"))
                val second = store.openTurn(PersistentTurnInput(source, "Source", "b", ReasoningEffort(), null))
                db.sessionDao().setMemorySnapshot(second.turn.turnId, "owned-by-original")
                db.sessionDao().insert(MessageEntity("answer-b", second.turn.turnId, 1, "Assistant", "private answer", "Complete"))
                store.openTurn(PersistentTurnInput(source, "Source", "after branch", ReasoningEffort(), null))
                assertNull(store.branchThrough("other", second.turn.turnId, "Wrong owner"))
                val branchId = requireNotNull(store.branchThrough(source, second.turn.turnId, "Branch"))
                val turns = requireNotNull(store.conversation(branchId)).turns
                assertEquals(listOf("a", "b"), turns.map { it.input })
                assertEquals(listOf("first", "private answer"), turns.map { it.assistantText })
                assertFalse(turns.first().localBranchAnswer)
                org.junit.Assert.assertTrue(turns.last().localBranchAnswer)
                assertNull(turns.last().memorySnapshotId)
                assertNull(turns.last().workspaceId)
                assertFalse(turns.any { it.scope == first || it.scope == second || it.cards.isNotEmpty() })
                assertFalse(db.sessionDao().quickSources(branchId).any { it.body == "private answer" })
                val nested = requireNotNull(store.branchThrough(branchId, turns.last().scope.turn.turnId, "Next branch"))
                org.junit.Assert.assertTrue(requireNotNull(store.conversation(nested)).turns.last().localBranchAnswer)
            }
        } finally { context.deleteDatabase(name) }
    }

    private suspend fun <T> withDatabase(context: Context, name: String, block: suspend (NoemaDatabase) -> T): T {
        val database = NoemaDatabase.open(context, name)
        try {
            return block(database)
        } finally {
            database.close()
        }
    }
}
