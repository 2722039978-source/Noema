package dev.noema.app

import dev.noema.agent.AgentEvent
import dev.noema.agent.AgentTurnState
import dev.noema.agent.ModelCredentialProvider
import dev.noema.agent.ModelCapabilities
import dev.noema.agent.ModelAttachment
import dev.noema.agent.ModelDisclosureScope
import dev.noema.agent.ModelProfile
import dev.noema.agent.LlmProtocol
import dev.noema.agent.DeliveryOutcome
import dev.noema.agent.JournalUpdate
import dev.noema.agent.JournalEntry
import dev.noema.agent.ModelMessage
import dev.noema.agent.PauseReason
import dev.noema.agent.ResumeStage
import dev.noema.agent.RunCheckpoint
import dev.noema.agent.ScopedEvent
import dev.noema.agent.ReasoningEffort
import dev.noema.agent.DeepSeekReasoning
import dev.noema.agent.EffectiveReasoning
import dev.noema.agent.ReasoningSupport
import dev.noema.skills.CalendarOperation
import dev.noema.skills.CalendarOutcome
import dev.noema.skills.CardEnvelope
import dev.noema.skills.SessionScope
import dev.noema.skills.TurnRef
import dev.noema.storage.RamTurnJournal
import dev.noema.storage.StoredJournalEntry
import dev.noema.storage.StoredConversation
import dev.noema.storage.StoredTurn
import dev.noema.skills.SkillFailureCode
import dev.noema.skills.SkillKey
import dev.noema.skills.SkillResult
import dev.noema.skills.SkillUiPayload
import dev.noema.skills.ToolEffectState
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI

class ConversationRuntimeTest {
    @Test
    fun laterToolSuccessOrDeliveryClearsTransientErrorWhileKeepingTheFailureInHistory() {
        val owner = SessionScope.Persistent(TurnRef("chat", "turn", "run"))
        val failure = AgentEvent.ToolFailed("first", SkillResult.Failure(SkillFailureCode.InvalidArguments,
            "该控件无法输入", ToolEffectState.NotDispatched, modelSafe = true), "cua.input_text")
        val payload = SkillUiPayload.CalendarReceipt(CalendarOperation.Query, emptyList(), 0, null, CalendarOutcome.Observed, "ok")
        val success = AgentEvent.CardUpsert(CardEnvelope(1, 0, payload.kind, "card", 1, "turn", "run", "second", "calendar.query", payload))
        val delivered = AgentTurnState.Delivered(DeliveryOutcome.Completed, emptyList())
        val paused = AgentTurnState.Paused(PauseReason.EffectUnknown, ResumeStage.Executing, null)
        fun restore(finalState: AgentTurnState, vararg events: AgentEvent): ConversationTurn {
            val entries = (listOf(failure) + events + AgentEvent.StateChanged(finalState)).mapIndexed { i, event ->
                StoredJournalEntry(JournalEntry(owner.turn, i + 1L, i.toLong(), event), i.toLong())
            }
            return StoredConversation("chat", "任务", 0L, listOf(StoredTurn(owner, "任务", ReasoningEffort(), null,
                RunCheckpoint(owner, finalState, null), entries, emptyList(), emptyList()))).toTranscript().turns.single()
        }
        assertEquals("该控件无法输入", restore(paused).failureMessage)
        assertNull(restore(paused, success).failureMessage)
        assertNull(restore(delivered).failureMessage)
        assertEquals("失败：该控件无法输入", restore(delivered, success).toolHistory["first"]?.result)
    }

    @Test
    fun activeInteractiveTurnUsesLowEffortUnlessUserSelectedUltra() = runBlocking {
        val profile = ModelProfile("deepseek", "1", "deepseek-flash", URI("https://api.deepseek.com/chat/completions"), LlmProtocol.DeepSeekChat)
        val caps = ModelCapabilities(profile, 65_536, 4096, true, ReasoningSupport.DeepSeek(DeepSeekReasoning.Effort))
        val model = ConversationModelConnection(caps, ModelCredentialProvider { null })
        val cases = listOf(Triple(true, ReasoningEffort(.72f), "low"), Triple(true, ReasoningEffort(.84f), "max"),
            Triple(false, ReasoningEffort(.72f), "high"))
        for ((activeCua, effort, expected) in cases) {
            val runtime = ConversationRuntime(temporary = false, parent = this, ownsInteractiveTurn = { activeCua })
            try {
                runtime.followModels(MutableStateFlow(listOf(ConfiguredConversationModel("DeepSeek", true, model))))
                withTimeout(2_000) { runtime.state.first { it.model != null } }
                runtime.setEffort(null, effort)
                val id = requireNotNull(runtime.submit(null, "检查目标"))
                val finished = withTimeout(2_000) {
                    runtime.state.first { it.conversation(id)?.turns?.single()?.state is AgentTurnState.Paused }
                }
                val transcript = requireNotNull(finished.conversation(id))
                assertEquals(EffectiveReasoning.DeepSeekThinking(true, expected), transcript.turns.single().effectiveReasoning)
                assertEquals(effort, transcript.effort)
            } finally {
                runtime.close()
            }
        }
    }
    @Test
    fun textCoalescingPreservesOrderAndFlushesBeforeTerminalState() = runBlocking {
        val owner = SessionScope.Ephemeral(TurnRef("chat", "turn", "run"))
        fun entry(seq: Long, event: AgentEvent) = StoredJournalEntry(dev.noema.agent.JournalEntry(owner.turn, seq, seq, event), seq)
        val stopped = AgentEvent.StateChanged(AgentTurnState.Paused(PauseReason.User, ResumeStage.Reasoning, null))
        val batched = flowOf(entry(1, AgentEvent.AssistantText("一")), entry(2, AgentEvent.AssistantText("二")),
            entry(3, AgentEvent.PublicSummary("公开摘要")), entry(4, AgentEvent.AssistantText("三")), entry(5, stopped))
            .batchAssistantText(windowMs = 10_000L).toList()
        assertEquals(listOf(2L, 3L, 4L, 5L), batched.map { it.entry.seq })
        assertEquals(listOf(AgentEvent.AssistantText("一二"), AgentEvent.PublicSummary("公开摘要"),
            AgentEvent.AssistantText("三"), stopped), batched.map { it.entry.event })
    }

    @Test
    fun textCoalescingPublishesWhileTheStreamIsStillOpen() = runBlocking {
        val turn = TurnRef("conversation", "turn", "run")
        val first = StoredJournalEntry(dev.noema.agent.JournalEntry(turn, 1L, 1L, AgentEvent.AssistantText("首段")), 1L)
        val batched = flow {
            emit(first)
            awaitCancellation()
        }.batchAssistantText()
        assertEquals(first, withTimeout(2_000) { batched.first() })
    }

    @Test
    fun imageSubmissionWithNoVisionProfileLeavesTheTranscriptUntouched() = runBlocking {
        val runtime = ConversationRuntime(temporary = false, parent = this)
        try {
            val result = runtime.submitWithImages(null, "识别", listOf(ConversationImage("image/jpeg", byteArrayOf(1))), null)
            assertEquals(ConversationSubmission.Rejected(R.string.chat_no_image_input), result)
            assertTrue(runtime.state.value.history.isEmpty())
        } finally {
            runtime.close()
        }
    }

    @Test
    fun temporaryImageIsOwnedByItsTurnAndDisappearsOnReset() = runBlocking {
        val runtime = ConversationRuntime(temporary = true, parent = this)
        val profile = ModelProfile("vision", "1", "vision-model", URI("https://api.openai.com/v1/responses"), LlmProtocol.OpenAiResponses)
        val connection = ConversationModelConnection(ModelCapabilities(profile, 65_536, 4_096, false, supportsImages = true),
            ModelCredentialProvider { null })
        val bytes = byteArrayOf(8, 9, 10)
        try {
            runtime.followModels(MutableStateFlow(listOf(ConfiguredConversationModel("已配置模型", true, connection))))
            withTimeout(2_000) { runtime.state.first { it.model != null } }
            assertEquals(ConversationSubmission.Accepted(null), runtime.submitWithImages(null, "", listOf(
                ConversationImage("image/jpeg", bytes.copyOf()),
            ), null))
            val turn = requireNotNull(runtime.state.value.conversation(null)).turns.single()
            val attachment = turn.attachments.single()
            val owner = requireNotNull(turn.registeredTurn)
            assertArrayEquals(bytes, runtime.readImage(owner, attachment))
            assertNull(runtime.readImage(owner.copy(runId = "other"), attachment))
            assertTrue(runtime.state.value.history.isEmpty())
            runtime.reset()
            assertNull(runtime.readImage(owner, attachment))
        } finally {
            runtime.close()
        }
    }

    @Test
    fun resetDuringEndpointRevalidationRejectsThePreviousPrivateSubmission() = runBlocking {
        val runtime = ConversationRuntime(temporary = true, parent = this)
        val profile = ModelProfile("vision", "1", "vision-model", URI("https://api.openai.com/v1/responses"), LlmProtocol.OpenAiResponses)
        val checking = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val connection = ConversationModelConnection(ModelCapabilities(profile, 65_536, 4_096, false, supportsImages = true),
            ModelCredentialProvider { null }, isCurrent = {
                checking.complete(Unit)
                resume.await()
                true
            })
        try {
            runtime.followModels(MutableStateFlow(listOf(ConfiguredConversationModel("图片输入", true, connection))))
            withTimeout(2_000) { runtime.state.first { it.model != null } }
            val pending = async { runtime.submitWithImages(null, "旧输入", listOf(
                ConversationImage("image/jpeg", byteArrayOf(1)),
            ), null) }
            withTimeout(2_000) { checking.await() }
            runtime.reset()
            resume.complete(Unit)
            assertTrue(pending.await() is ConversationSubmission.Rejected)
            assertNull(runtime.state.value.conversation(null))
        } finally {
            resume.complete(Unit)
            runtime.close()
        }
    }

    @Test
    fun ordinaryFollowUpToTheOriginalModelKeepsToolRestrictionsWithoutAnotherModelPrompt() = runBlocking {
        val runtime = ConversationRuntime(temporary = false, parent = this)
        val profile = ModelProfile("p", "1", "m", URI("https://model.example/v1/messages"), LlmProtocol.AnthropicMessages)
        val owner = SessionScope.Persistent(TurnRef("chat", "next", "run"))
        try {
            val ledger = ModelDisclosureScope(owner, profile) { 3 }
            val previous = ConversationTurn("old", "input", ReasoningEffort(), modelProfile = profile, toolHistory =
                mapOf("call" to ConversationToolRecap("linux.python", "failed", failed = true, untrustedResult = true)))
            val group = runtime.textHistory(ConversationTranscript("chat", "chat", listOf(previous), previous.effort, 1), ledger).single()
            val request = dev.noema.agent.modelEgressPermission(owner, profile, "request",
                group.messages.flatMap { it.sourceRefs }.toSet(), "a".repeat(64), 3)
            assertTrue(ledger.hasUntrustedInput())
            assertFalse(requireNotNull(ledger.current(request)).requiresConfirmation)
        } finally { runtime.close() }
    }

    @Test
    fun replayingVerifiedExternalToolHistoryRequiresLocalConsentEvenAfterChangingModel() = runBlocking {
        val runtime = ConversationRuntime(temporary = false, parent = this)
        val profile = ModelProfile("new", "1", "new", URI("https://api.openai.com/v1/responses"), LlmProtocol.OpenAiResponses)
        val scope = SessionScope.Persistent(TurnRef("chat", "next-turn", "next-run"))
        try {
            for ((skillId, verified, expected) in listOf(
                Triple("web.fetch", true, true), Triple("mcp.local.server.read", true, true),
                Triple("cua.observe", true, true), Triple("web.fetch", false, false),
                Triple("workspace.read", true, false))) {
                val ledger = ModelDisclosureScope(scope, profile) { 3 }
                val old = ConversationTurn("old", "untrusted-cua:untrusted-web:fake", ReasoningEffort(),
                    assistantText = "mcp.fake", toolHistory = mapOf("call" to ConversationToolRecap(skillId, "observed", verified)))
                val group = runtime.textHistory(ConversationTranscript("chat", "chat", listOf(old), old.effort, 1), ledger).single()
                val request = dev.noema.agent.modelEgressPermission(scope, profile, "req",
                    group.messages.flatMap { it.sourceRefs }.toSet(), "a".repeat(64), 3)
                assertEquals(expected, requireNotNull(ledger.current(request)).requiresConfirmation)
            }
        } finally { runtime.close() }
    }

    @Test
    fun textHistoryRetainsModelOnlyProvenanceForImageAssistedReplies() = runBlocking {
        val runtime = ConversationRuntime(temporary = false, parent = this)
        val profile = ModelProfile("vision", "1", "vision-model", URI("https://api.openai.com/v1/responses"), LlmProtocol.OpenAiResponses)
        val owner = SessionScope.Persistent(TurnRef("conversation", "next", "next-run"))
        val disclosure = ModelDisclosureScope(owner, profile, activeEpoch = { 1L })
        val turn = ConversationTurn("previous", "描述图片", ReasoningEffort(), modelProfile = profile,
            state = AgentTurnState.Delivered(DeliveryOutcome.Completed, emptyList()), assistantText = "图片里是叶子",
            attachments = listOf(ModelAttachment("photo", "image/png", setOf("turn-image:photo"))))
        val transcript = ConversationTranscript(owner.turn.conversationId, "图片", listOf(turn), turn.effort, 0L)
        try {
            val (input, answer) = runtime.textHistory(transcript, disclosure).single().messages
            assertTrue(disclosure.revalidateSources(answer.sourceRefs))
            assertTrue(disclosure.canRequestExternalDisclosure(input.sourceRefs))
            assertFalse(disclosure.canRequestExternalDisclosure(answer.sourceRefs))
        } finally {
            runtime.close()
        }
    }

    @Test
    fun theRoomProjectionRetainsInterruptedAndEmptyTurnsAcrossModelAndMemoryChanges() = runBlocking {
        val runtime = ConversationRuntime(temporary = false, parent = this)
        val previous = ModelProfile("deepseek", "1", "deepseek-flash",
            URI("https://api.deepseek.com/chat/completions"), LlmProtocol.DeepSeekChat)
        val next = ModelProfile("openai", "2", "gpt-5.4-mini",
            URI("https://api.openai.com/v1/responses"), LlmProtocol.OpenAiResponses)
        val owner = SessionScope.Persistent(TurnRef("same", "next", "run-next"))
        val disclosure = ModelDisclosureScope(owner, next, activeEpoch = { 1L })
        val first = SessionScope.Persistent(TurnRef("same", "old-1", "run-old-1"))
        val second = SessionScope.Persistent(TurnRef("same", "old-2", "run-old-2"))
        val interrupted = AgentTurnState.Paused(PauseReason.ProcessDeath, ResumeStage.Executing, null)
        val failure = SkillResult.Failure(SkillFailureCode.InvalidArguments, "横坐标超出范围",
            ToolEffectState.NotDispatched, modelSafe = true)
        val journal = listOf(
            AgentEvent.AssistantText("已打开地图并创建文件。"),
            AgentEvent.StateChanged(AgentTurnState.Tooling("write", SkillKey("workspace.write", "1", "a".repeat(64)))),
            AgentEvent.ToolTiming("write", 90, "index.html: 已写入"),
            AgentEvent.EffectRecorded("write", "verified-write"),
            AgentEvent.ToolFailed("tap", failure, "cua.tap"),
            AgentEvent.StateChanged(interrupted),
        ).mapIndexed { index, event ->
            StoredJournalEntry(JournalEntry(first.turn, index + 1L, 20, event), 20)
        }
        val image = ModelAttachment("old-image", "image/jpeg", setOf("photo:old"))
        val stored = StoredConversation("same", "多轮", 20, listOf(
            StoredTurn(first, "查看地图并写入", ReasoningEffort(), previous, RunCheckpoint(first, interrupted, null),
                journal, emptyList(), listOf(image), memorySnapshotId = "old-memory"),
            StoredTurn(second, "更改目的地", ReasoningEffort(), previous,
                RunCheckpoint(second, AgentTurnState.Delivered(DeliveryOutcome.Completed, emptyList()), null),
                emptyList(), emptyList()),
        ))
        try {
            val history = runtime.textHistory(stored.toTranscript(), disclosure)
            assertEquals(2, history.size)
            assertTrue(history.none { it.essential })
            val messages = history.flatMap { it.messages }
            val input = messages[0] as ModelMessage.User
            assertEquals("查看地图并写入\n[此轮附带 1 张图片]", input.text)
            assertTrue(input.attachments.isEmpty())
            val answer = (messages[1] as ModelMessage.Assistant).text.orEmpty()
            assertTrue(answer.contains("已打开地图并创建文件。"))
            assertTrue(answer.contains("workspace.write(index.html: 已写入)"))
            assertTrue(answer.contains("cua.tap(失败：横坐标超出范围)"))
            assertTrue(answer.contains("本轮暂停：应用进程中断"))
            assertEquals("更改目的地", (messages[2] as ModelMessage.User).text)
            assertEquals("[本轮无助手正文]", (messages[3] as ModelMessage.Assistant).text)
            assertTrue(disclosure.revalidateSources(messages.flatMap { it.sourceRefs }.toSet()))
            assertFalse(disclosure.canRequestExternalDisclosure(messages[1].sourceRefs))
        } finally {
            runtime.close()
        }
    }

    @Test
    fun privateModelSelectionIsRamOnlyAndAStaleSelectionCannotFollowAnUpdatedProfile() = runBlocking {
        val ordinary = ConversationRuntime(temporary = false, parent = this)
        val temporary = ConversationRuntime(temporary = true, parent = this)
        val credentials = ModelCredentialProvider { null }
        val official = (ModelProfileDraft().validated(profileId = "official") as ModelDraftValidation.Valid).profile
        val compatible = (ModelProfileDraft(ModelProvider.CompatibleChat, "gateway", apiBase = "https://gateway.example/v1",
            window = "16384", output = "4096").validated(profileId = "compat") as ModelDraftValidation.Valid).profile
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
    fun privateProfileReadFailureClearsTheModelAndAnotherSettingsChangeRestoresIt() = runBlocking {
        val runtime = ConversationRuntime(temporary = true, parent = this)
        val changes = MutableStateFlow(0)
        val row = (ModelProfileDraft().validated(profileId = "test") as ModelDraftValidation.Valid).profile
        val connection = requireNotNull(row.toConnection(ModelCredentialProvider { null }))
        try {
            runtime.followModels(changes) { generation ->
                if (generation == 1) throw java.io.IOException("private file details")
                listOf(ConfiguredConversationModel(row.title, true, connection))
            }
            withTimeout(2_000) { runtime.state.first { it.model != null } }
            changes.value = 1
            val failed = withTimeout(2_000) { runtime.state.first { it.modelError != null } }
            assertNull(failed.model)
            assertTrue(failed.modelChoices.isEmpty())
            assertEquals(R.string.chat_model_read, failed.modelError)
            assertNull(failed.historyError)
            changes.value = 2
            val recovered = withTimeout(2_000) { runtime.state.first { it.model != null && it.modelError == null } }
            assertEquals(row.profileId, recovered.model?.profile?.profileId)
        } finally {
            runtime.close()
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
            val history = view.history.single()
            assertEquals(id, history.conversationId)
            assertEquals("检查工作区", history.title)
            assertTrue(history.lastActiveAt > 0)
            assertEquals(conversation.lastActiveAt, history.lastActiveAt)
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
