package dev.noema.linux

import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class QmpClientTest {
    @Test
    fun `capabilities then NAT down precede guest CPU continued`() {
        val wire = Wire(reply(1), """{"event":"RESET"}""", reply(2), forwarding(3, "127.0.0.1"), reply(4))
        wire.client().use { monitor -> assertEquals(54414, QemuGuestNetwork(monitor).startPausedGuest()) }
        assertEquals(listOf("qmp_capabilities", "set_link", "human-monitor-command", "cont"), wire.commands())
        assertEquals("""{"name":"net1","up":false}""", wire.requestArguments(1))
    }

    @Test
    fun `failed startup isolation never continues the guest`() {
        val wire = Wire(reply(1), error(2))
        wire.client().use { monitor ->
            assertThrows(IOException::class.java) { QemuGuestNetwork(monitor).startPausedGuest() }
        }
        assertEquals(listOf("qmp_capabilities", "set_link"), wire.commands())
    }

    @Test
    fun `forwarding on a non-loopback interface never continues the guest`() {
        val wire = Wire(reply(1), reply(2), forwarding(3, "0.0.0.0"))
        wire.client().use { monitor ->
            assertThrows(IOException::class.java) { QemuGuestNetwork(monitor).startPausedGuest() }
        }
        assertEquals(listOf("qmp_capabilities", "set_link", "human-monitor-command"), wire.commands())
    }

    @Test
    fun `network lease restores link after the action throws`() = runBlocking {
        val wire = Wire(reply(1), reply(2), reply(3))
        wire.client().use { monitor ->
            val state = mutableListOf<Boolean>()
            var terminated = false
            var actionFailed = false
            try {
                QemuGuestNetwork(monitor).withLease(true, state::add, { terminated = true }) {
                    throw IllegalArgumentException("guest command failed")
                }
            } catch (_: IllegalArgumentException) {
                actionFailed = true
            }
            assertTrue(actionFailed)
            assertEquals(listOf(true, false), state)
            assertFalse(terminated)
        }
        assertEquals("""{"name":"net1","up":true}""", wire.requestArguments(1))
        assertEquals("""{"name":"net1","up":false}""", wire.requestArguments(2))
    }

    @Test
    fun `lost link down acknowledgement terminates the process before a new lease`() = runBlocking {
        val wire = Wire(reply(1), reply(2), error(3))
        wire.client().use { monitor ->
            var terminated = false
            var failed = false
            try {
                QemuGuestNetwork(monitor).withLease(true, {}, { terminated = true }) { 123 }
            } catch (_: IOException) {
                failed = true
            }
            assertTrue(failed)
            assertTrue(terminated)
        }
    }

    @Test
    fun `cancelled lease closes NAT before finishing`() = runBlocking {
        val wire = Wire(reply(1), reply(2), reply(3))
        wire.client().use { monitor ->
            val link = mutableListOf<Boolean>()
            val task = launch(start = CoroutineStart.UNDISPATCHED) {
                QemuGuestNetwork(monitor).withLease(true, link::add, { throw it }) { awaitCancellation() }
            }
            assertEquals(listOf(true), link)
            task.cancelAndJoin()
            assertEquals(listOf(true, false), link)
        }
    }

    @Test
    fun `offline lease leaves the NAT link alone`() = runBlocking {
        val wire = Wire(reply(1))
        wire.client().use { monitor ->
            val network = QemuGuestNetwork(monitor)
            assertEquals(42, network.withLease(false, { error("unexpected link change") }, { throw it }) { 42 })
        }
        assertEquals(listOf("qmp_capabilities"), wire.commands())
    }

    @Test
    fun `unrelated response ids invalidate the QMP connection`() {
        val wire = Wire(reply(1), reply(23))
        wire.client().use { monitor ->
            assertThrows(IOException::class.java) { monitor.execute("query-status") }
            assertThrows(IOException::class.java) { monitor.execute("cont") }
        }
        assertEquals(listOf("qmp_capabilities", "query-status"), wire.commands())
    }

    private class Wire(vararg messages: String) {
        private val input = (listOf("""{"QMP":{"version":{},"capabilities":[]}}""") + messages)
            .joinToString("\r\n", postfix = "\r\n").byteInputStream()
        private val output = ByteArrayOutputStream()

        fun client(): QmpClient = QmpClient.connect(input, output)

        fun commands(): List<String> = requests().map { it.getValue("execute").jsonPrimitive.content }

        fun requestArguments(index: Int): String = requests()[index].getValue("arguments").toString()

        private fun requests() = output.toString(Charsets.UTF_8.name()).trim().lineSequence()
            .map { Json.parseToJsonElement(it).jsonObject }.toList()
    }

    private fun reply(id: Int) = """{"return":{},"id":$id}"""

    private fun error(id: Int) = """{"error":{"class":"DeviceNotFound","desc":"adapter unavailable"},"id":$id}"""

    private fun forwarding(id: Int, address: String) =
        """{"return":"Hub -1 (net0):\r\n  TCP[HOST_FORWARD] 444  $address 54414 10.0.2.15 22 0 0\r\nHub -1 (net1):\r\n","id":$id}"""
}
