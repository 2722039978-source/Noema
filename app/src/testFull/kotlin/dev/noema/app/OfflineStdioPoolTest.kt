package dev.noema.app

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OfflineStdioPoolTest {
    private class Peer : AutoCloseable {
        var calls = 0
        @Volatile var closed = false
        override fun close() { closed = true }
    }

    private class Rig(idleMs: Long = 30_000) {
        val files = mutableListOf<String>()
        val pool = OfflineStdioPool<String, Unit, Peer>(idleMs) { files.clear() }
        val turn = SupervisorJob()
        val stop = CompletableDeferred<Unit>()
        lateinit var retire: () -> Unit
        val peer = Peer()
        var opens = 0
        suspend fun call(
            key: String = "turn/server/revision", lifetime: Job = turn,
            current: () -> Boolean = { true }, authorize: suspend () -> Boolean = { true },
            fallback: suspend () -> Boolean = { error("Unexpected second guest") },
            use: suspend (Peer) -> Boolean = { it.calls++; true },
        ): Boolean = pool.use(key, lifetime, current, authorize,
            holdGuest = { _, yield, action ->
                retire = yield
                try { action(Unit) } finally { stop.complete(Unit) }
            }, open = { opens++; peer }, retain = { it }, fallback = fallback, action = use)

        suspend fun waitStopped() { withTimeout(3000) { stop.await() } }
    }

    @Test fun reusesOnlyThePeerAndRequiresCurrentSourcesForEveryDispatch() = runBlocking {
        val rig = Rig()
        var firstCurrent = true
        var checks = 0
        assertTrue(rig.call(current = { firstCurrent }, authorize = { checks++; true }))
        firstCurrent = false
        assertTrue(rig.call(authorize = { checks++; true }))
        val denied = runCatching { rig.call(authorize = { checks++; false }) }.exceptionOrNull()
        assertTrue(denied is IllegalStateException)
        rig.waitStopped()
        assertEquals(3, checks)
        assertEquals(2, rig.peer.calls)
        assertEquals(1, rig.opens)
        assertTrue(rig.peer.closed)
        rig.turn.cancelAndJoin()
    }

    @Test fun everyReusedRpcStartsAndEndsWithAnEmptyWorkspace() = runBlocking {
        val rig = Rig()
        repeat(2) {
            rig.files += "previous"
            assertTrue(rig.call { assertTrue(rig.files.isEmpty()); rig.files += "output"; true })
            assertTrue(rig.files.isEmpty())
        }
        assertEquals(1, rig.opens)
        rig.turn.cancelAndJoin()
    }

    @Test fun competitionRetiresAfterTheActiveCallAndRejectsAnotherOwnerOrGeneration() = runBlocking {
        val rig = Rig()
        val entered = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val active = async(start = CoroutineStart.UNDISPATCHED) {
            rig.call { entered.complete(Unit); finish.await(); true }
        }
        entered.await()
        rig.retire()
        assertFalse(rig.peer.closed)
        val other = SupervisorJob()
        assertFalse(rig.call(lifetime = other, fallback = { false }))
        assertFalse(rig.call(key = "turn/server/new-revision", fallback = { false }))
        finish.complete(Unit)
        assertTrue(active.await())
        rig.waitStopped()
        assertTrue(rig.peer.closed)
        other.cancelAndJoin()
        rig.turn.cancelAndJoin()
    }

    @Test fun idleTimeoutTurnCancellationAndInterruptedRpcCloseTheGuest() = runBlocking {
        val idle = Rig(idleMs = 20)
        assertTrue(idle.call())
        idle.waitStopped()
        assertTrue(idle.peer.closed)
        idle.turn.cancelAndJoin()

        val completed = Rig()
        assertTrue(completed.call())
        completed.turn.cancelAndJoin()
        assertTrue(completed.peer.closed && completed.stop.isCompleted)

        val rpc = Rig()
        val entered = CompletableDeferred<Unit>()
        val call = async { rpc.call { entered.complete(Unit); awaitCancellation() } }
        entered.await()
        call.cancelAndJoin()
        rpc.waitStopped()
        assertTrue(rpc.peer.closed)
        rpc.turn.cancelAndJoin()
    }
}
