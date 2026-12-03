package dev.noema.mcp

import dev.noema.skills.ExecutionGrantRef
import dev.noema.skills.SessionScope
import dev.noema.skills.SkillEffect
import dev.noema.skills.SkillKey
import dev.noema.skills.ToolEffectState
import kotlinx.serialization.json.JsonObject
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.security.MessageDigest
import java.util.Collections
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

data class McpServerEndpoint(val serverId: String, val endpoint: URI, val allowLegacySse: Boolean = false, val revision: Long = 0) {
    init {
        require(serverId.matches(Regex("[A-Za-z0-9_-]{1,64}")))
        require(safeHttps(endpoint) && endpoint.rawQuery == null)
        require(revision >= 0)
    }

    val origin: String get() = URI("https", null, endpoint.host.lowercase(Locale.ROOT),
        endpoint.port.takeUnless { it == 443 } ?: -1, null, null, null).toASCIIString()

    fun allows(target: URI): Boolean {
        if (!safeHttps(target) || !endpoint.host.equals(target.host, ignoreCase = true) ||
            effectivePort(endpoint) != effectivePort(target)) return false
        if (target == endpoint) return true
        if (!allowLegacySse || (target.rawQuery?.length ?: 0) > 2048) return false
        val parent = endpoint.rawPath.substringBeforeLast('/', "") + "/"
        return target.rawPath.startsWith(parent)
    }

    private companion object {
        fun effectivePort(uri: URI) = uri.port.takeUnless { it == -1 } ?: 443

        fun safeHttps(uri: URI): Boolean {
            val raw = uri.rawPath ?: return false
            val decoded = uri.path ?: return false
            val blocked = listOf("%2f", "%5c", "%25", "%00", "%2e")
            return uri.scheme.equals("https", true) && !uri.host.isNullOrBlank() && uri.rawUserInfo == null &&
                uri.rawFragment == null && (uri.port == -1 || uri.port in 1..65535) && uri.normalize() == uri &&
                raw.length <= 1024 && blocked.none { raw.contains(it, ignoreCase = true) } && !raw.startsWith("//") &&
                decoded.none { it.isISOControl() || it == '\\' } && decoded.split('/').none { it == "." || it == ".." }
        }
    }
}

enum class McpHttpMethod { Get, Post, Delete }

data class McpProgress(val callId: String, val completed: Double, val total: Double?)

data class McpCallAuthority(
    val scope: SessionScope,
    val callId: String,
    val key: SkillKey,
    val epoch: Long,
    val grant: ExecutionGrantRef,
    val sourceRefs: Set<String>,
    val effect: SkillEffect,
) {
    init {
        require(callId.isNotBlank() && epoch >= 0 && grant.callId == callId && grant.epoch == epoch)
        require(sourceRefs.isNotEmpty() && sourceRefs.all(String::isNotBlank))
    }
}

/** The port receives immutable wire data and no credentials, workspace handle, or platform object. */
class McpHttpRequest internal constructor(
    val server: McpServerEndpoint,
    val endpoint: URI,
    val method: McpHttpMethod,
    headers: Map<String, String>,
    val body: String?,
    val requestId: String,
    authority: McpCallAuthority?,
) {
    val headers: Map<String, String> = Collections.unmodifiableMap(LinkedHashMap(headers))
    val authority = authority?.copy(sourceRefs = Collections.unmodifiableSet(LinkedHashSet(authority.sourceRefs)))
    val bodySha256 = mcpSha256(body.orEmpty())

    init {
        require(server.allows(endpoint) && requestId.isNotBlank())
        require((method == McpHttpMethod.Post) == (body != null))
        require(headers.keys.none { it.equals("Authorization", true) || it.equals("Cookie", true) })
    }
}

fun interface McpHttpPort {
    fun permitsResultResumption(): Boolean = true

    /** Recheck consent, destination, source refs and body hash before sending. Never follow a redirect. */
    suspend fun exchange(request: McpHttpRequest): McpHttpResponse
}

class McpHttpResponse(
    val status: Int,
    headers: Map<String, String>,
    val body: InputStream?,
    private val onClose: () -> Unit = {},
) : Closeable {
    val headers: Map<String, String> = Collections.unmodifiableMap(LinkedHashMap(headers))
    private val closed = AtomicBoolean(false)

    init { require(status in 100..599) }

    fun header(name: String): String? = headers.entries.singleOrNull { it.key.equals(name, ignoreCase = true) }?.value

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try { onClose() } finally { body?.close() }
    }
}

enum class McpProtocol(val version: String) {
    RequestScoped20260728("2026-07-28"),
    Session20251125("2025-11-25"),
    LegacySse20241105("2024-11-05"),
}

enum class McpFailureCode {
    Denied, Authentication, ProxyAuthentication, Tls, IncompatibleProtocol, InvalidResponse, LimitExceeded, Transport, Server,
    SessionExpired, UnsupportedInput, UnsupportedOutput, StaleTool, EffectUnknown,
}

class McpTransportRefused(val reason: McpFailureCode) : IOException("MCP transport refused the request before dispatch")

class McpException(val code: McpFailureCode, val rpcCode: Int? = null) : IOException(code.name)

data class McpDiscovery(
    val protocol: McpProtocol,
    val tools: List<McpToolDefinition>,
    val supportsToolUpdates: Boolean,
    val rejectedToolCount: Int,
)

class McpToolDefinition internal constructor(
    val name: String,
    val title: String,
    val description: String,
    val inputSchema: JsonObject,
    val outputSchema: JsonObject?,
    val key: SkillKey,
    internal val parameterHeaders: List<McpParameterHeader>,
    val readOnlyHint: Boolean? = null,
    val destructiveHint: Boolean? = null,
    val rpcMethod: String = "tools/call",
)

internal data class McpParameterHeader(val name: String, val path: List<String>, val type: String)

sealed interface McpCallResult {
    data class Complete(val structuredContent: JsonObject?, val content: List<McpContent>) : McpCallResult
    data class Failure(val code: McpFailureCode, val effectState: ToolEffectState, val rpcCode: Int? = null) : McpCallResult
}

sealed interface McpContent {
    data class Text(val text: String) : McpContent
    data class Image(val mimeType: String, val base64: String) : McpContent
    data class Resource(val mimeType: String?, val text: String?, val base64: String?) : McpContent
}

internal fun mcpSha256(text: String): String = MessageDigest.getInstance("SHA-256").digest(text.encodeToByteArray())
    .joinToString("") { "%02x".format(Locale.ROOT, it) }
