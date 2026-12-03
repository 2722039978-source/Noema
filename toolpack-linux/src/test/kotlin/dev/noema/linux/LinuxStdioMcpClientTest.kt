package dev.noema.linux

import dev.noema.skills.SkillEffect
import dev.noema.skills.ToolEffectState
import dev.noema.skills.wire.parseWireJsonObject
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream

class LinuxStdioMcpClientTest {
    @Test fun `initializes once and reads cursor pages before calling an advertised tool`() = runBlocking {
        val channel = FixtureChannel { request ->
            when (request.method) {
                "initialize" -> reply(request, ready)
                "tools/list" -> if ((request["params"] as? JsonObject)?.get("cursor") == JsonPrimitive("page-2")) {
                    reply(request, """{"tools":[$tool]}""")
                } else {
                    reply(request, """{"tools":[],"nextCursor":"page-2"}""")
                }
                "tools/call" -> reply(request, """{"content":[{"type":"text","text":"工单"}],"structuredContent":{"done":true}}""")
                else -> emptyList()
            }
        }
        LinuxStdioMcpClient(channel).use { client ->
            val discovery = client.discover()
            val result = client.call("measure", argument, SkillEffect.Read) as LinuxMcpCallResult.Complete

            assertEquals("2025-11-25", discovery.protocolVersion)
            assertEquals(listOf("measure"), discovery.tools.map { it.name })
            assertEquals(JsonPrimitive(true), result.structuredContent?.get("done"))
            assertTrue(result.content.toString().contains("工单"))
            assertEquals(listOf("initialize", "notifications/initialized", "tools/list", "tools/list", "tools/call"),
                channel.requests.map { it.method })
        }
        assertTrue(channel.closed)
    }

    @Test fun `input schema rejection never dispatches a tool call`() = runBlocking {
        val channel = standardPeer()
        LinuxStdioMcpClient(channel).use { client ->
            client.discover()
            val result = client.call("measure", buildJsonObject { put("count", "wrong type") }) as LinuxMcpCallResult.Failed

            assertEquals(LinuxMcpFailure.UnsupportedInput, result.failure)
            assertEquals(ToolEffectState.NotDispatched, result.effect)
            assertEquals(0, channel.requests.count { it.method == "tools/call" })
        }
    }

    @Test fun `remote readonly hints do not turn a lost response into a trusted read`() = runBlocking {
        val channel = standardPeer()
        LinuxStdioMcpClient(channel).use { client ->
            client.discover()
            val result = client.call("measure", argument) as LinuxMcpCallResult.Failed

            assertEquals(LinuxMcpFailure.ConnectionLost, result.failure)
            assertEquals(ToolEffectState.EffectUnknown, result.effect)
            assertEquals(1, channel.requests.count { it.method == "tools/call" })
            assertTrue(channel.closed)
        }
    }

    @Test fun `plain text remains readable for servers advertising structured output`() = runBlocking {
        LinuxStdioMcpClient(standardPeer("""{"content":[{"type":"text","text":"plain reply"}]}""")).use { client ->
            client.discover()
            val result = client.call("measure", argument) as LinuxMcpCallResult.Complete
            assertEquals(1, result.content.size)
            assertTrue(result.content.single().toString().contains("plain reply"))
        }
    }

    @Test fun `rejects a response violating the advertised output schema`() = runBlocking {
        LinuxStdioMcpClient(standardPeer("""{"structuredContent":{"done":"not boolean"}}""")).use { client ->
            client.discover()
            val result = client.call("measure", argument) as LinuxMcpCallResult.Failed

            assertEquals(LinuxMcpFailure.UnsupportedOutput, result.failure)
            assertEquals(ToolEffectState.EffectUnknown, result.effect)
        }
    }

    @Test fun `rejects repeated discovery cursors without following them again`() = runBlocking {
        val channel = FixtureChannel { request ->
            when (request.method) {
                "initialize" -> reply(request, ready)
                "tools/list" -> reply(request, """{"tools":[],"nextCursor":"repeat"}""")
                else -> emptyList()
            }
        }
        LinuxStdioMcpClient(channel).use { client ->
            val failure = expectFailure<LinuxMcpException> { client.discover() }

            assertEquals(LinuxMcpFailure.InvalidResponse, failure.failure)
            assertEquals(2, channel.requests.count { it.method == "tools/list" })
            assertTrue(channel.closed)
        }
    }

    @Test fun `rejects malformed UTF-8 in the stdio frame`() = runBlocking {
        val channel = FixtureChannel { listOf(byteArrayOf(0xc3.toByte(), 0x28, 0x0a)) }
        LinuxStdioMcpClient(channel).use { client ->
            assertEquals(LinuxMcpFailure.InvalidResponse, expectFailure<LinuxMcpException> { client.discover() }.failure)
            assertTrue(channel.closed)
        }
    }

    @Test fun `negotiates the supported legacy version and rejects unknown versions before initialized`() = runBlocking {
        val legacy = FixtureChannel { request ->
            when (request.method) {
                "initialize" -> reply(request, ready.replace("2025-11-25", "2024-11-05"))
                "tools/list" -> reply(request, """{"tools":[$tool]}""")
                else -> emptyList()
            }
        }
        LinuxStdioMcpClient(legacy).use { client ->
            assertEquals("2024-11-05", client.discover().protocolVersion)
        }
        val unknown = FixtureChannel { request -> reply(request, ready.replace("2025-11-25", "2099-01-01")) }
        LinuxStdioMcpClient(unknown).use { client ->
            val failure = expectFailure<LinuxMcpException> { client.discover() }
            assertEquals(LinuxMcpFailure.IncompatibleProtocol, failure.failure)
            assertEquals(listOf("initialize"), unknown.requests.map { it.method })
        }
    }

    @Test fun `oversized response frames are rejected before JSON decoding`() = runBlocking {
        val peer = FixtureChannel { listOf(ByteArray(1024 * 1024 + 1) { 'x'.code.toByte() }) }
        LinuxStdioMcpClient(peer).use { client ->
            val failure = expectFailure<LinuxMcpException> { client.discover() }
            assertEquals(LinuxMcpFailure.LimitExceeded, failure.failure)
            assertTrue(peer.closed)
        }
    }

    private fun standardPeer(result: String? = null) = FixtureChannel { request ->
        when (request.method) {
            "initialize" -> reply(request, ready)
            "tools/list" -> reply(request, """{"tools":[$tool]}""")
            "tools/call" -> result?.let { reply(request, it) }.orEmpty()
            else -> emptyList()
        }
    }

    private fun reply(request: JsonObject, result: String) = listOf(
        """{"jsonrpc":"2.0","id":${request["id"]},"result":$result}""".plus('\n').encodeToByteArray()
    )

    private class FixtureChannel(private val reply: (JsonObject) -> List<ByteArray>) : LinuxStdioChannel {
        private val outgoing = ArrayDeque<Int>()
        val requests = mutableListOf<JsonObject>()
        var closed = false
            private set

        override val stdin: OutputStream = object : ByteArrayOutputStream() {
            override fun flush() {
                val line = toByteArray().decodeToString(throwOnInvalidSequence = true)
                assertTrue(line.endsWith('\n'))
                assertEquals(1, line.count { it == '\n' })
                val request = parseWireJsonObject(line.dropLast(1))
                requests += request
                reply(request).forEach { bytes -> bytes.forEach { outgoing += it.toInt() and 0xff } }
                reset()
            }
        }
        override val stdout: InputStream = object : InputStream() {
            override fun read(): Int = outgoing.removeFirstOrNull() ?: -1
        }

        override fun stderrSnapshot() = LinuxOutput(ByteArray(0), false)
        override fun close() { closed = true }
    }

    private val JsonObject.method: String? get() = (get("method") as? JsonPrimitive)?.content

    companion object {
        private const val ready = """{"protocolVersion":"2025-11-25","capabilities":{"tools":{}},"serverInfo":{"name":"fixture","version":"1"}}"""
        private const val tool = """{"name":"measure","annotations":{"readOnlyHint":true},"inputSchema":{"type":"object","properties":{"count":{"type":"integer"}},"required":["count"]},"outputSchema":{"type":"object","properties":{"done":{"type":"boolean"}},"required":["done"]}}"""
        private val argument = buildJsonObject { put("count", 1) }
    }
}
