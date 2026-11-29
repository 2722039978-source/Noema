package dev.noema.agent

import dev.noema.skills.SessionScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink
import java.io.IOException
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Locale
import kotlin.coroutines.resumeWithException

/** Credentials are injected by the app for an exact configured profile. */
fun interface ModelCredentialProvider {
    suspend fun keyFor(profile: ModelProfile): String?

    suspend fun credentialFor(profile: ModelProfile): ModelCredential? =
        keyFor(profile)?.let { ModelCredential(it) { true } }
}

/** An in-memory credential snapshot and the live validity check for its exact binding. */
class ModelCredential(val secret: String, val isCurrent: () -> Boolean)

class ModelDestinationPolicy(
    approvedCompatibility: Set<ModelProfile> = emptySet(),
    approvedTemporaryCompatibility: Set<ModelProfile> = emptySet(),
) {
    private val approvedCompatibility = approvedCompatibility.toSet()
    private val approvedTemporaryCompatibility = approvedTemporaryCompatibility.toSet()

    fun allowsIn(profile: ModelProfile, temporary: Boolean): Boolean =
        if (temporary) allowsOfficial(profile) || (profile in approvedTemporaryCompatibility && allows(profile))
        else allows(profile)

    fun allows(profile: ModelProfile): Boolean {
        val url = validatedUrl(profile) ?: return false
        return isOfficial(profile.protocol, url) || (
            url.host !in OFFICIAL_HOSTS &&
                profile.protocol in setOf(LlmProtocol.OpenAiResponses, LlmProtocol.OpenAiChat) &&
                profile in approvedCompatibility
            )
    }

    fun allowsOfficial(profile: ModelProfile): Boolean =
        validatedUrl(profile)?.let { isOfficial(profile.protocol, it) } == true

    private fun validatedUrl(profile: ModelProfile): HttpUrl? {
        val endpoint = profile.endpoint
        val url = endpoint.toString().toHttpUrlOrNull() ?: return null
        val path = endpoint.rawPath.ifEmpty { "/" }
        val port = if (endpoint.port == -1) 443 else endpoint.port
        if (!url.isHttps || endpoint.rawQuery != null || url.encodedPath != path || url.port != port) return null
        val host = endpoint.host.removeSurrounding("[", "]").lowercase(Locale.ROOT)
        return url.takeIf { it.host == host }
    }

    private fun isOfficial(protocol: LlmProtocol, url: HttpUrl): Boolean {
        if (url.port != 443) return false
        val host = url.host
        val requiredPath = when (protocol) {
            LlmProtocol.OpenAiResponses -> "/v1/responses".takeIf { host == "api.openai.com" }
            LlmProtocol.OpenAiChat -> "/v1/chat/completions".takeIf { host == "api.openai.com" }
            LlmProtocol.DeepSeekChat -> "/chat/completions".takeIf { host == "api.deepseek.com" }
            LlmProtocol.AnthropicMessages -> "/v1/messages".takeIf { host == "api.anthropic.com" }
        }
        return requiredPath == url.encodedPath
    }

    private companion object {
        val OFFICIAL_HOSTS = setOf("api.openai.com", "api.deepseek.com", "api.anthropic.com")
    }
}

/** A single HTTPS call per collection. Authorization covers the same bytes written to the socket. */
class OkHttpLlmProviderClient internal constructor(
    override val protocol: LlmProtocol,
    private val encoder: ModelRequestEncoder,
    private val egress: ModelEgressGate,
    private val credentialProvider: ModelCredentialProvider,
    private val destinationPolicy: ModelDestinationPolicy,
    baseClient: OkHttpClient?,
) : LlmProviderClient {
    constructor(
        protocol: LlmProtocol,
        encoder: ModelRequestEncoder,
        egress: ModelEgressGate,
        credentialProvider: ModelCredentialProvider,
        destinationPolicy: ModelDestinationPolicy = ModelDestinationPolicy(),
    ) : this(protocol, encoder, egress, credentialProvider, destinationPolicy, null)

    private val transport = HttpsTransport(baseClient)

    override fun stream(request: LlmRequest): Flow<LlmStreamEvent> = flow<LlmStreamEvent> {
        val temporary = request.scope is SessionScope.Ephemeral
        val destinationAllowed = destinationPolicy.allowsIn(request.profile, temporary)
        if (request.profile.protocol != protocol || !destinationAllowed || (temporary && request.tools.isNotEmpty())) {
            emit(LlmStreamEvent.Failed(StreamFailure.Provider))
            return@flow
        }
        val prepared = try {
            withContext(Dispatchers.IO) {
                val draft = request.snapshotDraft()
                val snapshot = draft.withGrant(request.egress)
                val bytes = encoder.encode(draft)
                PreparedRequest(snapshot, bytes, hashModelBody(bytes))
            }
        } catch (_: IllegalArgumentException) {
            emit(LlmStreamEvent.Failed(StreamFailure.Malformed))
            return@flow
        } catch (_: IOException) {
            emit(LlmStreamEvent.Failed(StreamFailure.Provider))
            return@flow
        }
        if (prepared.sha256 != prepared.snapshot.egress.bodyDigest) {
            emit(LlmStreamEvent.Failed(StreamFailure.Provider))
            return@flow
        }

        val credential = credentialProvider.credentialFor(prepared.snapshot.profile)?.takeIf {
            it.secret.isNotEmpty() && it.secret.length <= 8192 && it.secret.all { ch -> ch in '!'..'~' }
        }
        if (credential == null) {
            emit(LlmStreamEvent.Failed(StreamFailure.Authentication))
            return@flow
        }
        try {
            val call = transport.newCall(networkRequest(prepared, credential.secret))
            coroutineScope {
                val socketCloser = launch(start = CoroutineStart.UNDISPATCHED) {
                    try { awaitCancellation() } finally { call.cancel() }
                }
                try {
                    currentCoroutineContext().ensureActive()
                    if (!egress.consume(prepared.snapshot, prepared.sha256)) {
                        emit(LlmStreamEvent.Failed(StreamFailure.Provider))
                        return@coroutineScope
                    }
                    if (!credential.isCurrent()) {
                        emit(LlmStreamEvent.Failed(StreamFailure.Authentication))
                        return@coroutineScope
                    }
                    call.awaitResponse().use { response ->
                        if (!response.isSuccessful) {
                            emit(response.failure())
                            return@use
                        }
                        val body = response.body
                        if (body == null || !isEventStream(response)) {
                            emit(LlmStreamEvent.Failed(StreamFailure.Malformed))
                            return@use
                        }
                        flow {
                            decodeProviderStream(body.byteStream(), prepared.snapshot, { blocks, calls ->
                                encoder.retainContinuation(prepared.snapshot, blocks, calls)
                            }, ::emit)
                        }.flowOn(Dispatchers.IO).collect { event ->
                            try {
                                emit(event)
                            } catch (failure: Exception) {
                                call.cancel()
                                throw failure
                            }
                        }
                    }
                } finally {
                    socketCloser.cancel()
                }
            }
        } catch (failure: IOException) {
            currentCoroutineContext().ensureActive()
            val reason = when (failure.httpsConnectionFailure()) {
                HttpsConnectionFailure.ProxyAuthentication -> StreamFailure.ProxyAuthentication
                HttpsConnectionFailure.Tls -> StreamFailure.Tls
                null -> StreamFailure.Network
            }
            emit(LlmStreamEvent.Failed(reason))
        }
    }.onCompletion { cause ->
        if (cause is CancellationException) encoder.discardContinuations(request.scope, request.protocolSessionId)
    }

    private fun networkRequest(prepared: PreparedRequest, secret: String): Request = Request.Builder()
        .url(prepared.snapshot.profile.endpoint.toString())
        .header("Accept", "text/event-stream")
        .header("Cache-Control", "no-store")
        .apply {
            if (protocol == LlmProtocol.AnthropicMessages) {
                header("x-api-key", secret)
                header("anthropic-version", "2023-06-01")
            } else {
                header("Authorization", "Bearer $secret")
            }
        }
        .post(ApprovedBody(prepared.bytes))
        .build()

    private class PreparedRequest(val snapshot: LlmRequest, val bytes: ByteArray, val sha256: String)

    /** OkHttp may otherwise replay a POST for selected HTTP status codes, even with connection retry off. */
    private class ApprovedBody(private val bytes: ByteArray) : RequestBody() {
        override fun contentType() = "application/json; charset=utf-8".toMediaType()
        override fun contentLength() = bytes.size.toLong()
        override fun isOneShot() = true
        override fun writeTo(sink: BufferedSink) { sink.write(bytes) }
    }
}

private suspend fun Call.awaitResponse(): Response = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    if (continuation.isActive) enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            continuation.resumeWithException(e)
        }

        override fun onResponse(call: Call, response: Response) {
            continuation.resume(response) { _, undelivered, _ -> undelivered.close() }
        }
    })
}

private fun isEventStream(response: Response): Boolean =
    response.header("Content-Type")?.substringBefore(';')?.trim().equals("text/event-stream", ignoreCase = true)

private fun Response.failure(): LlmStreamEvent.Failed = when (code) {
    401, 403 -> LlmStreamEvent.Failed(StreamFailure.Authentication)
    407 -> LlmStreamEvent.Failed(StreamFailure.ProxyAuthentication)
    429 -> LlmStreamEvent.Failed(StreamFailure.RateLimited, retryAfterMillis(header("Retry-After")))
    408, 502, 503, 504 -> LlmStreamEvent.Failed(StreamFailure.Network, retryAfterMillis(header("Retry-After")))
    else -> LlmStreamEvent.Failed(StreamFailure.Provider)
}

private fun retryAfterMillis(value: String?): Long? {
    val header = value?.trim() ?: return null
    header.toLongOrNull()?.let { return it.coerceIn(0, Long.MAX_VALUE / 1000) * 1000 }
    return try {
        val deadline = ZonedDateTime.parse(header, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()
        (deadline.toEpochMilli() - Instant.now().toEpochMilli()).coerceAtLeast(0)
    } catch (_: DateTimeParseException) {
        null
    } catch (_: ArithmeticException) {
        null
    }
}
