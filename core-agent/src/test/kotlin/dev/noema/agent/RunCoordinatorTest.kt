package dev.noema.agent

import dev.noema.skills.CalendarOperation
import dev.noema.skills.CalendarOutcome
import dev.noema.skills.CardEnvelope
import dev.noema.skills.ExecutionGrantRef
import dev.noema.skills.ModelResult
import dev.noema.skills.SessionScope
import dev.noema.skills.SkillFailureCode
import dev.noema.skills.SkillKey
import dev.noema.skills.SkillResult
import dev.noema.skills.SkillUiPayload
import dev.noema.skills.ToolEffectState
import dev.noema.skills.TurnRef
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.URI

class RunCoordinatorTest {
    @Test fun queuedSteeringReachesNextModelRequestWithoutApprovingOrDispatchingStaleCalls() = runBlocking {
        val reading = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        val fixture = Fixture { req ->
            if (req.messages.size == 1) flow {
                emit(LlmStreamEvent.TextDelta("first"))
                reading.complete(Unit)
                proceed.await()
                emit(LlmStreamEvent.Completed(listOf(call)))
            } else {
                assertEquals("只需要说明", (req.messages.last() as ModelMessage.User).text)
                flowOf(LlmStreamEvent.Completed(emptyList()))
            }
        }
        val run = fixture.coordinator(this)
        val work = requireNotNull(run.start(input))
        reading.await()
        assertTrue(run.steer("只需要说明"))
        proceed.complete(Unit)
        work.join()
        assertEquals(0, fixture.dispatchCount)
        assertFalse(run.steer("late"))
        assertTrue(fixture.journal.entries.any { it.event == AgentEvent.UserSteering("只需要说明", 5) })
        val stale = fixture.journal.entries.mapNotNull { it.event as? AgentEvent.ToolFailed }.single()
        assertEquals(call.callId, stale.callId)
        assertEquals(ToolEffectState.NotDispatched, stale.failure.effectState)
    }

    private val scope = SessionScope.Persistent(TurnRef("chat", "turn", "run"))
    private val profile = ModelProfile("profile", "1", "model", URI("https://example.org/v1/chat/completions"), LlmProtocol.OpenAiChat)
    private val tool = ProviderTool("noema_t0001", SkillKey("calendar.query", "1", "b".repeat(64)), "Query", JsonObject(emptyMap()), setOf("schema"))
    private val call = ProviderCall("call", tool.wireName, JsonObject(emptyMap()), setOf("input"))
    private val input = ModelMessage.User("Read the schedule", setOf("input"))

    @Test
    fun exceptionStagesProduceSafeDiagnosticsWithoutProviderOrSourceText() = runBlocking {
        val secret = "sk-private-credential and confidential attachment text"
        val decode = Fixture { flow { throw IllegalArgumentException(secret) } }
        val network = Fixture { flow { throw IOException(secret) } }
        val encode = Fixture { error("must not send") }.apply {
            prepareModel = { _, _ -> throw IllegalArgumentException(secret) }
        }
        val source = Fixture { error("must not send") }.apply {
            val realPreparer = ModelTurnPreparer(
                ModelCapabilities(profile, 8192, 2048, false), ModelRequestEncoder(),
                ModelDestinationPolicy(setOf(profile)), LocalPermissionEngine(PermissionFactsProvider { error("must not issue a grant") }),
                "fixture", revalidateSources = { throw SecurityException(secret) },
            )
            prepareModel = { prompt, approval -> realPreparer.prepare(prompt, approval) }
        }
        val cases = listOf(Triple(decode, "STREAM-DECODE", RunFailure.Protocol),
            Triple(network, "STREAM-NETWORK", RunFailure.Provider),
            Triple(encode, "REQUEST-ENCODE", RunFailure.Protocol),
            Triple(source, "SOURCE-CHECK", RunFailure.Verification))
        for ((fixture, code, reason) in cases) {
            val run = fixture.coordinator(this)
            requireNotNull(run.start(input)).join()
            val failure = run.status.value.state as AgentTurnState.Failed
            assertEquals(reason, failure.reason)
            assertTrue(failure.safeMessage, failure.safeMessage.startsWith("[$code]"))
            assertFalse(fixture.journal.entries.toString().contains(secret))
            assertEquals(0, fixture.dispatchCount)
        }
    }

    @Test
    fun ledgerFailureNeverRetriesAnAmbiguousAppendAndPreservesTheLastConfirmedWatermark() = runBlocking {
        val fixture = Fixture { flowOf(LlmStreamEvent.Completed(listOf(call))) }
        var appendFailures = 0
        fixture.journal.beforeAppend = { update ->
            if (update.events.any { it.event is AgentEvent.EffectRecorded }) {
                appendFailures++
                throw IOException("private receipt contents")
            }
            check(appendFailures == 0) { "Must not write after an unverified append" }
        }
        val run = fixture.coordinator(this)
        requireNotNull(run.start(input)).join()
        assertEquals(1, fixture.dispatchCount)
        assertEquals(1, appendFailures)
        assertEquals(fixture.journal.entries.size.toLong(), run.status.value.lastSeq)
        assertEquals(AgentTurnState.Paused(PauseReason.EffectUnknown, ResumeStage.Executing, null), run.status.value.state)
        assertTrue(run.status.value.journalFailure.orEmpty().startsWith("[LEDGER-WRITE]"))
        assertFalse(fixture.journal.entries.toString().contains("private receipt contents"))
    }

    @Test
    fun appendCancelledAfterDurableWriteDoesNotAttemptACancellationAppend() = runBlocking {
        val fixture = Fixture { flowOf(LlmStreamEvent.Completed(listOf(call))) }
        var lastConfirmation = 0L
        var writes = 0
        fixture.journal.beforeAppend = { update ->
            writes++
            check(lastConfirmation == 0L) { "Append attempted after local write returned no confirmation" }
            if (update.events.any { it.event is AgentEvent.EffectRecorded }) lastConfirmation = update.expectedLastSeq
        }
        fixture.journal.afterAppend = { update ->
            if (update.events.any { it.event is AgentEvent.EffectRecorded }) throw CancellationException("private log data")
        }
        val run = fixture.coordinator(this)
        val job = requireNotNull(run.start(input))
        job.join()
        assertFalse(job.isCancelled)
        assertEquals(5, writes)
        assertEquals(lastConfirmation, run.status.value.lastSeq)
        assertTrue(run.status.value.journalFailure.orEmpty().startsWith("[LEDGER-WRITE]"))
        assertEquals(AgentTurnState.Paused(PauseReason.EffectUnknown, ResumeStage.Executing, null), run.status.value.state)
        assertTrue(fixture.journal.entries.any { it.event is AgentEvent.EffectRecorded })
        assertFalse(fixture.journal.entries.toString().contains("private log data"))
    }

    @Test
    fun textIsBatchedOnTheTimerAndPhaseBoundaries() = runBlocking {
        val checkpoint = CompletableDeferred<Unit>()
        var textWrites = 0
        var firstTokenAt = 0L
        val fixture = Fixture { flow {
            firstTokenAt = System.nanoTime()
            repeat(200) { emit(LlmStreamEvent.TextDelta("a")) }
            checkpoint.await()
            emit(LlmStreamEvent.TextDelta("b"))
            emit(LlmStreamEvent.PublicSummary("summary"))
            emit(LlmStreamEvent.TextDelta("c"))
            emit(LlmStreamEvent.Completed(emptyList()))
        } }
        fixture.journal.afterAppend = { update ->
            if (update.events.any { it.event is AgentEvent.AssistantText }) {
                if (++textWrites == 1) assertTrue(System.nanoTime() - firstTokenAt >= 450_000_000L)
                checkpoint.complete(Unit)
            }
        }
        val run = fixture.coordinator(this)
        withTimeout(5_000) { requireNotNull(run.start(input)).join() }
        val visible = fixture.journal.entries.map { it.event }.filter { it is AgentEvent.AssistantText || it is AgentEvent.PublicSummary }
        assertEquals(listOf(AgentEvent.AssistantText("a".repeat(200)), AgentEvent.AssistantText("b"),
            AgentEvent.PublicSummary("summary"), AgentEvent.AssistantText("c")), visible)
        assertEquals(3, textWrites)
    }

    @Test
    fun continuousStreamMayOutliveItsIndividualReadDeadline() = runBlocking {
        val fixture = Fixture { flow {
            repeat(8) {
                kotlinx.coroutines.delay(25)
                emit(LlmStreamEvent.TextDelta("x"))
            }
            emit(LlmStreamEvent.Completed(emptyList()))
        } }
        val run = fixture.coordinator(this, firstByte = 100, idleRead = 100)
        requireNotNull(run.start(input)).join()
        assertEquals(AgentTurnState.Delivered(DeliveryOutcome.Completed, emptyList()), run.status.value.state)
        assertEquals(1, fixture.requestCount)
    }

    @Test
    fun textTurnPublishesOnlyJournaledPhases() = runBlocking {
        val fixture = Fixture { flowOf(LlmStreamEvent.TextDelta("Answer"), LlmStreamEvent.Completed(emptyList())) }
        val coordinator = fixture.coordinator(this)

        requireNotNull(coordinator.start(input)).join()

        assertEquals(AgentTurnState.Delivered(DeliveryOutcome.Completed, emptyList()), coordinator.status.value.state)
        assertEquals(fixture.journal.entries.size.toLong(), coordinator.status.value.lastSeq)
        assertEquals(listOf(1L, 2L, 3L, 4L, 5L), fixture.journal.entries.map { it.seq })
        assertEquals(listOf("Input", "Reasoning", "Executing", "Delivered"), fixture.journal.entries.mapNotNull {
            (it.event as? AgentEvent.StateChanged)?.state?.javaClass?.simpleName
        })
        assertEquals(AgentEvent.AssistantText("Answer"), fixture.journal.entries[2].event)
    }

    @Test
    fun proxyAuthenticationAndTlsFailuresSurfaceDiagnosticsWithoutModelRetries() = runBlocking {
        val cases = listOf(StreamFailure.ProxyAuthentication to HttpsConnectionFailure.ProxyAuthentication,
            StreamFailure.Tls to HttpsConnectionFailure.Tls)
        for ((reason, diagnostic) in cases) {
            val fixture = Fixture { flowOf(LlmStreamEvent.Failed(reason)) }
            val coordinator = fixture.coordinator(this)
            requireNotNull(coordinator.start(input)).join()
            assertEquals(1, fixture.requestCount)
            assertEquals(AgentTurnState.Failed(RunFailure.Provider, diagnostic.userMessage), coordinator.status.value.state)
        }
    }

    @Test
    fun aProviderFailureWithoutHttpMetadataStillUsesClearChineseGuidance() = runBlocking {
        val fixture = Fixture { flowOf(LlmStreamEvent.Failed(StreamFailure.Provider)) }
        val coordinator = fixture.coordinator(this)
        requireNotNull(coordinator.start(input)).join()
        assertEquals(AgentTurnState.Failed(RunFailure.Provider, "模型服务未完成请求，请检查模型配置后重试"),
            coordinator.status.value.state)
    }

    @Test
    fun rejectedApiKeyShowsTheProviderStatusWhileMissingLocalCredentialRemainsPaused() = runBlocking {
        val http = ModelHttpFailure(401, "invalid_api_key", null, null, false, null, false)
        val rejected = Fixture { flowOf(LlmStreamEvent.Failed(StreamFailure.Authentication, http = http)) }
        val failed = rejected.coordinator(this)
        requireNotNull(failed.start(input)).join()
        assertEquals(AgentTurnState.Failed(RunFailure.Provider, "API Key 无效、已过期或无权访问该模型（HTTP 401）"),
            failed.status.value.state)
        assertEquals(1, rejected.requestCount)

        val unavailable = Fixture { flowOf(LlmStreamEvent.Failed(StreamFailure.Authentication)) }
        val paused = unavailable.coordinator(this)
        requireNotNull(paused.start(input)).join()
        assertEquals(PauseReason.MissingCredential, (paused.status.value.state as AgentTurnState.Paused).reason)
    }

    @Test
    fun sealedCallsUseOnlyFrozenAliasesAndNeverReplayAnAlreadyDispatchedCall() = runBlocking {
        val fixture = Fixture { flowOf(LlmStreamEvent.Completed(listOf(call))) }
        val coordinator = fixture.coordinator(this)

        requireNotNull(coordinator.start(input)).join()

        assertEquals(1, fixture.dispatchCount)
        assertEquals(2, fixture.requestCount)
        assertEquals(RunFailure.Protocol, (coordinator.status.value.state as AgentTurnState.Failed).reason)
        assertEquals(1, fixture.journal.entries.count { it.event is AgentEvent.CardUpsert })
    }

    @Test
    fun unknownAliasAndUnsealedStreamNeverReachTheToolResolver() = runBlocking {
        val responses = listOf(flowOf(LlmStreamEvent.Completed(listOf(call.copy(wireName = "unlisted")))),
            flowOf(LlmStreamEvent.TextDelta("partial")))
        for (response in responses) {
            val fixture = Fixture { response }
            val run = fixture.coordinator(this)
            requireNotNull(run.start(input)).join()
            assertEquals(0, fixture.resolveCount)
            assertEquals(0, fixture.dispatchCount)
            assertEquals(RunFailure.Protocol, (run.status.value.state as AgentTurnState.Failed).reason)
        }
    }

    @Test
    fun aSealedToolResponseCompletesTheFlowNormallyAndRetainsContinuation() = runBlocking {
        val completion = CompletableDeferred<Throwable?>()
        val continuation = ContinuationRef(profile, scope, "session", "opaque", setOf("input"))
        val fixture = Fixture { request ->
            if (request.messages.size == 1) {
                flowOf(LlmStreamEvent.Completed(listOf(call), continuation)).onCompletion { completion.complete(it) }
            } else flow {
                assertEquals(null, completion.await())
                assertEquals(continuation, request.continuationRef)
                emit(LlmStreamEvent.Completed(emptyList()))
            }
        }
        val run = fixture.coordinator(this)

        requireNotNull(run.start(input)).join()

        assertEquals(1, fixture.dispatchCount)
        assertEquals(2, fixture.requestCount)
        assertTrue(run.status.value.state is AgentTurnState.Delivered)
    }

    @Test
    fun deepSeekThinkingPausesBeforeToolDispatchWhenTheSealedResponseHasNoContinuation() = runBlocking {
        val deepSeek = profile.copy(endpoint = URI("https://api.deepseek.com/chat/completions"), protocol = LlmProtocol.DeepSeekChat)
        val fixture = Fixture(deepSeek, EffectiveReasoning.DeepSeekThinking(true, "high")) {
            flowOf(LlmStreamEvent.Completed(listOf(call)))
        }
        val run = fixture.coordinator(this)

        requireNotNull(run.start(input)).join()

        assertEquals(AgentTurnState.Paused(PauseReason.ModelContinuationUnavailable, ResumeStage.Reasoning, null), run.status.value.state)
        assertEquals(1, fixture.requestCount)
        assertEquals(0, fixture.resolveCount)
        assertEquals(0, fixture.dispatchCount)
    }

    @Test
    fun eventsAfterASealedResponsePreventToolDispatch() = runBlocking {
        val fixture = Fixture { flowOf(LlmStreamEvent.Completed(listOf(call)), LlmStreamEvent.TextDelta("too late")) }
        val run = fixture.coordinator(this)

        requireNotNull(run.start(input)).join()

        assertEquals(0, fixture.dispatchCount)
        assertEquals(RunFailure.Protocol, (run.status.value.state as AgentTurnState.Failed).reason)
    }

    @Test
    fun rejectsAChangedTargetAtTheExecutionBoundaryEvenAfterLocalApproval() = runBlocking {
        val fixture = Fixture { request ->
            if (request.messages.size == 1) flowOf(LlmStreamEvent.Completed(listOf(call)))
            else flowOf(LlmStreamEvent.Completed(emptyList()))
        }
        fixture.decide = { request, proof ->
            when (proof) {
                null -> PermissionDecision.Ask(ApprovalChallenge("approval", request, "Review selected calendar", 30_000L))
                "approval" -> if (fixture.permissionCount == 2) grant(request)
                else PermissionDecision.Deny(DenyReason.Stale, "Target changed")
                else -> error("Wrong proof")
            }
        }
        val coordinator = fixture.coordinator(this)
        val job = requireNotNull(coordinator.start(input))
        withTimeout(5_000) { coordinator.status.first { it.state is AgentTurnState.AwaitingApproval } }

        assertFalse(coordinator.resolveLocalApproval("another", true))
        assertTrue(coordinator.resolveLocalApproval("approval", true))
        assertFalse(coordinator.resolveLocalApproval("approval", true))
        job.join()

        assertEquals(3, fixture.permissionCount)
        assertEquals(0, fixture.dispatchCount)
        assertEquals(2, fixture.requestCount)
        assertTrue(fixture.journal.entries.any { (it.event as? AgentEvent.ToolFailed)?.failure?.code == SkillFailureCode.Denied })
    }

    @Test
    fun modelPreparationPauseIsPreservedWhenTheRequestIsRebuiltAfterApproval() = runBlocking {
        val fixture = Fixture { error("Paused preparation must never reach the network") }
        fixture.prepareModel = { prompt, approvalId ->
            if (approvalId == null) {
                val request = modelEgressPermission(scope, profile, "request-1", setOf("input"), "a".repeat(64), prompt.epoch)
                ModelPreparation.Ask(ApprovalChallenge("model-approval", request, "Review request", 30_000L))
            } else ModelPreparation.Pause(PauseReason.Budget)
        }
        val coordinator = fixture.coordinator(this)
        val job = requireNotNull(coordinator.start(input))
        withTimeout(5_000) { coordinator.status.first { it.state is AgentTurnState.AwaitingApproval } }

        assertTrue(coordinator.resolveLocalApproval("model-approval", true))
        job.join()

        val paused = AgentTurnState.Paused(PauseReason.Budget, ResumeStage.Reasoning, null)
        assertEquals(paused, coordinator.status.value.state)
        assertEquals(paused, fixture.journal.checkpoint(scope)?.state)
        assertEquals(0, fixture.requestCount)
    }

    @Test
    fun stopClosesProviderFlowAndInvalidatesEpochBeforeReturning() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val exited = CompletableDeferred<Unit>()
        val fixture = Fixture {
            flow {
                entered.complete(Unit)
                try { awaitCancellation() } finally { exited.complete(Unit) }
            }
        }
        val coordinator = fixture.coordinator(this)
        val job = requireNotNull(coordinator.start(input))
        withTimeout(5_000) { entered.await() }

        assertTrue(coordinator.stop(CancelReason.EmergencyStop))
        assertEquals(1L, coordinator.epoch)
        withTimeout(5_000) { exited.await() }
        job.join()

        assertEquals(AgentTurnState.Cancelled(CancelReason.EmergencyStop, emptyList()), coordinator.status.value.state)
        assertFalse(coordinator.stop(CancelReason.User))
        assertEquals(null, coordinator.start(input))
    }

    @Test
    fun backgroundRestrictionClosesProviderAndPersistsTheLastSafeStage() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val exited = CompletableDeferred<Unit>()
        val fixture = Fixture {
            flow {
                entered.complete(Unit)
                try { awaitCancellation() } finally { exited.complete(Unit) }
            }
        }
        val coordinator = fixture.coordinator(this)
        assertFalse(coordinator.pauseForBackground())
        val job = requireNotNull(coordinator.start(input))
        withTimeout(5_000) { entered.await() }

        assertTrue(coordinator.pauseForBackground())
        assertFalse(coordinator.isActive)
        assertEquals(1L, coordinator.epoch)
        assertEquals(1, fixture.invalidations)
        assertFalse(coordinator.stop(CancelReason.User))
        withTimeout(5_000) { exited.await() }
        job.join()

        val paused = AgentTurnState.Paused(PauseReason.BackgroundRestricted, ResumeStage.Reasoning, null)
        assertEquals(paused, coordinator.status.value.state)
        assertEquals(paused, fixture.journal.checkpoint(scope)?.state)
        assertEquals(0, fixture.dispatchCount)
        assertEquals(1, fixture.requestCount)
    }

    @Test
    fun backgroundRestrictionRevokesAPendingApprovalBeforeReturning() = runBlocking {
        val fixture = Fixture { flowOf(LlmStreamEvent.Completed(listOf(call))) }
        fixture.decide = { request, _ ->
            PermissionDecision.Ask(ApprovalChallenge("approval", request, "Review selected calendar", 30_000L))
        }
        val coordinator = fixture.coordinator(this)
        val job = requireNotNull(coordinator.start(input))
        withTimeout(5_000) { coordinator.status.first { it.state is AgentTurnState.AwaitingApproval } }

        assertTrue(coordinator.pauseForBackground())
        assertFalse(coordinator.resolveLocalApproval("approval", true))
        job.join()

        assertEquals(AgentTurnState.Paused(PauseReason.BackgroundRestricted, ResumeStage.Tooling, null),
            fixture.journal.checkpoint(scope)?.state)
        assertEquals(0, fixture.dispatchCount)
        assertEquals(1, fixture.requestCount)
    }

    @Test
    fun backgroundRestrictionPreservesAnUnverifiedInFlightTool() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val fixture = Fixture { flowOf(LlmStreamEvent.Completed(listOf(call))) }
        fixture.performTool = { entered.complete(Unit); awaitCancellation() }
        val coordinator = fixture.coordinator(this)
        val job = requireNotNull(coordinator.start(input))
        withTimeout(5_000) { entered.await() }

        assertTrue(coordinator.pauseForBackground())
        job.join()

        assertEquals(AgentTurnState.Paused(PauseReason.EffectUnknown, ResumeStage.Executing, null),
            fixture.journal.checkpoint(scope)?.state)
        assertTrue(fixture.journal.entries.any {
            (it.event as? AgentEvent.ToolFailed)?.failure?.effectState == ToolEffectState.EffectUnknown
        })
        assertEquals(1, fixture.dispatchCount)
        assertEquals(1, fixture.requestCount)
    }

    @Test
    fun completedUnknownReceiptWinsARaceWithBackgroundRestriction() = runBlocking {
        val fixture = Fixture { flowOf(LlmStreamEvent.Completed(listOf(call))) }
        val coordinator = fixture.coordinator(this)
        fixture.performTool = {
            assertTrue(coordinator.pauseForBackground())
            SkillResult.Failure(SkillFailureCode.EffectUnknown, "Unknown", ToolEffectState.EffectUnknown,
                receiptRef = "unknown-receipt")
        }

        requireNotNull(coordinator.start(input)).join()

        assertEquals(AgentTurnState.Paused(PauseReason.EffectUnknown, ResumeStage.Executing, "unknown-receipt"),
            fixture.journal.checkpoint(scope)?.state)
        assertTrue(fixture.journal.entries.any { it.event == AgentEvent.EffectRecorded("call", "unknown-receipt") })
        assertEquals(1, fixture.dispatchCount)
        assertEquals(1, fixture.requestCount)
    }

    @Test
    fun unknownEffectPausesWithoutAnotherModelCallOrDispatch() = runBlocking {
        val fixture = Fixture { flowOf(LlmStreamEvent.Completed(listOf(call))) }
        fixture.result = SkillResult.Failure(SkillFailureCode.EffectUnknown, "Unknown", ToolEffectState.EffectUnknown,
            receiptRef = "unknown-receipt")
        val coordinator = fixture.coordinator(this)

        requireNotNull(coordinator.start(input)).join()

        assertEquals(1, fixture.dispatchCount)
        assertEquals(1, fixture.requestCount)
        assertEquals(PauseReason.EffectUnknown, (coordinator.status.value.state as AgentTurnState.Paused).reason)
        assertTrue(fixture.journal.entries.any { it.event == AgentEvent.EffectRecorded("call", "unknown-receipt") })
    }

    @Test
    fun cancellingAnInFlightToolFromItsTransportLeavesAnUnknownEffect() = runBlocking {
        val fixture = Fixture { flowOf(LlmStreamEvent.Completed(listOf(call))) }
        fixture.performTool = { throw kotlinx.coroutines.CancellationException("Transport detached") }
        val coordinator = fixture.coordinator(this)

        requireNotNull(coordinator.start(input)).join()

        assertEquals(1, fixture.dispatchCount)
        assertEquals(1, fixture.requestCount)
        assertEquals(AgentTurnState.Paused(PauseReason.EffectUnknown, ResumeStage.Executing, null), coordinator.status.value.state)
        assertTrue(fixture.journal.entries.any {
            (it.event as? AgentEvent.ToolFailed)?.failure?.effectState == ToolEffectState.EffectUnknown
        })
    }

    @Test
    fun stopsNonEmptyDeliveryWithAnUnknownEffectCheckpoint() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val fixture = Fixture { flowOf(LlmStreamEvent.TextDelta("Draft ready"), LlmStreamEvent.Completed(emptyList())) }
        fixture.deliveryIds = listOf("draft-op")
        fixture.finishDelivery = { entered.complete(Unit); awaitCancellation() }
        val coordinator = fixture.coordinator(this)
        val job = requireNotNull(coordinator.start(input))
        withTimeout(5_000) { entered.await() }

        assertTrue(coordinator.stop(CancelReason.User))
        job.join()

        assertEquals(AgentTurnState.Paused(PauseReason.EffectUnknown, ResumeStage.Executing, null), coordinator.status.value.state)
        assertTrue(fixture.journal.entries.any { it.event == AgentEvent.StateChanged(
            AgentTurnState.Executing(ExecutionStep.Delivery(listOf("draft-op")))) })
        assertEquals(1, fixture.requestCount)
    }

    @Test
    fun mismatchedCanonicalToolArgumentsNeverReachTooling() = runBlocking {
        val fixture = Fixture { request ->
            if (request.messages.size == 1) flowOf(LlmStreamEvent.Completed(listOf(call)))
            else flowOf(LlmStreamEvent.Completed(emptyList()))
        }
        fixture.boundArgsDigest = "c".repeat(64)
        val coordinator = fixture.coordinator(this)

        requireNotNull(coordinator.start(input)).join()

        assertEquals(0, fixture.permissionCount)
        assertEquals(0, fixture.dispatchCount)
        assertFalse(fixture.journal.entries.any { (it.event as? AgentEvent.StateChanged)?.state is AgentTurnState.Tooling })
        assertEquals(tool.key.skillId, fixture.journal.entries.map { it.event }.filterIsInstance<AgentEvent.ToolFailed>().single().skillId)
    }

    @Test
    fun pausesAfterThreeConsecutiveEqualActionsAndObservations() = runBlocking {
        val fixture = Fixture { request ->
            val attempt = request.requestId.substringAfterLast('-').toInt()
            val fields = if (attempt % 2 == 0) listOf("x" to JsonPrimitive(1), "y" to JsonPrimitive(2))
            else listOf("y" to JsonPrimitive(2), "x" to JsonPrimitive(1))
            flowOf(LlmStreamEvent.Completed(listOf(call.copy(callId = "call-$attempt", arguments = JsonObject(fields.toMap())))))
        }
        val run = fixture.coordinator(this)

        requireNotNull(run.start(input)).join()

        assertEquals(3, fixture.dispatchCount)
        assertEquals(3, fixture.requestCount)
        assertEquals(AgentTurnState.Paused(PauseReason.Budget, ResumeStage.Tooling, null), run.status.value.state)
    }

    @Test
    fun changingObservationAllowsTheSameActionToRevisitAnEarlierScreen() = runBlocking {
        val fixture = Fixture { request ->
            val attempt = request.requestId.substringAfterLast('-').toInt()
            val calls = if (attempt < 6) listOf(call.copy(callId = "call-$attempt")) else emptyList()
            flowOf(LlmStreamEvent.Completed(calls))
        }
        fixture.performTool = { current ->
            val baseline = fixture.successFor(current)
            val page = current.callId.substringAfterLast('-').toInt() % 2
            baseline.copy(modelResult = baseline.modelResult.copy(observationFingerprint = "page-$page"))
        }
        val run = fixture.coordinator(this)

        requireNotNull(run.start(input)).join()

        assertEquals(5, fixture.dispatchCount)
        assertEquals(6, fixture.requestCount)
        assertTrue(run.status.value.state is AgentTurnState.Delivered)
    }

    @Test
    fun customIntentIgnoresRotatingSnapshotIdsAndComparesTheProvidedObservation() = runBlocking {
        val fixture = Fixture { request ->
            val attempt = request.requestId.substringAfterLast('-').toInt()
            val args = JsonObject(mapOf("snapshotId" to JsonPrimitive("snapshot-$attempt")))
            flowOf(LlmStreamEvent.Completed(listOf(call.copy(callId = "call-$attempt", arguments = args))))
        }
        fixture.repeatIntent = "same-action-on-target"
        fixture.performTool = { current ->
            val baseline = fixture.successFor(current)
            baseline.copy(modelResult = baseline.modelResult.copy(facts = "snapshot-id:${current.callId}",
                observationFingerprint = "same-content"))
        }
        val run = fixture.coordinator(this)

        requireNotNull(run.start(input)).join()

        assertEquals(3, fixture.dispatchCount)
        assertEquals(AgentTurnState.Paused(PauseReason.Budget, ResumeStage.Tooling, null), run.status.value.state)
    }

    @Test
    fun statusOnlyRepliesForACustomActionDoNotPretendToObserveTheScreen() = runBlocking {
        val fixture = Fixture { request ->
            val attempt = request.requestId.substringAfterLast('-').toInt()
            val calls = if (attempt < 5) listOf(call.copy(callId = "call-$attempt")) else emptyList()
            flowOf(LlmStreamEvent.Completed(calls))
        }
        fixture.repeatIntent = "swipe-on-target"
        fixture.performTool = { current ->
            val baseline = fixture.successFor(current)
            baseline.copy(modelResult = baseline.modelResult.copy(facts = "手势已送达，请重新观察"))
        }
        val run = fixture.coordinator(this)

        requireNotNull(run.start(input)).join()

        assertEquals(4, fixture.dispatchCount)
        assertTrue(run.status.value.state is AgentTurnState.Delivered)
    }

    @Test
    fun followUpsAreModelOnlyAndAppearAfterEveryToolReplyInTheGroup() = runBlocking {
        val second = call.copy(callId = "second")
        val attachment = ModelAttachment("ram-only-image", "image/jpeg", setOf("approved-image-source"))
        val followUp = ModelMessage.User("现场画面", emptySet(), listOf(attachment))
        val fixture = Fixture { request ->
            if (request.messages == listOf(input)) flowOf(LlmStreamEvent.Completed(listOf(call, second)))
            else {
                assertEquals(listOf(
                    ModelMessage.ToolReply(call.callId, "No events", setOf("tool-source")),
                    ModelMessage.ToolReply(second.callId, "No events\n本机提示：连续两次相同调用得到了相同结果。请重新核对目标、参数和已取得的回执。", setOf("tool-source")),
                    followUp,
                ), request.messages.drop(2))
                assertTrue("approved-image-source" in request.requiredSourceRefs)
                flowOf(LlmStreamEvent.Completed(emptyList()))
            }
        }
        fixture.followUp = { callId -> followUp.takeIf { callId == call.callId } }
        fixture.performTool = { current ->
            val baseline = fixture.successFor(current)
            baseline.copy(modelResult = baseline.modelResult.copy(historySummary = "界面\n已更新"))
        }
        val run = fixture.coordinator(this)

        requireNotNull(run.start(input)).join()

        assertEquals(2, fixture.requestCount)
        assertEquals(listOf("界面 已更新", "界面 已更新"), fixture.journal.entries.map { it.event }
            .filterIsInstance<AgentEvent.ToolTiming>().map { it.summary })
        assertFalse(fixture.journal.entries.any { "ram-only-image" in it.event.toString() })
        assertTrue(run.status.value.state is AgentTurnState.Delivered)
    }

    @Test
    fun toolRepliesIncludeOnlyModelSafeFailureDetails() = runBlocking {
        val cases = listOf(
            SkillResult.Failure(SkillFailureCode.InvalidArguments, "请先\n刷新当前页面\u202e", ToolEffectState.NotDispatched,
                modelSafe = true) to "请先 刷新当前页面",
            SkillResult.Failure(SkillFailureCode.Unavailable, "private diagnostic", ToolEffectState.NotDispatched)
                to "工具当前不可用",
        )
        for ((failure, expectedDetail) in cases) {
            val fixture = Fixture { request ->
                if (request.messages == listOf(input)) flowOf(LlmStreamEvent.Completed(listOf(call)))
                else {
                    assertEquals(ModelMessage.ToolReply(call.callId, expectedDetail, emptySet()), request.messages.last())
                    flowOf(LlmStreamEvent.Completed(emptyList()))
                }
            }
            fixture.result = failure
            val run = fixture.coordinator(this)

            requireNotNull(run.start(input)).join()

            assertTrue(run.status.value.state is AgentTurnState.Delivered)
        }
    }

    @Test
    fun thirtiethModelRequestMayFinishTheTurnButTheThirtyFirstCannotStart() = runBlocking {
        for (finishes in listOf(true, false)) {
            val fixture = Fixture { request ->
                val attempt = request.requestId.substringAfterLast('-').toInt()
                val calls = if (finishes && attempt == 30) emptyList() else listOf(call.copy(callId = "call-$attempt",
                    arguments = JsonObject(mapOf("step" to JsonPrimitive(attempt)))))
                flowOf(LlmStreamEvent.Completed(calls))
            }
            val run = fixture.coordinator(this)

            requireNotNull(run.start(input)).join()

            assertEquals(30, fixture.requestCount)
            assertEquals(if (finishes) 29 else 30, fixture.dispatchCount)
            val expected = if (finishes) AgentTurnState.Delivered(DeliveryOutcome.Completed,
                (1..29).map { "receipt-call-$it" }) else AgentTurnState.Paused(PauseReason.Budget, ResumeStage.Reasoning, null)
            assertEquals(expected, run.status.value.state)
        }
    }

    @Test
    fun fortyToolCallsFitTheTurnButAnAdditionalCallIsNeverDispatched() = runBlocking {
        val fixture = Fixture { request ->
            val range = when (request.requestId) {
                "request-1" -> 1..20
                "request-2" -> 21..40
                else -> 41..41
            }
            val calls = range.map { call.copy(callId = "call-$it", arguments = JsonObject(mapOf("step" to JsonPrimitive(it)))) }
            flowOf(LlmStreamEvent.Completed(calls))
        }
        val run = fixture.coordinator(this)

        requireNotNull(run.start(input)).join()

        assertEquals(3, fixture.requestCount)
        assertEquals(40, fixture.resolveCount)
        assertEquals(40, fixture.dispatchCount)
        assertEquals(AgentTurnState.Paused(PauseReason.Budget, ResumeStage.Tooling, null), run.status.value.state)
    }

    private fun grant(request: PermissionRequest): PermissionDecision.Allow = PermissionDecision.Allow(
        ExecutionGrantRef("tool-grant", (request.subject as PermissionSubject.Tool).callId, request.epoch)
    )

    @Test fun independentReadsOverlapThreeAtATimeAndPublishInPlanOrder() = runBlocking {
        for (sameResource in listOf(false, true)) {
            val calls = (1..5).map { call.copy(callId = "read-$it", arguments = JsonObject(mapOf("page" to JsonPrimitive(it)))) }
            val fixture = Fixture { request ->
                flowOf(LlmStreamEvent.Completed(if (request.requestId == "request-1") calls else emptyList()))
            }
            var active = 0
            var peak = 0
            fixture.readResource = { if (sameResource) "shared" else it.callId }
            fixture.performTool = { invocation ->
                active++
                peak = maxOf(peak, active)
                kotlinx.coroutines.delay(if (invocation == calls.first()) 60 else 10)
                active--
                fixture.successFor(invocation)
            }
            requireNotNull(fixture.coordinator(this).start(input)).join()
            assertEquals(if (sameResource) 1 else 3, peak)
            assertEquals(calls.map { it.callId }, fixture.journal.entries.mapNotNull { (it.event as? AgentEvent.EffectRecorded)?.callId })
        }
    }

    @Test fun independentCoordinatorsDoNotSerializeEachOthersResourceLocks() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        fun response(request: LlmRequest) = flowOf(LlmStreamEvent.Completed(if (request.messages.size == 1) listOf(call) else emptyList()))
        val first = Fixture(response = ::response)
        first.performTool = { entered.complete(Unit); release.await(); first.successFor(it) }
        val otherScope = SessionScope.Persistent(TurnRef("another-chat", "another-turn", "another-run"))
        val other = Fixture(scope = otherScope, response = ::response)
        val held = requireNotNull(first.coordinator(this).start(input))
        try {
            withTimeout(2_000) { entered.await() }
            val second = other.coordinator(this)
            withTimeout(2_000) { requireNotNull(second.start(input)).join() }
            assertTrue(second.status.value.state is AgentTurnState.Delivered)
            assertEquals(1, other.dispatchCount)
        } finally { release.complete(Unit); held.join() }
    }

    @Test fun cancelPreservesCompletedSiblingReceiptsBehindABlockedRead() = runBlocking {
        val calls = listOf(call.copy(callId = "slow"), call.copy(callId = "done"))
        val completed = CompletableDeferred<Unit>()
        val fixture = Fixture { flowOf(LlmStreamEvent.Completed(calls)) }
        fixture.readResource = { it.callId }
        fixture.performTool = {
            if (it.callId == "slow") awaitCancellation()
            completed.complete(Unit)
            fixture.successFor(it)
        }
        val run = fixture.coordinator(this)
        val job = requireNotNull(run.start(input))
        withTimeout(2_000) { completed.await() }
        assertTrue(run.stop(CancelReason.User))
        job.join()
        val events = fixture.journal.entries.map { it.event }
        assertEquals(listOf("done"), events.filterIsInstance<AgentEvent.CardUpsert>().map { it.card.callId })
        assertEquals(listOf("slow"), events.filterIsInstance<AgentEvent.ToolFailed>().map { it.callId })
    }

    @Test fun firstTokenAndFollowingBatchReachLiveDisplayBeforeJournalFlush() = runBlocking {
        val next = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val fixture = Fixture { flow {
            emit(LlmStreamEvent.TextDelta("a"))
            next.await()
            emit(LlmStreamEvent.TextDelta("b"))
            finish.await()
            emit(LlmStreamEvent.Completed(emptyList()))
        } }
        val run = fixture.coordinator(this)
        val job = requireNotNull(run.start(input))
        withTimeout(300) { run.streamingAnswer.first { it == "a" } }
        next.complete(Unit)
        withTimeout(300) { run.streamingAnswer.first { it == "ab" } }
        assertFalse(fixture.journal.entries.any { it.event is AgentEvent.AssistantText })
        finish.complete(Unit)
        job.join()
        assertEquals(listOf("ab"), fixture.journal.entries.mapNotNull { (it.event as? AgentEvent.AssistantText)?.delta })
    }

    private inner class Fixture(
        private val requestProfile: ModelProfile = profile,
        private val effectiveReasoning: EffectiveReasoning = EffectiveReasoning.EndpointDefault,
        private val scope: SessionScope.Persistent = this@RunCoordinatorTest.scope,
        private val response: (LlmRequest) -> Flow<LlmStreamEvent>,
    ) {
        val journal = TestJournal()
        var requestCount = 0
        var resolveCount = 0
        var dispatchCount = 0
        var performTool: suspend (ProviderCall) -> SkillResult = { if (result is SkillResult.Success) successFor(it) else result }
        var permissionCount = 0
        var invalidations = 0
        var boundArgsDigest: String? = null
        var repeatIntent: String? = null
        var readResource: (ProviderCall) -> String? = { null }
        var followUp: (String) -> ModelMessage.User? = { null }
        var deliveryIds: List<String> = emptyList()
        var finishDelivery: suspend () -> TurnDelivery = { TurnDelivery.Verified(DeliveryOutcome.Completed, emptyList()) }
        var decide: (PermissionRequest, String?) -> PermissionDecision = { request, _ -> grant(request) }
        var prepareModel: (suspend (TurnPrompt<SessionScope.Persistent>, String?) -> ModelPreparation)? = null
        private val card = SkillUiPayload.CalendarReceipt(CalendarOperation.Query, emptyList(), 0, null, CalendarOutcome.Observed, "receipt")
        var result: SkillResult = SkillResult.Success(ModelResult("No events", listOf("tool-source")),
            listOf(CardEnvelope(1, 0, card.kind, "card", 1, scope.turn.turnId, scope.turn.runId, call.callId, tool.key.skillId, card)), "receipt")

        fun successFor(call: ProviderCall): SkillResult.Success = (result as SkillResult.Success).let { success ->
            success.copy(cards = success.cards.map { it.copy(callId = call.callId) }, receiptRef = "receipt-${call.callId}")
        }

        fun coordinator(parent: kotlinx.coroutines.CoroutineScope, firstByte: Long = 120_000, idleRead: Long = 90_000): RunCoordinator<SessionScope.Persistent> = RunCoordinator(
            scope, parent, journal, object : LlmProviderClient {
                override val protocol = requestProfile.protocol
                override fun stream(request: LlmRequest): Flow<LlmStreamEvent> {
                    requestCount++
                    return response(request)
                }
            }, object : RunPermissionBoundary {
                override suspend fun evaluate(request: PermissionRequest, approvalId: String?): PermissionDecision {
                    permissionCount++
                    return decide(request, approvalId)
                }

                override fun approveFromTrustedUi(approvalId: String, scope: SessionScope, epoch: Long) = true
                override fun denyFromTrustedUi(approvalId: String, scope: SessionScope, epoch: Long) = true
                override fun consumeTool(request: PermissionRequest, grant: ExecutionGrantRef) = true
                override fun invalidateRun(scope: SessionScope) { invalidations++ }
            }, object : TurnDriver<SessionScope.Persistent> {
                override suspend fun prepare(prompt: TurnPrompt<SessionScope.Persistent>, approvalId: String?): ModelPreparation {
                    prepareModel?.let { return it(prompt, approvalId) }
                    val requestId = "request-${prompt.attempt}"
                    val refs = modelSourceRefs(prompt.messages, listOf(tool), prompt.continuation)
                    return ModelPreparation.Ready(LlmRequest(requestId, scope, requestProfile, prompt.effort, effectiveReasoning,
                        2048, prompt.messages, listOf(tool), EgressGrantRef("grant", requestId, requestProfile.endpoint, refs, "a".repeat(64)),
                        "session", prompt.continuation))
                }

                override suspend fun resolve(call: ProviderCall, tool: ProviderTool, scope: SessionScope.Persistent, epoch: Long): ToolPreparation {
                    resolveCount++
                    val request = PermissionRequest(scope, PermissionSubject.Tool(call.callId, tool.key, "Read"),
                        boundArgsDigest ?: canonicalCallArguments(call.arguments).sha256, "calendar:chosen", epoch, PermissionGate.Tool)
                    return ToolPreparation.Valid(request, repeatIntent = repeatIntent, readResource = readResource(call)) {
                        dispatchCount++
                        performTool(call)
                    }
                }

                override fun toolFollowUp(callId: String, result: SkillResult.Success): ModelMessage.User? = followUp(callId)

                override fun deliveryOperationIds(scope: SessionScope.Persistent) = deliveryIds

                override suspend fun deliver(scope: SessionScope.Persistent, operationIds: List<String>, epoch: Long) =
                    finishDelivery()
            }, wallClock = { 0L }, firstByteTimeoutMs = firstByte, idleReadTimeoutMs = idleRead)
    }

    private inner class TestJournal : RunJournal<SessionScope.Persistent> {
        val entries = mutableListOf<JournalEntry>()
        var beforeAppend: (JournalUpdate<SessionScope.Persistent>) -> Unit = {}
        var afterAppend: (JournalUpdate<SessionScope.Persistent>) -> Unit = {}
        private var checkpoint: RunCheckpoint<SessionScope.Persistent>? = null

        override suspend fun append(update: JournalUpdate<SessionScope.Persistent>): AppendResult {
            beforeAppend(update)
            if (update.expectedLastSeq != entries.size.toLong()) return AppendResult.Stale(entries.size.toLong())
            update.events.forEach { entries += JournalEntry(update.scope.turn, entries.size + 1L, 0L, it.event) }
            checkpoint = update.checkpoint
            afterAppend(update)
            return AppendResult.Stored(entries.size.toLong())
        }

        override suspend fun checkpoint(scope: SessionScope.Persistent): RunCheckpoint<SessionScope.Persistent>? = checkpoint

        override fun observe(scope: SessionScope.Persistent, afterSeq: Long): Flow<JournalEntry> = flow {
            entries.filter { it.seq > afterSeq }.forEach { emit(it) }
        }
    }
}
