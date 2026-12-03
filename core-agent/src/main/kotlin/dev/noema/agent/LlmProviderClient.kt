package dev.noema.agent

import dev.noema.skills.SessionScope
import dev.noema.skills.SkillKey
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonObject
import java.net.URI

enum class LlmProtocol { OpenAiResponses, OpenAiChat, DeepSeekChat, AnthropicMessages, GeminiGenerateContent }

data class ModelProfile(
    val profileId: String, val revision: String, val modelId: String, val endpoint: URI, val protocol: LlmProtocol,
    val allowLocalLoopback: Boolean = false,
) {
    init {
        require(!endpoint.host.isNullOrBlank() && (endpoint.scheme.equals("https", true) ||
            (allowLocalLoopback && endpoint.isModelLoopback() && protocol in setOf(LlmProtocol.OpenAiChat, LlmProtocol.OpenAiResponses))))
        require(endpoint.userInfo == null && endpoint.fragment == null)
    }
}

sealed interface EffectiveReasoning {
    data object EndpointDefault : EffectiveReasoning
    data class OpenAiEffort(val value: String) : EffectiveReasoning
    data class DeepSeekThinking(val enabled: Boolean, val effort: String?) : EffectiveReasoning
    data class GeminiThinking(val tokens: Int) : EffectiveReasoning { init { require(tokens >= 0) } }
    data class AnthropicBudget(val tokens: Int) : EffectiveReasoning { init { require(tokens >= 1024) } }
    data class AnthropicAdaptive(val effort: String) : EffectiveReasoning
}

private val wireNamePattern = Regex("[A-Za-z0-9_-]{1,64}")
data class ProviderTool(
    val wireName: String, val key: SkillKey, val description: String, val inputSchema: JsonObject, val sourceRefs: Set<String>,
) { init { require(wireNamePattern.matches(wireName)) } }
data class ProviderCall(val callId: String, val wireName: String, val arguments: JsonObject, val sourceRefs: Set<String>) {
    init { require(wireNamePattern.matches(wireName)) }
}
data class ModelAttachment(
    val artifactId: String, val mime: String, val sourceRefs: Set<String>, val highDetail: Boolean = true,
) {
    init { require(artifactId.isNotBlank() && sourceRefs.isNotEmpty()) }
}
data class EgressGrantRef(val grantId: String, val requestId: String, val endpoint: URI, val sourceRefs: Set<String>, val bodyDigest: String) {
    init { require(grantId.isNotBlank() && bodyDigest.matches(Regex("[0-9a-f]{64}"))) }
}
/** Opaque reference to same-session, same-profile continuation data held in RAM. */
data class ContinuationRef(
    val profile: ModelProfile, val scope: SessionScope, val protocolSessionId: String, val ref: String,
    val sourceRefs: Set<String>,
) {
    init { require(protocolSessionId.isNotBlank() && ref.isNotBlank()) }
}

sealed interface ModelMessage {
    val sourceRefs: Set<String>
    data class System(val text: String, override val sourceRefs: Set<String>) : ModelMessage
    data class User(val text: String, override val sourceRefs: Set<String>, val attachments: List<ModelAttachment> = emptyList()) : ModelMessage
    data class Assistant(val text: String?, val calls: List<ProviderCall>, override val sourceRefs: Set<String>, val pauseRef: String? = null) : ModelMessage
    data class ToolReply(val callId: String, val result: String, override val sourceRefs: Set<String>) : ModelMessage
}

/** The transport rechecks the actual serialized body digest, source permissions and registered grant before sending any bytes. */
data class LlmRequest(
    val requestId: String, val scope: SessionScope, val profile: ModelProfile, val requested: ReasoningEffort,
    val effective: EffectiveReasoning, val maxOutputTokens: Int, val messages: List<ModelMessage>,
    val tools: List<ProviderTool>, val egress: EgressGrantRef, val protocolSessionId: String,
    val continuationRef: ContinuationRef? = null,
) {
    // Set only by the preparer for a deeply immutable draft. Data-class copy drops the binding.
    internal var encodedBody: ByteArray? = null
        private set

    internal var attachmentHashes: Map<ModelAttachment, String> = emptyMap()
        private set
    internal fun bindEncodedBody(bytes: ByteArray, hashes: Map<ModelAttachment, String>): LlmRequest = apply {
        encodedBody = bytes
        attachmentHashes = hashes.toMap()
    }
    internal fun frozen(): LlmRequest = if (encodedBody != null) this else snapshotDraft().withGrant(egress)

    val requiredSourceRefs: Set<String> get() = modelSourceRefs(messages, tools, continuationRef)
    init {
        require(maxOutputTokens > 0 && messages.isNotEmpty() && protocolSessionId.isNotBlank())
        require(egress.requestId == requestId && egress.endpoint == profile.endpoint && egress.sourceRefs == requiredSourceRefs)
        continuationRef?.let {
            require(it.scope == scope && it.profile == profile && it.protocolSessionId == protocolSessionId)
        }
        require(tools.distinctBy { it.wireName }.size == tools.size)
        require(when (effective) {
            is EffectiveReasoning.GeminiThinking -> profile.protocol == LlmProtocol.GeminiGenerateContent
            is EffectiveReasoning.AnthropicAdaptive, is EffectiveReasoning.AnthropicBudget -> profile.protocol == LlmProtocol.AnthropicMessages
            is EffectiveReasoning.DeepSeekThinking -> profile.protocol == LlmProtocol.DeepSeekChat
            is EffectiveReasoning.OpenAiEffort -> profile.protocol == LlmProtocol.OpenAiChat || profile.protocol == LlmProtocol.OpenAiResponses
            EffectiveReasoning.EndpointDefault -> true
        })
        if (effective is EffectiveReasoning.AnthropicBudget) require(effective.tokens < maxOutputTokens)
    }
}

internal fun modelSourceRefs(
    messages: List<ModelMessage>, tools: List<ProviderTool>, continuation: ContinuationRef?,
): Set<String> = buildSet {
    for (message in messages) {
        addAll(message.sourceRefs)
        when (message) {
            is ModelMessage.User -> message.attachments.forEach { addAll(it.sourceRefs) }
            is ModelMessage.Assistant -> message.calls.forEach { addAll(it.sourceRefs) }
            else -> Unit
        }
    }
    tools.forEach { addAll(it.sourceRefs) }
    continuation?.let { addAll(it.sourceRefs) }
}

enum class StreamFailure {
    Network, RateLimited, Authentication, ProxyAuthentication, Tls, Malformed, Truncated, Filtered, Provider,
    RequestEncoding, SourceValidation,
}

sealed interface LlmStreamEvent {
    data class TextDelta(val text: String) : LlmStreamEvent
    data class PublicSummary(val text: String) : LlmStreamEvent
    data class Completed(val sealedCalls: List<ProviderCall>, val continuationRef: ContinuationRef? = null, val usage: ModelUsage? = null, val pausedByProvider: Boolean = false) : LlmStreamEvent
    data class Failed(
        val reason: StreamFailure,
        val retryAfterMs: Long? = null,
        val http: ModelHttpFailure? = null,
        internal val diagnostic: String? = null,
    ) : LlmStreamEvent {
        fun userMessage(): String = http?.userMessage() ?: when (reason) {
            StreamFailure.Authentication -> "请检查 API Key 是否可用，以及是否有权访问所选模型"
            StreamFailure.ProxyAuthentication -> HttpsConnectionFailure.ProxyAuthentication.userMessage
            StreamFailure.Tls -> HttpsConnectionFailure.Tls.userMessage
            StreamFailure.Network -> "无法连接模型服务，请检查网络和服务地址后重试"
            StreamFailure.RateLimited -> "请求过于频繁或额度超限，请稍后重试"
            StreamFailure.Malformed -> "模型服务返回了无法识别的数据，请检查服务地址和协议"
            StreamFailure.Truncated -> "模型没有完整发送回复，请重试或检查输出预算"
            StreamFailure.Filtered -> "模型服务拦截了本次回复，请调整输入后重试"
            StreamFailure.Provider -> "模型服务未完成请求，请检查模型配置后重试"
            StreamFailure.RequestEncoding -> RunDiagnostic.RequestEncoding.message
            StreamFailure.SourceValidation -> RunDiagnostic.SourceValidation.message
        }
    }
}

/** Cold, one request per collection. Cancellation closes the transport.
 * Only a successful terminal event may hand complete tool calls to the coordinator. */
interface LlmProviderClient {
    val protocol: LlmProtocol
    fun stream(request: LlmRequest): Flow<LlmStreamEvent>
}
