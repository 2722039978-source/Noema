package dev.noema.app

import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.noema.agent.*
import dev.noema.skills.SessionScope
import dev.noema.skills.TurnRef
import dev.noema.storage.RamTurnJournal
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.net.URI
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class LinuxApprovalLeaseDeviceTest {
    @Test fun pendingLocalConfirmationKeepsOnlyTheOwnersLinuxLeaseUntilGraceExpires() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as NoemaApplication
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val host = app.taskForeground
            val owner = SessionScope.Persistent(TurnRef("fixture", UUID.randomUUID().toString(), UUID.randomUUID().toString()))
            val linux = LinuxOperations({ false }, { host.runningLeases.value })
            val profile = ModelProfile("fixture", "1", "fixture", URI("https://api.openai.com/v1/responses"), LlmProtocol.OpenAiResponses)
            val gate = LocalPermissionEngine(PermissionFactsProvider { PermissionFacts(it.epoch, requiresConfirmation = true) })
            val presentApproval = CompletableDeferred<Unit>()
            val parent = CoroutineScope(coroutineContext + Dispatchers.Main.immediate)
            val driver = object : TurnDriver<SessionScope.Persistent> {
                override suspend fun prepare(prompt: TurnPrompt<SessionScope.Persistent>, approvalId: String?): ModelPreparation {
                    presentApproval.await()
                    val request = modelEgressPermission(owner, profile, "request", setOf("source"), "a".repeat(64), prompt.epoch)
                    return ModelPreparation.Ask((gate.evaluate(request) as PermissionDecision.Ask).challenge)
                }
                override suspend fun resolve(call: ProviderCall, tool: ProviderTool, scope: SessionScope.Persistent, epoch: Long) =
                    error("No tool is approved in this test")
            }
            val provider = object : LlmProviderClient {
                override val protocol = profile.protocol
                override fun stream(request: LlmRequest) = error("Model request dispatched without confirmation")
            }
            val run = RunCoordinator(owner, parent, RamTurnJournal(owner), provider, gate, driver)
            val runtime = ConversationRuntime(temporary = false, parent = parent)
            try {
                withContext(Dispatchers.Main) {
                    requireNotNull(run.start(ModelMessage.User("Review", setOf("source"))))
                    host.track(owner, run, runtime, profile, fromVisibleInput = true)
                }
                val lease = withTimeout(8_000) { host.runningLeases.first { all -> all.any { it.owner == owner } }.single { it.owner == owner } }
                val operation = launch(start = CoroutineStart.UNDISPATCHED) {
                    linux.track({ linux.allows(owner) }) { awaitCancellation() }
                }
                try {
                    presentApproval.complete(Unit)
                    withTimeout(5_000) { host.allNotices.first { all -> all.any { it.leaseId == lease.id && it.stage == TaskNoticeStage.AwaitingApproval } } }
                    scenario.moveToState(Lifecycle.State.CREATED)
                    linux.cancelUnhosted()
                    assertTrue(operation.isActive)
                    assertTrue(linux.allows(owner))
                    assertFalse(linux.allows(owner.copy(turn = owner.turn.copy(runId = "other-run"))))
                    withTimeout(40_000) { host.runningLeases.first { lease !in it } }
                    linux.cancelUnhosted()
                    withTimeout(2_000) { operation.join() }
                    assertTrue(operation.isCancelled)
                    assertFalse(linux.allows(owner))
                } finally {
                    operation.cancelAndJoin()
                }
            } finally {
                withContext(Dispatchers.Main) {
                    run.stop(CancelReason.User)
                    runtime.close()
                }
            }
        }
    }
}
