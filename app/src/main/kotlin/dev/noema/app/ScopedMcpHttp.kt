package dev.noema.app

import dev.noema.agent.HttpsConnectionFailure
import dev.noema.agent.HttpsTransport
import dev.noema.agent.LocalPermissionEngine
import dev.noema.agent.PermissionDecision
import dev.noema.agent.PermissionFacts
import dev.noema.agent.PermissionFactsProvider
import dev.noema.agent.PermissionGate
import dev.noema.agent.PermissionRequest
import dev.noema.agent.PermissionSubject
import dev.noema.agent.httpsConnectionFailure
import dev.noema.mcp.McpException
import dev.noema.mcp.McpFailureCode
import dev.noema.mcp.McpHttpMethod
import dev.noema.mcp.McpHttpPort
import dev.noema.mcp.McpHttpRequest
import dev.noema.mcp.McpHttpResponse
import dev.noema.mcp.McpServerEndpoint
import dev.noema.mcp.McpTransportRefused
import dev.noema.skills.SessionScope
import dev.noema.skills.SkillEffect
import dev.noema.storage.AndroidCredentialStore
import dev.noema.storage.CredentialBinding
import dev.noema.storage.McpServerEntity
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Call
import okhttp3.Callback
import okhttp3.EventListener
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.resumeWithException

/** Created only inside the approved tool dispatch; the exact request consumes it once. */
internal class McpInvocation(
    val source: ExternalToolInvocation,
    val toolName: String,
    val endpoint: McpServerEndpoint,
    val rpcMethod: String = "tools/call",
) : AbstractCoroutineContextElement(Key) {
    companion object Key : kotlin.coroutines.CoroutineContext.Key<McpInvocation>

    private var used = false
    private var pending: PermissionRequest? = null
    private val permission = LocalPermissionEngine(PermissionFactsProvider { request ->
        if (request != pending || !source.isCurrent() || used) null
        else PermissionFacts(source.context.epoch, lowRisk = true)
    })

    suspend fun authorize(request: McpHttpRequest, origin: String, rpc: JsonObject): Boolean {
        val proof = request.authority ?: return false
        val context = source.context
        val params = rpc["params"] as? JsonObject ?: return false
        if (request.server != endpoint || !endpoint.allows(request.endpoint) || origin != endpoint.origin ||
            proof.scope != context.scope || proof.callId != context.callId || proof.key != context.key ||
            proof.epoch != context.epoch || proof.grant != context.grant || proof.sourceRefs != source.sourceRefs ||
            proof.effect != SkillEffect.Unknown || context.scope !is SessionScope.Persistent ||
            rpc.string("method") != rpcMethod || usesLocalFile(source.args) || pending != null || used
        ) return false
        if (rpcMethod == "tools/call") {
            if (params.string("name") != toolName || params["arguments"] != source.args) return false
        } else if (rpcMethod !in setOf("resources/list", "resources/read", "prompts/list", "prompts/get") ||
            JsonObject(params - "_meta") != source.args) return false
        if (!source.revalidate() || !source.isCurrent()) return false
        val gate = PermissionRequest(
            context.scope,
            PermissionSubject.Egress(request.requestId, origin, proof.sourceRefs.sorted(), request.bodySha256, context.callId),
            request.bodySha256, request.endpoint.toASCIIString(), context.epoch, PermissionGate.ToolEgress,
        )
        pending = gate
        try {
            val replay = permission.evaluate(gate) as? PermissionDecision.Allow ?: return false
            return permission.consumeToolEgress(gate, replay.grant).also { used = it }
        } finally {
            pending = null
        }
    }
}

internal fun usesLocalFile(value: JsonElement): Boolean = when (value) {
    is JsonObject -> value.entries.any { (key, child) -> LocalUri.containsMatchIn(key) || usesLocalFile(child) }
    is JsonArray -> value.any(::usesLocalFile)
    is JsonPrimitive -> value.isString && LocalUri.containsMatchIn(value.content)
}

private val LocalUri = Regex("(?:content|file|android\\.resource|intent|data):", RegexOption.IGNORE_CASE)

internal fun validMcpCredentialHeader(name: String): Boolean =
    name.length in 1..64 && Regex("[A-Za-z][A-Za-z0-9-]*").matches(name) &&
        !name.startsWith("Mcp-", true) && !name.startsWith("Proxy-", true) &&
        (name.endsWith("key", true) || name.endsWith("token", true) ||
            name.endsWith("auth", true) || name.endsWith("authorization", true))

internal class ScopedMcpHttp(
    private val server: McpServerEndpoint,
    private val profile: McpServerEntity,
    private val credentials: AndroidCredentialStore,
    private val current: () -> Boolean,
    private val configurationIsCurrent: suspend () -> Boolean,
) : McpHttpPort {
    override fun permitsResultResumption() = false

    override suspend fun exchange(request: McpHttpRequest): McpHttpResponse {
        currentCoroutineContext().ensureActive()
        if (request.server != server || !server.allows(request.endpoint)) refuse(McpFailureCode.Denied)
        if (!current() || !configurationIsCurrent()) refuse(McpFailureCode.Denied)
        val url = request.endpoint.toASCIIString().toHttpUrlOrNull() ?: refuse(McpFailureCode.Denied)
        if (url.encodedPath != request.endpoint.rawPath.orEmpty().ifEmpty { "/" } ||
            url.encodedQuery != request.endpoint.rawQuery ||
            dev.noema.agent.httpsOrigin(url.toUri()) != profile.origin
        ) refuse(McpFailureCode.Denied)
        val bytes = request.body?.toByteArray(Charsets.UTF_8)
        if (mcpBodyHash(bytes ?: ByteArray(0)) != request.bodySha256 ||
            bytes?.size?.let { it > 1024 * 1024 } == true
        ) refuse(McpFailureCode.Denied)
        val rpc = request.body?.let { raw ->
            runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: refuse(McpFailureCode.Denied)
        }
        val headers = request.headers
        // A resumed result stream needs its own source-bound approval. Leave a dropped call unknown.
        if (request.method == McpHttpMethod.Get && (request.authority != null ||
                headers.keys.any { it.equals("Last-Event-ID", true) })) refuse(McpFailureCode.Denied)
        if (headers.keys.any { it.lowercase(Locale.ROOT) in ForbiddenHeaders }) refuse(McpFailureCode.Denied)
        val binding = CredentialBinding.forMcp(profile.serverId, server.endpoint)
        if (binding.origin != profile.origin) refuse(McpFailureCode.Denied)
        val credential = if (profile.requiresCredential) credentials.credentialFor(binding)?.takeIf {
            it.secret.isNotEmpty() && it.secret.length <= dev.noema.agent.MaxWireCredentialBytes && it.secret.all { ch -> ch in '!'..'~' }
        } ?: refuse(McpFailureCode.Authentication) else null
        val wire = Request.Builder().url(url).apply {
            headers.forEach { (name, value) -> header(name, value) }
            credential?.let {
                val name = profile.credentialHeader
                if (name == null) header("Authorization", "Bearer ${it.secret}") else {
                    if (!validMcpCredentialHeader(name) || headers.keys.any { k -> k.equals(name, true) })
                        refuse(McpFailureCode.Authentication)
                    header(name, it.secret)
                }
            }
            method(when (request.method) {
                McpHttpMethod.Get -> "GET"
                McpHttpMethod.Post -> "POST"
                McpHttpMethod.Delete -> "DELETE"
            }, bytes?.let(::McpRequestBody))
        }.build()
        val context = currentCoroutineContext()
        val invocation = context[McpInvocation]
        if (request.authority == null && !isControl(request, rpc)) refuse(McpFailureCode.Denied)
        val originStarted = AtomicBoolean()
        val call = http.newCall(wire, object : EventListener() {
            override fun requestHeadersStart(call: Call) { originStarted.set(true) }
        })
        if (!configurationIsCurrent() || !current()) refuse(McpFailureCode.Denied)
        if (request.authority != null && (invocation == null || rpc == null ||
                !invocation.authorize(request, profile.origin, rpc))) {
            refuse(McpFailureCode.Denied)
        }
        context.ensureActive()
        if (!current() || (request.authority != null && invocation?.source?.isCurrent?.invoke() != true)) {
            refuse(McpFailureCode.Denied)
        }
        if (credential?.isCurrent?.invoke() == false) refuse(McpFailureCode.Authentication)
        val response = try {
            call.open()
        } catch (failure: IOException) {
            context.ensureActive()
            val code = when (failure.httpsConnectionFailure()) {
                HttpsConnectionFailure.ProxyAuthentication -> McpFailureCode.ProxyAuthentication
                HttpsConnectionFailure.Tls -> McpFailureCode.Tls
                null -> throw failure
            }
            if (!originStarted.get()) refuse(code)
            throw McpException(code)
        }
        return McpHttpResponse(
            response.code, response.headers.toMultimap().mapValues { (_, values) -> values.joinToString(",") },
            response.body?.byteStream(),
        ) {
            call.cancel()
            response.close()
        }
    }

    private fun isControl(request: McpHttpRequest, rpc: JsonObject?): Boolean =
        if (request.method != McpHttpMethod.Post) rpc == null
        else rpc?.string("method") in ControlMethods && rpc?.get("params")?.let(::usesLocalFile) != true

    private fun refuse(code: McpFailureCode): Nothing = throw McpTransportRefused(code)

    private companion object {
        val ControlMethods = setOf("tools/list", "server/discover", "initialize", "notifications/initialized", "subscriptions/listen")
        val ForbiddenHeaders = setOf(
            "authorization", "cookie", "proxy-authorization", "host", "connection", "content-length",
            "transfer-encoding", "upgrade", "referer", "origin",
        )
        val http = HttpsTransport()
    }
}

private class McpRequestBody(private val bytes: ByteArray) : RequestBody() {
    override fun isOneShot() = true
    override fun contentType() = "application/json".toMediaType()
    override fun contentLength() = bytes.size.toLong()
    override fun writeTo(sink: BufferedSink) { sink.write(bytes) }
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
private suspend fun Call.open(): Response = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) { continuation.resumeWithException(e) }
        override fun onResponse(call: Call, response: Response) {
            continuation.resume(response) { _, unopened, _ -> unopened.close() }
        }
    })
}

internal fun mcpBodyHash(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
    .digest(bytes).joinToString("") { "%02x".format(Locale.ROOT, it) }
