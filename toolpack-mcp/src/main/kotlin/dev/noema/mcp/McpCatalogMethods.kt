package dev.noema.mcp

import dev.noema.skills.SkillKey
import kotlinx.serialization.json.*

/** These tool definitions come only from this client and are bound to an advertised server capability. */
internal fun catalogMethods(server: McpServerEndpoint, capabilities: Set<String>): List<McpToolDefinition> {
    val methods = listOf("resources/list", "resources/read", "prompts/list", "prompts/get")
    return methods.filter { it.substringBefore('/') in capabilities }.map { method ->
        val schema = buildJsonObject {
            put("type", "object")
            put("additionalProperties", false)
            putJsonObject("properties") {
                fun stringField(key: String, limit: Int) = putJsonObject(key) {
                    put("type", "string"); put("maxLength", limit); put("minLength", 1)
                }
                when (method) {
                    "resources/read" -> stringField("uri", 2048)
                    "prompts/get" -> {
                        stringField("name", 128)
                        putJsonObject("arguments") {
                            put("type", "object"); putJsonObject("additionalProperties") { put("type", "string") }
                        }
                    }
                    else -> stringField("cursor", 1024)
                }
            }
            if (method == "resources/read" || method == "prompts/get") putJsonArray("required") {
                add(if (method == "resources/read") "uri" else "name")
            }
        }
        val hash = mcpSha256(server.endpoint.toASCIIString() + "\n" + server.revision + "\n" + method + "\n" + schema)
        McpToolDefinition(method, method, "Read MCP " + method, schema, null,
            SkillKey("mcp." + server.serverId + ".catalog." + method.replace('/', '.'), server.revision.toString(), hash),
            emptyList(), readOnlyHint = true, rpcMethod = method)
    }
}

internal fun catalogResult(method: String, response: JsonObject): McpCallResult.Complete {
    if (method == "resources/read") {
        val items = response["contents"] as? JsonArray ?: invalidMcp()
        if (items.size > 128) invalidMcp()
        val blocks = items.map {
            val item = it as? JsonObject ?: invalidMcp()
            val text = item.string("text")
            val blob = item.string("blob")
            if ((text == null) == (blob == null)) invalidMcp()
            McpContent.Resource(item.string("mimeType"), text, blob)
        }
        return McpCallResult.Complete(null, blocks)
    }
    val field = when (method) {
        "resources/list" -> "resources"
        "prompts/list" -> "prompts"
        "prompts/get" -> "messages"
        else -> invalidMcp()
    }
    if (response[field] !is JsonArray) invalidMcp()
    // A remote prompt is displayed and disclosed as data. It has no system role or approval authority.
    return McpCallResult.Complete(response, emptyList())
}

