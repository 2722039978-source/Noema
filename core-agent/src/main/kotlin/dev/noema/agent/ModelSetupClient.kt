package dev.noema.agent

import dev.noema.skills.SessionScope
import dev.noema.skills.TurnRef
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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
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
        if (!destination.allows(profile)) return ModelProbeResult.Failed(invalidAddress)
        if (!credential.secret.isWireCredential()) return ModelProbeResult.Failed(invalidKey)
        if (!canSend() || !credential.isCurrent()) return ModelProbeResult.Failed(staleSettings)

        return withTimeoutOrNull(SETUP_TIMEOUT_MS) {
            val id = UUID.randomUUID().toString()
            val scope = SessionScope.Persistent(TurnRef(id, id, id))
            val disclosure = ModelDisclosureScope(scope, profile) {
                0L.takeIf { canSend() && credential.isCurrent() }
            }
            val fixedInput = ModelMessage.User("Reply only with OK.", setOf("settings-connection-check"))
            disclosure.register(fixedInput.sourceRefs.single(), ModelDisclosure.AlreadyAuthorized, permitsOtherDestinations = false)
            val permission = LocalPermissionEngine(disclosure)
            val encoder = ModelRequestEncoder()
            val effort = ReasoningEffort(EffortTier.Light.anchor)
            val outputLimit = minOf(capabilities.maxOutputTokens, PROBE_OUTPUT_BUDGET)
            val effective = when {
                profile.protocol == LlmProtocol.DeepSeekChat -> EffectiveReasoning.DeepSeekThinking(false, null)
                capabilities.reasoning is ReasoningSupport.OpenAi -> capabilities.effective(effort, outputLimit)
                else -> null
            } ?: EffectiveReasoning.EndpointDefault
            val draft = ModelRequestDraft(id, scope, profile, effort, effective, outputLimit, listOf(fixedInput), emptyList(), id)
            val digest = withContext(Dispatchers.IO) { encoder.bodyDigest(draft) }
            val requestPermission = modelEgressPermission(scope, profile, id, draft.requiredSourceRefs, digest, 0L)
            val grant = permission.evaluate(requestPermission, null) as? PermissionDecision.Allow
                ?: return@withTimeoutOrNull ModelProbeResult.Failed(staleSettings)
            val request = draft.withGrant(EgressGrantRef(grant.grant.id, id, profile.endpoint, draft.requiredSourceRefs, digest))
            val credentials = object : ModelCredentialProvider {
                override suspend fun keyFor(profile: ModelProfile): String? = credentialFor(profile)?.secret
                override suspend fun credentialFor(profile: ModelProfile): ModelCredential? =
                    credential.takeIf { profile == request.profile }
            }
            val client = OkHttpLlmProviderClient(profile.protocol, encoder, permission, credentials, destination, baseClient)
            val started = System.nanoTime()
            when (val event = client.stream(request).first {
                it is LlmStreamEvent.Completed || it is LlmStreamEvent.Failed ||
                    it is LlmStreamEvent.TextDelta && it.text.isNotBlank()
            }) {
                is LlmStreamEvent.Failed -> ModelProbeResult.Failed(event.userMessage())
                else -> ModelProbeResult.Connected((System.nanoTime() - started) / 1_000_000)
            }
        } ?: ModelProbeResult.Failed("测试连接超时，请检查网络和服务地址后重试")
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
            try {
                coroutineScope {
                    val request = Request.Builder().url(url).header("Accept", "application/json")
                        .header("Cache-Control", "no-store").modelAuthentication(profile.protocol, credential.secret).get().build()
                    val call = transport.newCall(request)
                    val closer = launch(start = CoroutineStart.UNDISPATCHED) {
                        try { awaitCancellation() } finally { call.cancel() }
                    }
                    try {
                        if (!canSend() || !credential.isCurrent()) return@coroutineScope ModelListResult.Failed(staleSettings)
                        call.awaitResponse().use { response ->
                            withContext(Dispatchers.IO) {
                                if (!response.isSuccessful) {
                                    ModelListResult.Failed(response.modelFailure(profile, credential.secret).userMessage())
                                } else {
                                    val data = response.readModelJson(MAX_LIST_BYTES)?.get("data") as? JsonArray
                                    readModels(data, credential.secret)
                                }
                            }
                        }
                    } finally {
                        closer.cancel()
                    }
                }
            } catch (failure: IOException) {
                currentCoroutineContext().ensureActive()
                ModelListResult.Failed(failure.httpsConnectionFailure()?.userMessage ?: "无法连接服务商以获取模型列表")
            }
        } ?: ModelListResult.Failed("获取模型列表超时，请稍后重试")
    }

    private fun readModels(data: JsonArray?, secret: String): ModelListResult {
        if (data == null) return ModelListResult.Failed("服务商未返回有效的模型列表，可以在高级选项手动填写模型 ID")
        val models = data.asSequence().mapNotNull { (it as? JsonObject)?.get("id") as? JsonPrimitive }
            .filter { it.isString }.map { it.content }
            .filter { it.isDisplayableModelId() && !it.contains(secret, ignoreCase = true) }
            .distinct().take(MAX_MODELS).toList()
        return if (models.isEmpty()) ModelListResult.Failed("服务商未返回可用模型") else ModelListResult.Loaded(models)
    }

    private companion object {
        const val SETUP_TIMEOUT_MS = 20_000L
        const val PROBE_OUTPUT_BUDGET = 128
        const val MAX_LIST_BYTES = 512 * 1024L
        const val MAX_MODELS = 512
        const val invalidAddress = "请输入有效的 HTTPS API 地址并核对所选协议"
        const val invalidKey = "请输入可用于该地址的 API Key"
        const val staleSettings = "请返回当前模型配置页面后重试"
    }
}
