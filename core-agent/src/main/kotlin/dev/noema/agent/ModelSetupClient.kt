package dev.noema.agent

import dev.noema.skills.SessionScope
import dev.noema.skills.TurnRef
import dev.noema.skills.wire.WireJsonException
import dev.noema.skills.wire.parseWireJsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.ProtocolException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.charset.CharacterCodingException
import java.util.UUID

sealed interface ModelProbeResult {
    data class Connected(val elapsedMs: Long) : ModelProbeResult
    data class Failed(val message: String) : ModelProbeResult
}

sealed interface ModelListResult {
    data class Loaded(val modelIds: List<String>) : ModelListResult
    data class Failed(val message: String) : ModelListResult
}

/** User-initiated settings operations. No conversation data or tool schemas enter these calls. */
class ModelSetupClient internal constructor(private val baseClient: OkHttpClient?, private val labels: ModelSetupLabels = DefaultSetupLabels) {
    constructor(labels: ModelSetupLabels = DefaultSetupLabels) : this(null, labels)

    private val transport = HttpsTransport(baseClient)

    suspend fun probe(
        capabilities: ModelCapabilities,
        destination: ModelDestinationPolicy,
        credential: ModelCredential,
        canSend: () -> Boolean,
    ): ModelProbeResult {
        val profile = capabilities.profile
        val url = destination.modelListUrl(profile) ?: return ModelProbeResult.Failed(labels.text(SetupMessage.InvalidAddress))
        if (!credential.secret.isWireCredential()) return ModelProbeResult.Failed(labels.text(SetupMessage.InvalidKey))
        if (!canSend() || !credential.isCurrent()) return ModelProbeResult.Failed(labels.text(SetupMessage.Stale))

        val started = System.nanoTime()
        return withTimeoutOrNull(SETUP_TIMEOUT_MS) {
            val catalog = readCatalog(url, profile, credential, canSend)
            if (!canSend() || !credential.isCurrent()) return@withTimeoutOrNull ModelProbeResult.Failed(labels.text(SetupMessage.Stale))
            when (catalog) {
                is ModelCatalog.Available -> if (profile.modelId in catalog.ids) {
                    ModelProbeResult.Connected(elapsedMs(started))
                } else {
                    val id = profile.modelId.takeIf { it.isDisplayableModelId() && !it.contains(credential.secret, ignoreCase = true) }
                    ModelProbeResult.Failed(if (id == null) labels.text(SetupMessage.MissingModel, catalog.status)
                        else labels.text(SetupMessage.MissingNamedModel, id, catalog.status))
                }
                is ModelCatalog.Failed -> if (catalog.unsupported && !destination.allowsOfficial(profile)) {
                    probeWithGeneration(capabilities, destination, credential, canSend, started)
                } else {
                    ModelProbeResult.Failed(catalog.message)
                }
            }
        } ?: ModelProbeResult.Failed(labels.text(SetupMessage.ProbeTimeout))
    }

    suspend fun listModels(
        profile: ModelProfile,
        destination: ModelDestinationPolicy,
        credential: ModelCredential,
        canSend: () -> Boolean,
    ): ModelListResult {
        val url = destination.modelListUrl(profile) ?: return ModelListResult.Failed(labels.text(SetupMessage.InvalidAddress))
        if (!credential.secret.isWireCredential()) return ModelListResult.Failed(labels.text(SetupMessage.InvalidKey))
        return withTimeoutOrNull(SETUP_TIMEOUT_MS) {
            val catalog = readCatalog(url, profile, credential, canSend)
            if (!canSend() || !credential.isCurrent()) return@withTimeoutOrNull ModelListResult.Failed(labels.text(SetupMessage.Stale))
            when (catalog) {
                is ModelCatalog.Available -> {
                    val ids = catalog.ids.asSequence().filter {
                        it.isDisplayableModelId() && !it.contains(credential.secret, ignoreCase = true)
                    }.distinct().take(MAX_MODELS).toList()
                    if (ids.isEmpty()) ModelListResult.Failed(labels.text(SetupMessage.NoModels, catalog.status))
                    else ModelListResult.Loaded(ids)
                }
                is ModelCatalog.Failed -> ModelListResult.Failed(catalog.message)
            }
        } ?: ModelListResult.Failed(labels.text(SetupMessage.ListTimeout))
    }

    private suspend fun readCatalog(
        url: HttpUrl,
        profile: ModelProfile,
        credential: ModelCredential,
        canSend: () -> Boolean,
    ): ModelCatalog {
        val ids = linkedSetOf<String>()
        val tokens = mutableSetOf<String>()
        var pageUrl = url
        while (true) {
            val page = readCatalogPage(pageUrl, profile, credential, canSend)
            if (page !is ModelCatalog.Available) return page
            ids += page.ids
            val token = page.nextPage ?: return ModelCatalog.Available(page.status, ids.toList())
            if (tokens.size >= 128 || token.length > 2048 || !tokens.add(token) || ids.size > 32_768)
                return ModelCatalog.Failed(labels.text(SetupMessage.Pagination))
            pageUrl = url.newBuilder().setQueryParameter("pageToken", token).build()
        }
    }

    private suspend fun readCatalogPage(
        url: HttpUrl,
        profile: ModelProfile,
        credential: ModelCredential,
        canSend: () -> Boolean,
    ): ModelCatalog = try {
        coroutineScope {
            val request = Request.Builder().url(url).header("Accept", "application/json")
                .header("Cache-Control", "no-store").modelAuthentication(profile, credential.secret).get().build()
            val call = transport.catalogCall(request, profile, Interceptor { chain ->
                if (!canSend() || !credential.isCurrent()) throw IOException("Model catalog request no longer authorized")
                val response = chain.proceed(chain.request())
                // OkHttp may replay a 503 with Retry-After: 0 even when connection retries are disabled.
                if (response.code == 503) response.newBuilder().removeHeader("Retry-After").build() else response
            })
            val closer = launch(start = CoroutineStart.UNDISPATCHED) {
                try { awaitCancellation() } finally { call.cancel() }
            }
            try {
                if (!canSend() || !credential.isCurrent()) return@coroutineScope ModelCatalog.Failed(labels.text(SetupMessage.Stale))
                call.awaitResponse().use { response ->
                    withContext(Dispatchers.IO) { response.catalog(profile, credential.secret) }
                }
            } finally {
                closer.cancel()
            }
        }
    } catch (failure: IOException) {
        currentCoroutineContext().ensureActive()
        ModelCatalog.Failed(modelSetupFailureMessage(failure, labels))
    }

    private fun Response.catalog(profile: ModelProfile, secret: String): ModelCatalog {
        if (!isSuccessful) {
            val failure = requireNotNull(modelFailure(profile, secret).http)
            return ModelCatalog.Failed(failure.setupMessage(labels), failure.catalogUnsupported)
        }
        val bytes = peekBody(MAX_LIST_BYTES + 1).bytes()
        if (bytes.size > MAX_LIST_BYTES) return ModelCatalog.Failed(labels.text(SetupMessage.CatalogLimit, code))
        val response = try {
            parseWireJsonObject(bytes.decodeToString(throwOnInvalidSequence = true))
        } catch (_: WireJsonException) {
            null
        } catch (_: CharacterCodingException) {
            null
        }
        if (response?.get("error")?.let { it != JsonNull } == true) {
            return ModelCatalog.Failed(labels.text(SetupMessage.CatalogError, code))
        }
        val gemini = profile.protocol == LlmProtocol.GeminiGenerateContent
        val data = response?.get(if (gemini) "models" else "data") as? JsonArray
        val ids = data?.mapNotNull { entry ->
            ((entry as? JsonObject)?.get(if (gemini) "name" else "id") as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.content?.let { if (gemini) it.removePrefix("models/") else it }
        }
        return if (ids == null || (ids.isEmpty() && !data.isNullOrEmpty())) {
            ModelCatalog.Failed(labels.text(SetupMessage.CatalogUnsupported, code), unsupported = true)
        } else {
            val next = if (gemini) (response["nextPageToken"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotEmpty() } else null
            ModelCatalog.Available(code, ids, next)
        }
    }

    private suspend fun probeWithGeneration(
        capabilities: ModelCapabilities,
        destination: ModelDestinationPolicy,
        credential: ModelCredential,
        canSend: () -> Boolean,
        started: Long,
    ): ModelProbeResult {
        val profile = capabilities.profile
        val id = UUID.randomUUID().toString()
        val scope = SessionScope.Persistent(TurnRef(id, id, id))
        val disclosure = ModelDisclosureScope(scope, profile) { 0L.takeIf { canSend() && credential.isCurrent() } }
        val fixedInput = ModelMessage.User("Reply only with OK.", setOf("settings-connection-check"))
        disclosure.register(fixedInput.sourceRefs.single(), ModelDisclosure.AlreadyAuthorized, permitsOtherDestinations = false)
        val permission = LocalPermissionEngine(disclosure)
        val encoder = ModelRequestEncoder()
        val effort = ReasoningEffort(EffortTier.Light.anchor)
        val responsesReasoning = profile.protocol == LlmProtocol.OpenAiResponses && capabilities.reasoning is ReasoningSupport.OpenAi
        val outputLimit = if (responsesReasoning) REASONING_PROBE_OUTPUT_BUDGET else minOf(capabilities.maxOutputTokens, PROBE_OUTPUT_BUDGET)
        val effective = if (responsesReasoning) EffectiveReasoning.OpenAiEffort("low") else EffectiveReasoning.EndpointDefault
        val draft = ModelRequestDraft(id, scope, profile, effort, effective, outputLimit, listOf(fixedInput), emptyList(), id)
        val digest = withContext(Dispatchers.IO) { encoder.bodyDigest(draft) }
        val requestPermission = modelEgressPermission(scope, profile, id, draft.requiredSourceRefs, digest, 0L)
        val grant = permission.evaluate(requestPermission, null) as? PermissionDecision.Allow
            ?: return ModelProbeResult.Failed(labels.text(SetupMessage.Stale))
        val request = draft.withGrant(EgressGrantRef(grant.grant.id, id, profile.endpoint, draft.requiredSourceRefs, digest))
        val credentials = object : ModelCredentialProvider {
            override suspend fun keyFor(profile: ModelProfile): String? = credentialFor(profile)?.secret
            override suspend fun credentialFor(profile: ModelProfile): ModelCredential? = credential.takeIf { profile == request.profile }
        }
        val client = OkHttpLlmProviderClient(profile.protocol, encoder, permission, credentials, destination, baseClient,
            setupDiagnostics = true, setupLabels = labels)
        val event = client.stream(request).first {
            it is LlmStreamEvent.Completed || it is LlmStreamEvent.Failed || it is LlmStreamEvent.TextDelta && it.text.isNotBlank()
        }
        if (!canSend() || !credential.isCurrent()) return ModelProbeResult.Failed(labels.text(SetupMessage.Stale))
        return when (event) {
            is LlmStreamEvent.Failed -> ModelProbeResult.Failed(event.http?.setupMessage(labels) ?: event.diagnostic ?: labels.text(event.reason.setupKey))
            else -> ModelProbeResult.Connected(elapsedMs(started))
        }
    }

    private sealed interface ModelCatalog {
        data class Available(val status: Int, val ids: List<String>, val nextPage: String? = null) : ModelCatalog
        data class Failed(val message: String, val unsupported: Boolean = false) : ModelCatalog
    }

    private companion object {
        const val SETUP_TIMEOUT_MS = 20_000L
        const val PROBE_OUTPUT_BUDGET = 128
        const val REASONING_PROBE_OUTPUT_BUDGET = 512
        const val MAX_LIST_BYTES = 512 * 1024L
        const val MAX_MODELS = 512
    }
}

private fun elapsedMs(started: Long): Long = (System.nanoTime() - started) / 1_000_000

/** Exception type and local diagnosis only. Exception messages may contain headers or provider input. */
fun modelSetupFailureMessage(failure: Exception, labels: ModelSetupLabels = DefaultSetupLabels): String {
    if (failure is CancellationException) throw failure
    val detail = when ((failure as? IOException)?.httpsConnectionFailure()) {
        HttpsConnectionFailure.Tls -> SetupMessage.Tls
        HttpsConnectionFailure.ProxyAuthentication -> SetupMessage.Proxy
        null -> when (failure) {
            is UnknownHostException -> SetupMessage.Dns
            is SocketTimeoutException -> SetupMessage.Timeout
            is NoRouteToHostException -> SetupMessage.Route
            is ConnectException -> SetupMessage.Connect
            is EOFException -> SetupMessage.Eof
            is ProtocolException -> SetupMessage.Protocol
            is InterruptedIOException -> SetupMessage.Interrupted
            is IOException -> SetupMessage.Io
            is IllegalArgumentException -> SetupMessage.Request
            else -> SetupMessage.Other
        }
    }
    return "${failure.javaClass.simpleName.ifEmpty { failure.javaClass.name }} · ${labels.text(detail)}"
}
