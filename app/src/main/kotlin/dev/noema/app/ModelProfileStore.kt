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
import dev.noema.storage.CredentialBinding
import dev.noema.storage.CredentialFallbackOffer
import dev.noema.storage.CredentialWrite
import dev.noema.storage.CredentialWriteFailure
import dev.noema.storage.ModelProfileDao
import dev.noema.storage.ModelProfileEntity
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.URI
import java.util.UUID

internal class ModelProfileStore(private val dao: ModelProfileDao, private val changed: () -> Unit) {
    private val updates = Mutex()
    val profiles = dao.observeAll().distinctUntilChanged()
    fun profile(id: String) = dao.observe(id).distinctUntilChanged()

    suspend fun isCurrent(profile: ModelProfile): Boolean = dao.find(profile.profileId)?.let {
        it.enabled && it.capabilities()?.profile == profile
    } == true

    suspend fun saveAndActivate(
        profile: ModelProfileEntity,
        editing: ModelProfileEntity?,
        resolveCredential: suspend (CredentialBinding) -> CredentialWrite?,
        discardUnboundCredential: suspend (CredentialBinding) -> Unit = {},
    ): ModelActivation = updates.withLock {
        val current = dao.find(editing?.profileId ?: profile.profileId)
        if (current?.revision != editing?.revision) return@withLock ModelActivation.Stale
        val capabilities = profile.capabilities() ?: return@withLock ModelActivation.Stale
        val newBinding = current?.profileId != profile.profileId
        if (current != null && current.origin != profile.origin && !newBinding) return@withLock ModelActivation.Stale
        if (newBinding && dao.find(profile.profileId) != null) return@withLock ModelActivation.Stale
        val binding = CredentialBinding.forModel(capabilities.profile)
        // A successful vault write must be followed by the profile transaction even if the editor closes.
        withContext(NonCancellable) {
            when (val credential = resolveCredential(binding)) {
                null -> return@withContext ModelActivation.MissingCredential
                is CredentialWrite.NeedsChoice -> return@withContext ModelActivation.CredentialFallback(credential.offer)
                is CredentialWrite.Failed -> return@withContext ModelActivation.CredentialFailed(credential.reason)
                is CredentialWrite.Stored -> Unit
            }
            var saved = false
            try {
                saved = dao.putAndSelect(profile, current)
            } finally {
                if (!saved && newBinding && runCatching { dao.find(profile.profileId) == null }.getOrDefault(false)) {
                    runCatching { discardUnboundCredential(binding) }
                }
            }
            if (!saved) return@withContext ModelActivation.Stale
            if (newBinding) current?.capabilities()?.profile?.let { retired ->
                runCatching { discardUnboundCredential(CredentialBinding.forModel(retired)) }
            }
            changed()
            ModelActivation.Activated(profile.copy(enabled = true, selected = true))
        }
    }

    suspend fun select(id: String): Boolean = updates.withLock {
        if (dao.find(id)?.capabilities() == null) return@withLock false
        (dao.select(id) > 0).also { if (it) changed() }
    }

    suspend fun setEnabled(id: String, enabled: Boolean): Boolean = updates.withLock {
        (dao.setEnabled(id, enabled) > 0).also { if (it) changed() }
    }

    suspend fun setTemporaryApproval(row: ModelProfileEntity, allowed: Boolean): Boolean = updates.withLock {
        val profile = row.capabilities()?.profile ?: return@withLock false
        if (!row.enabled || !ModelProvider.valueOf(row.provider).compatible) return@withLock false
        val nextRevision = if (allowed) row.revision else UUID.randomUUID().toString()
        val approval = if (allowed) temporaryApprovalFingerprint(profile) else null
        (dao.setTemporaryApproval(row.profileId, row.revision, nextRevision, approval) > 0).also {
            if (it) changed()
        }
    }
}

internal sealed interface ModelActivation {
    data class Activated(val profile: ModelProfileEntity) : ModelActivation
    data class CredentialFallback(val offer: CredentialFallbackOffer) : ModelActivation
    data class CredentialFailed(val reason: CredentialWriteFailure) : ModelActivation
    data object MissingCredential : ModelActivation
    data object Stale : ModelActivation
}

internal enum class ModelProvider(
    val label: String,
    val protocol: LlmProtocol,
    val officialEndpoint: String?,
    val presetIds: List<String> = emptyList(),
) {
    DeepSeek("DeepSeek", LlmProtocol.DeepSeekChat, "https://api.deepseek.com/chat/completions", listOf("deepseek-flash", "deepseek-v4-pro")),
    OpenAi("OpenAI", LlmProtocol.OpenAiResponses, "https://api.openai.com/v1/responses", listOf("gpt-6.2-sol", "gpt-5.4")),
    Anthropic("Claude", LlmProtocol.AnthropicMessages, "https://api.anthropic.com/v1/messages", listOf("claude-sonnet-5-5", "claude-sonnet-4-6")),
    CompatibleChat("兼容 Chat", LlmProtocol.OpenAiChat, null),
    CompatibleResponses("兼容 Responses", LlmProtocol.OpenAiResponses, null),
    ;

    val suggested get() = presetIds.firstOrNull().orEmpty()
    val compatible get() = officialEndpoint == null
    val suffix get() = when (protocol) {
        LlmProtocol.OpenAiChat, LlmProtocol.DeepSeekChat -> "/chat/completions"
        LlmProtocol.OpenAiResponses -> "/responses"
        LlmProtocol.AnthropicMessages -> "/messages"
    }

    fun defaultDraft(modelId: String = suggested): ModelProfileDraft =
        ModelProfileDraft(provider = this, modelId = modelId, apiBase = officialEndpoint.orEmpty())

    fun setupDestination(profile: ModelProfile): ModelDestinationPolicy =
        if (compatible) ModelDestinationPolicy(setOf(profile)) else ModelDestinationPolicy()

    fun allowsConfiguredEndpoint(profile: ModelProfile): Boolean {
        if (profile.protocol != protocol) return false
        val policy = setupDestination(profile)
        return if (compatible) {
            profile.endpoint.rawPath.endsWith(suffix) && !policy.allowsOfficial(profile) && policy.allows(profile)
        } else {
            profile.endpoint.toString() == officialEndpoint && policy.allowsOfficial(profile)
        }
    }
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
    val supportsImages: Boolean,
    val manualThinking: Boolean = false,
)

// https://developers.openai.com/api/docs/models/gpt-6.2-sol
// https://api-docs.deepseek.com/api/list-models/
// https://platform.claude.com/docs/en/models/overview
internal fun verifiedModelLimits(provider: ModelProvider, modelId: String): VerifiedModelLimits? = when (provider) {
    ModelProvider.OpenAi -> when (modelId) {
        "gpt-6.2-sol", "gpt-6.2-astra", "gpt-5.4" -> VerifiedModelLimits(1_050_000, 128_000, ModelReasoningMode.OpenAiFourLevels, supportsImages = true)
        else -> null
    }
    ModelProvider.DeepSeek -> when (modelId) {
        "deepseek-flash", "deepseek-v4-pro" -> VerifiedModelLimits(1_048_576, 393_216, ModelReasoningMode.DeepSeekEffort, supportsImages = modelId == "deepseek-flash")
        else -> null
    }
    ModelProvider.Anthropic -> when (modelId) {
        "claude-sonnet-5-5" -> VerifiedModelLimits(1_000_000, PINNED_ANTHROPIC_OUTPUT, ModelReasoningMode.AnthropicAdaptive, supportsImages = true)
        "claude-sonnet-4-6" -> VerifiedModelLimits(1_000_000, PINNED_ANTHROPIC_OUTPUT, ModelReasoningMode.AnthropicAdaptive, supportsImages = true, manualThinking = true)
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
    val window: String = defaultWindow(provider, modelId).toString(),
    val output: String = defaultOutput(provider, modelId).toString(),
    val supportsTools: Boolean = verifiedModelLimits(provider, modelId) != null,
    val manualThinking: Boolean = false,
    val supportsImages: Boolean = verifiedModelLimits(provider, modelId)?.supportsImages == true,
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
        val windowTokens = window.trim().toIntOrNull()
            ?.takeIf { it in 1024..(limits?.window ?: Int.MAX_VALUE) }
            ?: return invalid("上下文窗口需在模型支持的范围内")
        val outputTokens = output.trim().toIntOrNull()?.takeIf {
            validBudget(provider.protocol, windowTokens, it, limits?.maxOutput ?: windowTokens)
        } ?: return invalid("输出上限需在模型限制内，并为输入留出空间")
        if (supportsImages && limits?.supportsImages == false) return invalid("此模型仅支持文本输入")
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
            supportsTools = supportsTools, supportsImages = supportsImages,
            enabled = true, selected = false, updatedAt = updatedAt,
        )
        if (record.capabilities() == null) return invalid("端点与所选协议不匹配，请核对 API 地址")
        return ModelDraftValidation.Valid(record)
    }

    fun endpoint(): URI? {
        if (provider == ModelProvider.DeepSeek) {
            return deepSeekEndpoint(apiBase.trim().ifEmpty { requireNotNull(provider.officialEndpoint) })
        }
        provider.officialEndpoint?.let { return officialEndpoint(apiBase.trim().ifEmpty { it }, it) }
        val input = apiBase.trim().takeIf { it.isNotEmpty() && it.length <= 1800 } ?: return null
        return runCatching {
            val base = URI(input)
            require(base.rawQuery == null && base.rawFragment == null && base.rawUserInfo == null)
            require(base.port == -1 || base.port in 1..65_535)
            val path = base.rawPath.orEmpty().trimEnd('/')
            val other = if (provider.protocol == LlmProtocol.OpenAiChat) "/responses" else "/chat/completions"
            require(!path.endsWith(other))
            val withProtocol = if (path.endsWith(provider.suffix)) path else path + provider.suffix
            URI(httpsOrigin(base) + withProtocol)
        }.getOrNull()
    }

    fun discoveryProfile(): ModelProfile? = endpoint()?.let { uri ->
        ModelProfile("model-list", "settings", "model-discovery", uri, provider.protocol)
            .takeIf(provider::allowsConfiguredEndpoint)
    }

    private fun invalid(message: String) = ModelDraftValidation.Invalid(message)
}

internal fun ModelProfileDraft.prepareSave(
    editing: ModelProfileEntity?,
    temporaryConfirmed: Boolean = false,
    replacesCredential: Boolean = false,
): ModelDraftValidation {
    val result = validated(editing?.profileId ?: UUID.randomUUID().toString())
    if (result !is ModelDraftValidation.Valid) return result
    val row = if (editing != null && (editing.origin != result.profile.origin || replacesCredential)) {
        result.profile.copy(profileId = UUID.randomUUID().toString())
    } else result.profile
    if (!provider.compatible || !temporaryConfirmed) return ModelDraftValidation.Valid(row)
    val profile = requireNotNull(row.capabilities()).profile
    return ModelDraftValidation.Valid(row.copy(temporaryApproval = temporaryApprovalFingerprint(profile)))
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
    require(kind.allowsConfiguredEndpoint(profile))
    if (limits != null) {
        require(capabilityVersion == OFFICIAL_CAPABILITIES && window <= limits.window && (!supportsImages || limits.supportsImages))
        require(mode == limits.reasoning || (mode == ModelReasoningMode.AnthropicManual && limits.manualThinking && outputTokens >= 2048))
    } else {
        require(capabilityVersion == LOCAL_CAPABILITIES && mode == ModelReasoningMode.EndpointDefault)
    }
    ModelCapabilities(profile, window, outputTokens, supportsTools, mode.support(), supportsImages = supportsImages)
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

private fun officialEndpoint(input: String, canonical: String): URI? = runCatching {
    val uri = URI(input)
    val target = URI(canonical)
    require(uri.rawQuery == null && uri.rawFragment == null && uri.rawUserInfo == null)
    require(httpsOrigin(uri) == httpsOrigin(target))
    require(uri.rawPath.orEmpty().trimEnd('/') in setOf("", "/v1", target.rawPath))
    target
}.getOrNull()

internal fun ModelProfileEntity.editDraft(): ModelProfileDraft {
    val kind = ModelProvider.entries.firstOrNull { it.name == provider }
        ?: return ModelProvider.CompatibleResponses.defaultDraft(modelId).copy(title = title)
    return ModelProfileDraft(
        provider = kind,
        modelId = modelId,
        title = title,
        apiBase = endpoint,
        window = windowTokens?.toString().orEmpty(),
        output = outputTokens.toString(),
        supportsTools = supportsTools,
        manualThinking = reasoningMode == ModelReasoningMode.AnthropicManual.name,
        supportsImages = supportsImages,
    )
}

private fun validBudget(protocol: LlmProtocol, window: Int, output: Int, max: Int): Boolean {
    val minimumOutput = if (protocol == LlmProtocol.OpenAiResponses) 16 else 1
    return window >= 1024 && output in minimumOutput..max && output < window - (window + 19L) / 20L
}

private const val PINNED_ANTHROPIC_OUTPUT = 128_000
private fun defaultWindow(provider: ModelProvider, modelId: String): Int {
    val preferred = if (provider.compatible) 128_000 else 200_000
    return verifiedModelLimits(provider, modelId)?.window?.coerceAtMost(preferred) ?: preferred
}

private fun defaultOutput(provider: ModelProvider, modelId: String): Int {
    val preferred = if (provider.compatible) 16_384 else 32_768
    return verifiedModelLimits(provider, modelId)?.maxOutput?.coerceAtMost(preferred) ?: preferred
}

private const val OFFICIAL_CAPABILITIES = "official-2026-11-29"
private const val LOCAL_CAPABILITIES = "configured-1"

private fun validModelId(value: String): Boolean =
    value.codePointCount(0, value.length) in 1..160 && value.none { it.isWhitespace() || it.isISOControl() }
