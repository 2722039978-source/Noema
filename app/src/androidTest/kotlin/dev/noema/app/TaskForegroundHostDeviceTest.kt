package dev.noema.app

import android.app.Activity
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.noema.agent.AgentEvent
import dev.noema.agent.AgentTurnState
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
import dev.noema.agent.PauseReason
import dev.noema.agent.ProviderCall
import dev.noema.agent.ProviderTool
import dev.noema.agent.RunCoordinator
import dev.noema.agent.TurnDriver
import dev.noema.agent.TurnPrompt
import dev.noema.skills.SessionScope
import dev.noema.skills.TurnRef
import dev.noema.storage.RamTurnJournal
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.net.URI
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class TaskForegroundHostDeviceTest {
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as NoemaApplication
    private val profile = ModelProfile("test", "1", "test-model", URI("https://example.org/v1/chat/completions"), LlmProtocol.OpenAiChat)

    @Test fun firstAndSubsequentOrdinaryTurnsStreamInTheVisibleActivity() =
        verifyVisibleRounds(MainActivity::class.java, temporary = false)

    @Test fun firstAndSubsequentPrivateTurnsStreamInTheVisibleActivity() =
        verifyVisibleRounds(TemporaryChatActivity::class.java, temporary = true)

    @Test fun stoppingOneOfTwoConfirmedOperationsKeepsTheOtherHosted() = runBlocking {
        ActivityScenario.launch(MainActivity::class.java).use {
            val host = app.taskForeground
            val first = Job()
            val second = Job()
            try {
                val leases = withContext(Dispatchers.Main) {
                    requireNotNull(host.startConfirmedOperation(first, TaskNoticeStage.Downloading)) to
                        requireNotNull(host.startConfirmedOperation(second, TaskNoticeStage.Downloading))
                }
                withTimeout(5_000) { host.runningLeases.first { it == setOf(leases.first, leases.second) } }
                withContext(Dispatchers.Main) { host.stopFromNotification(leases.first.id) }
                assertTrue(first.isCancelled)
                assertTrue(second.isActive)
                assertEquals(setOf(leases.second), host.runningLeases.value)
                withContext(Dispatchers.Main) { host.stopFromNotification(leases.second.id) }
                assertTrue(second.isCancelled)
                assertTrue(host.runningLeases.value.isEmpty())
            } finally {
                first.cancel()
                second.cancel()
            }
        }
    }

    @Test fun confirmedOperationKeepsItsServiceAcrossRecreationAndCanBeStopped() = runBlocking {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val host = app.taskForeground
            val operation = Job()
            val lease = withContext(Dispatchers.Main) {
                checkNotNull(host.startConfirmedOperation(operation, TaskNoticeStage.Downloading))
            }
            try {
                withTimeout(5_000) { host.runningLeases.first { lease in it } }
                scenario.recreate()
                scenario.moveToState(Lifecycle.State.CREATED)
                assertEquals(setOf(lease), host.runningLeases.value)
                assertTrue(operation.isActive)

                withContext(Dispatchers.Main) { host.stopFromNotification(lease.id) }
                assertTrue(operation.isCancelled)
                assertTrue(host.runningLeases.value.isEmpty())
            } finally {
                withContext(Dispatchers.Main) {
                    operation.cancel()
                    host.finishOperation(lease)
                }
            }
        }
    }

    @Test fun aLateHostUsesResumedAndStartedLifecyclesWhenForegroundServiceIsUnavailable() = runBlocking {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            var serviceAttempts = 0
            // This host intentionally missed both start and resume callbacks from the Activity.
            val lateHost = withContext(Dispatchers.Main) {
                val trackingScope = CoroutineScope(this@runBlocking.coroutineContext + Dispatchers.Main.immediate)
                TaskForegroundHost(app, trackingScope) { _, _ ->
                    serviceAttempts++
                    false
                }
            }
            val runtime = ConversationRuntime(temporary = false, parent = this)
            try {
                repeat(2) {
                    startRound(lateHost, runtime, serviceEligible = true).assertDelivered()
                }
                assertEquals(2, serviceAttempts)
                scenario.moveToState(Lifecycle.State.STARTED)
                startRound(lateHost, runtime, serviceEligible = true).assertDelivered()
                assertEquals(2, serviceAttempts)
            } finally {
                withContext(Dispatchers.Main) {
                    app.unregisterActivityLifecycleCallbacks(lateHost)
                    runtime.close()
                }
            }
        }
    }

    @Test fun leavingTheLastVisibleOwnerWithoutAServicePausesTheRun() = runBlocking {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val runtime = ConversationRuntime(temporary = false, parent = this)
            try {
                val turn = startRound(app.taskForeground, runtime, serviceEligible = false)
                withTimeout(5_000L) { turn.streaming.await() }
                scenario.moveToState(Lifecycle.State.CREATED)
                withTimeout(5_000L) { turn.job.join() }
                assertEquals(PauseReason.BackgroundRestricted, (turn.run.status.value.state as AgentTurnState.Paused).reason)
            } finally {
                withContext(Dispatchers.Main) { runtime.close() }
            }
        }
    }

    @Test fun aPersistentInteractiveTurnContinuesWhenMainActivityStopsWithoutAService() = runBlocking {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val runtime = ConversationRuntime(temporary = false, parent = this)
            val ownerScope = CoroutineScope(this@runBlocking.coroutineContext + Dispatchers.Main.immediate)
            var bound: SessionScope.Persistent? = null
            val host = withContext(Dispatchers.Main) {
                TaskForegroundHost(app, ownerScope, ownsInteractiveTurn = { it == bound })
            }
            try {
                val turn = startRound(host, runtime, serviceEligible = false)
                withContext(Dispatchers.Main) { bound = turn.run.scope as SessionScope.Persistent }
                withTimeout(5_000L) { turn.streaming.await() }
                scenario.moveToState(Lifecycle.State.CREATED)
                assertTrue(turn.run.isActive)
                turn.assertDelivered()
            } finally {
                withContext(Dispatchers.Main) {
                    app.unregisterActivityLifecycleCallbacks(host)
                    runtime.close()
                }
            }
        }
    }

    private fun <T : Activity> verifyVisibleRounds(activity: Class<T>, temporary: Boolean) = runBlocking {
        ActivityScenario.launch(activity).use {
            val runtime = ConversationRuntime(temporary = temporary, parent = this)
            try {
                repeat(3) { startRound(app.taskForeground, runtime, serviceEligible = false).assertDelivered() }
            } finally {
                withContext(Dispatchers.Main) { runtime.close() }
            }
        }
    }

    private suspend fun startRound(
        host: TaskForegroundHost,
        runtime: ConversationRuntime,
        serviceEligible: Boolean,
    ): ActiveRound {
        val parent = CoroutineScope(currentCoroutineContext() + Dispatchers.Main.immediate)
        return withContext(Dispatchers.Main) { startOnMain(host, runtime, serviceEligible, parent) }
    }

    private fun startOnMain(
        host: TaskForegroundHost,
        runtime: ConversationRuntime,
        serviceEligible: Boolean,
        parent: CoroutineScope,
    ): ActiveRound {
        val ref = TurnRef("conversation", UUID.randomUUID().toString(), UUID.randomUUID().toString())
        val owner: SessionScope = if (runtime.temporary) SessionScope.Ephemeral(ref) else SessionScope.Persistent(ref)
        val streaming = CompletableDeferred<Unit>()
        val finishResponse = CompletableDeferred<Unit>()
        val run = RunCoordinator(owner, parent, RamTurnJournal(owner), object : LlmProviderClient {
            override val protocol = profile.protocol
            override fun stream(request: LlmRequest) = flow {
                emit(LlmStreamEvent.TextDelta("前半句"))
                streaming.complete(Unit)
                finishResponse.await()
                emit(LlmStreamEvent.TextDelta("后半句"))
                emit(LlmStreamEvent.Completed(emptyList()))
            }
        }, LocalPermissionEngine({ null }), object : TurnDriver<SessionScope> {
            override suspend fun prepare(prompt: TurnPrompt<SessionScope>, approvalId: String?): ModelPreparation {
                val sources = prompt.messages.flatMap { it.sourceRefs }.toSet()
                val grant = EgressGrantRef("grant", "request", profile.endpoint, sources, "a".repeat(64))
                return ModelPreparation.Ready(LlmRequest("request", owner, profile, prompt.effort,
                    EffectiveReasoning.EndpointDefault, 2048, prompt.messages, emptyList(), grant, "session", null))
            }

            override suspend fun resolve(call: ProviderCall, tool: ProviderTool, scope: SessionScope, epoch: Long) =
                error("A text round does not call tools")
        })
        // The round outlives this main-thread setup so the test can drive Activity transitions.
        val job = requireNotNull(run.start(ModelMessage.User("你好", setOf("user:input"))))
        host.track(owner, run, runtime, profile, fromVisibleInput = serviceEligible)
        return ActiveRound(run, job, streaming, finishResponse)
    }

    private data class ActiveRound(
        val run: RunCoordinator<SessionScope>,
        val job: Job,
        val streaming: CompletableDeferred<Unit>,
        val finishResponse: CompletableDeferred<Unit>,
    ) {
        suspend fun assertDelivered() {
            finishResponse.complete(Unit)
            withTimeout(5_000L) { job.join() }
            assertTrue(run.status.value.state.toString(), run.status.value.state is AgentTurnState.Delivered)
            val chunks = withTimeout(5_000L) {
                run.events().take(run.status.value.lastSeq.toInt()).map { it.event }
                    .filterIsInstance<AgentEvent.AssistantText>().toList()
            }
            assertEquals("前半句后半句", chunks.joinToString("") { it.delta })
        }
    }
}
