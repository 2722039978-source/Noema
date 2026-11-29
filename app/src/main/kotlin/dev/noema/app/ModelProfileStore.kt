package dev.noema.app

import dev.noema.agent.DeepSeekReasoning
import dev.noema.agent.LlmProtocol
import dev.noema.agent.ModelCapabilities
import dev.noema.agent.ModelCredentialProvider
import dev.noema.agent.ModelDestinationPolicy
import dev.noema.agent.ModelProfile
import dev.noema.agent.ReasoningSupport
import dev.noema.agent.canonicalCallArguments
import dev.noema.agent.httpsOrigin
import dev.noema.storage.ModelProfileDao
import dev.noema.storage.ModelProfileEntity
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.URI
import java.util.UUID

internal class ModelProfileStore(private val dao: ModelProfileDao, private val changed: () -> Unit) {
    val profiles = dao.observeAll().distinctUntilChanged()
    fun profile(id: String) = dao.observe(id).distinctUntilChanged()

    suspend fun isCurrent(profile: ModelProfile): Boolean = dao.find(profile.profileId)?.let {
        it.enabled && it.capabilities()?.profile == profile
    } == true

    suspend fun save(draft: ModelProfileDraft, editing: ModelProfileEntity? = null): ModelDraftValidation {
        val prepared = draft.validated(editing?.profileId ?: UUID.randomUUID().toString())
        if (prepared !is ModelDraftValidation.Valid) return prepared
        val previous = editing
        val moved = previous != null && previous.origin != prepared.profile.origin
        val next = if (moved) prepared.profile.copy(profileId = UUID.randomUUID().toString()) else prepared.profile
        val saved = if (moved) {
            dao.moveToOrigin(previous.profileId, previous.revision, next)
        } else {
            dao.put(next, previous?.revision)
        }
        if (!saved) {
            return ModelDraftValidation.Invalid("该模型配置已更新，请重新打开后编辑")
        }
        changed()
        return ModelDraftValidation.Valid(next)
    }

    suspend fun select(id: String): Boolean = (dao.select(id) > 0).also { if (it) changed() }
    suspend fun setEnabled(id: String, enabled: Boolean): Boolean = (dao.setEnabled(id, enabled) > 0).also { if (it) changed() }

    suspend fun setTemporaryApproval(row: ModelProfileEntity, allowed: Boolean): Boolean {
        val profile = row.capabilities()?.profile ?: return false
        if (!row.enabled || !ModelProvider.valueOf(row.provider).compatible) return false
        val nextRevision = if (allowed) row.revision else UUID.randomUUID().toString()
        val approval = if (allowed) temporaryApprovalFingerprint(profile) else null
        return (dao.setTemporaryApproval(row.profileId, row.revision, nextRevision, approval) > 0).also {
            if (it) changed()
        }
    }
}

internal enum class ModelProvider(val label: String, val protocol: LlmProtocol, val officialEndpoint: String?, val suggested: String) {
    OpenAi("OpenAI", LlmProtocol.OpenAiResponses, "https://api.openai.com/v1/responses", "gpt-6.2-sol"),
    DeepSeek("DeepSeek", LlmProtocol.DeepSeekChat, "https://api.deepseek.com/chat/completions", "deepseek-flash"),
    Anthropic("Anthropic", LlmProtocol.AnthropicMessages, "https://api.anthropic.com/v1/messages", "claude-sonnet-5-5"),
    CompatibleResponses("兼容 Responses", LlmProtocol.OpenAiResponses, null, ""),
    CompatibleChat("兼容 Chat", LlmProtocol.OpenAiChat, null, ""),
    ;

    val compatible get() = officialEndpoint == null
    val suffix get() = if (protocol == LlmProtocol.OpenAiChat) "/chat/completions" else "/responses"
}

internal enum class ModelReasoningMode {
    EndpointDefault, OpenAiFourLevels, DeepSeekEffort, AnthropicAdaptive, AnthropicManual,
    ;

    fun support(): ReasoningSupport = when (this) {
        EndpointDefault -> ReasoningSupport.Unsupported
        OpenAiFourLevels -> ReasoningSupport.OpenAi(listOf("low", "medium", "high", "xhigh"))
        DeepSeekEffort -> ReasoningSupport.DeepSeek(DeepSeekReasoning.Effort)
        AnthropicAdaptive -> ReasoningSupport.AnthropicAdaptive(listOf("low", "medium", "high", "max"))
        AnthropicManual -> ReasoningSupport.AnthropicManual(PINNED_ANTHROPIC_OUTPUT)
    }
}

internal data class VerifiedModelLimits(
    val window: Int,
    val maxOutput: Int,
    val reasoning: ModelReasoningMode,
    val manualThinking: Boolean = false,
)

// https://developers.openai.com/api/docs/models
// https://api-docs.deepseek.com/quick_start/pricing/
// https://platform.claude.com/docs/en/models/sonnet-5-5/overview
internal fun verifiedModelLimits(provider: ModelProvider, modelId: String): VerifiedModelLimits? = when (provider) {
    ModelProvider.OpenAi -> when (modelId) {
        "gpt-6.2-sol", "gpt-6.2-astra", "gpt-5.4" -> VerifiedModelLimits(1_050_000, 128_000, ModelReasoningMode.OpenAiFourLevels)
        else -> null
    }
    ModelProvider.DeepSeek -> when (modelId) {
        "deepseek-flash", "deepseek-v4-pro" -> VerifiedModelLimits(1_000_000, 384_000, ModelReasoningMode.DeepSeekEffort)
        else -> null
    }
    ModelProvider.Anthropic -> when (modelId) {
        "claude-sonnet-5-5" -> VerifiedModelLimits(1_000_000, PINNED_ANTHROPIC_OUTPUT, ModelReasoningMode.AnthropicAdaptive)
        "claude-sonnet-4-6" -> VerifiedModelLimits(1_000_000, PINNED_ANTHROPIC_OUTPUT, ModelReasoningMode.AnthropicAdaptive, true)
        else -> null
    }
    ModelProvider.CompatibleResponses, ModelProvider.CompatibleChat -> null
}

internal sealed interface ModelDraftValidation {
    data class Valid(val profile: ModelProfileEntity) : ModelDraftValidation
    data class Invalid(val message: String) : ModelDraftValidation
}

internal data class ModelProfileDraft(
    val provider: ModelProvider = ModelProvider.OpenAi,
    val modelId: String = provider.suggested,
    val title: String = "",
    val apiBase: String = "",
    val window: String = "",
    val output: String = "4096",
    val supportsTools: Boolean = false,
    val manualThinking: Boolean = false,
) {
    fun validated(
        profileId: String = "draft",
        revision: String = UUID.randomUUID().toString(),
        updatedAt: Long = System.currentTimeMillis(),
    ): ModelDraftValidation {
        val id = modelId.trim()
        val display = title.trim().ifEmpty { id }
        val limits = verifiedModelLimits(provider, id)
        if (!validModelId(id)) return invalid("请输入有效的模型 ID")
        retiredDeepSeekHint(provider, id)?.let { return invalid(it) }
        if (display.codePointCount(0, display.length) > 80 || display.any(Char::isISOControl)) {
            return invalid("模型名称过长或包含不可用字符")
        }
        val endpoint = endpoint() ?: return invalid("请输入有效的 HTTPS API 地址")
        val windowTokens = limits?.window ?: window.trim().toIntOrNull()?.takeIf { it >= 1024 }
            ?: return invalid("填写该模型支持的上下文窗口")
        val outputTokens = output.trim().toIntOrNull()?.takeIf {
            validBudget(provider.protocol, windowTokens, it, limits?.maxOutput ?: windowTokens)
        } ?: return invalid("输出上限需在模型限制内，并为输入留出空间")
        val reasoning = when {
            manualThinking && limits?.manualThinking == true -> {
                if (outputTokens < 2048) return invalid("手工推理至少需要 2048 个输出 token")
                ModelReasoningMode.AnthropicManual
            }
            limits != null -> limits.reasoning
            else -> ModelReasoningMode.EndpointDefault
        }
        val record = ModelProfileEntity(
            profileId = profileId, title = display, provider = provider.name, modelId = id,
            endpoint = endpoint.toString(), origin = httpsOrigin(endpoint), revision = revision,
            capabilityVersion = if (limits == null) LOCAL_CAPABILITIES else OFFICIAL_CAPABILITIES,
            reasoningMode = reasoning.name, windowTokens = windowTokens, outputTokens = outputTokens,
            supportsTools = limits != null || supportsTools,
            enabled = true, selected = false, updatedAt = updatedAt,
        )
        if (record.capabilities() == null) return invalid("端点与所选协议不匹配，请核对 API 地址")
        return ModelDraftValidation.Valid(record)
    }

    fun endpoint(): URI? {
        if (provider == ModelProvider.DeepSeek) {
            return deepSeekEndpoint(apiBase.trim().ifEmpty { requireNotNull(provider.officialEndpoint) })
        }
        provider.officialEndpoint?.let { return URI(it) }
        val input = apiBase.trim().takeIf { it.isNotEmpty() && it.length <= 1800 } ?: return null
        return runCatching {
            val base = URI(input)
            require(base.rawQuery == null && base.rawFragment == null && base.rawUserInfo == null)
            require(base.port == -1 || base.port in 1..65_535)
            val path = base.rawPath.orEmpty().trimEnd('/')
            val withProtocol = if (path.endsWith(provider.suffix)) path else path + provider.suffix
            URI(httpsOrigin(base) + withProtocol)
        }.getOrNull()
    }

    private fun invalid(message: String) = ModelDraftValidation.Invalid(message)
}

internal fun ModelProfileEntity.capabilities(): ModelCapabilities? = runCatching {
    val kind = ModelProvider.valueOf(provider)
    val endpointUri = if (kind == ModelProvider.DeepSeek) requireNotNull(deepSeekEndpoint(endpoint)) else URI(endpoint)
    val limits = verifiedModelLimits(kind, modelId)
    val mode = ModelReasoningMode.valueOf(reasoningMode)
    val window = requireNotNull(windowTokens)
    val profile = ModelProfile(profileId, revision, modelId, endpointUri, kind.protocol)
    require(profileId.isNotBlank() && revision.isNotBlank() && validModelId(modelId))
    require(origin == httpsOrigin(endpointUri))
    require(validBudget(kind.protocol, window, outputTokens, limits?.maxOutput ?: window))
    if (kind.compatible) {
        require(endpointUri.rawPath.endsWith(kind.suffix))
        val policy = ModelDestinationPolicy(setOf(profile))
        require(!policy.allowsOfficial(profile) && policy.allows(profile))
    } else {
        require(endpointUri.toString() == kind.officialEndpoint && ModelDestinationPolicy().allowsOfficial(profile))
    }
    if (limits != null) {
        require(capabilityVersion == OFFICIAL_CAPABILITIES && window == limits.window && supportsTools)
        require(mode == limits.reasoning || (mode == ModelReasoningMode.AnthropicManual && limits.manualThinking && outputTokens >= 2048))
    } else {
        require(capabilityVersion == LOCAL_CAPABILITIES && mode == ModelReasoningMode.EndpointDefault)
    }
    ModelCapabilities(profile, window, outputTokens, supportsTools, mode.support())
}.getOrNull()

internal fun ModelProfileEntity.toConnection(
    credentials: ModelCredentialProvider,
    isCurrent: suspend (ModelProfile) -> Boolean = { true },
): ConversationModelConnection? {
    if (!enabled) return null
    val capabilities = capabilities() ?: return null
    val policy = if (ModelProvider.valueOf(provider).compatible) {
        val profile = capabilities.profile
        ModelDestinationPolicy(setOf(profile), setOf(profile).filterTo(mutableSetOf()) { hasTemporaryApproval(profile) })
    } else {
        ModelDestinationPolicy()
    }
    return ConversationModelConnection(capabilities, credentials, policy) { isCurrent(capabilities.profile) }
}

internal fun ModelProfileEntity.hasTemporaryApproval(profile: ModelProfile): Boolean =
    enabled && (provider == ModelProvider.CompatibleChat.name || provider == ModelProvider.CompatibleResponses.name) &&
        profile.profileId == profileId && profile.revision == revision && profile.modelId == modelId &&
        endpoint == profile.endpoint.toASCIIString() && origin == httpsOrigin(profile.endpoint) &&
        ModelProvider.valueOf(provider).protocol == profile.protocol &&
        temporaryApproval == temporaryApprovalFingerprint(profile)

internal fun temporaryApprovalFingerprint(profile: ModelProfile): String = canonicalCallArguments(buildJsonObject {
    put("profileId", profile.profileId)
    put("revision", profile.revision)
    put("modelId", profile.modelId)
    put("origin", httpsOrigin(profile.endpoint))
    put("endpoint", profile.endpoint.toASCIIString())
    put("protocol", profile.protocol.name)
}).sha256

internal fun retiredDeepSeekHint(provider: ModelProvider, modelId: String): String? =
    if (provider == ModelProvider.DeepSeek && modelId in setOf("deepseek-chat", "deepseek-reasoner")) {
        "$modelId 已退役，请改用 deepseek-flash 或 deepseek-v4-pro。"
    } else null

private fun deepSeekEndpoint(input: String): URI? = runCatching {
    val uri = URI(input)
    require(uri.rawQuery == null && uri.rawFragment == null && uri.rawUserInfo == null)
    require(httpsOrigin(uri) == "https://api.deepseek.com")
    require(uri.rawPath in setOf("", "/", "/v1", "/v1/chat/completions", "/chat/completions"))
    URI(requireNotNull(ModelProvider.DeepSeek.officialEndpoint))
}.getOrNull()

internal fun ModelProfileEntity.editDraft(): ModelProfileDraft = ModelProfileDraft(
    provider = ModelProvider.valueOf(provider),
    modelId = modelId,
    title = title,
    apiBase = endpoint,
    window = windowTokens?.toString().orEmpty(),
    output = outputTokens.toString(),
    supportsTools = supportsTools,
    manualThinking = reasoningMode == ModelReasoningMode.AnthropicManual.name,
)

private fun validBudget(protocol: LlmProtocol, window: Int, output: Int, max: Int): Boolean {
    val minimumOutput = if (protocol == LlmProtocol.OpenAiResponses) 16 else 1
    return window >= 1024 && output in minimumOutput..max && output < window - (window + 19L) / 20L
}

private const val PINNED_ANTHROPIC_OUTPUT = 128_000
private const val OFFICIAL_CAPABILITIES = "official-2026-11-29"
private const val LOCAL_CAPABILITIES = "configured-1"

private fun validModelId(value: String): Boolean =
    value.codePointCount(0, value.length) in 1..160 && value.none { it.isWhitespace() || it.isISOControl() }
