package dev.noema.mcp

import dev.noema.skills.ExecutionGrantRef
import dev.noema.skills.SessionScope
import dev.noema.skills.SkillEffect
import dev.noema.skills.ToolEffectState
import dev.noema.skills.ToolExecutionContext
import dev.noema.skills.TurnRef
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.URI

class McpClientTest {
    private val server = McpServerEndpoint("test", URI.create("https://mcp.example.test/agent/sse"))

    @Test
    fun modernToolsUseMatchingJsonRpcMetaAndBoundMirroredHeaders() = runBlocking {
        val requests = mutableListOf<McpHttpRequest>()
        val client = McpClient(server) { request ->
            requests.add(request)
            val body = request.rpc()
            val meta = body.getValue("params").jsonObject.getValue("_meta").jsonObject
            assertEquals(JsonPrimitive("2026-07-28"), meta["io.modelcontextprotocol/protocolVersion"])
            assertEquals("2026-07-28", request.headers["MCP-Protocol-Version"])
            assertEquals(body.method, request.headers["Mcp-Method"])
            if (body.method == "tools/list") {
                val event = response(body, """{"resultType":"complete","tools":[$tool]}""")
                McpHttpResponse(200, mapOf("content-type" to "text/event-stream"),
                    ("\ufeff: heartbeat\r\n\r\nid: e1\r\ndata: $event\r\n\r\n").byteInputStream())
            } else if (body.method == "server/discover") {
                json(body, """{"resultType":"complete","capabilities":{"tools":{}}}""")
            } else {
                assertEquals("search.note", request.headers["Mcp-Name"])
                assertEquals("=?base64?5LiW55WM?=", request.headers["Mcp-Param-Region"])
                assertEquals(setOf("source:user"), request.authority?.sourceRefs)
                assertEquals(0L, request.authority?.epoch)
                json(body, """{"resultType":"complete","structuredContent":{"value":"found"},"content":[{"type":"text","text":"found"}]}""")
            }
        }
        val listed = client.discover()
        assertEquals(McpProtocol.RequestScoped20260728, listed.protocol)
        val selected = listed.tools.single()
        val args = buildJsonObject { put("where", "世界") }
        val result = client.call(selected, args, context(selected), setOf("source:user"), SkillEffect.Read)
        assertEquals(McpContent.Text("found"), (result as McpCallResult.Complete).content.single())
        assertEquals(listOf("tools/list", "server/discover", "tools/call"), requests.map { it.rpc().method })
        client.close()
    }

    @Test
    fun legacyHandshakeCarriesVersionAndSessionThenClosesOnce() = runBlocking {
        val requests = mutableListOf<McpHttpRequest>()
        val client = McpClient(server) { request ->
            requests.add(request)
            val rpc = request.body?.let { request.rpc() }
            when (requests.size) {
                1 -> McpHttpResponse(400, emptyMap(), null)
                2 -> json(requireNotNull(rpc), """{"protocolVersion":"2025-11-25","capabilities":{"tools":{}},"serverInfo":{"name":"test","version":"1"}}""",
                    mapOf("Mcp-Session-Id" to "session-1"))
                3 -> McpHttpResponse(202, emptyMap(), null)
                4 -> json(requireNotNull(rpc), """{"tools":[$tool]}""")
                else -> McpHttpResponse(204, emptyMap(), null)
            }
        }
        assertEquals(McpProtocol.Session20251125, client.discover().protocol)
        assertEquals(listOf("tools/list", "initialize", "notifications/initialized", "tools/list"), requests.map { it.rpc().method })
        assertEquals("session-1", requests.last().headers["Mcp-Session-Id"])
        assertEquals("2025-11-25", requests.last().headers["MCP-Protocol-Version"])
        client.close()
        client.close()
        assertEquals(McpHttpMethod.Delete, requests.last().method)
        assertEquals(5, requests.size)
    }

    @Test
    fun structuredAndAuthErrorsDoNotTriggerLegacyGetOrInitialize() = runBlocking {
        for (status in listOf(401, 403, 404, 400)) {
            var sent = 0
            val client = McpClient(server.copy(allowLegacySse = true)) { request ->
                sent++
                val body = request.rpc()
                val response = """{"jsonrpc":"2.0","id":${body.getValue("id")},"error":{"code":-32601,"message":"unsupported"}}"""
                McpHttpResponse(status, mapOf("Content-Type" to "application/json"), response.byteInputStream())
            }
            assertTrue(runCatching { client.discover() }.exceptionOrNull() is McpException)
            assertEquals(1, sent)
            client.close()
        }
    }

    @Test
    fun proxyAndTlsFailuresStopNegotiationWithoutDroppingTheirDiagnostics() = runBlocking {
        for (code in listOf(McpFailureCode.ProxyAuthentication, McpFailureCode.Tls)) {
            val methods = mutableListOf<String>()
            val client = McpClient(server.copy(allowLegacySse = true)) { request ->
                val rpc = request.rpc()
                methods += rpc.method
                if (rpc.method == "tools/list") json(rpc, """{"tools":[$tool]}""")
                else if (code == McpFailureCode.ProxyAuthentication) McpHttpResponse(407, emptyMap(), null)
                else throw McpTransportRefused(code)
            }
            try {
                val failure = runCatching { client.discover() }.exceptionOrNull() as McpException
                assertEquals(code, failure.code)
                assertEquals(listOf("tools/list", "server/discover"), methods)
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun refusalBeforeOriginAndFailureAfterARequestKeepDistinctEffectStates() = runBlocking {
        var calls = 0
        val client = McpClient(server) { request ->
            val rpc = request.rpc()
            when (rpc.method) {
                "tools/list" -> json(rpc, """{"tools":[$tool]}""")
                "server/discover" -> json(rpc, """{"capabilities":{"tools":{}}}""")
                "tools/call" -> {
                    calls++
                    if (calls == 1) throw McpTransportRefused(McpFailureCode.ProxyAuthentication)
                    throw McpException(McpFailureCode.Tls)
                }
                else -> error("Unexpected network request ${rpc.method}")
            }
        }
        try {
            val definition = client.discover().tools.single()
            val args = buildJsonObject { put("where", "example") }
            val before = client.call(definition, args, context(definition), setOf("source:user"))
            val after = client.call(definition, args, context(definition, "second"), setOf("source:user"))
            assertEquals(McpCallResult.Failure(McpFailureCode.ProxyAuthentication, ToolEffectState.NotDispatched), before)
            assertEquals(McpCallResult.Failure(McpFailureCode.Tls, ToolEffectState.EffectUnknown), after)
            assertEquals(2, calls)
        } finally {
            client.close()
        }
    }

    @Test
    fun deprecatedEndpointCannotRedirectCredentialedRequestsOffOrigin() = runBlocking {
        val requests = mutableListOf<McpHttpRequest>()
        val client = McpClient(server.copy(allowLegacySse = true)) { request ->
            requests.add(request)
            if (request.method == McpHttpMethod.Get) McpHttpResponse(200, mapOf("Content-Type" to "text/event-stream"),
                "event: endpoint\ndata: https://foreign.example.test/messages\n\n".byteInputStream())
            else McpHttpResponse(404, emptyMap(), null)
        }
        val failure = runCatching { client.discover() }.exceptionOrNull() as McpException
        assertEquals(McpFailureCode.Denied, failure.code)
        assertEquals(listOf(McpHttpMethod.Post, McpHttpMethod.Post, McpHttpMethod.Get), requests.map { it.method })
        assertTrue(requests.all { it.endpoint == server.endpoint })
        client.close()
    }

    @Test
    fun optedInLegacySsePairsPostsWithTheOneAuthorizedGetResponse() = runBlocking {
        val target = URI.create("https://mcp.example.test/agent/message?session=sample")
        val input = PipedInputStream(16_384)
        val output = PipedOutputStream(input)
        val requests = mutableListOf<McpHttpRequest>()
        var closed = false
        fun send(event: String, value: String) {
            output.write("event: $event\ndata: $value\n\n".encodeToByteArray())
            output.flush()
        }
        val client = McpClient(server.copy(allowLegacySse = true)) { request ->
            requests.add(request)
            when {
                request.method == McpHttpMethod.Get -> {
                    send("endpoint", "/agent/message?session=sample")
                    McpHttpResponse(200, mapOf("Content-Type" to "text/event-stream"), input) { closed = true; output.close() }
                }
                request.endpoint == server.endpoint -> McpHttpResponse(404, emptyMap(), null)
                else -> {
                    assertEquals(target, request.endpoint)
                    val rpc = request.rpc()
                    when (rpc.method) {
                        "initialize" -> send("message", response(rpc,
                            """{"protocolVersion":"2024-11-05","capabilities":{"tools":{}},"serverInfo":{"name":"test","version":"1"}}"""))
                        "tools/list" -> send("message", response(rpc, """{"tools":[$tool]}"""))
                        "notifications/initialized" -> Unit
                        else -> error("Unexpected request")
                    }
                    McpHttpResponse(202, emptyMap(), null)
                }
            }
        }
        try {
            val discovered = withTimeout(5_000) { client.discover() }
            assertEquals(McpProtocol.LegacySse20241105, discovered.protocol)
            assertEquals("search.note", discovered.tools.single().name)
            assertEquals(1, requests.count { it.method == McpHttpMethod.Get })
            assertEquals(3, requests.count { it.endpoint == target })
        } finally { client.close() }
        assertTrue(closed)
    }

    @Test
    fun modernSubscriptionRefreshesPinnedToolsAndClosesWithTheCollector() = runBlocking {
        var lists = 0
        var responseClosed = false
        val client = McpClient(server) { request ->
            val rpc = request.rpc()
            when (rpc.method) {
                "tools/list" -> {
                    lists++
                    val definition = if (lists == 1) tool else tool.replace("Lookup docs", "Lookup updated docs")
                    json(rpc, """{"resultType":"complete","tools":[$definition]}""")
                }
                "server/discover" -> json(rpc, """{"resultType":"complete","capabilities":{"tools":{"listChanged":true}}}""")
                "subscriptions/listen" -> {
                    val id = rpc.getValue("id")
                    val ack = """{"jsonrpc":"2.0","method":"notifications/subscriptions/acknowledged","params":{"notifications":{"toolsListChanged":true},"_meta":{"io.modelcontextprotocol/subscriptionId":$id}}}"""
                    val changed = """{"jsonrpc":"2.0","method":"notifications/tools/list_changed","params":{"_meta":{"io.modelcontextprotocol/subscriptionId":$id}}}"""
                    McpHttpResponse(200, mapOf("Content-Type" to "text/event-stream"), "data: $ack\n\ndata: $changed\n\n".byteInputStream()) {
                        responseClosed = true
                    }
                }
                else -> error("Old schema was dispatched")
            }
        }
        val initial = client.discover()
        assertTrue(initial.supportsToolUpdates)
        val first = initial.tools.single()
        val updated = withTimeout(5_000) { client.observeToolChanges().first() }.tools.single()
        assertEquals(first.key.skillId, updated.key.skillId)
        assertTrue(first.key.manifestDigest != updated.key.manifestDigest)
        val stale = client.call(first, buildJsonObject { put("where", "test") }, context(first), setOf("source:user")) as McpCallResult.Failure
        assertEquals(McpFailureCode.StaleTool, stale.code)
        assertTrue(responseClosed)
        assertEquals(2, lists)
        client.close()
    }

    @Test
    fun anUncertainWriteIsNeverReplayedAndExplicitTransportRejectionIsNotDispatched() = runBlocking {
        var calls = 0
        val client = McpClient(server) { request ->
            val body = request.rpc()
            if (body.method == "tools/list") json(body, """{"resultType":"complete","tools":[$tool]}""")
            else if (body.method == "server/discover") json(body, """{"resultType":"complete","capabilities":{"tools":{}}}""")
            else {
                calls++
                if (calls == 1) throw IOException("after network submission")
                throw McpTransportRefused(McpFailureCode.Denied)
            }
        }
        val selected = client.discover().tools.single()
        val args = buildJsonObject { put("where", "a") }
        val uncertain = client.call(selected, args, context(selected), setOf("source:user")) as McpCallResult.Failure
        assertEquals(McpFailureCode.EffectUnknown, uncertain.code)
        assertEquals(ToolEffectState.EffectUnknown, uncertain.effectState)
        assertEquals(1, calls)
        val replay = client.call(selected, args, context(selected), setOf("source:user")) as McpCallResult.Failure
        assertEquals(McpFailureCode.StaleTool, replay.code)
        assertEquals(1, calls)
        val denied = client.call(selected, args, context(selected, "call-2"), setOf("source:user")) as McpCallResult.Failure
        assertEquals(ToolEffectState.NotDispatched, denied.effectState)
        assertEquals(2, calls)
        client.close()
    }

    private fun context(tool: McpToolDefinition, callId: String = "call") = ToolExecutionContext(
        SessionScope.Persistent(TurnRef("chat", "turn", "run")), callId, tool.key, ExecutionGrantRef("grant", callId, 0), 0, null,
    )

    private fun McpHttpRequest.rpc() = Json.parseToJsonElement(requireNotNull(body)).jsonObject
    private val JsonObject.method: String get() = (getValue("method") as JsonPrimitive).content
    private fun response(rpc: JsonObject, value: String) = """{"jsonrpc":"2.0","id":${rpc.getValue("id")},"result":$value}"""
    private fun json(rpc: JsonObject, value: String, headers: Map<String, String> = emptyMap()) =
        McpHttpResponse(200, headers + ("Content-Type" to "application/json"), response(rpc, value).byteInputStream())

    private val tool = """{"name":"search.note","title":"Search notes","description":"Lookup docs","inputSchema":{"type":"object","properties":{"where":{"type":"string","x-mcp-header":"Region"}},"required":["where"]},"outputSchema":{"type":"object","properties":{"value":{"type":"string"}},"required":["value"]}}"""
}
