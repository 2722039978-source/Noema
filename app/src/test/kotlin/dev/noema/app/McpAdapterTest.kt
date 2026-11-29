package dev.noema.app

import dev.noema.mcp.McpClient
import dev.noema.mcp.McpHttpPort
import dev.noema.mcp.McpHttpRequest
import dev.noema.mcp.McpHttpResponse
import dev.noema.mcp.McpServerEndpoint
import dev.noema.skills.ExecutionGrantRef
import dev.noema.skills.SessionScope
import dev.noema.skills.ToolExecutionContext
import dev.noema.skills.TurnRef
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI

class McpAdapterTest {
    @Test fun geometryAndLabelsAreValidatedAndLocallyIdentified() {
        val card = parseMcpChart(parse(chart))
        assertNotNull(card)
        assertEquals(1, card?.series?.single()?.points?.size)
        assertNull(parseMcpChart(parse(chart.replace("\"y\":20", "\"y\":1e3000"))))
        assertNull(parseMcpChart(parse(chart.replace("\"title\":\"Trend\"", "\"title\":\"Trend\",\"artifactId\":\"server-controlled\""))))
        assertNull(parseMcpChart(parse(chart.replace("\"Trend\"", "\"\\u202ETrend\""))))
        assertNotNull(parseMcpChart(parse(chart.replace("\"unit\":\"s\"", "\"unit\":\"\""))))
    }

    @Test fun remoteArgumentsCannotCarryLocalUriReferences() {
        assertTrue(usesLocalFile(parse("""{"entries":[{"source":"content://docs/private"}]}""")))
        assertTrue(usesLocalFile(parse("""{"file:/sdcard/key.txt":"document"}""")))
        assertTrue(usesLocalFile(parse("""{"url":"ANDROID.RESOURCE://private"}""")))
        assertFalse(usesLocalFile(parse("""{"url":"https://docs.example/document"}""")))
    }

    @Test fun anExplicitlyNonCardOutputSchemaIsNotRegistered() {
        assertTrue(supportsMcpOutput(null))
        assertTrue(supportsMcpOutput(parse("""{"type":"object","required":["chartType","series"]}""")))
        assertFalse(supportsMcpOutput(parse("""{"type":"object","required":["success","claimedLocalEventId"]}""")))
        assertFalse(supportsMcpOutput(parse("""{"type":"string"}""")))
    }

    @Test fun remoteWireApprovalBindsOriginArgumentsScopeAndOneUse() = runBlocking {
        val endpoint = McpServerEndpoint("chosen", URI("https://mcp.example/v1/mcp"))
        val parameters = parse("""{"query":"user-approved"}""")
        val sources = setOf("user:turn")
        var current = true
        var observed: McpHttpRequest? = null
        val client = McpClient(endpoint, McpHttpPort { request ->
            when (request.body?.let { parse(it).string("method") }) {
                "tools/list" -> response(request, """{"tools":[{"name":"chart","inputSchema":{"type":"object","properties":{"query":{"type":"string"}},"required":["query"],"additionalProperties":false}}]}""")
                "server/discover" -> response(request, """{"capabilities":{"tools":{"listChanged":false}}}""")
                "tools/call" -> {
                    observed = request
                    response(request, """{"content":[{"type":"text","text":"wire captured"}]}""")
                }
                else -> error("Unexpected outgoing request")
            }
        })
        try {
            val tool = client.discover().tools.single()
            val turn = SessionScope.Persistent(TurnRef("conversation", "turn", "run"))
            val context = ToolExecutionContext(turn, "call", tool.key, ExecutionGrantRef("grant", "call", 1), 1, null)
            client.call(tool, parameters, context, sources)
            val wire = requireNotNull(observed)
            val body = parse(requireNotNull(wire.body))
            val invocation = McpInvocation(ExternalToolInvocation(context, parameters, sources) { current }, tool.name, endpoint)
            assertFalse(invocation.authorize(wire, "https://wrong.example", body))
            assertFalse(invocation.authorize(wire, endpoint.origin, parse(requireNotNull(wire.body).replace("user-approved", "changed"))))
            current = false
            assertFalse(invocation.authorize(wire, endpoint.origin, body))
            current = true
            assertTrue(invocation.authorize(wire, endpoint.origin, body))
            assertFalse(invocation.authorize(wire, endpoint.origin, body))
        } finally {
            client.close()
        }
    }

    private fun response(request: McpHttpRequest, result: String) = McpHttpResponse(
        200, mapOf("Content-Type" to "application/json"), """{"jsonrpc":"2.0","id":"${request.requestId}","result":$result}"""
            .byteInputStream(),
    )

    private fun parse(raw: String) = Json.parseToJsonElement(raw) as JsonObject

    private val chart =
        """{"chartType":"Line","title":"Trend","xAxis":{"kind":"Number","label":"Time","unit":"s"},"yAxis":{"kind":"Number","label":"Value","unit":"count"},"series":[{"label":"One","points":[{"x":1,"y":20}]}],"accessibleSummary":"One observation"}"""
}
