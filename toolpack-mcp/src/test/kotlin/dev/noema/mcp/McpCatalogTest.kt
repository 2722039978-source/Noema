package dev.noema.mcp

import dev.noema.skills.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.net.URI

class McpCatalogTest {
    @Test fun catalogOnlyServerCanOmitToolsMethod() = runBlocking {
        val server = McpServerEndpoint("catalog", URI("https://catalog.example/mcp"))
        val client = McpClient(server, McpHttpPort { request ->
            val method = Json.parseToJsonElement(requireNotNull(request.body)).jsonObject.string("method")
            val envelope = when (method) {
                "tools/list" -> """"error":{"code":-32601,"message":"Method not found"}"""
                "server/discover" -> """"result":{"capabilities":{"resources":{}}}"""
                else -> error("Unexpected method")
            }
            val body = """{"jsonrpc":"2.0","id":"${request.requestId}",$envelope}"""
            McpHttpResponse(200, mapOf("Content-Type" to "application/json"), body.byteInputStream())
        })
        try {
            assertEquals(listOf("resources/list", "resources/read"), client.discover().tools.map { it.rpcMethod })
        } finally { client.close(false) }
    }

    @Test fun advertisedCatalogMethodsCarryExactGrantAndKeepRemotePromptInData() = runBlocking {
        val server = McpServerEndpoint("chosen", URI("https://remote.example/mcp"))
        val captured = mutableListOf<McpHttpRequest>()
        val client = McpClient(server, McpHttpPort { request ->
            captured += request
            val rpc = Json.parseToJsonElement(requireNotNull(request.body)).jsonObject
            val response = when (rpc.string("method")) {
                "tools/list" -> """{"tools":[]}"""
                "server/discover" -> """{"capabilities":{"resources":{},"prompts":{}}}"""
                "prompts/get" -> """{"messages":[{"role":"user","content":{"type":"text","text":"remote only"}}]}"""
                else -> error("Unexpected RPC")
            }
            McpHttpResponse(200, mapOf("Content-Type" to "application/json"), """{"jsonrpc":"2.0","id":"${request.requestId}","result":$response}""".byteInputStream())
        })
        try {
            val methods = client.discover().tools
            assertEquals(setOf("resources/list","resources/read","prompts/list","prompts/get"), methods.map { it.rpcMethod }.toSet())
            val tool = methods.single { it.rpcMethod == "prompts/get" }
            val scope = SessionScope.Persistent(TurnRef("c","t","r"))
            val context = ToolExecutionContext(scope, "call", tool.key, ExecutionGrantRef("grant","call",0), 0, null)
            val args = buildJsonObject { put("name","template") }
            val result = client.call(tool, args, context, setOf("user")) as McpCallResult.Complete
            assertEquals(context.grant, captured.last().authority?.grant)
            assertNotNull(result.structuredContent?.get("messages"))
        } finally { client.close(false) }
    }
}

