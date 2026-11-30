package dev.noema.app

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.noema.agent.EffortTier
import dev.noema.agent.ModelCapabilities
import dev.noema.agent.ModelCredential
import dev.noema.agent.ModelListResult
import dev.noema.agent.ModelProbeResult
import dev.noema.agent.ModelProfile
import dev.noema.agent.ModelSetupClient
import dev.noema.agent.ReasoningEffort
import dev.noema.agent.httpsOrigin
import dev.noema.design.IconGlyph
import dev.noema.design.NoemaAction
import dev.noema.design.NoemaActionVariant
import dev.noema.design.NoemaColors
import dev.noema.design.NoemaIcon
import dev.noema.design.NoemaSettingsDivider
import dev.noema.design.NoemaSettingsGroup
import dev.noema.design.NoemaSettingsRow
import dev.noema.design.NoemaShapes
import dev.noema.design.NoemaSpacing
import dev.noema.design.NoemaTypography
import dev.noema.design.StatusPill
import dev.noema.design.StatusTone
import dev.noema.storage.AndroidCredentialStore
import dev.noema.storage.CredentialBinding
import dev.noema.storage.CredentialStatus
import dev.noema.storage.CredentialWrite
import dev.noema.storage.CredentialWriteFailure
import dev.noema.storage.KeyStorageChoice
import dev.noema.storage.ModelProfileEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@Composable
internal fun ModelSettingsContent(
    store: ModelProfileStore,
    credentials: AndroidCredentialStore,
    onActivated: (Long?) -> Unit = {},
    onOpenModel: (String) -> Unit,
) {
    val profiles by store.profiles.collectAsStateWithLifecycle(emptyList())
    val scope = rememberCoroutineScope()
    var preset by remember { mutableStateOf<ModelProvider?>(null) }
    var editing by remember { mutableStateOf<ModelProfileEntity?>(null) }
    var switching by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    Text("选择模型服务商", style = NoemaTypography.Title, color = NoemaColors.Ink)
    val presets = listOf(ModelProvider.DeepSeek, ModelProvider.OpenAi, ModelProvider.Anthropic, ModelProvider.CompatibleChat)
    Column(verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
        presets.chunked(2).forEach { group ->
            Row(horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
                group.forEach { provider ->
                    ProviderPresetCard(provider, Modifier.weight(1f)) {
                        error = null
                        editing = null
                        preset = provider
                    }
                }
            }
        }
    }
    if (profiles.isNotEmpty()) Text("已保存的模型", style = NoemaTypography.Title, color = NoemaColors.Ink)
    profiles.forEach { row ->
        key(row.profileId) {
            val model = remember(row) { row.capabilities()?.profile }
            val status = modelCredentialStatus(credentials, model)
            ModelListCard(
                row, status, valid = model != null, switching = switching,
                onOpen = { onOpenModel(row.profileId) },
                onEdit = {
                    error = null
                    preset = null
                    editing = row
                },
                onSelect = {
                    switching = true
                    error = null
                    scope.launch {
                        try {
                            if (!settingsWrite { store.select(row.profileId) }) error = "无法切换到该模型"
                        } finally {
                            switching = false
                        }
                    }
                },
            )
        }
    }
    error?.let { ModelError(it) }
    if (preset != null || editing != null) {
        fun closeEditor() {
            editing = null
            preset = null
        }
        ModelProfileEditor(store, credentials, editing, initialProvider = preset ?: ModelProvider.DeepSeek,
            onDismiss = ::closeEditor) { _, latency ->
            closeEditor()
            onActivated(latency)
        }
    }
}

@Composable
private fun ProviderPresetCard(provider: ModelProvider, modifier: Modifier, onClick: () -> Unit) {
    Surface(onClick = onClick, modifier = modifier, shape = NoemaShapes.Card, color = NoemaColors.Canvas,
        border = BorderStroke(NoemaSpacing.Hairline, NoemaColors.Hairline)) {
        Column(Modifier.heightIn(min = 84.dp).padding(NoemaSpacing.Medium),
            verticalArrangement = Arrangement.spacedBy(NoemaSpacing.ExtraSmall)) {
            ProviderBadge(provider, compact = true)
            Text(if (provider.compatible) "自定义兼容中转" else provider.label, style = NoemaTypography.Action, color = NoemaColors.Ink)
            Text(if (provider.compatible) "Chat / Responses" else provider.suggested,
                style = NoemaTypography.Micro, color = NoemaColors.InkMuted)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ModelListCard(
    row: ModelProfileEntity,
    credential: CredentialStatus?,
    valid: Boolean,
    switching: Boolean,
    onOpen: () -> Unit,
    onEdit: () -> Unit,
    onSelect: () -> Unit,
) {
    val provider = ModelProvider.entries.firstOrNull { it.name == row.provider }
    NoemaSettingsGroup {
        NoemaSettingsRow(row.title, row.origin, icon = NoemaIcon.Model, onClick = onOpen)
        NoemaSettingsDivider()
        Column(
            Modifier.fillMaxWidth().padding(horizontal = NoemaSpacing.Content, vertical = NoemaSpacing.Small),
            verticalArrangement = Arrangement.spacedBy(NoemaSpacing.ExtraSmall),
        ) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.ExtraSmall),
                verticalArrangement = Arrangement.spacedBy(NoemaSpacing.ExtraSmall)) {
                provider?.let { ProviderBadge(it) }
                when {
                    !valid -> StatusPill("配置需核对", StatusTone.Danger)
                    !row.enabled -> StatusPill("已停用", StatusTone.Neutral)
                    row.selected -> StatusPill("当前模型", StatusTone.Active)
                }
                if (valid) CredentialStatusPill(credential)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onEdit) { Text("编辑") }
                if (!row.selected && valid && row.enabled) {
                    NoemaAction("切换", onClick = onSelect, enabled = !switching && credential is CredentialStatus.Available)
                }
            }
        }
    }
}

@Composable
internal fun ModelDetailRoute(
    profileId: String,
    store: ModelProfileStore,
    credentials: AndroidCredentialStore,
    effort: ReasoningEffort,
    onBack: () -> Unit,
    onProfileReplaced: (String) -> Unit = { onBack() },
    onTestedActivation: (Long) -> Unit = { onBack() },
) {
    val profiles = remember(store, profileId) { store.profile(profileId) }
    val profile by profiles.collectAsStateWithLifecycle(null)
    val row = profile
    val capabilities = remember(row) { row?.capabilities() }
    var editing by remember(profileId) { mutableStateOf<ModelProfileEntity?>(null) }
    SettingsPage("模型详情", onBack) {
        when {
            row == null -> Text("模型配置已移除", style = NoemaTypography.BodySmall, color = NoemaColors.InkMuted)
            capabilities == null -> {
                Text(row.title, style = NoemaTypography.Title)
                ModelError("模型配置需重新核对")
                NoemaAction("编辑配置", onClick = { editing = row })
            }
            else -> {
                val credential = modelCredentialStatus(credentials, capabilities.profile)
                ModelDetailContent(row, capabilities, credential, store, effort, onEdit = { editing = row })
            }
        }
    }
    editing?.let { initial ->
        ModelProfileEditor(store, credentials, initial, onDismiss = { editing = null }) { saved, latency ->
            editing = null
            if (latency != null) onTestedActivation(latency)
            else if (saved.profileId != initial.profileId) onProfileReplaced(saved.profileId)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ModelDetailContent(
    row: ModelProfileEntity,
    capabilities: ModelCapabilities,
    credential: CredentialStatus?,
    store: ModelProfileStore,
    effort: ReasoningEffort,
    onEdit: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var error by remember { mutableStateOf<String?>(null) }
    var confirmTemporary by remember(row.revision) { mutableStateOf(false) }
    var advanced by remember { mutableStateOf(false) }
    val provider = ModelProvider.valueOf(row.provider)
    NoemaSettingsGroup {
        NoemaSettingsRow(row.title, row.modelId, icon = NoemaIcon.Model)
        NoemaSettingsDivider()
        ModelFormSection {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small),
                verticalArrangement = Arrangement.spacedBy(NoemaSpacing.ExtraSmall)) {
                ProviderBadge(provider)
                if (row.selected) StatusPill("当前模型", StatusTone.Active)
                CredentialStatusPill(credential)
            }
            Text(row.endpoint, style = NoemaTypography.Code, color = NoemaColors.InkMuted)
            Text("上下文 ${row.windowTokens} · 输出上限 ${row.outputTokens} tokens", style = NoemaTypography.Micro, color = NoemaColors.InkMuted)
            val inputLabel = if (row.supportsImages) "文字与图片" else "文字输入"
            val toolLabel = if (row.supportsTools) "工具调用已开启" else "工具调用已关闭"
            Text("$inputLabel · $toolLabel", style = NoemaTypography.Micro, color = NoemaColors.InkMuted)
        }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
        NoemaAction("编辑配置", onClick = onEdit, variant = NoemaActionVariant.Primary)
        if (row.enabled && !row.selected) {
            NoemaAction("设为当前模型", enabled = credential is CredentialStatus.Available, onClick = {
                error = null
                scope.launch {
                    if (!settingsWrite { store.select(row.profileId) }) error = "无法切换到该模型"
                }
            })
        }
        TextButton(onClick = {
            error = null
            scope.launch {
                if (!settingsWrite { store.setEnabled(row.profileId, !row.enabled) }) error = "未能更新模型状态"
            }
        }) { Text(if (row.enabled) "停用模型" else "启用模型") }
    }
    NoemaSettingsGroup {
        AdvancedHeader(advanced, enabled = true) { advanced = !advanced }
        if (advanced) {
            NoemaSettingsDivider()
            ModelFormSection {
                if (provider.compatible) {
                    val approved = row.hasTemporaryApproval(capabilities.profile)
                    ConfigSwitch("授权用于临时对话", approved, row.enabled) {
                        if (!approved) confirmTemporary = true
                        else scope.launch {
                            if (!settingsWrite { store.setTemporaryApproval(row, false) }) error = "无法撤回授权，请重新打开配置"
                        }
                    }
                }
                ReasoningPreview(capabilities, effort)
            }
        }
    }
    if (confirmTemporary) {
        TemporaryModelConfirmation(capabilities.profile, onCancel = { confirmTemporary = false }) {
            confirmTemporary = false
            scope.launch {
                if (!settingsWrite { store.setTemporaryApproval(row, true) }) error = "模型配置已更新，请重新确认"
            }
        }
    }
    error?.let { ModelError(it) }
}

@Composable
private fun ReasoningPreview(model: ModelCapabilities, effort: ReasoningEffort) {
    Text("推理参数", style = NoemaTypography.Action, color = NoemaColors.Ink)
    val value = model.effective(effort)?.let(::reasoningLabel) ?: "当前输出预算不足"
    Text("${effort.tier.name} · $value", style = NoemaTypography.Action, color = NoemaColors.Focus)
    Box(
        Modifier.fillMaxWidth().height(12.dp).clip(NoemaShapes.Pill).background(NoemaColors.Surface)
            .semantics { progressBarRangeInfo = ProgressBarRangeInfo(effort.value, 0f..1f) },
    ) {
        Box(Modifier.fillMaxWidth(effort.value).height(12.dp).clip(NoemaShapes.Pill).background(
            Brush.horizontalGradient(listOf(NoemaColors.EffortStart, NoemaColors.EffortMid, NoemaColors.EffortEnd)),
        ))
    }
    EffortTier.entries.forEach { tier ->
        val effective = model.effective(ReasoningEffort(tier.anchor))?.let(::reasoningLabel) ?: "输出预算不足"
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
            Text(tier.name, Modifier.weight(1f), style = NoemaTypography.Action, color = NoemaColors.Ink)
            Text(effective, style = NoemaTypography.Code, color = NoemaColors.InkMuted)
        }
    }
}

private class PendingModelActivation(val profile: ModelProfileEntity, val secret: ByteArray?, val latency: Long?)
private enum class ModelSetupAction { Probe, Discover }

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ModelProfileEditor(
    store: ModelProfileStore,
    credentials: AndroidCredentialStore,
    editing: ModelProfileEntity?,
    initialProvider: ModelProvider = ModelProvider.DeepSeek,
    onDismiss: () -> Unit,
    onSaved: (ModelProfileEntity, Long?) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var draft by remember(editing?.revision, initialProvider) { mutableStateOf(editing?.editDraft() ?: initialProvider.defaultDraft()) }
    var advanced by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var pending by remember { mutableStateOf<PendingModelActivation?>(null) }
    var fallback by remember { mutableStateOf<CredentialDialog?>(null) }
    var operation by remember { mutableStateOf<ModelSetupAction?>(null) }
    var networkJob by remember { mutableStateOf<Job?>(null) }
    var discovered by remember { mutableStateOf<List<String>?>(null) }
    val setup = remember { ModelSetupClient() }
    val busy = saving || operation != null

    val endpoint = remember(draft.provider, draft.apiBase) { draft.endpoint() }
    val limits = remember(draft.provider, draft.modelId) { verifiedModelLimits(draft.provider, draft.modelId.trim()) }
    val origin = endpoint?.let(::httpsOrigin)
    val oldProfile = remember(editing) { editing?.capabilities()?.profile }
    val status = modelCredentialStatus(credentials, oldProfile?.takeIf { editing?.origin == origin })
    val keyField = remember(origin) { TextFieldState() }
    val replacesCredential = keyField.text.isNotBlank()
    var authorizedTemporary by remember(draft, replacesCredential) { mutableStateOf<ModelProfileEntity?>(null) }
    var confirmTemporary by remember(draft, replacesCredential) { mutableStateOf<ModelProfileEntity?>(null) }
    var memoryOnly by remember(origin) { mutableStateOf(false) }

    fun clearPending() {
        fallback.cancel(credentials)
        fallback = null
        pending?.secret?.fill(0)
        pending = null
    }

    DisposableEffect(credentials) { onDispose { clearPending() } }
    DisposableEffect(keyField) { onDispose { keyField.edit { replace(0, length, "") } } }

    fun activate(write: (suspend (CredentialBinding, ByteArray) -> CredentialWrite)? = null) {
        val submitted = pending ?: return
        saving = true
        error = null
        scope.launch {
            try {
                when (val result = store.saveAndActivate(
                    submitted.profile, editing,
                    resolveCredential = { binding ->
                        val secret = submitted.secret
                        if (secret == null) {
                            (credentials.status(binding) as? CredentialStatus.Available)?.let { CredentialWrite.Stored(it.choice) }
                        } else {
                            requireNotNull(write)(binding, secret)
                        }
                    },
                    discardUnboundCredential = { credentials.remove(it) },
                )) {
                    is ModelActivation.Activated -> {
                        val stillVisible = pending === submitted && lifecycle.currentState == Lifecycle.State.RESUMED
                        clearPending()
                        if (stillVisible) onSaved(result.profile, submitted.latency)
                    }
                    is ModelActivation.CredentialFallback -> {
                        if (lifecycle.currentState == Lifecycle.State.RESUMED && pending === submitted) {
                            fallback = CredentialDialog.Choose(result.offer)
                        } else {
                            credentials.cancel(result.offer)
                            clearPending()
                        }
                    }
                    else -> {
                        error = when (result) {
                            is ModelActivation.CredentialFailed -> result.reason.label()
                            ModelActivation.MissingCredential -> "请输入可用于该地址的 API Key"
                            else -> "此模型配置已更新，请重新打开后编辑"
                        }
                        clearPending()
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = "无法保存模型配置，请重新打开核对"
                clearPending()
            } finally {
                saving = false
            }
        }
    }

    fun selectModel(modelId: String) {
        if (modelId == draft.modelId) return
        draft = draft.provider.defaultDraft(modelId).copy(title = draft.title, apiBase = draft.apiBase)
        error = null
    }

    fun enterKey(): String? = keyField.text.toString().trim().takeIf { it.isNotEmpty() }

    suspend fun resolveSetupCredential(profile: ModelProfile, typed: String?): ModelCredential? =
        if (typed != null) ModelCredential(typed) { true }
        else oldProfile?.takeIf { httpsOrigin(it.endpoint) == httpsOrigin(profile.endpoint) }?.let { credentials.credentialFor(it) }

    fun runSetup(action: ModelSetupAction, operationBlock: suspend () -> Unit) {
        operation = action
        error = null
        networkJob = scope.launch {
            try {
                operationBlock()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                error = "无法连接模型服务，请检查网络和服务地址后重试"
            } finally {
                operation = null
                networkJob = null
            }
        }
    }

    fun save(profile: ModelProfileEntity, typed: String?, latency: Long?) {
        keyField.edit { replace(0, length, "") }
        pending = PendingModelActivation(profile, typed?.encodeToByteArray(), latency)
        val useMemory = memoryOnly
        activate { binding, bytes ->
            if (useMemory) credentials.storeMemoryOnly(binding, bytes) else credentials.storeHardware(binding, bytes)
        }
    }

    fun submit(test: Boolean, isTrusted: () -> Boolean) {
        if (operation != null || saving || pending != null) return
        if (!isTrusted()) {
            error = "请在当前 Noema 页面操作"
            return
        }
        val typed = enterKey()
        val preparation = authorizedTemporary?.let { ModelDraftValidation.Valid(it) }
            ?: draft.prepareSave(editing, replacesCredential = typed != null)
        when (preparation) {
            is ModelDraftValidation.Invalid -> {
                error = preparation.message
                advanced = true
            }
            is ModelDraftValidation.Valid -> {
                if (!test) {
                    save(preparation.profile, typed, null)
                    return
                }
                val capabilities = requireNotNull(preparation.profile.capabilities())
                val destination = draft.provider.setupDestination(capabilities.profile)
                runSetup(ModelSetupAction.Probe) {
                    val credential = resolveSetupCredential(capabilities.profile, typed)
                    if (credential == null) {
                        error = "请粘贴可用于该地址的 API Key"
                        return@runSetup
                    }
                    when (val result = setup.probe(capabilities, destination, credential, isTrusted)) {
                        is ModelProbeResult.Connected -> {
                            if (isTrusted()) save(preparation.profile, typed, result.elapsedMs)
                            else error = "连接已验证，请回到当前配置页面后启用模型"
                        }
                        is ModelProbeResult.Failed -> error = result.message
                    }
                }
            }
        }
    }

    fun discover(isTrusted: () -> Boolean) {
        if (operation != null || saving || pending != null) return
        if (!isTrusted()) return
        val profile = draft.discoveryProfile()
        if (profile == null) {
            error = "请先填入有效的 HTTPS API 地址"
            return
        }
        val provider = draft.provider
        val typed = enterKey()
        runSetup(ModelSetupAction.Discover) {
            val credential = resolveSetupCredential(profile, typed)
            if (credential == null) {
                error = "请先粘贴该服务商的 API Key"
                return@runSetup
            }
            when (val result = setup.listModels(profile, provider.setupDestination(profile), credential, isTrusted)) {
                is ModelListResult.Loaded -> if (isTrusted()) discovered = result.modelIds
                is ModelListResult.Failed -> error = result.message
            }
        }
    }

    fun closeEditor() {
        if (saving) return
        networkJob?.cancel()
        onDismiss()
    }

    TrustedSettingsDialog(
        onDismiss = ::closeEditor, busy = saving,
        onUntrusted = {
            networkJob?.cancel()
            discovered = null
            keyField.edit { replace(0, length, "") }
            clearPending()
            authorizedTemporary = null
            confirmTemporary = null
        },
    ) { isTrusted ->
        SettingsPage(
            if (draft.provider.compatible) "自定义兼容中转" else "${draft.provider.label} 模型配置",
            onBack = ::closeEditor,
            footer = {
                error?.let { ModelError(it) }
                NoemaAction(
                    label = when {
                        operation == ModelSetupAction.Probe -> "正在测试连接"
                        saving -> "正在保存"
                        else -> "测试连接并启用"
                    },
                    enabled = !busy,
                    variant = NoemaActionVariant.Primary,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { submit(test = true, isTrusted = isTrusted) },
                )
                TextButton(onClick = { submit(test = false, isTrusted = isTrusted) }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                    Text("跳过测试直接保存")
                }
            },
        ) {
            NoemaSettingsGroup(if (draft.provider.compatible) "服务地址与模型" else "选一个模型") {
                ModelFormSection {
                    if (draft.provider.compatible) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
                            listOf(ModelProvider.CompatibleChat, ModelProvider.CompatibleResponses).forEach { provider ->
                                ModelChoice(provider.label, draft.provider == provider, !busy, onClick = {
                                    if (provider != draft.provider) {
                                        draft = draft.copy(provider = provider,
                                            apiBase = draft.apiBase.trim().trimEnd('/').removeSuffix(draft.provider.suffix))
                                        error = null
                                    }
                                })
                            }
                        }
                        ModelField("API 基础地址", draft.apiBase, KeyboardType.Uri, !busy) { draft = draft.copy(apiBase = it) }
                    }
                    val presets = draft.provider.presetIds
                    if (presets.isNotEmpty()) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
                            presets.forEach { id ->
                                ModelChoice(id, draft.modelId == id, !busy, mono = true, onClick = { selectModel(id) })
                            }
                        }
                    }
                    if (draft.modelId !in presets) {
                        Text(draft.modelId.ifBlank { "拉取模型列表，或在高级选项填写模型 ID" },
                            style = if (draft.modelId.isEmpty()) NoemaTypography.Micro else NoemaTypography.Code,
                            color = NoemaColors.InkMuted)
                    }
                    retiredDeepSeekHint(draft.provider, draft.modelId.trim())?.let { ModelError(it) }
                }
            }
            NoemaSettingsGroup("API 凭据") {
                ModelFormSection {
                    if (draft.provider.compatible && origin != null) Text(origin, style = NoemaTypography.Code, color = NoemaColors.InkMuted)
                    if (editing != null && origin != null && origin != editing.origin) {
                        Text("服务域名已变更，请录入新地址的 API Key。", style = NoemaTypography.BodySmall)
                    }
                    SecureCredentialField(keyField, enabled = !busy,
                        label = if (status is CredentialStatus.Available) "新的 API Key（留空保留）" else "粘贴 API Key")
                    if (status != null) CredentialStatusPill(status)
                    NoemaAction(if (operation == ModelSetupAction.Discover) "正在获取模型列表" else "自动拉取模型列表",
                        onClick = { discover(isTrusted) }, enabled = !busy)
                }
            }
            NoemaSettingsGroup {
                AdvancedHeader(advanced, enabled = !busy) { advanced = !advanced }
                if (advanced) {
                    NoemaSettingsDivider()
                    ModelFormSection {
                        ModelField("模型 ID", draft.modelId, KeyboardType.Ascii, !busy) { id ->
                            val known = verifiedModelLimits(draft.provider, id.trim())
                            draft = draft.copy(modelId = id, supportsTools = known != null,
                                supportsImages = known?.supportsImages == true, manualThinking = false)
                        }
                        ModelField("显示名称（可选）", draft.title, KeyboardType.Text, !busy) { draft = draft.copy(title = it) }
                        if (!draft.provider.compatible) {
                            ModelField("API 地址", draft.apiBase, KeyboardType.Uri, !busy) { draft = draft.copy(apiBase = it) }
                        }
                        if (endpoint != null) Text(endpoint.toASCIIString(), style = NoemaTypography.Code, color = NoemaColors.InkMuted)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
                            ModelField("上下文窗口", draft.window, KeyboardType.Number, !busy, Modifier.weight(1f)) {
                                draft = draft.copy(window = it)
                            }
                            ModelField("输出上限", draft.output, KeyboardType.Number, !busy, Modifier.weight(1f)) {
                                draft = draft.copy(output = it)
                            }
                        }
                        Text("预算单位为 token。输出按实际生成字数计费，以服务商的 token 计量为准。",
                            style = NoemaTypography.Micro, color = NoemaColors.InkMuted)
                        Text("新密钥存储方式", style = NoemaTypography.Action, color = NoemaColors.Ink)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
                            ModelChoice("硬件加密", !memoryOnly, !busy, onClick = { memoryOnly = false })
                            ModelChoice("仅内存", memoryOnly, !busy, onClick = { memoryOnly = true })
                        }
                        val existing = (status as? CredentialStatus.Available)?.choice
                        val description = when {
                            memoryOnly && existing != null && existing != KeyStorageChoice.MemoryOnly ->
                                "保存新密钥时会停用原有持久化密钥，退出进程后需重新录入。"
                            memoryOnly -> "退出进程后清除。"
                            else -> "优先使用设备的 TEE 或 StrongBox。"
                        }
                        Text(description, style = NoemaTypography.Micro, color = NoemaColors.InkMuted)
                        ConfigSwitch("工具调用", draft.supportsTools, !busy) { draft = draft.copy(supportsTools = it) }
                        ConfigSwitch("图片输入", draft.supportsImages, !busy && limits?.supportsImages != false) {
                            draft = draft.copy(supportsImages = it)
                        }
                        if (limits?.manualThinking == true) {
                            ConfigSwitch("手工推理预算", draft.manualThinking, !busy) { draft = draft.copy(manualThinking = it) }
                        }
                        if (draft.provider.compatible) {
                            ConfigSwitch("授权用于临时对话", authorizedTemporary != null, !busy && endpoint != null) { grant ->
                                if (!grant) {
                                    authorizedTemporary = null
                                } else {
                                    when (val prepared = draft.prepareSave(editing, temporaryConfirmed = true,
                                        replacesCredential = replacesCredential)) {
                                        is ModelDraftValidation.Invalid -> error = prepared.message
                                        is ModelDraftValidation.Valid -> confirmTemporary = prepared.profile
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        discovered?.let { ids ->
            DiscoveredModelDialog(ids, onDismiss = { discovered = null }) { id ->
                selectModel(id)
                discovered = null
            }
        }
        confirmTemporary?.let { row ->
            val profile = requireNotNull(row.capabilities()).profile
            TemporaryModelConfirmation(profile, onCancel = { confirmTemporary = null }) {
                authorizedTemporary = row
                confirmTemporary = null
            }
        }
        CredentialFallbackDialogs(
            fallback, credentials, saving,
            onCancel = ::clearPending,
            onChooseDebug = { approval ->
                if (approval == null) {
                    error = CredentialWriteFailure.ApprovalExpired.label()
                    clearPending()
                } else fallback = CredentialDialog.Debug(approval)
            },
            onWrite = { write -> activate { _, bytes -> write(bytes) } },
        )
    }
}

@Composable
private fun DiscoveredModelDialog(modelIds: List<String>, onDismiss: () -> Unit, onSelect: (String) -> Unit) {
    var search by remember(modelIds) { mutableStateOf("") }
    val matching = remember(modelIds, search) { modelIds.filter { it.contains(search.trim(), ignoreCase = true) } }
    TrustedAlertDialog(
        challenge = modelIds,
        onInvalidated = onDismiss,
        title = { Text("选择服务商模型") },
        text = { confirmation ->
            Column(verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
                OutlinedTextField(search, { search = it }, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text("搜索模型 ID") })
                if (matching.isEmpty()) Text("没有匹配的模型", style = NoemaTypography.BodySmall, color = NoemaColors.InkMuted)
                else LazyColumn(Modifier.fillMaxWidth().heightIn(max = 300.dp)) {
                    items(matching, key = { it }) { id ->
                        NoemaSettingsRow(id, onClick = { confirmation.approve { onSelect(id) } })
                    }
                }
            }
        },
        confirmButton = { confirmation -> TextButton(onClick = confirmation::invalidate) { Text("关闭") } },
        dismissButton = {},
    )
}

@Composable
private fun TemporaryModelConfirmation(profile: ModelProfile, onCancel: () -> Unit, onApprove: () -> Unit) {
    TrustedAlertDialog(
        challenge = profile,
        onInvalidated = onCancel,
        title = { Text("授权用于临时对话") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
                Text(profile.modelId, style = NoemaTypography.Action)
                Text(profile.endpoint.toASCIIString(), style = NoemaTypography.Code)
                Text("授权仅用于此模型配置。服务端可能按自己的政策保存请求与回复。")
            }
        },
        confirmButton = { confirmation ->
            TextButton(onClick = { confirmation.approve(onApprove) }) { Text("授权此配置") }
        },
        dismissButton = { confirmation ->
            TextButton(onClick = confirmation::invalidate) { Text("取消") }
        },
    )
}

@Composable
private fun modelCredentialStatus(store: AndroidCredentialStore, model: ModelProfile?): CredentialStatus? {
    val binding = remember(model) { model?.let { CredentialBinding.forModel(it) } }
    val status by produceState<CredentialStatus?>(null, store, binding, model?.revision) {
        value = null
        if (binding != null) {
            value = try {
                store.status(binding)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                CredentialStatus.Invalidated
            }
        }
    }
    return status
}

@Composable
private fun ModelFormSection(content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxWidth().padding(NoemaSpacing.Content),
        verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small),
        content = content,
    )
}

@Composable
private fun ProviderBadge(provider: ModelProvider, compact: Boolean = false) {
    val symbol = when (provider) {
        ModelProvider.DeepSeek -> "D"
        ModelProvider.OpenAi -> "O"
        ModelProvider.Anthropic -> "A"
        ModelProvider.CompatibleChat -> "C"
        ModelProvider.CompatibleResponses -> "R"
    }
    val tone = when (provider) {
        ModelProvider.DeepSeek -> StatusTone.Active
        ModelProvider.OpenAi -> StatusTone.Ready
        ModelProvider.Anthropic -> StatusTone.Pending
        else -> StatusTone.Neutral
    }
    if (compact) {
        Box(Modifier.widthIn(min = 20.dp).background(tone.background, NoemaShapes.Control)
            .padding(vertical = 1.dp), contentAlignment = Alignment.Center) {
            Text(symbol, style = NoemaTypography.Hash, color = tone.foreground)
        }
    } else StatusPill(provider.label, tone)
}

@Composable
private fun ModelChoice(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    mono: Boolean = false,
    onClick: () -> Unit,
) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(label, style = if (mono) NoemaTypography.Code else NoemaTypography.Action) },
        enabled = enabled,
        shape = NoemaShapes.Pill,
        colors = FilterChipDefaults.filterChipColors(
            containerColor = NoemaColors.Canvas,
            selectedContainerColor = StatusTone.Active.background,
            selectedLabelColor = StatusTone.Active.foreground,
        ),
    )
}

@Composable
private fun AdvancedHeader(expanded: Boolean, enabled: Boolean, onToggle: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = NoemaSpacing.TouchTarget)
            .clickable(enabled = enabled, role = Role.Button, onClick = onToggle)
            .semantics { stateDescription = if (expanded) "已展开" else "已收起" }
            .padding(horizontal = NoemaSpacing.Content, vertical = NoemaSpacing.Small),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Medium),
    ) {
        IconGlyph(NoemaIcon.Settings)
        Text("高级选项", Modifier.weight(1f), style = NoemaTypography.Action, color = NoemaColors.Ink)
        IconGlyph(if (expanded) NoemaIcon.ChevronDown else NoemaIcon.ChevronRight)
    }
}

@Composable
private fun ModelField(
    label: String,
    value: String,
    keyboard: KeyboardType,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    edit: (String) -> Unit,
) {
    OutlinedTextField(
        value = value,
        onValueChange = edit,
        modifier = modifier.fillMaxWidth(),
        label = { Text(label) },
        singleLine = true,
        enabled = enabled,
        shape = NoemaShapes.Control,
        keyboardOptions = KeyboardOptions(keyboardType = keyboard, autoCorrectEnabled = false),
    )
}

@Composable
private fun ConfigSwitch(label: String, checked: Boolean, enabled: Boolean, change: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = NoemaSpacing.TouchTarget)
            .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = change),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, Modifier.weight(1f), style = NoemaTypography.BodySmall, color = NoemaColors.Ink)
        Switch(checked, onCheckedChange = null, enabled = enabled)
    }
}

@Composable
private fun ModelError(message: String) {
    Text(message, style = NoemaTypography.BodySmall, color = NoemaColors.Danger)
}

private suspend fun settingsWrite(operation: suspend () -> Boolean): Boolean = try {
    operation()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    false
}
