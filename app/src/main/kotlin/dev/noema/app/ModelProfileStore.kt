package dev.noema.app

import dev.noema.agent.DeepSeekReasoning
import dev.noema.agent.LlmProtocol
import dev.noema.agent.ModelCapabilities
import dev.noema.agent.ModelCredentialProvider
import dev.noema.agent.ModelDestinationPolicy
import dev.noema.agent.ModelProfile
import dev.noema.agent.ReasoningSupport
import dev.noema.agent.canonicalCallArguments
import dev.noema.agent.modelOrigin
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
import java.util.concurrent.atomic.AtomicBoolean

internal class ModelProfileStore(private val dao: ModelProfileDao, private val changed: () -> Unit) {
    private class SetupVersion(val revision: String, val usable: AtomicBoolean = AtomicBoolean(true))

    private val updates = Mutex()
    private val setupVersions = mutableMapOf<String, SetupVersion>()
    val profiles = dao.observeAll().distinctUntilChanged()
    fun profile(id: String) = dao.observe(id).distinctUntilChanged()

    suspend fun isCurrent(profile: ModelProfile): Boolean = dao.find(profile.profileId)?.let {
        it.enabled && it.capabilities()?.profile == profile
    } == true

    suspend fun setupVersionFence(row: ModelProfileEntity): (() -> Boolean)? = updates.withLock {
        val current = dao.find(row.profileId)
        if (setupVersions[row.profileId]?.revision != current?.revision) invalidateSetupVersion(row.profileId)
        if (current?.revision != row.revision) return@withLock null
        setupVersions.getOrPut(row.profileId) { SetupVersion(row.revision) }.usable::get
    }

    suspend fun saveAndActivate(
        profile: ModelProfileEntity,
        editing: ModelProfileEntity?,
        resolveCredential: suspend (CredentialBinding) -> CredentialWrite?,
        discardUnboundCredential: suspend (CredentialBinding) -> Unit = {},
    ): ModelActivation = updates.withLock {
        val current = dao.find(editing?.profileId ?: profile.profileId)
        if (current?.revision != editing?.revision) return@withLock ModelActivation.Stale
        val capabilities = profile.capabilities() ?: return@withLock ModelActivation.Stale
        val binding = CredentialBinding.forModel(capabilities.profile)
        val newBinding = current?.profileId != profile.profileId
        if (current != null && !newBinding &&
            current.reusableCredentialFor(ModelProvider.valueOf(profile.provider), capabilities.profile.endpoint) != binding
        ) return@withLock ModelActivation.Stale
        if (newBinding && dao.find(profile.profileId) != null) return@withLock ModelActivation.Stale
        // A successful vault write must be followed by the profile transaction even if the editor closes.
        withContext(NonCancellable) {
            when (val credential = resolveCredential(binding)) {
                null -> return@withContext ModelActivation.MissingCredential
                is CredentialWrite.NeedsChoice -> return@withContext ModelActivation.CredentialFallback(credential.offer)
                is CredentialWrite.Failed -> return@withContext ModelActivation.CredentialFailed(credential.reason)
                is CredentialWrite.Stored -> Unit
            }
            // Commit or replace the revision only after revoking in-flight setup requests for it.
            current?.let { invalidateSetupVersion(it.profileId) }
            var saved = false
            try {
                saved = dao.putAndSelect(profile, current)
            } finally {
                if (!saved && newBinding && runCatching { dao.find(profile.profileId) == null }.getOrDefault(false)) {
                    runCatching { discardUnboundCredential(binding) }
                }
            }
            if (!saved) return@withContext ModelActivation.Stale
            if (newBinding) current?.storedCredentialBinding()?.let { retired ->
                runCatching { discardUnboundCredential(retired) }
            }
            changed()
            ModelActivation.Activated(profile.copy(enabled = true, selected = true))
        }
    }

    suspend fun remove(
        row: ModelProfileEntity,
        removeCredential: suspend (CredentialBinding) -> Boolean,
    ): ModelRemoval = updates.withLock {
        val current = dao.find(row.profileId)?.takeIf { it.revision == row.revision }
            ?: return@withLock ModelRemoval.Stale
        withContext(NonCancellable) {
            invalidateSetupVersion(current.profileId)
            val binding = current.storedCredentialBinding()
            if (binding != null && !removeCredential(binding)) return@withContext ModelRemoval.CredentialCleanupFailed
            if (dao.deleteIfCurrent(current.profileId, current.revision) != 1) return@withContext ModelRemoval.Stale
            changed()
            ModelRemoval.Removed
        }
    }

    suspend fun quickModel() = dao.quick()
    suspend fun selectQuick(row: ModelProfileEntity): Boolean = updates.withLock {
        val current = dao.find(row.profileId) ?: return@withLock false
        if (!current.enabled || current.revision != row.revision || current.capabilities() == null) return@withLock false
        (dao.selectQuick(if (row.quickSelected) null else row.profileId) > 0).also { if (it) changed() }
    }

    suspend fun select(id: String): Boolean = updates.withLock {
        if (dao.find(id)?.capabilities() == null) return@withLock false
        (dao.select(id) > 0).also { if (it) changed() }
    }

    suspend fun setEnabled(id: String, enabled: Boolean): Boolean = updates.withLock {
        val current = dao.find(id) ?: return@withLock false
        if (current.enabled == enabled) return@withLock false
        invalidateSetupVersion(id)
        (dao.setEnabled(id, enabled) > 0).also { if (it) changed() }
    }

    suspend fun setTemporaryApproval(row: ModelProfileEntity, allowed: Boolean): Boolean = updates.withLock {
        val profile = row.capabilities()?.profile ?: return@withLock false
        if (!row.enabled || !ModelProvider.valueOf(row.provider).compatible) return@withLock false
        if (dao.find(row.profileId)?.revision != row.revision) return@withLock false
        val nextRevision = if (allowed) row.revision else UUID.randomUUID().toString()
        val approval = if (allowed) temporaryApprovalFingerprint(profile) else null
        if (!allowed) invalidateSetupVersion(row.profileId)
        (dao.setTemporaryApproval(row.profileId, row.revision, nextRevision, approval) > 0).also {
            if (it) changed()
        }
    }

    private fun invalidateSetupVersion(id: String) {
        setupVersions.remove(id)?.usable?.set(false)
    }
}

internal enum class ModelRemoval { Removed, Stale, CredentialCleanupFailed }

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
    OpenAi("OpenAI", LlmProtocol.OpenAiResponses, "https://api.openai.com/v1/responses",
        listOf("gpt-5.4-mini", "gpt-5.4", "gpt-6.2-sol", "gpt-6.2-astra")),
    Gemini("Google Gemini", LlmProtocol.GeminiGenerateContent, "https://generativelanguage.googleapis.com/v1beta/models", listOf("gemini-2.5-flash", "gemini-2.5-pro")),
    Anthropic("Anthropic Claude", LlmProtocol.AnthropicMessages, "https://api.anthropic.com/v1/messages",
        listOf("claude-sonnet-4-6", "claude-opus-4-6", "claude-haiku-4-5")),
    CompatibleChat("兼容 Chat", LlmProtocol.OpenAiChat, null),
    CompatibleResponses("兼容 Responses", LlmProtocol.OpenAiResponses, null),
    ;

    val suggested get() = presetIds.firstOrNull().orEmpty()
    val compatible get() = officialEndpoint == null
    val suffix get() = when (protocol) {
        LlmProtocol.OpenAiChat, LlmProtocol.DeepSeekChat -> "/chat/completions"
        LlmProtocol.OpenAiResponses -> "/responses"
        LlmProtocol.GeminiGenerateContent -> ":streamGenerateContent"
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
        } else if (this == Gemini) {
            policy.allowsOfficial(profile)
        } else {
            profile.endpoint.toString() == officialEndpoint && policy.allowsOfficial(profile)
        }
    }
}

internal enum class ModelReasoningMode {
    EndpointDefault, OpenAiFourLevels, DeepSeekEffort, AnthropicAdaptive, AnthropicManual, GeminiFlash, GeminiPro,
    ;

    fun support(): ReasoningSupport = when (this) {
        EndpointDefault -> ReasoningSupport.Unsupported
        OpenAiFourLevels -> ReasoningSupport.OpenAi(listOf("low", "medium", "high", "xhigh"))
        GeminiFlash -> ReasoningSupport.Gemini(0, 24_576)
        GeminiPro -> ReasoningSupport.Gemini(128, 32_768)
        AnthropicAdaptive -> ReasoningSupport.AnthropicAdaptive(listOf("low", "medium", "high", "max"))
        AnthropicManual -> ReasoningSupport.AnthropicManual(32_768)
        DeepSeekEffort -> ReasoningSupport.DeepSeek(DeepSeekReasoning.Effort)
    }
}

internal data class VerifiedModelLimits(
    val window: Int,
    val maxOutput: Int,
    val reasoning: ModelReasoningMode,
    val supportsImages: Boolean,
)

// https://developers.openai.com/api/docs/models/
// https://api-docs.deepseek.com/quick_start/pricing/
internal fun verifiedModelLimits(provider: ModelProvider, modelId: String): VerifiedModelLimits? = when (provider) {
    ModelProvider.OpenAi -> when (modelId) {
        "gpt-5.4-mini" -> VerifiedModelLimits(400_000, 128_000, ModelReasoningMode.OpenAiFourLevels, supportsImages = true)
        "gpt-6.2-sol", "gpt-6.2-astra", "gpt-5.4" -> VerifiedModelLimits(1_050_000, 128_000, ModelReasoningMode.OpenAiFourLevels, supportsImages = true)
        else -> null
    }
    ModelProvider.DeepSeek -> when (modelId) {
        "deepseek-flash", "deepseek-v4-pro" -> VerifiedModelLimits(1_048_576, 393_216, ModelReasoningMode.DeepSeekEffort, supportsImages = modelId == "deepseek-flash")
        else -> null
    }
    ModelProvider.Gemini -> when (modelId) {
        "gemini-2.5-flash" -> VerifiedModelLimits(1_048_576, 65_536, ModelReasoningMode.GeminiFlash, true)
        "gemini-2.5-pro" -> VerifiedModelLimits(1_048_576, 65_536, ModelReasoningMode.GeminiPro, true)
        else -> null
    }
    ModelProvider.Anthropic -> when (modelId) {
        "claude-sonnet-4-6" -> VerifiedModelLimits(1_000_000, 64_000, ModelReasoningMode.AnthropicAdaptive, true)
        "claude-opus-4-6" -> VerifiedModelLimits(1_000_000, 128_000, ModelReasoningMode.AnthropicAdaptive, true)
        "claude-haiku-4-5" -> VerifiedModelLimits(200_000, 64_000, ModelReasoningMode.AnthropicManual, true)
        else -> null
    }
    ModelProvider.CompatibleResponses, ModelProvider.CompatibleChat -> null
}

internal sealed interface ModelDraftValidation {
    data class Valid(val profile: ModelProfileEntity) : ModelDraftValidation
    data class Invalid(@param:androidx.annotation.StringRes val message: Int) : ModelDraftValidation
}

internal data class ModelProfileDraft(
    val provider: ModelProvider = ModelProvider.OpenAi,
    val modelId: String = provider.suggested,
    val title: String = "",
    val apiBase: String = "",
    val window: String = defaultWindow(provider, modelId).toString(),
    val output: String = defaultOutput(provider, modelId).toString(),
    val supportsTools: Boolean = verifiedModelLimits(provider, modelId) != null,
    val supportsImages: Boolean = verifiedModelLimits(provider, modelId)?.supportsImages == true,
    val compatibleReasoning: Boolean = false,
    val allowLocalLoopback: Boolean = false,
) {
    fun validated(
        profileId: String = "draft",
        revision: String = UUID.randomUUID().toString(),
        updatedAt: Long = System.currentTimeMillis(),
    ): ModelDraftValidation {
        val id = modelId.trim()
        val display = title.trim().ifEmpty { id }
        val limits = verifiedModelLimits(provider, id)
        if (!validModelId(id)) return invalid(R.string.draft_id)
        if (display.codePointCount(0, display.length) > 80 || display.any(Char::isISOControl)) {
            return invalid(R.string.draft_name)
        }
        val endpoint = endpoint() ?: return invalid(R.string.draft_address)
        val windowTokens = window.trim().toIntOrNull()
            ?.takeIf { it in 1024..(limits?.window ?: Int.MAX_VALUE) }
            ?: return invalid(R.string.draft_context)
        val outputTokens = output.trim().toIntOrNull()?.takeIf {
            validBudget(provider.protocol, windowTokens, it, limits?.maxOutput ?: windowTokens)
        } ?: return invalid(R.string.draft_output)
        if (supportsImages && limits?.supportsImages == false) return invalid(R.string.draft_vision)
        val reasoning = limits?.reasoning ?: if (provider.compatible && compatibleReasoning) ModelReasoningMode.OpenAiFourLevels else ModelReasoningMode.EndpointDefault
        val record = ModelProfileEntity(
            profileId = profileId, title = display, provider = provider.name, modelId = id,
            endpoint = endpoint.toString(), origin = modelOrigin(endpoint), revision = revision,
            capabilityVersion = if (endpoint.scheme == "http" && allowLocalLoopback) LOOPBACK_CAPABILITIES else if (limits == null) LOCAL_CAPABILITIES else OFFICIAL_CAPABILITIES,
            reasoningMode = reasoning.name, windowTokens = windowTokens, outputTokens = outputTokens,
            supportsTools = supportsTools, supportsImages = supportsImages,
            enabled = true, selected = false, updatedAt = updatedAt,
        )
        if (record.capabilities() == null) return invalid(R.string.draft_protocol)
        return ModelDraftValidation.Valid(record)
    }

    fun endpoint(): URI? {
        if (provider == ModelProvider.Gemini) {
            val base = requireNotNull(provider.officialEndpoint)
            val model = modelId.trim().ifEmpty { provider.suggested }
            if (!model.matches(Regex("[A-Za-z0-9._-]{1,160}"))) return null
            val endpoint = "$base/$model:streamGenerateContent?alt=sse"
            return if (apiBase.trim().trimEnd('/') in setOf("", base, endpoint)) URI(endpoint) else null
        }
        if (provider == ModelProvider.DeepSeek) {
            return deepSeekEndpoint(apiBase.trim().ifEmpty { requireNotNull(provider.officialEndpoint) })
        }
        provider.officialEndpoint?.let { return officialEndpoint(apiBase.trim().ifEmpty { it }, it) }
        val input = apiBase.trim().takeIf { it.isNotEmpty() && it.length <= 1800 } ?: return null
        return runCatching {
            val base = URI(input)
            require(base.scheme.equals("https", true) || (allowLocalLoopback && base.host == "127.0.0.1" && base.scheme == "http"))
            require(base.rawFragment == null && base.rawUserInfo == null)
            require(base.rawQuery == null || dev.noema.agent.azureVersionAllowed(provider.protocol, requireNotNull(base.host), base.rawQuery))
            require(base.port == -1 || base.port in 1..65_535)
            val path = base.rawPath.orEmpty().trimEnd('/')
            val other = if (provider.protocol == LlmProtocol.OpenAiChat) "/responses" else "/chat/completions"
            require(!path.endsWith(other))
            val withProtocol = if (path.endsWith(provider.suffix)) path else path + provider.suffix
            URI(modelOrigin(base) + withProtocol + base.rawQuery?.let { "?$it" }.orEmpty())
        }.getOrNull()
    }

    fun discoveryProfile(): ModelProfile? = endpoint()?.let { uri ->
        ModelProfile("model-list", "settings", if (provider == ModelProvider.Gemini) modelId.trim().ifEmpty { provider.suggested } else "model-discovery", uri, provider.protocol, allowLocalLoopback)
            .takeIf(provider::allowsConfiguredEndpoint)
    }

    private fun invalid(@androidx.annotation.StringRes message: Int) = ModelDraftValidation.Invalid(message)
}

internal fun ModelProfileDraft.prepareSave(
    editing: ModelProfileEntity?,
    temporaryConfirmed: Boolean = false,
    replacesCredential: Boolean = false,
): ModelDraftValidation {
    val result = validated(editing?.profileId ?: UUID.randomUUID().toString())
    if (result !is ModelDraftValidation.Valid) return result
    val row = if (editing != null && (replacesCredential || editing.reusableCredentialFor(provider, endpoint()) == null)) {
        result.profile.copy(profileId = UUID.randomUUID().toString())
    } else result.profile
    if (!provider.compatible || !temporaryConfirmed) return ModelDraftValidation.Valid(row)
    val profile = requireNotNull(row.capabilities()).profile
    return ModelDraftValidation.Valid(row.copy(temporaryApproval = temporaryApprovalFingerprint(profile)))
}

internal fun ModelProfileEntity.capabilities(): ModelCapabilities? = runCatching {
    val kind = ModelProvider.valueOf(provider)
    val profile = configuredProfile(kind)
    val limits = verifiedModelLimits(kind, modelId)
    val mode = ModelReasoningMode.valueOf(reasoningMode)
    val window = requireNotNull(windowTokens)
    require(profileId.isNotBlank() && revision.isNotBlank() && validModelId(modelId))
    require(validBudget(kind.protocol, window, outputTokens, limits?.maxOutput ?: window))
    if (limits != null) {
        val verified = capabilityVersion == OFFICIAL_CAPABILITIES && mode == limits.reasoning
        val legacyMini = kind == ModelProvider.OpenAi && modelId == "gpt-5.4-mini" &&
            capabilityVersion == LOCAL_CAPABILITIES && mode == ModelReasoningMode.EndpointDefault
        require((verified || legacyMini) && window <= limits.window && (!supportsImages || limits.supportsImages))
    } else {
        require(capabilityVersion == (if (profile.allowLocalLoopback) LOOPBACK_CAPABILITIES else LOCAL_CAPABILITIES) && (mode == ModelReasoningMode.EndpointDefault ||
            (kind.compatible && mode == ModelReasoningMode.OpenAiFourLevels)))
    }
    ModelCapabilities(profile, window, outputTokens, supportsTools, mode.support(), supportsImages = supportsImages)
}.getOrNull()

private fun ModelProfileEntity.configuredProfile(kind: ModelProvider): ModelProfile {
    val uri = if (kind == ModelProvider.DeepSeek) requireNotNull(deepSeekEndpoint(endpoint)) else URI(endpoint)
    val loopback = capabilityVersion == LOOPBACK_CAPABILITIES
    require(!loopback || (uri.scheme == "http" && kind.compatible))
    val profile = ModelProfile(profileId, revision, modelId, uri, kind.protocol, loopback)
    require(origin == modelOrigin(uri) && kind.allowsConfiguredEndpoint(profile))
    return profile
}

private fun ModelProfileEntity.storedCredentialBinding(): CredentialBinding? =
    runCatching { CredentialBinding.forModelProfile(profileId, origin) }.getOrNull()

// Do not derive a new destination from an unsupported legacy provider or a mismatched stored origin.
internal fun ModelProfileEntity.reusableCredentialFor(targetProvider: ModelProvider, target: URI?): CredentialBinding? = runCatching {
    val previous = ModelProvider.valueOf(provider)
    require(target != null && modelOrigin(target) == origin && previous.compatible == targetProvider.compatible)
    configuredProfile(previous)
    storedCredentialBinding()
}.getOrNull()

internal fun ModelCapabilities.forSetupProbe(provider: ModelProvider): ModelCapabilities {
    if (provider != ModelProvider.CompatibleResponses) return this
    val known = verifiedModelLimits(ModelProvider.OpenAi, profile.modelId) ?: return this
    return copy(reasoning = known.reasoning.support())
}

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
        endpoint == profile.endpoint.toASCIIString() && origin == modelOrigin(profile.endpoint) &&
        ModelProvider.valueOf(provider).protocol == profile.protocol &&
        temporaryApproval == temporaryApprovalFingerprint(profile)

internal fun temporaryApprovalFingerprint(profile: ModelProfile): String = canonicalCallArguments(buildJsonObject {
    put("profileId", profile.profileId)
    put("revision", profile.revision)
    put("modelId", profile.modelId)
    put("origin", modelOrigin(profile.endpoint))
    put("endpoint", profile.endpoint.toASCIIString())
    put("protocol", profile.protocol.name)
}).sha256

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
        ?: return ModelProvider.CompatibleChat.defaultDraft(modelId).copy(title = title)
    return ModelProfileDraft(
        provider = kind,
        modelId = modelId,
        title = title,
        apiBase = if (kind == ModelProvider.Gemini) kind.officialEndpoint.orEmpty() else endpoint,
        allowLocalLoopback = capabilityVersion == LOOPBACK_CAPABILITIES,
        compatibleReasoning = kind.compatible && reasoningMode == ModelReasoningMode.OpenAiFourLevels.name,
        window = windowTokens?.toString().orEmpty(),
        output = outputTokens.toString(),
        supportsTools = supportsTools,
        supportsImages = supportsImages,
    )
}

private fun validBudget(protocol: LlmProtocol, window: Int, output: Int, max: Int): Boolean {
    val minimumOutput = if (protocol == LlmProtocol.OpenAiResponses) 16 else 1
    return window >= 1024 && output in minimumOutput..max && output < window - (window + 19L) / 20L
}

private fun defaultWindow(provider: ModelProvider, modelId: String): Int {
    val preferred = if (provider.compatible) 128_000 else 200_000
    return verifiedModelLimits(provider, modelId)?.window?.coerceAtMost(preferred) ?: preferred
}

private fun defaultOutput(provider: ModelProvider, modelId: String): Int {
    val preferred = if (provider.compatible) 16_384 else 32_768
    return verifiedModelLimits(provider, modelId)?.maxOutput?.coerceAtMost(preferred) ?: preferred
}

private const val OFFICIAL_CAPABILITIES = "official-2026-11-29"
private const val LOOPBACK_CAPABILITIES = "configured-loopback-1"
private const val LOCAL_CAPABILITIES = "configured-1"

private fun validModelId(value: String): Boolean =
    value.codePointCount(0, value.length) in 1..160 && value.none { it.isWhitespace() || it.isISOControl() }
