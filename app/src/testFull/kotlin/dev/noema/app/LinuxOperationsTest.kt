package dev.noema.app

import dev.noema.skills.SessionScope
import dev.noema.skills.TurnRef
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LinuxOperationsTest {
    @Test fun onlyTheTurnWithARunningServiceSurvivesTheActivityStopping() = runBlocking {
        val owner = SessionScope.Persistent(TurnRef("chat", "turn", "run"))
        val other = SessionScope.Persistent(owner.turn.copy(runId = "previous"))
        var visible = true
        var runningService: TaskServiceLease? = TaskServiceLease(owner)
        val operations = LinuxOperations({ visible }, { runningService })
        val protected = launch(start = CoroutineStart.UNDISPATCHED) {
            operations.track({ operations.allows(owner = owner) }) { awaitCancellation() }
        }
        val otherTurn = launch(start = CoroutineStart.UNDISPATCHED) {
            operations.track({ operations.allows(owner = other) }) { awaitCancellation() }
        }

        visible = false
        operations.cancelUnhosted()
        assertTrue(protected.isActive)
        withTimeout(2_000) { otherTurn.join() }
        assertTrue(otherTurn.isCancelled)
        assertFalse(operations.allows())

        runningService = null
        operations.cancelUnhosted()
        withTimeout(2_000) { protected.join() }
        assertTrue(protected.isCancelled)
    }

    @Test fun downloadSurvivesOnlyWithItsOwnAdmittedForegroundService() = runBlocking {
        val lease = TaskServiceLease(null)
        var visible = true
        var runningService: TaskServiceLease? = null
        val operations = LinuxOperations({ visible }, { runningService })
        val download = launch(start = CoroutineStart.UNDISPATCHED) {
            operations.track({ operations.allows(standalone = lease) }) { awaitCancellation() }
        }

        runningService = lease
        visible = false
        operations.cancelUnhosted()
        assertTrue(download.isActive)
        assertFalse(operations.allows(standalone = TaskServiceLease(null)))

        runningService = TaskServiceLease(null)
        operations.cancelUnhosted()
        withTimeout(2_000) { download.join() }
        assertTrue(download.isCancelled)

        visible = true
        runningService = null
        val pending = launch(start = CoroutineStart.UNDISPATCHED) {
            operations.track({ operations.allows(standalone = lease) }) { awaitCancellation() }
        }
        visible = false
        operations.cancelUnhosted()
        withTimeout(2_000) { pending.join() }
        assertTrue(pending.isCancelled)
    }
}
