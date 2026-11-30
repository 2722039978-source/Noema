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
class ModelSetupClient internal constructor(private val baseClient: OkHttpClient?) {
    constructor() : this(null)

    private val transport = HttpsTransport(baseClient)

    suspend fun probe(
        capabilities: ModelCapabilities,
        destination: ModelDestinationPolicy,
        credential: ModelCredential,
        canSend: () -> Boolean,
    ): ModelProbeResult {
        val profile = capabilities.profile
        val url = destination.modelListUrl(profile) ?: return ModelProbeResult.Failed(invalidAddress)
        if (!credential.secret.isWireCredential()) return ModelProbeResult.Failed(invalidKey)
        if (!canSend() || !credential.isCurrent()) return ModelProbeResult.Failed(staleSettings)

        val started = System.nanoTime()
        return withTimeoutOrNull(SETUP_TIMEOUT_MS) {
            val catalog = readCatalog(url, profile, credential, canSend)
            if (!canSend() || !credential.isCurrent()) return@withTimeoutOrNull ModelProbeResult.Failed(staleSettings)
            when (catalog) {
                is ModelCatalog.Available -> if (profile.modelId in catalog.ids) {
                    ModelProbeResult.Connected(elapsedMs(started))
                } else {
                    val id = profile.modelId.takeIf { it.isDisplayableModelId() && !it.contains(credential.secret, ignoreCase = true) }
                    val label = id?.let { "模型 ID「$it」" } ?: "所选模型 ID"
                    ModelProbeResult.Failed("服务商可用模型列表中没有$label（HTTP ${catalog.status}）")
                }
                is ModelCatalog.Failed -> if (catalog.unsupported && !destination.allowsOfficial(profile)) {
                    probeWithGeneration(capabilities, destination, credential, canSend, started)
                } else {
                    ModelProbeResult.Failed(catalog.message)
                }
            }
        } ?: ModelProbeResult.Failed("TimeoutCancellationException · 测试连接超时，请检查网络和服务地址")
    }

    suspend fun listModels(
        profile: ModelProfile,
        destination: ModelDestinationPolicy,
        credential: ModelCredential,
        canSend: () -> Boolean,
    ): ModelListResult {
        val url = destination.modelListUrl(profile) ?: return ModelListResult.Failed(invalidAddress)
        if (!credential.secret.isWireCredential()) return ModelListResult.Failed(invalidKey)
        return withTimeoutOrNull(SETUP_TIMEOUT_MS) {
            val catalog = readCatalog(url, profile, credential, canSend)
            if (!canSend() || !credential.isCurrent()) return@withTimeoutOrNull ModelListResult.Failed(staleSettings)
            when (catalog) {
                is ModelCatalog.Available -> {
                    val ids = catalog.ids.asSequence().filter {
                        it.isDisplayableModelId() && !it.contains(credential.secret, ignoreCase = true)
                    }.distinct().take(MAX_MODELS).toList()
                    if (ids.isEmpty()) ModelListResult.Failed("服务商未返回可用模型（HTTP ${catalog.status}）")
                    else ModelListResult.Loaded(ids)
                }
                is ModelCatalog.Failed -> ModelListResult.Failed(catalog.message)
            }
        } ?: ModelListResult.Failed("TimeoutCancellationException · 获取模型列表超时，请检查网络和服务地址")
    }

    private suspend fun readCatalog(
        url: HttpUrl,
        profile: ModelProfile,
        credential: ModelCredential,
        canSend: () -> Boolean,
    ): ModelCatalog = try {
        coroutineScope {
            val request = Request.Builder().url(url).header("Accept", "application/json")
                .header("Cache-Control", "no-store").modelAuthentication(profile.protocol, credential.secret).get().build()
            val call = transport.newCall(request, Interceptor { chain ->
                if (!canSend() || !credential.isCurrent()) throw IOException("Model catalog request no longer authorized")
                val response = chain.proceed(chain.request())
                // OkHttp may replay a 503 with Retry-After: 0 even when connection retries are disabled.
                if (response.code == 503) response.newBuilder().removeHeader("Retry-After").build() else response
            })
            val closer = launch(start = CoroutineStart.UNDISPATCHED) {
                try { awaitCancellation() } finally { call.cancel() }
            }
            try {
                if (!canSend() || !credential.isCurrent()) return@coroutineScope ModelCatalog.Failed(staleSettings)
                call.awaitResponse().use { response ->
                    withContext(Dispatchers.IO) { response.catalog(profile, credential.secret) }
                }
            } finally {
                closer.cancel()
            }
        }
    } catch (failure: IOException) {
        currentCoroutineContext().ensureActive()
        ModelCatalog.Failed(modelSetupFailureMessage(failure))
    }

    private fun Response.catalog(profile: ModelProfile, secret: String): ModelCatalog {
        if (!isSuccessful) {
            val failure = requireNotNull(modelFailure(profile, secret).http)
            return ModelCatalog.Failed(failure.setupMessage(), failure.catalogUnsupported)
        }
        val bytes = peekBody(MAX_LIST_BYTES + 1).bytes()
        if (bytes.size > MAX_LIST_BYTES) return ModelCatalog.Failed("模型列表超过可读取的大小（HTTP $code）")
        val response = try {
            parseWireJsonObject(bytes.decodeToString(throwOnInvalidSequence = true))
        } catch (_: WireJsonException) {
            null
        } catch (_: CharacterCodingException) {
            null
        }
        if (response?.get("error")?.let { it != JsonNull } == true) {
            return ModelCatalog.Failed("服务商返回了模型列表错误（HTTP $code）")
        }
        val data = response?.get("data") as? JsonArray
        val ids = data?.mapNotNull { entry ->
            ((entry as? JsonObject)?.get("id") as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.content
        }
        return if (ids == null || (ids.isEmpty() && !data.isNullOrEmpty())) {
            ModelCatalog.Failed("服务商未返回兼容的模型列表，可手动输入模型 ID（HTTP $code）", unsupported = true)
        } else {
            ModelCatalog.Available(code, ids)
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
            ?: return ModelProbeResult.Failed(staleSettings)
        val request = draft.withGrant(EgressGrantRef(grant.grant.id, id, profile.endpoint, draft.requiredSourceRefs, digest))
        val credentials = object : ModelCredentialProvider {
            override suspend fun keyFor(profile: ModelProfile): String? = credentialFor(profile)?.secret
            override suspend fun credentialFor(profile: ModelProfile): ModelCredential? = credential.takeIf { profile == request.profile }
        }
        val client = OkHttpLlmProviderClient(profile.protocol, encoder, permission, credentials, destination, baseClient,
            setupDiagnostics = true)
        val event = client.stream(request).first {
            it is LlmStreamEvent.Completed || it is LlmStreamEvent.Failed || it is LlmStreamEvent.TextDelta && it.text.isNotBlank()
        }
        if (!canSend() || !credential.isCurrent()) return ModelProbeResult.Failed(staleSettings)
        return when (event) {
            is LlmStreamEvent.Failed -> ModelProbeResult.Failed(event.http?.setupMessage() ?: event.diagnostic ?: event.userMessage())
            else -> ModelProbeResult.Connected(elapsedMs(started))
        }
    }

    private sealed interface ModelCatalog {
        data class Available(val status: Int, val ids: List<String>) : ModelCatalog
        data class Failed(val message: String, val unsupported: Boolean = false) : ModelCatalog
    }

    private companion object {
        const val SETUP_TIMEOUT_MS = 20_000L
        const val PROBE_OUTPUT_BUDGET = 128
        const val REASONING_PROBE_OUTPUT_BUDGET = 512
        const val MAX_LIST_BYTES = 512 * 1024L
        const val MAX_MODELS = 512
        const val invalidAddress = "请输入有效的 HTTPS API 地址并核对所选协议"
        const val invalidKey = "请输入可用于该地址的 API Key"
        const val staleSettings = "模型配置或 API Key 已失效，请重新打开配置后重试"
    }
}

private fun elapsedMs(started: Long): Long = (System.nanoTime() - started) / 1_000_000

/** Exception type and local diagnosis only. Exception messages may contain headers or provider input. */
fun modelSetupFailureMessage(failure: Exception): String {
    if (failure is CancellationException) throw failure
    val detail = (failure as? IOException)?.httpsConnectionFailure()?.userMessage ?: when (failure) {
        is UnknownHostException -> "无法解析服务商域名，请检查 DNS 和服务地址"
        is SocketTimeoutException -> "连接或读取响应超时"
        is NoRouteToHostException -> "系统网络无法到达服务商地址"
        is ConnectException -> "无法建立到服务商的连接，请检查目标端口和网络"
        is EOFException -> "服务商在响应完成前关闭了连接"
        is ProtocolException -> "服务商返回了无效的 HTTP 响应"
        is InterruptedIOException -> "读取服务商响应时连接中断"
        is IOException -> "服务商连接或响应读取失败"
        is IllegalArgumentException -> "模型配置或请求参数无效"
        else -> "无法完成模型操作"
    }
    return "${failure.javaClass.simpleName.ifEmpty { failure.javaClass.name }} · $detail"
}
