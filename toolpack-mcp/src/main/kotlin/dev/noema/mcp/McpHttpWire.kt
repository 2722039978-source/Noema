package dev.noema.mcp

import dev.noema.skills.wire.WireJsonException
import dev.noema.skills.wire.WireSseException
import dev.noema.skills.wire.WireSseFailure
import dev.noema.skills.wire.WireSseReader
import dev.noema.skills.wire.parseWireJsonObject
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.nio.charset.CharacterCodingException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

internal class McpHttpRejected(val status: Int, val error: JsonObject?) : IOException("HTTP status $status") {
    val rpcCode get() = error?.integer("code")
    val isLegacyStatus get() = error == null && status in LEGACY_STATUS

    fun asProtocolFailure(): McpException = McpException(when {
        status == 401 || status == 403 -> McpFailureCode.Authentication
        status == 407 -> McpFailureCode.ProxyAuthentication
        status in 300..399 -> McpFailureCode.Denied
        rpcCode == -32022 -> McpFailureCode.IncompatibleProtocol
        else -> McpFailureCode.Server
    }, rpcCode)

    private companion object { val LEGACY_STATUS = setOf(400, 404, 405) }
}

internal data class McpHttpReply(val result: JsonObject, val sessionId: String?)
internal class McpSseDropped(val lastEventId: String?) : IOException("MCP SSE response ended before a result")

internal class McpHttpWire(private val server: McpServerEndpoint, private val transport: McpHttpPort,
    private val progress: (McpProgress) -> Unit = {}) {
    private val responses = ConcurrentHashMap.newKeySet<McpHttpResponse>()

    fun post(
        method: String,
        params: JsonObject,
        protocol: McpProtocol,
        sessionId: String? = null,
        endpoint: URI = server.endpoint,
        authority: McpCallAuthority? = null,
        mirrored: Map<String, String> = emptyMap(),
        notification: Boolean = false,
    ): McpHttpRequest {
        val id = UUID.randomUUID().toString()
        val modern = protocol == McpProtocol.RequestScoped20260728
        val body = buildJsonObject {
            put("jsonrpc", "2.0")
            if (!notification) put("id", id)
            put("method", method)
            val metadata = buildJsonObject {
                if (modern) {
                    put("io.modelcontextprotocol/protocolVersion", protocol.version)
                    put("io.modelcontextprotocol/clientInfo", clientInfo)
                    put("io.modelcontextprotocol/clientCapabilities", emptyObject)
                }
                if (authority != null) put("progressToken", id)
            }
            put("params", if (metadata.isEmpty()) params else JsonObject(params + ("_meta" to metadata)))
        }.toString()
        if (body.encodeToByteArray().size > MAX_REQUEST_BYTES) throw McpException(McpFailureCode.LimitExceeded)
        val headers = buildMap {
            put("Accept", JSON_OR_SSE)
            put("Content-Type", "application/json")
            if (protocol != McpProtocol.LegacySse20241105) put("MCP-Protocol-Version", protocol.version)
            if (sessionId != null) put("Mcp-Session-Id", sessionId)
            if (modern) {
                put("Mcp-Method", method)
                if (method == "tools/call") put("Mcp-Name", encodeHeaderValue(requireNotNull(params.string("name"))))
                putAll(mirrored)
            }
        }
        if (headers.entries.sumOf { it.key.length + it.value.length } > MAX_HEADERS) throw McpException(McpFailureCode.LimitExceeded)
        return McpHttpRequest(server, endpoint, McpHttpMethod.Post, headers, body, id, authority)
    }

    fun eventStream(protocol: McpProtocol, sessionId: String? = null, lastEventId: String? = null,
        authority: McpCallAuthority? = null): McpHttpRequest =
        McpHttpRequest(server, server.endpoint, McpHttpMethod.Get, buildMap {
            put("Accept", "text/event-stream")
            if (protocol != McpProtocol.LegacySse20241105) put("MCP-Protocol-Version", protocol.version)
            if (sessionId != null) put("Mcp-Session-Id", sessionId)
            if (lastEventId != null) put("Last-Event-ID", lastEventId)
        }, null, UUID.randomUUID().toString(), authority)

    fun closeRequest(sessionId: String): McpHttpRequest = McpHttpRequest(server, server.endpoint, McpHttpMethod.Delete,
        mapOf("Accept" to JSON_OR_SSE, "MCP-Protocol-Version" to McpProtocol.Session20251125.version, "Mcp-Session-Id" to sessionId),
        null, UUID.randomUUID().toString(), null)

    suspend fun open(request: McpHttpRequest): McpHttpResponse = transport.exchange(request).also { responses.add(it) }

    suspend fun reply(request: McpHttpRequest, protocol: McpProtocol, allowReadResumption: Boolean = false): McpHttpReply = withinRpc {
        try {
            consume(open(request)) { response ->
                requireSuccess(response)
                val body = response.body ?: invalidMcp()
                val payload = when (contentType(response)) {
                    "application/json" -> wireObject(readBounded(body))
                    "text/event-stream" -> readFinalSse(WireSseReader(body, MAX_RESPONSE_BYTES), request, progress)
                    else -> invalidMcp()
                }
                McpHttpReply(rpcResult(payload, request.requestId), sessionHeader(response))
            }
        } catch (drop: McpSseDropped) {
            val eventId = drop.lastEventId
            if (protocol != McpProtocol.Session20251125 || !allowReadResumption || !transport.permitsResultResumption() || eventId == null || !validSessionValue(eventId)) throw drop
            val get = eventStream(protocol, request.headers["Mcp-Session-Id"], eventId, request.authority)
            consume(open(get)) { response ->
                requireSse(response)
                val payload = readFinalSse(WireSseReader(requireNotNull(response.body), MAX_RESPONSE_BYTES), request, progress)
                McpHttpReply(rpcResult(payload, request.requestId), sessionHeader(response))
            }
        }
    }

    suspend fun acknowledge(request: McpHttpRequest) = withinRpc {
        consume(open(request)) { response ->
            requireSuccess(response)
            if (response.status != 202 || response.body?.read()?.let { it != -1 } == true) invalidMcp()
        }
    }

    suspend fun <T> consume(response: McpHttpResponse, retain: Boolean = false, operation: (McpHttpResponse) -> T): T = coroutineScope {
        val completed = AtomicBoolean(false)
        val closer = launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { if (!completed.get()) release(response) }
        }
        try {
            val result = withContext(Dispatchers.IO) { operation(response) }
            completed.set(true)
            result
        } finally {
            if (!retain || !completed.get()) release(response)
            closer.cancel()
        }
    }

    fun release(response: McpHttpResponse) {
        responses.remove(response)
        runCatching { response.close() }
    }

    fun cancelOpenResponses() { responses.toList().forEach(::release) }

    fun requireSse(response: McpHttpResponse) {
        requireSuccess(response)
        if (contentType(response) != "text/event-stream" || response.body == null) invalidMcp()
    }

    fun requireSuccess(response: McpHttpResponse) {
        if (response.status in 200..299) return
        val body = response.body?.let { readBounded(it, MAX_ERROR_BYTES) }.orEmpty()
        val parsed = try { wireObject(body) } catch (_: McpException) { null }
        val error = parsed?.takeIf { it.string("jsonrpc") == "2.0" }?.get("error") as? JsonObject
        throw McpHttpRejected(response.status, error)
    }

    companion object {
        const val MAX_RESPONSE_BYTES = 4 * 1024 * 1024
        private const val MAX_ERROR_BYTES = 64 * 1024
        private const val MAX_REQUEST_BYTES = 192 * 1024
        private const val MAX_HEADERS = 16 * 1024
        private const val MAX_SSE_MESSAGES = 512
        private const val JSON_OR_SSE = "application/json, text/event-stream"
        val emptyObject = JsonObject(emptyMap())
        val clientInfo = buildJsonObject { put("name", "Noema"); put("version", "1") }

        fun initializeParams(protocol: McpProtocol): JsonObject = buildJsonObject {
            put("protocolVersion", protocol.version)
            put("capabilities", emptyObject)
            put("clientInfo", clientInfo)
        }

        suspend fun <T : Any> withinRpc(operation: suspend () -> T): T = withTimeoutOrNull(45_000L) { operation() }
            ?: throw McpException(McpFailureCode.Transport)

        fun validSessionValue(value: String) = value.length in 1..512 && value.all { it in '!'..'~' }

        fun wireObject(value: String): JsonObject = try { parseWireJsonObject(value) }
        catch (_: WireJsonException) { invalidMcp() }

        fun readFrame(reader: WireSseReader) = try { reader.next() } catch (failure: WireSseException) {
            if (failure.failure == WireSseFailure.TooLarge) throw McpException(McpFailureCode.LimitExceeded)
            if (failure.failure == WireSseFailure.Truncated) throw McpSseDropped(null)
            invalidMcp()
        }

        fun rpcResult(body: JsonObject, id: String): JsonObject {
            if (body.string("jsonrpc") != "2.0" || body["id"] != JsonPrimitive(id) || "method" in body) invalidMcp()
            val error = body["error"]
            if (error != null) {
                if ("result" in body || error !is JsonObject || error.string("message") == null) invalidMcp()
                throw McpException(McpFailureCode.Server, error.integer("code") ?: invalidMcp())
            }
            val result = body["result"] as? JsonObject ?: invalidMcp()
            when (result["resultType"]) {
                null, JsonPrimitive("complete") -> Unit
                JsonPrimitive("input_required") -> throw McpException(McpFailureCode.UnsupportedInput)
                else -> invalidMcp()
            }
            if ("inputRequests" in result || "requestState" in result) throw McpException(McpFailureCode.UnsupportedInput)
            return result
        }

        private fun sessionHeader(response: McpHttpResponse): String? = response.header("Mcp-Session-Id")?.also {
            if (!validSessionValue(it)) invalidMcp()
        }

        private fun contentType(response: McpHttpResponse): String? = response.header("Content-Type")
            ?.substringBefore(';')?.trim()?.lowercase(java.util.Locale.ROOT)

        private fun readFinalSse(reader: WireSseReader, request: McpHttpRequest, progress: (McpProgress) -> Unit): JsonObject {
            var lastId: String? = null
            var responseBytes = 0
            try {
                repeat(MAX_SSE_MESSAGES) {
                    val event = readFrame(reader) ?: throw McpSseDropped(lastId)
                    if (event.id != null) lastId = event.id
                    responseBytes += event.data.encodeToByteArray().size
                    if (responseBytes > MAX_RESPONSE_BYTES) throw McpException(McpFailureCode.LimitExceeded)
                    val payload = wireObject(event.data)
                    if (payload.string("jsonrpc") != "2.0") invalidMcp()
                    if ("id" in payload) return payload
                    if (payload.string("method")?.startsWith("notifications/") != true) invalidMcp()
                    if (payload.string("method") == "notifications/progress" && request.authority != null) {
                        val params = payload["params"] as? JsonObject
                        if (params?.string("progressToken") == request.requestId) {
                            fun amount(key: String) = (params[key] as? JsonPrimitive)?.takeUnless { it.isString }
                                ?.content?.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 }
                            val done = amount("progress")
                            val total = amount("total")
                            if (done != null && (total == null || done <= total)) progress(McpProgress(request.authority.callId, done, total))
                        }
                    }
                }
            } catch (failure: McpSseDropped) {
                throw McpSseDropped(lastId ?: failure.lastEventId)
            } catch (failure: IOException) {
                if (failure is McpException || failure is McpHttpRejected) throw failure
                throw McpSseDropped(lastId)
            }
            throw McpException(McpFailureCode.LimitExceeded)
        }

        private fun readBounded(input: InputStream, cap: Int = MAX_RESPONSE_BYTES): String {
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (count == 0) throw IOException("MCP stream made no progress")
                if (count > cap - output.size()) throw McpException(McpFailureCode.LimitExceeded)
                output.write(buffer, 0, count)
            }
            return try { output.toByteArray().decodeToString(throwOnInvalidSequence = true) }
            catch (_: CharacterCodingException) { invalidMcp() }
        }
    }
}

internal fun JsonObject.integer(name: String): Int? = (get(name) as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
