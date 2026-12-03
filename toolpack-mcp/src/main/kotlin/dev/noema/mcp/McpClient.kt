package dev.noema.mcp

import dev.noema.skills.LocalJsonSchema
import dev.noema.skills.SessionScope
import dev.noema.skills.SkillEffect
import dev.noema.skills.ToolEffectState
import dev.noema.skills.ToolExecutionContext
import dev.noema.skills.wire.WireSseReader
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.net.URI
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

class McpClient(private val server: McpServerEndpoint, transport: McpHttpPort, onProgress: (McpProgress) -> Unit) {
    constructor(server: McpServerEndpoint, transport: McpHttpPort) : this(server, transport, {})
    private sealed interface Link {
        val protocol: McpProtocol
        val supportsUpdates: Boolean

        data class Modern(override val supportsUpdates: Boolean) : Link {
            override val protocol = McpProtocol.RequestScoped20260728
        }

        data class Session(val id: String?, override val supportsUpdates: Boolean) : Link {
            override val protocol = McpProtocol.Session20251125
        }

        data class Legacy(val stream: McpLegacySse, override val supportsUpdates: Boolean) : Link {
            override val protocol = McpProtocol.LegacySse20241105
        }
    }

    private data class Negotiated(val link: Link, val firstPage: JsonObject? = null)
    private data class Invocation(val scope: SessionScope, val callId: String, val epoch: Long)

    private val gate = Mutex()
    private val wire = McpHttpWire(server, transport, onProgress)
    private val closed = AtomicBoolean(false)
    private val operations = ConcurrentHashMap.newKeySet<Job>()
    private val invoked = mutableSetOf<Invocation>()
    private var link: Link? = null
    private var definitions = emptyMap<String, McpToolDefinition>()
    private var catalogs: Set<String> = emptySet()
    private var toolsAvailable = true

    suspend fun discover(): McpDiscovery = tracked {
        gate.withLock {
            try {
                val current = link?.let { Negotiated(it) } ?: negotiate()
                link = current.link
                try {
                    refresh(current)
                } catch (failure: McpHttpRejected) {
                    if (failure.status != 404 || (current.link as? Link.Session)?.id == null) throw failure
                    invalidateLink()
                    val next = negotiate()
                    link = next.link
                    refresh(next)
                }
            } catch (refused: McpTransportRefused) {
                invalidateLink()
                throw McpException(refused.reason)
            } catch (failure: McpHttpRejected) {
                invalidateLink()
                throw failure.asProtocolFailure()
            } catch (failure: McpException) {
                invalidateLink()
                throw failure
            } catch (_: IOException) {
                invalidateLink()
                throw McpException(McpFailureCode.Transport)
            }
        }
    }

    suspend fun call(
        tool: McpToolDefinition,
        arguments: JsonObject,
        context: ToolExecutionContext<*>,
        sourceRefs: Set<String>,
        effect: SkillEffect = SkillEffect.Unknown,
    ): McpCallResult = tracked {
        gate.withLock {
            val current = link
            val live = definitions[tool.name]
            if (current == null || live == null || live.key != tool.key || context.key != live.key) {
                return@withLock refused(McpFailureCode.StaleTool)
            }
            if (context.scope is SessionScope.Ephemeral || sourceRefs.isEmpty() || sourceRefs.any(String::isBlank)) {
                return@withLock refused(McpFailureCode.Denied)
            }
            val snapshot = try {
                val body = arguments.toString()
                if (body.encodeToByteArray().size > 128 * 1024) return@withLock refused(McpFailureCode.LimitExceeded)
                McpHttpWire.wireObject(body)
            } catch (_: McpException) {
                return@withLock refused(McpFailureCode.UnsupportedInput)
            }
            if (!LocalJsonSchema.accepts(live.inputSchema, snapshot)) return@withLock refused(McpFailureCode.UnsupportedInput)
            val headers = try { toolRequestHeaders(live, snapshot) }
            catch (_: IllegalArgumentException) { return@withLock refused(McpFailureCode.UnsupportedInput) }
            catch (_: McpException) { return@withLock refused(McpFailureCode.UnsupportedInput) }
            val authority = McpCallAuthority(context.scope, context.callId, context.key, context.epoch, context.grant, sourceRefs, effect)
            val params = if (live.rpcMethod == "tools/call") buildJsonObject { put("name", live.name); put("arguments", snapshot) } else snapshot
            val request = try { request(current, live.rpcMethod, params, authority, headers) }
            catch (failure: McpException) { return@withLock refused(failure.code) }
            val invocation = Invocation(context.scope, context.callId, context.epoch)
            if (!invoked.add(invocation)) return@withLock refused(McpFailureCode.StaleTool)
            try {
                val result = rpc(current, request, allowReadResumption = effect == SkillEffect.Read)
                if (live.rpcMethod == "tools/call") callResult(live, result) else catalogResult(live.rpcMethod, result)
            } catch (rejection: McpTransportRefused) {
                if (rejection.reason == McpFailureCode.SessionExpired) invalidateLink()
                refused(rejection.reason)
            } catch (failure: McpHttpRejected) {
                val expired = failure.status == 404 && (current as? Link.Session)?.id != null
                if (expired) invalidateLink()
                val protocol = failure.asProtocolFailure()
                failedCall(effect, if (expired) McpFailureCode.SessionExpired else protocol.code, protocol.rpcCode)
            } catch (failure: McpException) {
                if (failure.code == McpFailureCode.SessionExpired) invalidateLink()
                failedCall(effect, failure.code, failure.rpcCode)
            } catch (_: IOException) {
                failedCall(effect, McpFailureCode.Transport)
            }
        }
    }

    /** Only local user-configured discovery and the declared change-notification stream are used here. */
    fun observeToolChanges(): Flow<McpDiscovery> = flow {
        val streamLink = gate.withLock { link } ?: return@flow
        if (!streamLink.supportsUpdates || closed.get()) return@flow
        try {
            when (streamLink) {
                is Link.Legacy -> streamLink.stream.changes.collect { emit(discover()) }
                is Link.Modern -> monitorModern(streamLink) { emit(discover()) }
                is Link.Session -> monitorSession(streamLink) { emit(discover()) }
            }
        } catch (refused: McpTransportRefused) {
            throw McpException(refused.reason)
        } catch (failure: McpHttpRejected) {
            if (failure.status == 404 && (streamLink as? Link.Session)?.id != null) {
                gate.withLock { if (link === streamLink) invalidateLink() }
                emit(discover())
            } else if (failure.status != 405) throw failure.asProtocolFailure()
        } catch (failure: McpException) {
            throw failure
        } catch (_: IOException) {
            throw McpException(McpFailureCode.Transport)
        }
    }

    suspend fun close(notifyServer: Boolean = true) {
        if (!closed.compareAndSet(false, true)) return
        operations.toList().forEach { it.cancel() }
        wire.cancelOpenResponses()
        val previous = gate.withLock {
            val old = link
            invalidateLink()
            invoked.clear()
            old
        }
        val sessionId = (previous as? Link.Session)?.id ?: return
        if (!notifyServer) return
        try {
            withTimeoutOrNull(2_000) { wire.consume(wire.open(wire.closeRequest(sessionId))) { } }
        } catch (_: IOException) {
            // The local session and its tool bindings are already closed.
        }
    }

    private suspend fun negotiate(): Negotiated {
        val modern = McpProtocol.RequestScoped20260728
        val page = try {
            wire.reply(wire.post("tools/list", McpHttpWire.emptyObject, modern), modern).result
        } catch (failure: McpException) {
            if (failure.rpcCode != -32601) throw failure
            val capabilities = wire.reply(wire.post("server/discover", McpHttpWire.emptyObject, modern), modern).result
            val supported = toolsCapabilities(capabilities) ?: throw failure
            if (toolsAvailable || catalogs.isEmpty()) throw failure
            return Negotiated(Link.Modern(supported.updates))
        } catch (failure: McpHttpRejected) {
            if (failure.status == 400 && failure.rpcCode == -32022) {
                val supported = ((failure.error?.get("data") as? JsonObject)?.get("supported") as? JsonArray).orEmpty()
                if (JsonPrimitive(McpProtocol.Session20251125.version) in supported && JsonPrimitive(modern.version) !in supported) {
                    return Negotiated(initializeSession())
                }
                throw McpException(McpFailureCode.IncompatibleProtocol, failure.rpcCode)
            }
            if (!failure.isLegacyStatus || (failure.status != 400 && !server.allowLegacySse)) throw failure
            return try { Negotiated(initializeSession()) }
            catch (older: McpHttpRejected) {
                if (!server.allowLegacySse || !older.isLegacyStatus) throw older
                Negotiated(initializeLegacySse())
            }
        }
        val updates = try {
            val capabilities = wire.reply(wire.post("server/discover", McpHttpWire.emptyObject, modern), modern).result
            toolsCapabilities(capabilities)?.updates == true
        } catch (failure: McpTransportRefused) {
            throw failure
        } catch (failure: McpHttpRejected) {
            if (failure.status in setOf(401, 403, 407)) throw failure
            false
        } catch (failure: McpException) {
            if (failure.code == McpFailureCode.ProxyAuthentication || failure.code == McpFailureCode.Tls) throw failure
            false
        } catch (_: IOException) {
            false
        }
        return Negotiated(Link.Modern(updates), page)
    }

    private suspend fun initializeSession(): Link.Session {
        val protocol = McpProtocol.Session20251125
        val reply = wire.reply(wire.post("initialize", McpHttpWire.initializeParams(protocol), protocol), protocol)
        if (reply.result.string("protocolVersion") != protocol.version) throw McpException(McpFailureCode.IncompatibleProtocol)
        val tools = toolsCapabilities(reply.result) ?: throw McpException(McpFailureCode.IncompatibleProtocol)
        wire.acknowledge(wire.post("notifications/initialized", McpHttpWire.emptyObject, protocol, reply.sessionId, notification = true))
        return Link.Session(reply.sessionId, tools.updates)
    }

    private suspend fun initializeLegacySse(): Link.Legacy = McpHttpWire.withinRpc {
        val protocol = McpProtocol.LegacySse20241105
        val response = wire.open(wire.eventStream(protocol))
        var stream: McpLegacySse? = null
        try {
            val (reader, destination) = wire.consume(response, retain = true) { opened ->
                wire.requireSse(opened)
                val reader = WireSseReader(requireNotNull(opened.body), McpHttpWire.MAX_RESPONSE_BYTES)
                val frame = McpHttpWire.readFrame(reader) ?: invalidMcp()
                if (frame.event != "endpoint" || frame.data.length > 2048 || frame.data.any(Char::isISOControl)) invalidMcp()
                val endpoint = try { server.endpoint.resolve(URI.create(frame.data)) }
                catch (_: IllegalArgumentException) { throw McpException(McpFailureCode.Denied) }
                if (!server.allows(endpoint)) throw McpException(McpFailureCode.Denied)
                reader to endpoint
            }
            val opened = McpLegacySse(destination, wire, response, reader)
            stream = opened
            val init = opened.rpc(wire.post("initialize", McpHttpWire.initializeParams(protocol), protocol, endpoint = destination))
            if (init.string("protocolVersion") != protocol.version) throw McpException(McpFailureCode.IncompatibleProtocol)
            val tools = toolsCapabilities(init) ?: throw McpException(McpFailureCode.IncompatibleProtocol)
            wire.acknowledge(wire.post("notifications/initialized", McpHttpWire.emptyObject, protocol, endpoint = destination, notification = true))
            Link.Legacy(opened, tools.updates)
        } catch (failure: Exception) {
            if (stream != null) stream.close() else wire.release(response)
            throw failure
        }
    }

    private suspend fun refresh(current: Negotiated): McpDiscovery {
        val tools = linkedMapOf<String, McpToolDefinition>()
        val ids = mutableSetOf<String>()
        val names = mutableSetOf<String>()
        val cursors = mutableSetOf<String>()
        var total = 0
        var rejected = 0
        var page = current.firstPage ?: if (toolsAvailable) null else buildJsonObject { put("tools", JsonArray(emptyList())) }
        var cursor: String? = null
        repeat(16) {
            val result = page ?: rpc(current.link, request(current.link, "tools/list", buildJsonObject {
                cursor?.let { put("cursor", it) }
            }), allowReadResumption = true)
            val remote = result["tools"] as? JsonArray ?: invalidMcp()
            total += remote.size
            if (total > 256) throw McpException(McpFailureCode.LimitExceeded)
            for (entry in remote) {
                val name = (entry as? JsonObject)?.string("name")
                if (name != null && !names.add(name)) invalidMcp()
                val tool = parseTool(server, entry)
                if (tool == null) rejected++ else {
                    if (!ids.add(tool.key.skillId)) invalidMcp()
                    tools[tool.name] = tool
                }
            }
            val next = result["nextCursor"]
            if (next == null) {
                for (method in catalogMethods(server, catalogs)) {
                    if (tools.containsKey(method.name)) continue
                    tools[method.name] = method
                }
                definitions = tools.toMap()
                return McpDiscovery(current.link.protocol, Collections.unmodifiableList(tools.values.toList()), current.link.supportsUpdates, rejected)
            }
            cursor = result.string("nextCursor") ?: invalidMcp()
            if (cursor.isBlank() || cursor.length > 1024 || !cursors.add(cursor)) invalidMcp()
            page = null
        }
        throw McpException(McpFailureCode.LimitExceeded)
    }

    private suspend fun monitorModern(current: Link.Modern, update: suspend () -> Unit) {
        val request = wire.post("subscriptions/listen", buildJsonObject {
            put("notifications", buildJsonObject { put("toolsListChanged", true) })
        }, current.protocol)
        val response = wire.open(request)
        try {
            val reader = streamReader(response)
            var acknowledged = false
            while (!closed.get()) {
                val frame = wire.consume(response, retain = true) { McpHttpWire.readFrame(reader) }
                    ?: throw McpException(McpFailureCode.Transport)
                val body = McpHttpWire.wireObject(frame.data)
                if (body.string("jsonrpc") != "2.0") invalidMcp()
                if ("id" in body) {
                    val result = McpHttpWire.rpcResult(body, request.requestId)
                    if (!subscriptionId(result, request.requestId)) invalidMcp()
                    return
                }
                val params = body["params"] as? JsonObject ?: invalidMcp()
                if (!subscriptionId(params, request.requestId)) invalidMcp()
                when (body.string("method")) {
                    "notifications/subscriptions/acknowledged" -> {
                        if (acknowledged) invalidMcp()
                        val filter = params["notifications"] as? JsonObject ?: invalidMcp()
                        if ((filter["toolsListChanged"] as? JsonPrimitive)?.booleanOrNull != true) return
                        acknowledged = true
                    }
                    "notifications/tools/list_changed" -> {
                        if (!acknowledged) invalidMcp()
                        update()
                    }
                    else -> invalidMcp()
                }
            }
        } finally { wire.release(response) }
    }

    private suspend fun monitorSession(current: Link.Session, update: suspend () -> Unit) {
        var lastId: String? = null
        repeat(2) { attempt ->
            val response = wire.open(wire.eventStream(current.protocol, current.id, lastId))
            try {
                val reader = streamReader(response)
                while (!closed.get()) {
                    val frame = wire.consume(response, retain = true) { McpHttpWire.readFrame(reader) } ?: throw McpSseDropped(lastId)
                    frame.id?.takeIf { McpHttpWire.validSessionValue(it) }?.let { lastId = it }
                    val body = McpHttpWire.wireObject(frame.data)
                    if (body.string("jsonrpc") != "2.0" || "id" in body) invalidMcp()
                    if (body.string("method") == "notifications/tools/list_changed") update()
                }
                return
            } catch (failure: IOException) {
                if (attempt != 0 || lastId == null || failure is McpException || failure is McpHttpRejected) throw failure
            } finally { wire.release(response) }
        }
    }

    private suspend fun streamReader(response: McpHttpResponse): WireSseReader = wire.consume(response, retain = true) {
        wire.requireSse(it)
        WireSseReader(requireNotNull(it.body), McpHttpWire.MAX_RESPONSE_BYTES)
    }

    private fun subscriptionId(params: JsonObject, expected: String): Boolean =
        (params["_meta"] as? JsonObject)?.get("io.modelcontextprotocol/subscriptionId") == JsonPrimitive(expected)

    private fun request(current: Link, method: String, params: JsonObject,
        authority: McpCallAuthority? = null, mirrors: Map<String, String> = emptyMap()): McpHttpRequest =
        wire.post(method, params, current.protocol, (current as? Link.Session)?.id,
            (current as? Link.Legacy)?.stream?.endpoint ?: server.endpoint, authority, mirrors)

    private suspend fun rpc(current: Link, request: McpHttpRequest, allowReadResumption: Boolean): JsonObject =
        if (current is Link.Legacy) current.stream.rpc(request) else wire.reply(request, current.protocol, allowReadResumption).result

    private fun invalidateLink() {
        (link as? Link.Legacy)?.stream?.close()
        link = null
        definitions = emptyMap()
        catalogs = emptySet()
        toolsAvailable = true
    }

    private suspend fun <T> tracked(operation: suspend () -> T): T = coroutineScope {
        val job = requireNotNull(currentCoroutineContext()[Job])
        operations.add(job)
        try {
            if (closed.get()) throw McpException(McpFailureCode.Denied)
            operation()
        } finally { operations.remove(job) }
    }

    private fun refused(reason: McpFailureCode) = McpCallResult.Failure(reason, ToolEffectState.NotDispatched)

    private fun failedCall(effect: SkillEffect, reason: McpFailureCode, rpcCode: Int? = null): McpCallResult.Failure =
        if (effect == SkillEffect.Read) McpCallResult.Failure(reason, ToolEffectState.NotDispatched, rpcCode)
        else McpCallResult.Failure(
            when (reason) {
                McpFailureCode.UnsupportedOutput, McpFailureCode.ProxyAuthentication, McpFailureCode.Tls -> reason
                else -> McpFailureCode.EffectUnknown
            },
            ToolEffectState.EffectUnknown, rpcCode,
        )

    private data class ToolCapabilities(val updates: Boolean)

    private fun toolsCapabilities(result: JsonObject): ToolCapabilities? {
        val capabilities = result["capabilities"] as? JsonObject ?: return null
        catalogs = setOf("resources", "prompts").filterTo(mutableSetOf()) { capabilities[it] is JsonObject }
        val tools = capabilities["tools"] as? JsonObject
        toolsAvailable = tools != null
        if (!toolsAvailable && catalogs.isEmpty()) return null
        return ToolCapabilities((tools?.get("listChanged") as? JsonPrimitive)?.booleanOrNull == true)
    }
}
