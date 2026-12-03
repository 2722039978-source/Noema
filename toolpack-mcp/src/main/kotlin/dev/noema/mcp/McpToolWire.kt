package dev.noema.mcp

import dev.noema.skills.LocalJsonSchema
import dev.noema.skills.SkillKey
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import java.math.BigInteger
import java.util.Base64
import java.util.Collections
import java.util.Locale

internal fun parseTool(server: McpServerEndpoint, value: JsonElement): McpToolDefinition? = try {
    parseDefinition(server, value as? JsonObject ?: invalidMcp())
} catch (_: IllegalArgumentException) {
    null
} catch (_: McpException) {
    null
}

private fun parseDefinition(server: McpServerEndpoint, tool: JsonObject): McpToolDefinition {
    val name = tool.string("name") ?: invalidMcp()
    require(name.isNotBlank() && name.codePointCount(0, name.length) <= 128 && name.none(Char::isISOControl))
    val title = boundedText(tool.string("title") ?: name, 40).ifBlank { boundedText(name, 40) }
    val description = boundedText(tool.string("description") ?: title, 96).ifBlank { title }
    val schema = tool["inputSchema"] as? JsonObject ?: invalidMcp()
    val headers = mutableListOf<McpParameterHeader>()
    val stripped = stripParameterHeaders(schema, emptyList(), headers)
    require(countHeaderAnnotations(schema) == headers.size)
    require(headers.size <= 16 && headers.distinctBy { it.name.lowercase(Locale.ROOT) }.size == headers.size)
    require(stripped.string("type") == "object" && LocalJsonSchema.acceptsDefinition(stripped))
    val output = tool["outputSchema"]?.let { it as? JsonObject ?: invalidMcp() }
    require(output == null || LocalJsonSchema.acceptsDefinition(output))
    val digest = mcpSha256("${server.endpoint.toASCIIString()}\n${server.revision}\n${canonical(tool)}")
    val key = SkillKey("mcp.${server.serverId}.${mcpSha256(name).take(24)}", "${server.revision}-${digest.take(16)}", digest)
    val annotations = tool["annotations"] as? JsonObject
    fun hint(field: String) = (annotations?.get(field) as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
    return McpToolDefinition(name, title, description, freeze(stripped) as JsonObject, output?.let { freeze(it) as JsonObject }, key,
        Collections.unmodifiableList(headers.toList()), hint("readOnlyHint"), hint("destructiveHint"))
}

internal fun toolRequestHeaders(tool: McpToolDefinition, arguments: JsonObject): Map<String, String> = buildMap {
    check(LocalJsonSchema.accepts(tool.inputSchema, arguments))
    for (header in tool.parameterHeaders) {
        var value: JsonElement = arguments
        var present = true
        for (segment in header.path) {
            val next = (value as? JsonObject)?.get(segment)
            if (next == null) {
                present = false
                break
            }
            value = next
        }
        if (!present) continue
        val primitive = value as? JsonPrimitive ?: invalidMcp()
        val text = when (header.type) {
            "string" -> primitive.content.takeIf { primitive.isString } ?: invalidMcp()
            "boolean" -> primitive.booleanOrNull?.takeIf { !primitive.isString }?.toString() ?: invalidMcp()
            "integer" -> {
                val number = try { primitive.content.toBigDecimal().toBigIntegerExact() }
                catch (_: ArithmeticException) { invalidMcp() }
                require(!primitive.isString && number.abs() <= safeInteger)
                number.toString()
            }
            else -> error("Unsupported mirrored header type")
        }
        put("Mcp-Param-${header.name}", encodeHeaderValue(text))
    }
}

internal fun encodeHeaderValue(value: String): String {
    val sentinel = value.startsWith("=?base64?") && value.endsWith("?=")
    if (!sentinel && value.trim() == value && value.all { it == '\t' || it in ' '..'~' }) return value
    return "=?base64?${Base64.getEncoder().encodeToString(value.encodeToByteArray())}?="
}

internal fun callResult(tool: McpToolDefinition, result: JsonObject): McpCallResult.Complete {
    if ((result["isError"] as? JsonPrimitive)?.booleanOrNull == true) throw McpException(McpFailureCode.Server)
    val structured = result["structuredContent"]?.let { it as? JsonObject ?: invalidMcp() }
    if (tool.outputSchema != null && structured != null && !LocalJsonSchema.accepts(tool.outputSchema, structured)) {
        throw McpException(McpFailureCode.UnsupportedOutput)
    }
    val jsonContent = result["content"]?.let { it as? JsonArray ?: invalidMcp() }.orEmpty()
    if (jsonContent.size > 128) throw McpException(McpFailureCode.LimitExceeded)
    val content = jsonContent.map { element ->
        val block = element as? JsonObject ?: invalidMcp()
        when (block.string("type")) {
            "text" -> McpContent.Text(block.string("text") ?: invalidMcp())
            "image" -> McpContent.Image(block.string("mimeType")?.takeIf { it.startsWith("image/") } ?: invalidMcp(),
                checkedBase64(block.string("data") ?: invalidMcp()))
            "resource" -> {
                val resource = block["resource"] as? JsonObject ?: invalidMcp()
                val text = resource.string("text")
                val bytes = resource.string("blob")?.let(::checkedBase64)
                if ((text == null) == (bytes == null)) throw McpException(McpFailureCode.UnsupportedOutput)
                McpContent.Resource(resource.string("mimeType"), text, bytes)
            }
            else -> throw McpException(McpFailureCode.UnsupportedOutput)
        }
    }
    if (structured == null && content.isEmpty()) throw McpException(McpFailureCode.UnsupportedOutput)
    return McpCallResult.Complete(structured?.let { freeze(it) as JsonObject }, Collections.unmodifiableList(content))
}

internal fun JsonObject.string(name: String): String? = (get(name) as? JsonPrimitive)?.let { it.content.takeIf { _ -> it.isString } }

internal fun invalidMcp(): Nothing = throw McpException(McpFailureCode.InvalidResponse)

private fun stripParameterHeaders(schema: JsonObject, path: List<String>, headers: MutableList<McpParameterHeader>): JsonObject {
    require(path.size <= 16)
    val extension = schema["x-mcp-header"]
    if (extension != null) {
        val name = schema.string("x-mcp-header") ?: invalidMcp()
        val type = schema.string("type") ?: invalidMcp()
        require(path.isNotEmpty() && name.length in 1..64 && name.all(::headerCharacter) && type in setOf("string", "integer", "boolean"))
        headers += McpParameterHeader(name, path, type)
    }
    val properties = schema["properties"] as? JsonObject
    val stripped = schema - "x-mcp-header"
    if (properties == null) return JsonObject(stripped)
    return JsonObject(stripped + ("properties" to JsonObject(properties.mapValues { (segment, entry) ->
        stripParameterHeaders(entry as? JsonObject ?: invalidMcp(), path + segment, headers)
    })))
}

private fun countHeaderAnnotations(value: JsonElement): Int = when (value) {
    is JsonObject -> value.entries.sumOf { (name, child) -> (if (name == "x-mcp-header") 1 else 0) + countHeaderAnnotations(child) }
    is JsonArray -> value.sumOf(::countHeaderAnnotations)
    else -> 0
}

private fun freeze(value: JsonElement): JsonElement = when (value) {
    is JsonObject -> JsonObject(Collections.unmodifiableMap(value.mapValues { freeze(it.value) }))
    is JsonArray -> JsonArray(Collections.unmodifiableList(value.map(::freeze)))
    else -> value
}

private fun canonical(value: JsonElement): JsonElement = when (value) {
    is JsonObject -> JsonObject(value.toSortedMap().mapValues { canonical(it.value) })
    is JsonArray -> JsonArray(value.map(::canonical))
    else -> value
}

private fun checkedBase64(data: String): String {
    if (data.length > 4 * 1024 * 1024 || data.isEmpty()) throw McpException(McpFailureCode.LimitExceeded)
    try { Base64.getDecoder().decode(data) } catch (_: IllegalArgumentException) { invalidMcp() }
    return data
}

private fun boundedText(text: String, count: Int): String = text.filterNot(Char::isISOControl).trim().let {
    it.substring(0, it.offsetByCodePoints(0, minOf(count, it.codePointCount(0, it.length))))
}

private fun headerCharacter(value: Char): Boolean = value in 'a'..'z' || value in 'A'..'Z' || value in '0'..'9' || value in "!#$%&'*+-.^_`|~"
private val safeInteger = BigInteger("9007199254740991")
