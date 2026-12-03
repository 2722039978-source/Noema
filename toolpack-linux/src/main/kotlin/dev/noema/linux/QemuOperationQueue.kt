package dev.noema.linux

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Waiting work asks a resident guest to retire after its current call, before acquiring the VM. */
internal class QemuOperationQueue {
    private val mutex = Mutex()
    private val guard = Any()
    private var admitted = 0
    private var retire: (() -> Unit)? = null

    suspend fun <T> withLock(retireWhenIdle: (() -> Unit)? = null, operation: suspend () -> T): T {
        val incumbent = synchronized(guard) {
            admitted++
            retire
        }
        try {
            incumbent?.invoke()
            return mutex.withLock {
                val alreadyQueued = synchronized(guard) {
                    retire = retireWhenIdle
                    admitted > 1
                }
                try {
                    if (alreadyQueued) retireWhenIdle?.invoke()
                    operation()
                } finally {
                    synchronized(guard) { retire = null }
                }
            }
        } finally {
            synchronized(guard) { admitted-- }
        }
    }
}
