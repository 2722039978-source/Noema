package dev.noema.linux

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class LinuxWorkspaceLeaseTest {
    @Test fun nextLeaseStartsEmptyEvenWhenThePreviousCallFailed() = runBlocking {
        val workspace = mutableListOf("legacy")
        val reset = suspend { workspace.clear() }
        val stop = suspend { error("Confirmed reset must keep the VM available") }
        val failure = runCatching {
            withFreshLinuxWorkspace(reset, stop) {
                assertTrue(workspace.isEmpty())
                workspace += "selected SAF input"
                throw CancellationException("revoked")
            }
        }
        assertTrue(failure.exceptionOrNull() is CancellationException)
        assertTrue(workspace.isEmpty())
        withFreshLinuxWorkspace(reset, stop) { assertTrue(workspace.isEmpty()) }
    }

    @Test fun unconfirmedCleanupClosesGuestBeforeReturning() = runBlocking {
        val events = mutableListOf<String>()
        var admitted = false
        val failure = runCatching {
            withFreshLinuxWorkspace(
                reset = { events += "reset"; if (admitted) throw IOException() },
                stop = { events += "stop" },
            ) { admitted = true; events += "action" }
        }
        assertTrue(failure.exceptionOrNull() is IOException)
        assertEquals(listOf("reset", "action", "reset", "stop"), events)
    }

    @Test fun initiallyDirtyGuestCannotRunCommandsOrEnableNetwork() = runBlocking {
        var stopped = false
        val failure = runCatching {
            withFreshLinuxWorkspace({ throw IOException() }, { stopped = true }) { fail("Unexpected lease") }
        }
        assertTrue(failure.exceptionOrNull() is IOException)
        assertTrue(stopped)
        assertTrue(workspaceLeaseCommand("prepare").contains("mount -t tmpfs"))
        assertTrue(runCatching { workspaceLeaseCommand("unknown") }.isFailure)
    }
}
