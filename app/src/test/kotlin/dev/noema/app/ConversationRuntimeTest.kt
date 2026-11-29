package dev.noema.app

import dev.noema.agent.AgentEvent
import dev.noema.agent.AgentTurnState
import dev.noema.agent.ModelCredentialProvider
import dev.noema.agent.JournalUpdate
import dev.noema.agent.PauseReason
import dev.noema.agent.RunCheckpoint
import dev.noema.agent.ScopedEvent
import dev.noema.agent.ReasoningEffort
import dev.noema.skills.SessionScope
import dev.noema.skills.TurnRef
import dev.noema.storage.RamTurnJournal
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationRuntimeTest {
    @Test
    fun privateModelSelectionIsRamOnlyAndAStaleSelectionCannotFollowAnUpdatedProfile() = runBlocking {
        val ordinary = ConversationRuntime(temporary = false, parent = this)
        val temporary = ConversationRuntime(temporary = true, parent = this)
        val credentials = ModelCredentialProvider { null }
        val official = (ModelProfileDraft().validated(profileId = "official") as ModelDraftValidation.Valid).profile
        val compatible = (ModelProfileDraft(ModelProvider.CompatibleChat, "gateway", apiBase = "https://gateway.example/v1",
            window = "16384").validated(profileId = "compat") as ModelDraftValidation.Valid).profile
        val approved = compatible.copy(temporaryApproval = temporaryApprovalFingerprint(requireNotNull(compatible.capabilities()).profile))
        fun offered(vararg rows: dev.noema.storage.ModelProfileEntity) = rows.map { row ->
            ConfiguredConversationModel(row.title, row.profileId == "official", requireNotNull(row.toConnection(credentials)))
        }
        val source = MutableStateFlow(offered(official, compatible))
        try {
            ordinary.followModels(source)
            temporary.followModels(source)
            withTimeout(2_000) { temporary.state.first { it.model != null } }
            withTimeout(2_000) { ordinary.state.first { it.model != null } }
            assertEquals(listOf("official"), temporary.state.value.modelChoices.map { it.profileId })
            source.value = offered(official, approved)
            withTimeout(2_000) { temporary.state.first { it.modelChoices.size == 2 } }
            temporary.selectTemporaryModel("compat")
            assertEquals("compat", temporary.state.value.model?.profile?.profileId)
            assertEquals("official", ordinary.state.value.model?.profile?.profileId)
            source.value = offered(official, compatible.copy(revision = "revoked"))
            withTimeout(2_000) { temporary.state.first { it.modelChoices.size == 1 } }
            assertNull(temporary.state.value.model)
            temporary.selectTemporaryModel("compat")
            assertNull(temporary.state.value.model)
        } finally {
            temporary.close()
            ordinary.close()
        }
    }

    @Test
    fun missingCredentialProducesAnActualPauseWithAnOrdinaryHistoryEntry() = runBlocking {
        val runtime = ConversationRuntime(temporary = false, parent = this)
        try {
            val effort = ReasoningEffort(0.84f)
            runtime.setEffort(null, effort)
            val id = requireNotNull(runtime.submit(null, "检查工作区"))
            val view = withTimeout(2_000) {
                runtime.state.first { it.conversation(id)?.turns?.last()?.state is AgentTurnState.Paused }
            }
            val conversation = requireNotNull(view.conversation(id))
            val turn = conversation.turns.single()
            assertEquals(PauseReason.MissingCredential, (turn.state as AgentTurnState.Paused).reason)
            assertEquals(effort, turn.effort)
            assertEquals(listOf(ConversationHistoryItem(id, "检查工作区")), view.history)
            assertEquals("", turn.assistantText)
            assertTrue(turn.steps.isEmpty())
            assertNull(turn.effectiveReasoning)
            assertFalse(conversation.busy)
        } finally {
            runtime.close()
        }
    }

    @Test
    fun ephemeralConversationNeverAppearsInOrdinaryHistoryAndResetsInMemory() = runBlocking {
        val regular = ConversationRuntime(temporary = false, parent = this)
        val temporary = ConversationRuntime(temporary = true, parent = this)
        try {
            val ordinaryId = requireNotNull(regular.submit(null, "普通任务"))
            assertNull(temporary.submit(null, "临时任务"))
            val temp = withTimeout(2_000) {
                temporary.state.first { it.conversation(null)?.turns?.last()?.state is AgentTurnState.Paused }
            }
            assertTrue(temp.history.isEmpty())
            assertNull(temp.conversation(ordinaryId))
            assertEquals("临时任务", temp.conversation(null)?.turns?.single()?.input)

            temporary.reset()
            assertNull(temporary.state.value.conversation(null))
            assertNotNull(regular.state.value.conversation(ordinaryId))
            assertEquals(listOf(ordinaryId), regular.state.value.history.map { it.conversationId })
        } finally {
            temporary.close()
            regular.close()
        }
    }

    @Test
    fun observerSeesTheOnlyLastEventEvenWhenItArrivesDuringInitialReplay() = runBlocking {
        val scope = SessionScope.Ephemeral(TurnRef("chat", "turn", "run"))
        val journal = RamTurnJournal(scope)
        val input = AgentEvent.StateChanged(AgentTurnState.Input)
        val pause = AgentTurnState.Paused(PauseReason.User, dev.noema.agent.ResumeStage.Input, null)
        val final = AgentEvent.StateChanged(pause)
        journal.append(JournalUpdate(scope, 0, listOf(ScopedEvent(scope, input)), RunCheckpoint(scope, AgentTurnState.Input, null)))

        val seen = mutableListOf<AgentEvent>()
        withTimeout(2_000) {
            journal.observe(scope, 0).take(2).collect { entry ->
                seen += entry.event
                if (entry.seq == 1L) journal.append(JournalUpdate(scope, 1, listOf(ScopedEvent(scope, final)), RunCheckpoint(scope, pause, null)))
            }
        }

        assertEquals(listOf(input, final), seen)
        assertEquals(listOf(final), journal.observe(scope, 1).take(1).toList().map { it.event })
        assertEquals(pause, journal.checkpoint(scope)?.state)
    }
}
