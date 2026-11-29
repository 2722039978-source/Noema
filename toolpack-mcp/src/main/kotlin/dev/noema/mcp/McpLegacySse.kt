package dev.noema.mcp

import dev.noema.skills.wire.WireSseReader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.IOException
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** 2024 HTTP+SSE keeps the explicitly authorized response stream open across POSTs. */
internal class McpLegacySse(
    val endpoint: URI,
    private val wire: McpHttpWire,
    private val response: McpHttpResponse,
    reader: WireSseReader,
) {
    private val owner = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val closed = AtomicBoolean(false)
    private val pending = ConcurrentHashMap<String, CompletableDeferred<JsonObject>>()
    private val updates = Channel<Unit>(Channel.CONFLATED)
    val changes = updates.receiveAsFlow()

    init {
        owner.launch {
            try {
                while (!closed.get()) {
                    val next = McpHttpWire.readFrame(reader) ?: break
                    if (next.event != null && next.event != "message") invalidMcp()
                    val body = McpHttpWire.wireObject(next.data)
                    if (body.string("jsonrpc") != "2.0") invalidMcp()
                    val id = (body["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                    if (id != null) {
                        if ("method" in body) invalidMcp()
                        pending.remove(id)?.complete(body)
                    } else if (body.string("method") == "notifications/tools/list_changed") {
                        updates.trySend(Unit)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: IOException) {
                // Local bindings are expired below and awaiters receive a typed failure.
            } finally {
                release()
            }
        }
    }

    suspend fun rpc(request: McpHttpRequest): JsonObject = McpHttpWire.withinRpc {
        if (closed.get()) throw McpTransportRefused(McpFailureCode.SessionExpired)
        val response = CompletableDeferred<JsonObject>()
        check(pending.putIfAbsent(request.requestId, response) == null)
        try {
            if (closed.get()) throw McpTransportRefused(McpFailureCode.SessionExpired)
            wire.acknowledge(request)
            McpHttpWire.rpcResult(response.await(), request.requestId)
        } finally {
            pending.remove(request.requestId)
        }
    }

    fun close() {
        release()
        owner.cancel()
    }

    private fun release() {
        if (!closed.compareAndSet(false, true)) return
        wire.release(response)
        pending.values.forEach { it.completeExceptionally(McpException(McpFailureCode.SessionExpired)) }
        pending.clear()
        updates.close()
    }
}
