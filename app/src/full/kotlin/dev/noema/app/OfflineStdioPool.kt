package dev.noema.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/** One built-in VM has one offline network lease. Never queue a call behind its own resident guest. */
internal class OfflineStdioPool<K, G, C : AutoCloseable>(
    private val idleMs: Long = 30_000, private val resetWorkspace: suspend (G) -> Unit,
) {
    private val lock = Any()
    private var entry: Entry? = null

    private inner class Entry(val key: K, val lifetime: Job) {
        val ready = CompletableDeferred<G>()
        val retired = CompletableDeferred<Unit>()
        lateinit var worker: Job
        var timer: Job? = null
        var retire = false
        var guestReleased = false
        var authority: (() -> Boolean)? = null
        var client: C? = null

        fun retireWhenIdle() = synchronized(lock) {
            retire = true
            if (authority == null) retired.complete(Unit)
            Unit
        }

        fun current(): Boolean {
            val check = synchronized(lock) {
                if (entry !== this || guestReleased || !lifetime.isActive || !worker.isActive || retired.isCompleted) return false
                authority
            }
            return check?.invoke() ?: true
        }

        fun start(holdGuest: suspend (() -> Boolean, () -> Unit, suspend (G) -> Unit) -> Unit) {
            worker = CoroutineScope(lifetime + Dispatchers.IO).launch(start = CoroutineStart.LAZY) {
                try {
                    holdGuest(::current, ::retireWhenIdle) { guest ->
                        ready.complete(guest)
                        try {
                            retired.await()
                        } finally {
                            val previous = synchronized(lock) {
                                retire = true
                                guestReleased = true
                                client.also { client = null }
                            }
                            previous?.close()
                        }
                    }
                } catch (failure: Exception) {
                    // The active caller receives startup failure, and an executing channel is closed by the VM.
                    ready.completeExceptionally(failure)
                }
            }
            worker.invokeOnCompletion { failure ->
                ready.completeExceptionally(failure ?: CancellationException("Offline guest retired"))
                synchronized(lock) {
                    timer?.cancel()
                    if (entry === this) entry = null
                }
            }
            worker.start()
        }
    }

    suspend fun <R> use(
        key: K, lifetime: Job, current: () -> Boolean, revalidate: suspend () -> Boolean,
        holdGuest: suspend (() -> Boolean, () -> Unit, suspend (G) -> Unit) -> Unit,
        open: suspend (G) -> C, retain: (R) -> Boolean, fallback: suspend () -> R,
        action: suspend (C) -> R,
    ): R {
        val slot = synchronized(lock) {
            val previous = entry
            when {
                !lifetime.isActive -> throw CancellationException("Turn ended")
                previous == null -> Entry(key, lifetime).also {
                    entry = it
                    it.authority = current
                    it.start(holdGuest)
                }
                previous.key == key && previous.lifetime === lifetime && previous.authority == null &&
                    !previous.retire && previous.worker.isActive -> previous.also {
                        it.timer?.cancel()
                        it.timer = null
                        it.authority = current
                    }
                else -> null
            }
        } ?: return fallback()
        var keep = false
        try {
            val guest = slot.ready.await()
            check(slot.current())
            resetWorkspace(guest)
            val result = try {
                check(slot.current() && revalidate() && slot.current()) { "本地 MCP 调用授权失效" }
                val client = synchronized(lock) { slot.client } ?: open(guest).also { opened ->
                    val active = synchronized(lock) {
                        (slot.worker.isActive && !slot.guestReleased && !slot.retired.isCompleted).also { if (it) slot.client = opened }
                    }
                    if (!active) {
                        opened.close()
                        throw CancellationException("Offline guest stopped")
                    }
                }
                action(client)
            } finally {
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { resetWorkspace(guest) }
            }
            currentCoroutineContext().ensureActive()
            keep = retain(result) && slot.current()
            return result
        } finally {
            synchronized(lock) {
                slot.authority = null
                if (!keep || slot.retire || !lifetime.isActive || !slot.worker.isActive) {
                    slot.retireWhenIdle()
                    if (!keep) slot.worker.cancel()
                } else {
                    slot.timer = CoroutineScope(lifetime + Dispatchers.IO).launch {
                        delay(idleMs)
                        val currentJob = currentCoroutineContext()[Job]
                        synchronized(lock) { if (slot.timer === currentJob && slot.authority == null) slot.retireWhenIdle() }
                    }
                }
            }
        }
    }
}
