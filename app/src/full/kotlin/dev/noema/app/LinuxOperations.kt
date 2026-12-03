package dev.noema.app

import dev.noema.skills.SessionScope
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.job

internal class LinuxOperations(
    private val visible: () -> Boolean,
    private val runningService: () -> Set<TaskServiceLease>,
) {
    private val active = ConcurrentHashMap<Job, () -> Boolean>()

    fun allows(owner: SessionScope.Persistent? = null, standalone: TaskServiceLease? = null): Boolean =
        visible() || runningService().any { it === standalone || (owner != null && it.owner == owner) }

    suspend fun <T> track(authorized: () -> Boolean = { allows() }, action: suspend () -> T): T = coroutineScope {
        val job = coroutineContext.job
        active[job] = authorized
        try {
            if (!authorized()) throw LinuxForegroundRequired()
            action()
        } finally {
            active.remove(job)
        }
    }

    fun cancelUnhosted() {
        active.forEach { (job, authorized) ->
            if (!authorized()) job.cancel(CancellationException("Linux operation lost foreground eligibility"))
        }
    }

    fun cancelAll() = active.keys.forEach(Job::cancel)
}

internal class LinuxForegroundRequired : IllegalStateException("Foreground operation required")
