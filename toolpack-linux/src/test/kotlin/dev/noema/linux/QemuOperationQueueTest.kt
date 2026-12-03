package dev.noema.linux

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class QemuOperationQueueTest {
    @Test fun aLaterNetworkOperationWaitsForTheEntireGuestShutdownReceipt() = runBlocking {
        val queue = QemuOperationQueue()
        val retire = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val resident = launch(start = CoroutineStart.UNDISPATCHED) {
            queue.withLock({ retire.complete(Unit) }) {
                events += "offline"
                retire.await()
                stopped.await()
                events += "guest-exited"
            }
        }
        val next = launch(start = CoroutineStart.UNDISPATCHED) { queue.withLock { events += "network" } }
        assertTrue(retire.isCompleted)
        assertEquals(listOf("offline"), events)
        stopped.complete(Unit)
        withTimeout(2000) { resident.join(); next.join() }
        assertEquals(listOf("offline", "guest-exited", "network"), events)
    }

    @Test fun aResidentQueuedBeforeAnotherCommandIsToldToReleaseAtAdmission() = runBlocking {
        val queue = QemuOperationQueue()
        val unlock = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val first = launch(start = CoroutineStart.UNDISPATCHED) { queue.withLock { unlock.await() } }
        val resident = launch(start = CoroutineStart.UNDISPATCHED) {
            val retire = CompletableDeferred<Unit>()
            queue.withLock({ retire.complete(Unit) }) {
                retire.await()
                events += "retired"
            }
        }
        val last = launch(start = CoroutineStart.UNDISPATCHED) { queue.withLock { events += "next" } }
        unlock.complete(Unit)
        withTimeout(2000) { first.join(); resident.join(); last.join() }
        assertEquals(listOf("retired", "next"), events)
    }
}
