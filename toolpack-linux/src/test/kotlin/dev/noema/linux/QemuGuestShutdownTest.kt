package dev.noema.linux

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class QemuGuestShutdownTest {
    @Test
    fun `failed standby resume still terminates guest and retains QMP failure`() = runBlocking {
        Guest("""{"error":{"desc":"resume rejected"},"id":2}""").use { guest ->
            val failure = expectFailure<IOException> {
                guest.stop(resume = { guest.monitor.execute("cont") })
            }

            assertFalse("QEMU must be terminated after resume fails", guest.process.isAlive)
            assertTrue(guest.transportClosed)
            assertEquals("QMP cont failed: resume rejected", failure.message)
            assertEquals(failure.message, guest.detail)
        }
    }

    @Test
    fun `unconfirmed sync and shutdown still terminate guest and retain prior failure`() = runBlocking {
        Guest("""{"return":{},"id":2}""").use { guest ->
            val priorDetail = "Previous guest control failure"
            val syncFailure = IOException("Guest disconnected during sync")
            val failure = expectFailure<IOException> {
                guest.stop(detail = priorDetail, sync = { throw syncFailure })
            }

            assertFalse("QEMU must be terminated without a shutdown receipt", guest.process.isAlive)
            assertTrue(guest.transportClosed)
            assertEquals(priorDetail, guest.detail)
            assertEquals("Guest disk sync and shutdown could not be confirmed", failure.message)
            assertSame(syncFailure, failure.cause)
        }
    }

    @Test
    fun `failed process termination remains secondary to failed resume`() = runBlocking {
        Guest("""{"error":{"desc":"resume rejected"},"id":2}""").use { guest ->
            val terminationFailure = IOException("QEMU process did not stop")
            val failure = expectFailure<IOException> {
                stopQemuGracefully(guest.process, guest.monitor, detail = null,
                    resume = { guest.monitor.execute("cont") }, sync = {}, powerOff = {},
                    dispose = { throw terminationFailure },
                )
            }

            assertEquals("QMP cont failed: resume rejected", failure.message)
            assertEquals(listOf(terminationFailure), failure.suppressed.toList())
        }
    }

    private class Guest(response: String) : AutoCloseable {
        val process = StalledProcess()
        var transportClosed = false
            private set
        var detail: String? = null
            private set
        val monitor = QmpClient.connect(
            """
                {"QMP":{"version":{},"capabilities":[]}}
                {"return":{},"id":1}
                $response
            """.trimIndent().plus("\n").byteInputStream(), ByteArrayOutputStream(),
        ) { transportClosed = true }

        suspend fun stop(detail: String? = null, resume: () -> Unit = {}, sync: suspend () -> Unit = {}) {
            stopQemuGracefully(process, monitor, detail, resume, sync, powerOff = {}, dispose = {
                QemuNativeRuntime(File("."), File(".")).terminate(process)
                monitor.close()
                this.detail = it
            })
        }

        override fun close() = monitor.close()
    }

    private class StalledProcess : Process() {
        private val output = ByteArrayOutputStream()
        private var alive = true
        override fun getOutputStream() = output
        override fun getInputStream() = byteArrayOf().inputStream()
        override fun getErrorStream() = byteArrayOf().inputStream()
        override fun isAlive() = alive
        override fun waitFor(timeout: Long, unit: TimeUnit) = !alive
        override fun waitFor() = exitValue()
        override fun exitValue() = if (alive) throw IllegalThreadStateException() else 0
        override fun destroy() { alive = false }
    }
}
