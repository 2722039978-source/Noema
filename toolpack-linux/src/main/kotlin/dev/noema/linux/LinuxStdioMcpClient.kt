package dev.noema.linux

import dev.noema.skills.LocalJsonSchema
import dev.noema.skills.SkillEffect
import dev.noema.skills.ToolEffectState
import dev.noema.skills.wire.WireJsonException
import dev.noema.skills.wire.parseWireJsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.charset.CharacterCodingException
import java.util.Base64
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

data class LinuxMcpTool(
    val name: String,
    val title: String,
    val description: String,
    val inputSchema: JsonObject,
    val outputSchema: JsonObject?,
)

data class LinuxMcpDiscovery(val protocolVersion: String, val tools: List<LinuxMcpTool>, val rejectedTools: Int)

sealed interface LinuxMcpCallResult {
    data class Complete(val content: JsonArray, val structuredContent: JsonObject?) : LinuxMcpCallResult
    data class Failed(val failure: LinuxMcpFailure, val effect: ToolEffectState) : LinuxMcpCallResult
}

enum class LinuxMcpFailure {
    Closed,
    IncompatibleProtocol,
    InvalidResponse,
    StaleTool,
    UnsupportedInput,
    UnsupportedOutput,
    LimitExceeded,
    CredentialsRevoked,
    ConnectionLost,
    Timeout,
    Server,
}

class LinuxMcpException(val failure: LinuxMcpFailure) : IOException(failure.name)

/** A client for one explicitly configured server process on one exec channel. */
class LinuxStdioMcpClient(private val channel: LinuxStdioChannel) : AutoCloseable {
    private val gate = Mutex()
    private val closed = AtomicBoolean(false)
    private val stdout = BufferedInputStream(channel.stdout)
    private var nextId = 1L
    private var protocol: String? = null
    private var tools = emptyMap<String, LinuxMcpTool>()
    private var toolRevision = 0L

    suspend fun discover(): LinuxMcpDiscovery = gate.withLock {
        requireOpen()
        try {
            val version = protocol ?: initialize()
            val revision = toolRevision
            val listed = linkedMapOf<String, LinuxMcpTool>()
            val toolNames = mutableSetOf<String>()
            val cursors = mutableSetOf<String>()
            var total = 0
            var rejected = 0
            var cursor: String? = null
            repeat(MAX_PAGES) {
                val page = request("tools/list", buildJsonObject { cursor?.let { put("cursor", it) } })
                val entries = page["tools"] as? JsonArray ?: invalid()
                total += entries.size
                if (total > MAX_TOOLS) mcpFailure(LinuxMcpFailure.LimitExceeded)
                for (entry in entries) {
                    val descriptor = entry as? JsonObject
                    val name = descriptor?.string("name")
                    if (name != null && !toolNames.add(name)) invalid()
                    val tool = descriptor?.let(::parseTool)
                    if (tool == null) rejected++ else listed[tool.name] = tool
                }
                val next = page["nextCursor"]
                if (next == null || next == JsonNull) {
                    if (revision != toolRevision) mcpFailure(LinuxMcpFailure.StaleTool)
                    tools = listed.toMap()
                    return@withLock LinuxMcpDiscovery(version, Collections.unmodifiableList(listed.values.toList()), rejected)
                }
                val value = page.string("nextCursor") ?: invalid()
                if (value.isBlank() || value.length > 1024 || !cursors.add(value)) invalid()
                cursor = value
            }
            mcpFailure(LinuxMcpFailure.LimitExceeded)
        } catch (failure: Exception) {
            close()
            throw failure
        }
    }

    suspend fun call(
        toolName: String,
        arguments: JsonObject,
        effect: SkillEffect = SkillEffect.Unknown,
    ): LinuxMcpCallResult = gate.withLock {
        if (closed.get()) return@withLock refused(LinuxMcpFailure.Closed)
        val tool = tools[toolName] ?: return@withLock refused(LinuxMcpFailure.StaleTool)
        val snapshot = try {
            val encoded = arguments.toString()
            if (encoded.encodeToByteArray(throwOnInvalidSequence = true).size > ARGUMENT_BYTES) {
                return@withLock refused(LinuxMcpFailure.LimitExceeded)
            }
            parseWireJsonObject(encoded)
        } catch (_: IllegalArgumentException) {
            return@withLock refused(LinuxMcpFailure.UnsupportedInput)
        } catch (_: CharacterCodingException) {
            return@withLock refused(LinuxMcpFailure.UnsupportedInput)
        }
        if (!LocalJsonSchema.accepts(tool.inputSchema, snapshot)) {
            return@withLock refused(LinuxMcpFailure.UnsupportedInput)
        }
        var attempted = false
        try {
            val result = request("tools/call", buildJsonObject {
                put("name", tool.name)
                put("arguments", snapshot)
            }) { attempted = true }
            parseCallResult(tool, result)
        } catch (failure: CancellationException) {
            close()
            throw failure
        } catch (failure: LinuxMcpException) {
            close()
            val state = when {
                !attempted -> ToolEffectState.NotDispatched
                effect == SkillEffect.Read -> ToolEffectState.Dispatched
                else -> ToolEffectState.EffectUnknown
            }
            LinuxMcpCallResult.Failed(failure.failure, state)
        }
    }

    fun stderrSnapshot(): LinuxOutput = channel.stderrSnapshot()

    override fun close() {
        if (closed.compareAndSet(false, true)) channel.close()
    }

    private suspend fun initialize(): String {
        val reply = request("initialize", buildJsonObject {
            put("protocolVersion", PREFERRED_PROTOCOL)
            put("capabilities", EMPTY_OBJECT)
            put("clientInfo", buildJsonObject {
                put("name", "Noema")
                put("version", "0.1.6")
            })
        })
        val version = reply.string("protocolVersion")?.takeIf { it in SUPPORTED_PROTOCOLS }
            ?: mcpFailure(LinuxMcpFailure.IncompatibleProtocol)
        val capabilities = reply["capabilities"] as? JsonObject ?: invalid()
        val info = reply["serverInfo"] as? JsonObject ?: invalid()
        if (capabilities["tools"] !is JsonObject || info.string("name").isNullOrBlank() || info.string("version").isNullOrBlank()) {
            mcpFailure(LinuxMcpFailure.IncompatibleProtocol)
        }
        withinRpc {
            send(buildJsonObject {
                put("jsonrpc", "2.0")
                put("method", "notifications/initialized")
            })
        }
        protocol = version
        return version
    }

    private suspend fun request(method: String, parameters: JsonObject, onAttempt: () -> Unit = {}): JsonObject {
        val id = JsonPrimitive(nextId++)
        return withinRpc {
            val request = buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", id)
                put("method", method)
                put("params", parameters)
            }
            send(request, onAttempt)
            response(id)
        }
    }

    private fun send(message: JsonObject, onAttempt: () -> Unit = {}) {
        val encoded = (message.toString() + '\n').encodeToByteArray(throwOnInvalidSequence = true)
        if (encoded.size > ARGUMENT_BYTES + 2048) mcpFailure(LinuxMcpFailure.LimitExceeded)
        requireOpen()
        (channel as? SshStdioChannel)?.requireWritable()
        onAttempt()
        channel.stdin.write(encoded)
        channel.stdin.flush()
    }

    private fun response(id: JsonPrimitive): JsonObject {
        var bytes = 0
        repeat(MAX_SIDE_MESSAGES + 1) {
            val frame = readFrame()
            bytes += frame.size + 1
            if (bytes > MAX_RESPONSE_BYTES) mcpFailure(LinuxMcpFailure.LimitExceeded)
            val body = try {
                parseWireJsonObject(frame.decodeToString(throwOnInvalidSequence = true))
            } catch (_: WireJsonException) {
                invalid()
            } catch (_: CharacterCodingException) {
                invalid()
            }
            if (body.string("jsonrpc") != "2.0") invalid()
            if ("method" in body) {
                sideMessage(body)
            } else {
                if (body["id"] != id || ("result" in body) == ("error" in body)) invalid()
                if ("error" in body) {
                    val error = body["error"] as? JsonObject ?: invalid()
                    val code = error["code"] as? JsonPrimitive ?: invalid()
                    if (code.isString || code.intOrNull == null || error.string("message") == null) invalid()
                    mcpFailure(LinuxMcpFailure.Server)
                }
                return body["result"] as? JsonObject ?: invalid()
            }
        }
        mcpFailure(LinuxMcpFailure.LimitExceeded)
    }

    private fun sideMessage(message: JsonObject) {
        val method = message.string("method")?.takeIf { it.isNotBlank() && it.length <= 256 } ?: invalid()
        if ("result" in message || "error" in message) invalid()
        val parameters = message["params"]
        if (parameters != null && parameters !is JsonObject && parameters !is JsonArray) invalid()
        val id = message["id"]
        if (id == null) {
            if (method == "notifications/tools/list_changed") {
                tools = emptyMap()
                toolRevision++
            }
            return
        }
        if (id !is JsonPrimitive || id == JsonNull || (!id.isString && !id.content.matches(INTEGER_ID))) invalid()
        send(buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            if (method == "ping") put("result", EMPTY_OBJECT) else put("error", buildJsonObject {
                put("code", -32601)
                put("message", "Method not found")
            })
        })
    }

    private fun readFrame(): ByteArray {
        requireOpen()
        val buffer = ByteArrayOutputStream(4096)
        while (true) {
            when (val value = stdout.read()) {
                -1 -> mcpFailure(LinuxMcpFailure.ConnectionLost)
                '\n'.code -> return buffer.toByteArray()
                else -> {
                    if (buffer.size() == FRAME_BYTES) mcpFailure(LinuxMcpFailure.LimitExceeded)
                    buffer.write(value)
                }
            }
        }
    }

    private suspend fun <T : Any> withinRpc(action: () -> T): T = try {
        withTimeoutOrNull(20_000) { interruptibleSsh(::abort, action) } ?: mcpFailure(LinuxMcpFailure.Timeout)
    } catch (failure: LinuxMcpException) {
        currentCoroutineContext().ensureActive()
        throw failure
    } catch (failure: LinuxTransportException) {
        currentCoroutineContext().ensureActive()
        mcpFailure(if (failure.failure == LinuxTransportFailure.CredentialsRevoked) LinuxMcpFailure.CredentialsRevoked
            else LinuxMcpFailure.ConnectionLost)
    } catch (_: IOException) {
        currentCoroutineContext().ensureActive()
        mcpFailure(LinuxMcpFailure.ConnectionLost)
    }

    private fun abort() {
        (channel as? SshStdioChannel)?.abort()
        close()
    }

    private fun requireOpen() {
        if (closed.get()) mcpFailure(LinuxMcpFailure.Closed)
    }

    private fun refused(failure: LinuxMcpFailure) = LinuxMcpCallResult.Failed(failure, ToolEffectState.NotDispatched)
}

private fun parseTool(value: JsonObject): LinuxMcpTool? {
    val name = value.string("name")?.takeIf { it.matches(TOOL_NAME) } ?: return null
    val input = value["inputSchema"] as? JsonObject ?: return null
    if (input.string("type") != "object" || !LocalJsonSchema.acceptsDefinition(input)) return null
    val output = value["outputSchema"]?.let { it as? JsonObject ?: return null }
    if (output != null && !LocalJsonSchema.acceptsDefinition(output)) return null
    val title = value.string("title").orEmpty().let(::displayText).ifBlank { name }
    val description = value.string("description").orEmpty().let(::displayText)
    return LinuxMcpTool(name, title, description, freeze(input) as JsonObject, output?.let { freeze(it) as JsonObject })
}

private fun parseCallResult(tool: LinuxMcpTool, result: JsonObject): LinuxMcpCallResult.Complete {
    result["isError"]?.let {
        val error = (it as? JsonPrimitive)?.takeUnless { flag -> flag.isString }?.booleanOrNull ?: invalid()
        if (error) mcpFailure(LinuxMcpFailure.Server)
    }
    val structured = result["structuredContent"]?.let { it as? JsonObject ?: invalid() }
    if (tool.outputSchema != null && (structured == null || !LocalJsonSchema.accepts(tool.outputSchema, structured))) {
        mcpFailure(LinuxMcpFailure.UnsupportedOutput)
    }
    val content = result["content"]?.let { it as? JsonArray ?: invalid() }
    if (content == null && structured == null) invalid()
    if (content != null) {
        if (content.size > MAX_CONTENT_BLOCKS) mcpFailure(LinuxMcpFailure.LimitExceeded)
        if (!content.all(::validContent)) mcpFailure(LinuxMcpFailure.UnsupportedOutput)
    }
    return LinuxMcpCallResult.Complete(content?.let { freeze(it) as JsonArray } ?: JsonArray(emptyList()),
        structured?.let { freeze(it) as JsonObject })
}

private fun validContent(element: JsonElement): Boolean {
    val content = element as? JsonObject ?: return false
    return when (content.string("type")) {
        "text" -> content.string("text") != null
        "image", "audio" -> {
            val type = content.string("type")
            content.string("mimeType")?.startsWith("$type/") == true && validBase64(content.string("data"))
        }
        "resource_link" -> validResourceLocator(content) && !content.string("name").isNullOrBlank()
        "resource" -> {
            val resource = content["resource"] as? JsonObject ?: return false
            val text = resource.string("text")
            val blob = resource.string("blob")
            validResourceLocator(resource) && ((text != null && blob == null) || (text == null && validBase64(blob)))
        }
        else -> false
    }
}

private fun validResourceLocator(resource: JsonObject): Boolean =
    resource.string("uri")?.let { it.isNotBlank() && it.length <= 2048 && it.none(Char::isISOControl) } == true

private fun validBase64(value: String?): Boolean = value != null && value.isNotEmpty() && try {
    Base64.getDecoder().decode(value)
    true
} catch (_: IllegalArgumentException) {
    false
}

private fun displayText(value: String): String = value.filterNot(Char::isISOControl).trim().take(256)

private fun freeze(value: JsonElement): JsonElement = when (value) {
    is JsonObject -> JsonObject(Collections.unmodifiableMap(value.mapValues { freeze(it.value) }))
    is JsonArray -> JsonArray(Collections.unmodifiableList(value.map(::freeze)))
    else -> value
}

private fun JsonObject.string(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun invalid(): Nothing = mcpFailure(LinuxMcpFailure.InvalidResponse)
private fun mcpFailure(failure: LinuxMcpFailure): Nothing = throw LinuxMcpException(failure)

private val EMPTY_OBJECT = JsonObject(emptyMap())
private val TOOL_NAME = Regex("[A-Za-z0-9._-]{1,128}")
private val INTEGER_ID = Regex("-?(0|[1-9][0-9]{0,18})")
private const val PREFERRED_PROTOCOL = "2025-11-25"
private val SUPPORTED_PROTOCOLS = setOf(PREFERRED_PROTOCOL, "2025-06-18", "2025-03-26", "2024-11-05")
private const val MAX_PAGES = 16
private const val MAX_TOOLS = 256
private const val MAX_SIDE_MESSAGES = 32
private const val MAX_CONTENT_BLOCKS = 128
private const val ARGUMENT_BYTES = 128 * 1024
private const val FRAME_BYTES = 1024 * 1024
private const val MAX_RESPONSE_BYTES = 2 * FRAME_BYTES
