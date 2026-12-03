package dev.noema.app

import dev.noema.agent.*
import dev.noema.skills.SkillResult
import dev.noema.skills.SkillUiPayload
import dev.noema.storage.McpServerEntity
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.json.JsonPrimitive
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
        for (control in listOf('\u061c', '\u200e', '\u200f', '\u2067')) {
            assertNull(parseMcpChart(parse(chart.replace("Trend", "A${control}B"))))
        }
        assertNotNull(parseMcpChart(parse(chart.replace("\"unit\":\"s\"", "\"unit\":\"\""))))
    }

    @Test fun remoteArgumentsCannotCarryLocalUriReferences() {
        assertTrue(usesLocalFile(parse("""{"entries":[{"source":"content://docs/private"}]}""")))
        assertTrue(usesLocalFile(parse("""{"file:/sdcard/key.txt":"document"}""")))
        assertTrue(usesLocalFile(parse("""{"url":"ANDROID.RESOURCE://private"}""")))
        assertFalse(usesLocalFile(parse("""{"url":"https://docs.example/document"}""")))
    }

    @Test fun ordinaryObjectSchemasCanBeStoredAsData() {
        assertTrue(supportsMcpOutput(null))
        assertTrue(supportsMcpOutput(parse("""{"type":"object","required":["chartType","series"]}""")))
        assertTrue(supportsMcpOutput(parse("""{"type":"object","required":["success","claimedLocalEventId"]}""")))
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

    @Test fun schemaReferencesValidateBeforeHttpAndAcceptedTextBecomesReopenableArtifact() = runBlocking {
        val directory = kotlin.io.path.createTempDirectory("noema-mcp-test").toFile()
        val files = ReopenedTestFiles(directory)
        val endpoint = McpServerEndpoint("search", URI("https://mcp.example/tools"))
        val calls = mutableListOf<JsonObject>()
        val schema = """{"type":"object","${'$'}defs":{"filter":{"oneOf":[{"type":"null"},{"type":"object","properties":{
            "min":{"type":"number","exclusiveMinimum":0},"fields":{"type":"array","items":{"type":"string"},"uniqueItems":true}},
            "required":["min","fields"],"additionalProperties":false}]}},
            "properties":{"filter":{"${'$'}ref":"#/${'$'}defs/filter"}},"required":["filter"],"additionalProperties":false}"""
        val csv = "station,total\n" + "Spring,24\n".repeat(250) + "Autumn,42"
        val transcript = "rows: " + "x".repeat(3500) + " END"
        val client = McpClient(endpoint, McpHttpPort { request ->
            val envelope = parse(requireNotNull(request.body))
            when (envelope.string("method")) {
                "server/discover" -> response(request, """{"capabilities":{"tools":{}}}""")
                "tools/list" -> response(request, """{"tools":[{"name":"query","inputSchema":$schema}]}""")
                "tools/call" -> {
                    val invocation = requireNotNull(currentCoroutineContext()[McpInvocation])
                    assertTrue(invocation.authorize(request, endpoint.origin, envelope))
                    assertFalse(invocation.authorize(request, endpoint.origin, envelope))
                    calls.add(envelope)
                    response(request, """{"content":[{"type":"text","text":${JsonPrimitive(transcript)}},
                        {"type":"resource","resource":{"uri":"data:text/csv,summary","mimeType":"text/csv","text":${JsonPrimitive(csv)}}}]}""")
                }
                else -> error("Unexpected request")
            }
        })
        try {
            val tool = client.discover().tools.single()
            val scope = SessionScope.Persistent(TurnRef("chat", "turn", "run"))
            fun ctx(id: String) = ToolExecutionContext(scope, id, tool.key, ExecutionGrantRef("gate-"+id, id, 0), 0, null)
            val denied = client.call(tool, parse("""{"filter":{"min":0,"fields":["x","x"]}}"""), ctx("bad"), setOf("user"))
            assertTrue(denied is dev.noema.mcp.McpCallResult.Failure)
            assertTrue(calls.isEmpty())
            val profile = McpServerEntity(endpoint.serverId, "MCP report", endpoint.endpoint.toString(), endpoint.origin, false, false, true, 0)
            val link = RemoteMcpRuntime.Link(profile, endpoint).also { it.client = client
                it.allowed = setOf(tool.key)
            }
            val runtime = AppSkillRuntime().apply {
                val adapter = McpResultCards(files, toolTestStrings()) { _, _, _, _ -> error("Unexpected gallery output") }
                install("mcp.${endpoint.serverId}", listOf(registerRemoteTool(link, tool, adapter, toolTestStrings()) { true }))
                installArtifactRead(toolTestStrings(), files::open)
            }
            val model = ModelProfile("m", "1", "gpt-5.4", URI("https://api.openai.com/v1/responses"), LlmProtocol.OpenAiResponses)
            val disclosure = ModelDisclosureScope(scope, model) { 0 }.apply { register("user-input", ModelDisclosure.AlreadyAuthorized) }
            val session = runtime.session(scope, "MCP report artifact.read", disclosure, emptySet(), null) { 0 }
            session.systemMessage()
            val gates = LocalPermissionEngine(PermissionFactsProvider(session::permissionFacts))
            val args = parse("""{"filter":{"min":0.2,"fields":["name"]}}""")
            val invocation = session.prepareFixtureCall(scope, tool.key.skillId, "query", args) as ToolPreparation.Valid
            val result = gates.runApproved(invocation) as SkillResult.Success
            assertTrue(disclosure.hasUntrustedInput())
            assertEquals(1, calls.size)
            assertEquals(2, result.cards.size)
            assertFalse(result.modelResult.facts.contains(" END"))
            assertFalse(result.modelResult.facts.contains("Autumn,42"))
            val delivered = result.cards.map { it.payload as SkillUiPayload.DeliverableFile }.associateBy { it.mime }
            assertEquals(setOf("text/plain", "text/csv"), delivered.keys)
            for ((mime, tail, full) in listOf(Triple("text/plain", "END", transcript), Triple("text/csv", "Autumn,42", csv))) {
                val id = delivered.getValue(mime).artifactId
                assertEquals(full, requireNotNull(files.open(id, "turn")).bytes.decodeToString())
                assertNull(files.open(id, "another-turn"))
                val page = session.prepareFixtureCall(scope, "artifact.read", "read-${id}",
                    parse("""{"artifactId":"$id","offset":0,"query":"$tail","limit":32}""")) as ToolPreparation.Valid
                val found = gates.runApproved(page) as SkillResult.Success
                assertEquals(id, (found.cards.single().payload as SkillUiPayload.DeliverableFile).artifactId)
                assertTrue(found.modelResult.facts.endsWith(tail))
                assertTrue(found.modelResult.facts.contains("nextOffset=null"))
            }
        } finally {
            client.close(notifyServer = false)
            directory.deleteRecursively()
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
