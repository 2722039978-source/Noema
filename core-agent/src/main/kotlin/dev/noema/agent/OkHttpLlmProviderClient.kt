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

    internal fun deepSeekOcrUrl(profile: ModelProfile): HttpUrl? =
        validatedUrl(profile)?.takeIf {
            profile.protocol == LlmProtocol.DeepSeekChat && isOfficial(profile.protocol, it)
        }?.let { DeepSeekOcrEndpoint.toString().toHttpUrlOrNull() }

    internal fun modelListUrl(profile: ModelProfile): HttpUrl? {
        if (!allows(profile)) return null
        val url = validatedUrl(profile) ?: return null
        if (profile.protocol == LlmProtocol.GeminiGenerateContent) return url.newBuilder().encodedPath("/v1beta/models").query(null).build()
        val suffix = when (profile.protocol) {
            LlmProtocol.GeminiGenerateContent -> error("Gemini model list handled above")
            LlmProtocol.OpenAiResponses -> "/responses"
            LlmProtocol.OpenAiChat, LlmProtocol.DeepSeekChat -> "/chat/completions"
            LlmProtocol.AnthropicMessages -> "/messages"
        }
        if (!url.encodedPath.endsWith(suffix)) return null
        return url.newBuilder().encodedPath(url.encodedPath.removeSuffix(suffix) + "/models").build()
    }

    private fun validatedUrl(profile: ModelProfile): HttpUrl? {
        val endpoint = profile.endpoint
        val url = endpoint.toString().toHttpUrlOrNull() ?: return null
        val path = endpoint.rawPath.ifEmpty { "/" }
        val port = if (endpoint.port != -1) endpoint.port else if (url.isHttps) 443 else 80
        val gemini = profile.protocol == LlmProtocol.GeminiGenerateContent
        if (gemini && (!profile.modelId.matches(Regex("[A-Za-z0-9._-]{1,160}")) ||
                path != "/v1beta/models/${profile.modelId}:streamGenerateContent")) return null
        val queryAllowed = if (gemini) endpoint.rawQuery == "alt=sse" else endpoint.rawQuery == null ||
            azureVersionAllowed(profile.protocol, url.host, endpoint.rawQuery)
        val allowedTransport = url.isHttps || (profile.allowLocalLoopback && endpoint.isModelLoopback())
        if (!allowedTransport || !queryAllowed || url.encodedPath != path || url.port != port) return null
        val host = endpoint.host.removeSurrounding("[", "]").lowercase(Locale.ROOT)
        return url.takeIf { it.host == host }
    }

    private fun isOfficial(protocol: LlmProtocol, url: HttpUrl): Boolean {
        if (url.port != 443) return false
        val host = url.host
        val requiredPath = when (protocol) {
            LlmProtocol.GeminiGenerateContent -> url.encodedPath.takeIf { host == "generativelanguage.googleapis.com" }
            LlmProtocol.OpenAiResponses -> "/v1/responses".takeIf { host == "api.openai.com" }
            LlmProtocol.OpenAiChat -> "/v1/chat/completions".takeIf { host == "api.openai.com" }
            LlmProtocol.DeepSeekChat -> "/chat/completions".takeIf { host == "api.deepseek.com" }
            LlmProtocol.AnthropicMessages -> "/v1/messages".takeIf { host == "api.anthropic.com" }
        }
        return requiredPath == url.encodedPath
    }

    private companion object {
        val OFFICIAL_HOSTS = setOf("api.openai.com", "api.deepseek.com", "api.anthropic.com", "generativelanguage.googleapis.com")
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
    private val setupDiagnostics: Boolean = false,
    private val setupLabels: ModelSetupLabels = DefaultSetupLabels,
) : LlmProviderClient {
    constructor(
        protocol: LlmProtocol,
        encoder: ModelRequestEncoder,
        egress: ModelEgressGate,
        credentialProvider: ModelCredentialProvider,
        destinationPolicy: ModelDestinationPolicy = ModelDestinationPolicy(),
        baseClient: OkHttpClient? = null,
    ) : this(protocol, encoder, egress, credentialProvider, destinationPolicy, baseClient, setupDiagnostics = false)

    private val transport = HttpsTransport(baseClient)

    override fun stream(request: LlmRequest): Flow<LlmStreamEvent> = flow<LlmStreamEvent> {
        val temporary = request.scope is SessionScope.Ephemeral
        val destinationAllowed = destinationPolicy.allowsIn(request.profile, temporary)
        if (request.profile.protocol != protocol || !destinationAllowed || (temporary && request.tools.isNotEmpty())) {
            emit(LlmStreamEvent.Failed(StreamFailure.Provider))
            return@flow
        }
        val prepared = atRunBoundary(RunDiagnostic.RequestEncoding) {
            try {
                withContext(Dispatchers.IO) {
                    val snapshot = request.frozen()
                    val bytes = snapshot.encodedBody ?: encoder.encode(snapshot.snapshotDraft())
                    PreparedRequest(snapshot, bytes, hashModelBody(bytes))
                }
            } catch (_: IllegalArgumentException) {
                emit(LlmStreamEvent.Failed(StreamFailure.RequestEncoding))
                return@flow
            } catch (_: IOException) {
                emit(LlmStreamEvent.Failed(StreamFailure.RequestEncoding))
                return@flow
            }
        }
        if (prepared.sha256 != prepared.snapshot.egress.bodyDigest ||
            !withContext(Dispatchers.IO) { encoder.attachmentsCurrent(prepared.snapshot) }) {
            emit(LlmStreamEvent.Failed(StreamFailure.SourceValidation))
            return@flow
        }

        val credential = atRunBoundary(RunDiagnostic.CredentialRead) {
            credentialProvider.credentialFor(prepared.snapshot.profile)
        }?.takeIf { it.secret.isWireCredential() }
        if (credential == null) {
            emit(LlmStreamEvent.Failed(StreamFailure.Authentication))
            return@flow
        }
        try {
            val call = transport.modelCall(networkRequest(prepared, credential.secret), prepared.snapshot.profile, prepared.snapshot.requested)
            coroutineScope {
                val socketCloser = launch(start = CoroutineStart.UNDISPATCHED) {
                    try { awaitCancellation() } finally { call.cancel() }
                }
                try {
                    currentCoroutineContext().ensureActive()
                    if (!atRunBoundary(RunDiagnostic.SourceValidation) { egress.consume(prepared.snapshot, prepared.sha256) }) {
                        emit(LlmStreamEvent.Failed(StreamFailure.SourceValidation))
                        return@coroutineScope
                    }
                    if (!atRunBoundary(RunDiagnostic.CredentialRead) { credential.isCurrent() }) {
                        emit(LlmStreamEvent.Failed(StreamFailure.Authentication))
                        return@coroutineScope
                    }
                    call.awaitResponse().use { response ->
                        if (!response.isSuccessful) {
                            val failure = withContext(Dispatchers.IO) {
                                response.modelFailure(prepared.snapshot.profile, credential.secret)
                            }
                            emit(failure)
                            return@use
                        }
                        val body = response.body
                        if (body == null || !isEventStream(response)) {
                            emit(LlmStreamEvent.Failed(StreamFailure.Malformed,
                                diagnostic = setupLabels.text(SetupMessage.NoStream, response.code).takeIf { setupDiagnostics }))
                            return@use
                        }
                        flow {
                            decodeProviderStream(body.byteStream(), prepared.snapshot, { blocks, calls ->
                                encoder.retainContinuation(prepared.snapshot, blocks, calls)
                            }, ::emit)
                        }.flowOn(Dispatchers.IO).collect { event ->
                            try {
                                emit(if (setupDiagnostics && event is LlmStreamEvent.Failed && event.http == null) {
                                    event.copy(diagnostic = "${setupLabels.text(event.reason.setupKey)} (HTTP ${response.code})")
                                } else event)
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
            emit(LlmStreamEvent.Failed(reason, diagnostic = if (setupDiagnostics) modelSetupFailureMessage(failure, setupLabels) else null))
        }
    }.onCompletion { cause ->
        if (cause is CancellationException) encoder.discardContinuations(request.scope, request.protocolSessionId)
    }

    private fun networkRequest(prepared: PreparedRequest, secret: String): Request = Request.Builder()
        .url(prepared.snapshot.profile.endpoint.toString())
        .header("Accept", "text/event-stream")
        .header("Cache-Control", "no-store")
        .modelAuthentication(prepared.snapshot.profile, secret)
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

const val MaxWireCredentialBytes = 16 * 1024

fun azureVersionAllowed(protocol: LlmProtocol, host: String, query: String?): Boolean =
    protocol in setOf(LlmProtocol.OpenAiChat, LlmProtocol.OpenAiResponses) &&
        host.lowercase(Locale.ROOT).endsWith(".openai.azure.com") &&
        query in setOf("api-version=2024-06-01", "api-version=2024-10-21", "api-version=2025-04-01-preview")

internal fun String.isWireCredential(): Boolean = length in 1..MaxWireCredentialBytes && all { it in '!'..'~' }

internal fun ModelProfile.isAzureOpenAi() = protocol in setOf(LlmProtocol.OpenAiChat, LlmProtocol.OpenAiResponses) &&
    endpoint.host.endsWith(".openai.azure.com", ignoreCase = true)

internal fun Request.Builder.modelAuthentication(profile: ModelProfile, secret: String): Request.Builder = apply {
    val protocol = profile.protocol
    if (protocol == LlmProtocol.GeminiGenerateContent) header("x-goog-api-key", secret)
    else if (protocol == LlmProtocol.AnthropicMessages) {
        header("x-api-key", secret)
        header("anthropic-version", "2023-06-01")
    } else if (profile.isAzureOpenAi()) header("api-key", secret)
    else {
        header("Authorization", "Bearer $secret")
    }
}

internal suspend fun Call.awaitResponse(): Response = suspendCancellableCoroutine { continuation ->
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
