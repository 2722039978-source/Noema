package dev.noema.app

import androidx.compose.ui.platform.LocalContext

import androidx.compose.ui.res.stringResource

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
import androidx.compose.material3.AlertDialog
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
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.noema.agent.EffortTier
import dev.noema.agent.ModelCapabilities
import dev.noema.agent.ModelCredential
import dev.noema.agent.ModelListResult
import dev.noema.agent.ModelProbeResult
import dev.noema.agent.ModelProfile
import dev.noema.agent.ModelSetupClient
import dev.noema.agent.ReasoningEffort
import dev.noema.agent.modelOrigin
import dev.noema.agent.modelSetupFailureMessage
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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

@Composable
internal fun ModelSettingsContent(
    store: ModelProfileStore,
    credentials: AndroidCredentialStore,
    onActivated: (Long?) -> Unit = {},
    onOpenModel: (String) -> Unit,
) {
    val labelContext = LocalContext.current
    val profiles by store.profiles.collectAsStateWithLifecycle(emptyList())
    val scope = rememberCoroutineScope()
    var preset by remember { mutableStateOf<ModelProvider?>(null) }
    var editing by remember { mutableStateOf<ModelProfileEntity?>(null) }
    var switching by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    var deleteTarget by remember { mutableStateOf<ModelProfileEntity?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val presets = listOf(ModelProvider.DeepSeek, ModelProvider.OpenAi, ModelProvider.Anthropic, ModelProvider.Gemini, ModelProvider.CompatibleChat)
    NoemaSettingsGroup(stringResource(R.string.ui_choose_a_model_provider)) {
        presets.forEachIndexed { index, provider ->
            if (index > 0) NoemaSettingsDivider()
            NoemaSettingsRow(
                title = if (provider.compatible) stringResource(R.string.custom_endpoint) else provider.label,
                subtitle = if (provider.compatible) "Chat / Responses" else provider.suggested,
                onClick = { error = null; editing = null; preset = provider },
                trailing = { ProviderBadge(provider, compact = true) },
            )
        }
    }
    if (profiles.isNotEmpty()) Text(stringResource(R.string.ui_saved_models), style = NoemaTypography.Title, color = NoemaColors.Ink)
    profiles.forEach { row ->
        key(row.profileId) {
            val model = remember(row) { row.capabilities()?.profile }
            val status = modelCredentialStatus(credentials, model?.let { CredentialBinding.forModel(it) }, row.revision)
            ModelListCard(
                row, status, valid = model != null, busy = switching || deleting,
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
                            if (!settingsWrite { store.select(row.profileId) }) error = labelContext.getString(R.string.label_unable_to_switch_models)
                        } finally {
                            switching = false
                        }
                    }
                },
                onQuick = {
                    scope.launch { if (!settingsWrite { store.selectQuick(row) }) error = labelContext.getString(R.string.label_fast_model_configuration_changed) }
                },
                onDelete = { deleteTarget = row },
            )
        }
    }
    error?.let { ModelError(it) }
    deleteTarget?.let { row ->
        TrustedAlertDialog(
            challenge = row,
            onInvalidated = { deleteTarget = null },
            title = { Text(stringResource(R.string.ui_delete_model_configuration)) },
            text = { Text(labelContext.getString(R.string.detail_remove_and_its_local_api_key, row.title)) },
            confirmButton = { confirmation ->
                TextButton(onClick = {
                    confirmation.approve {
                        deleteTarget = null
                        deleting = true
                        error = null
                        scope.launch {
                            try {
                                error = when (store.remove(row, credentials::remove)) {
                                    ModelRemoval.Removed -> null
                                    ModelRemoval.Stale -> labelContext.getString(R.string.label_model_configuration_changed_select_it_again_before)
                                    ModelRemoval.CredentialCleanupFailed -> labelContext.getString(R.string.label_key_cleanup_did_not_finish_delete_this)
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                error = labelContext.getString(R.string.detail_unable_to_remove_the_model, modelSetupFailureMessage(failure, labelContext.modelSetupLabels()))
                            } finally {
                                deleting = false
                            }
                        }
                    }
                }) { Text(stringResource(R.string.ui_confirm_deletion)) }
            },
            dismissButton = { confirmation -> TextButton(onClick = confirmation::invalidate) { Text(stringResource(R.string.ui_cancel)) } },
        )
    }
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ModelListCard(
    row: ModelProfileEntity,
    credential: CredentialStatus?,
    valid: Boolean,
    busy: Boolean,
    onOpen: () -> Unit,
    onEdit: () -> Unit,
    onSelect: () -> Unit,
    onQuick: () -> Unit,
    onDelete: () -> Unit,
) {
    val labelContext = LocalContext.current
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
                    !valid -> StatusPill(stringResource(R.string.ui_check_configuration), StatusTone.Danger)
                    !row.enabled -> StatusPill(stringResource(R.string.ui_disabled), StatusTone.Neutral)
                    row.selected -> StatusPill(stringResource(R.string.ui_current_model), StatusTone.Active)
                }
                if (row.quickSelected) StatusPill(stringResource(R.string.ui_fast_model), StatusTone.Active)
                if (valid) CredentialStatusPill(credential)
            }
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onQuick, enabled = !busy && valid && row.enabled && credential is CredentialStatus.Available) {
                    Text(if (row.quickSelected) labelContext.getString(R.string.label_unset_fast_model) else labelContext.getString(R.string.label_use_for_titles_and_summaries))
                }
                TextButton(onClick = onEdit, enabled = !busy) { Text(stringResource(R.string.ui_edit)) }
                TextButton(onClick = onDelete, enabled = !busy) { Text(stringResource(R.string.ui_delete), color = NoemaColors.Danger) }
                if (!row.selected && valid && row.enabled) {
                    NoemaAction(stringResource(R.string.ui_switch), onClick = onSelect, enabled = !busy && credential is CredentialStatus.Available)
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
    val labelContext = LocalContext.current
    val profiles = remember(store, profileId) { store.profile(profileId) }
    val profile by profiles.collectAsStateWithLifecycle(null)
    val row = profile
    val capabilities = remember(row) { row?.capabilities() }
    var editing by remember(profileId) { mutableStateOf<ModelProfileEntity?>(null) }
    SettingsPage(stringResource(R.string.ui_model_details), onBack) {
        when {
            row == null -> Text(stringResource(R.string.ui_model_configuration_removed), style = NoemaTypography.BodySmall, color = NoemaColors.InkMuted)
            capabilities == null -> {
                Text(row.title, style = NoemaTypography.Title)
                ModelError(labelContext.getString(R.string.label_review_the_model_configuration))
                NoemaAction(stringResource(R.string.ui_edit_configuration), onClick = { editing = row })
            }
            else -> {
                val credential = modelCredentialStatus(credentials, CredentialBinding.forModel(capabilities.profile), row.revision)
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
    val labelContext = LocalContext.current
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
                if (row.selected) StatusPill(stringResource(R.string.ui_current_model), StatusTone.Active)
                CredentialStatusPill(credential)
            }
            Text(row.endpoint, style = NoemaTypography.Code, color = NoemaColors.InkMuted)
            Text(labelContext.getString(R.string.detail_context_maximum_output_tokens, row.windowTokens, row.outputTokens), style = NoemaTypography.Micro, color = NoemaColors.InkMuted)
            val inputLabel = if (row.supportsImages) labelContext.getString(R.string.label_text_and_images) else labelContext.getString(R.string.label_text_input)
            val toolLabel = if (row.supportsTools) labelContext.getString(R.string.label_tool_calls_on) else labelContext.getString(R.string.label_tool_calls_off)
            Text("$inputLabel · $toolLabel", style = NoemaTypography.Micro, color = NoemaColors.InkMuted)
        }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
        NoemaAction(stringResource(R.string.ui_edit_configuration), onClick = onEdit, variant = NoemaActionVariant.Primary)
        if (row.enabled && !row.selected) {
            NoemaAction(stringResource(R.string.ui_set_as_current_model), enabled = credential is CredentialStatus.Available, onClick = {
                error = null
                scope.launch {
                    if (!settingsWrite { store.select(row.profileId) }) error = labelContext.getString(R.string.label_unable_to_switch_models)
                }
            })
        }
        TextButton(onClick = {
            error = null
            scope.launch {
                if (!settingsWrite { store.setEnabled(row.profileId, !row.enabled) }) error = labelContext.getString(R.string.label_unable_to_update_model_status)
            }
        }) { Text(if (row.enabled) labelContext.getString(R.string.label_disable_model) else labelContext.getString(R.string.label_enable_model)) }
    }
    NoemaSettingsGroup {
        AdvancedHeader(advanced, enabled = true) { advanced = !advanced }
        if (advanced) {
            NoemaSettingsDivider()
            ModelFormSection {
                if (provider.compatible) {
                    val approved = row.hasTemporaryApproval(capabilities.profile)
                    ConfigSwitch(labelContext.getString(R.string.label_allow_in_temporary_chats), approved, row.enabled) {
                        if (!approved) confirmTemporary = true
                        else scope.launch {
                            if (!settingsWrite { store.setTemporaryApproval(row, false) }) error = labelContext.getString(R.string.label_unable_to_revoke_permission_open_the_configuration)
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
                if (!settingsWrite { store.setTemporaryApproval(row, true) }) error = labelContext.getString(R.string.label_the_model_configuration_changed_confirm_again)
            }
        }
    }
    error?.let { ModelError(it) }
}

@Composable
private fun ReasoningPreview(model: ModelCapabilities, effort: ReasoningEffort) {
    val labelContext = LocalContext.current
    Text(stringResource(R.string.ui_reasoning_configuration), style = NoemaTypography.Action, color = NoemaColors.Ink)
    val value = model.effective(effort)?.let { reasoningLabel(it, labelContext) } ?: labelContext.getString(R.string.label_output_budget_is_too_small)
    Text("${labelContext.getString(effort.tier.labelResource())} · $value", style = NoemaTypography.Action, color = NoemaColors.Focus)
    Box(
        Modifier.fillMaxWidth().height(12.dp).clip(NoemaShapes.Pill).background(NoemaColors.Surface)
            .semantics { progressBarRangeInfo = ProgressBarRangeInfo(effort.value, 0f..1f) },
    ) {
        Box(Modifier.fillMaxWidth(effort.value).height(12.dp).clip(NoemaShapes.Pill).background(
            Brush.horizontalGradient(listOf(NoemaColors.EffortStart, NoemaColors.EffortMid, NoemaColors.EffortEnd)),
        ))
    }
    EffortTier.entries.forEach { tier ->
        val effective = model.effective(ReasoningEffort(tier.anchor))?.let { reasoningLabel(it, labelContext) } ?: labelContext.getString(R.string.label_insufficient_output_budget)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
            Text(stringResource(tier.labelResource()), Modifier.weight(1f), style = NoemaTypography.Action, color = NoemaColors.Ink)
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
    val labelContext = LocalContext.current
    val scope = rememberCoroutineScope()
    var draft by remember(editing?.revision, initialProvider) { mutableStateOf(editing?.editDraft() ?: initialProvider.defaultDraft()) }
    var advanced by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var pending by remember { mutableStateOf<PendingModelActivation?>(null) }
    var fallback by remember { mutableStateOf<CredentialDialog?>(null) }
    var operation by remember { mutableStateOf<ModelSetupAction?>(null) }
    var networkJob by remember { mutableStateOf<Job?>(null) }
    var discovered by remember { mutableStateOf<List<String>?>(null) }
    val setup = remember(labelContext) { ModelSetupClient(labelContext.modelSetupLabels()) }
    val busy = saving || operation != null

    val endpoint = remember(draft.provider, draft.apiBase) { draft.endpoint() }
    val limits = remember(draft.provider, draft.modelId) { verifiedModelLimits(draft.provider, draft.modelId.trim()) }
    val origin = endpoint?.let(::modelOrigin)
    val retainedBinding = remember(editing, draft.provider, endpoint) { editing?.reusableCredentialFor(draft.provider, endpoint) }
    val status = modelCredentialStatus(credentials, retainedBinding, editing?.revision)
    val keyField = remember(editing?.profileId, editing?.revision, initialProvider) { TextFieldState() }
    val replacesCredential = keyField.text.isNotBlank()
    var authorizedTemporary by remember(draft, replacesCredential) { mutableStateOf<ModelProfileEntity?>(null) }
    var confirmTemporary by remember(draft, replacesCredential) { mutableStateOf<ModelProfileEntity?>(null) }
    var memoryOnly by remember { mutableStateOf(false) }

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
                        val currentEditor = pending === submitted
                        clearPending()
                        if (currentEditor) onSaved(result.profile, submitted.latency)
                    }
                    is ModelActivation.CredentialFallback -> {
                        if (pending === submitted) {
                            fallback = CredentialDialog.Choose(result.offer)
                        } else {
                            credentials.cancel(result.offer)
                            clearPending()
                        }
                    }
                    else -> {
                        error = when (result) {
                            is ModelActivation.CredentialFailed -> result.reason.label(labelContext)
                            ModelActivation.MissingCredential -> labelContext.getString(R.string.label_enter_an_api_key_for_this_endpoint)
                            else -> labelContext.getString(R.string.label_model_configuration_changed_open_it_again_before)
                        }
                        clearPending()
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = labelContext.getString(R.string.detail_unable_to_save_the_model, modelSetupFailureMessage(failure, labelContext.modelSetupLabels()))
                clearPending()
            } finally {
                saving = false
            }
        }
    }

    fun selectModel(modelId: String) {
        if (modelId == draft.modelId) return
        draft = if (draft.provider.compatible) draft.copy(modelId = modelId)
        else draft.provider.defaultDraft(modelId).copy(title = draft.title, apiBase = draft.apiBase)
        error = null
    }

    fun enterKey(): String? = keyField.text.toString().trim().takeIf { it.isNotEmpty() }

    suspend fun resolveSetupCredential(typed: String?): ModelCredential? =
        if (typed != null) ModelCredential(typed) { true }
        else retainedBinding?.let { credentials.credentialFor(it) }

    fun runSetup(action: ModelSetupAction, operationBlock: suspend (canSend: () -> Boolean) -> Unit) {
        operation = action
        error = null
        networkJob = scope.launch {
            val requestContext = currentCoroutineContext()
            try {
                val versionFence = editing?.let {
                    store.setupVersionFence(it) ?: run {
                        error = labelContext.getString(R.string.label_model_configuration_changed_open_it_again_before)
                        return@launch
                    }
                }
                operationBlock { requestContext.isActive && versionFence?.invoke() != false }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = modelSetupFailureMessage(failure, labelContext.modelSetupLabels())
            } finally {
                operation = null
                networkJob = null
            }
        }
    }

    fun save(profile: ModelProfileEntity, typed: String?, latency: Long?) {
        pending = PendingModelActivation(profile, typed?.encodeToByteArray(), latency)
        val useMemory = memoryOnly
        activate { binding, bytes ->
            if (useMemory) credentials.storeMemoryOnly(binding, bytes) else credentials.storeHardware(binding, bytes)
        }
    }

    fun submit(test: Boolean) {
        if (operation != null || saving || pending != null) return
        val typed = enterKey()
        val preparation = authorizedTemporary?.let { ModelDraftValidation.Valid(it) }
            ?: draft.prepareSave(editing, replacesCredential = typed != null)
        when (preparation) {
            is ModelDraftValidation.Invalid -> {
                error = labelContext.getString(preparation.message)
                advanced = true
            }
            is ModelDraftValidation.Valid -> {
                if (!test) {
                    save(preparation.profile, typed, null)
                    return
                }
                val capabilities = requireNotNull(preparation.profile.capabilities()).forSetupProbe(draft.provider)
                val destination = draft.provider.setupDestination(capabilities.profile)
                runSetup(ModelSetupAction.Probe) { canSend ->
                    val credential = resolveSetupCredential(typed)
                    if (credential == null) {
                        error = labelContext.getString(R.string.label_paste_an_api_key_for_this_endpoint)
                        return@runSetup
                    }
                    when (val result = setup.probe(capabilities, destination, credential, canSend)) {
                        is ModelProbeResult.Connected -> if (canSend()) save(preparation.profile, typed, result.elapsedMs)
                        is ModelProbeResult.Failed -> error = result.message
                    }
                }
            }
        }
    }

    fun discover() {
        if (operation != null || saving || pending != null) return
        val profile = draft.discoveryProfile()
        if (profile == null) {
            error = labelContext.getString(R.string.label_enter_a_valid_https_api_address_first)
            return
        }
        val provider = draft.provider
        val typed = enterKey()
        runSetup(ModelSetupAction.Discover) { canSend ->
            val credential = resolveSetupCredential(typed)
            if (credential == null) {
                error = labelContext.getString(R.string.label_paste_the_provider_s_api_key_first)
                return@runSetup
            }
            when (val result = setup.listModels(profile, provider.setupDestination(profile), credential, canSend)) {
                is ModelListResult.Loaded -> if (canSend()) discovered = result.modelIds
                is ModelListResult.Failed -> error = result.message
            }
        }
    }

    fun closeEditor() {
        if (saving) return
        networkJob?.cancel()
        onDismiss()
    }

    Dialog(
        onDismissRequest = ::closeEditor,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn, dismissOnBackPress = !saving,
            dismissOnClickOutside = false, usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        SettingsPage(
            if (draft.provider.compatible) labelContext.getString(R.string.label_custom_compatible_endpoint) else labelContext.getString(R.string.detail_model_configuration, draft.provider.label),
            onBack = ::closeEditor,
            footer = {
                error?.let { ModelError(it) }
                NoemaAction(
                    label = when {
                        operation == ModelSetupAction.Probe -> labelContext.getString(R.string.label_testing_connection)
                        saving -> labelContext.getString(R.string.label_saving)
                        else -> labelContext.getString(R.string.label_test_connection_and_enable)
                    },
                    enabled = !busy,
                    variant = NoemaActionVariant.Primary,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { submit(test = true) },
                )
                TextButton(onClick = { submit(test = false) }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.ui_save_without_testing))
                }
            },
        ) {
            NoemaSettingsGroup(if (draft.provider.compatible) labelContext.getString(R.string.label_endpoint_and_model) else labelContext.getString(R.string.label_choose_a_model)) {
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
                        ConfigSwitch(labelContext.getString(R.string.label_allow_local_http_inference_127_0_0), draft.allowLocalLoopback, !busy) {
                            draft = draft.copy(allowLocalLoopback = it)
                        }
                        ModelField(labelContext.getString(R.string.label_api_base_address), draft.apiBase, KeyboardType.Uri, !busy) { draft = draft.copy(apiBase = it) }
                        ModelField(labelContext.getString(R.string.label_model_id), draft.modelId, KeyboardType.Ascii, !busy) { draft = draft.copy(modelId = it) }
                    }
                    val presets = draft.provider.presetIds
                    if (presets.isNotEmpty()) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
                            presets.forEach { id ->
                                ModelChoice(id, draft.modelId == id, !busy, mono = true, onClick = { selectModel(id) })
                            }
                        }
                    }
                    if (!draft.provider.compatible && draft.modelId !in presets) {
                        Text(draft.modelId.ifBlank { labelContext.getString(R.string.label_fetch_the_model_list_or_enter_a) },
                            style = if (draft.modelId.isEmpty()) NoemaTypography.Micro else NoemaTypography.Code,
                            color = NoemaColors.InkMuted)
                    }
                    limits?.let {
                        val input = if (it.supportsImages) labelContext.getString(R.string.label_text_and_images) else labelContext.getString(R.string.label_text_input)
                        Text(labelContext.getString(R.string.detail_tools_reasoning, input), style = NoemaTypography.Micro, color = NoemaColors.InkMuted)
                        Text(labelContext.getString(R.string.detail_provider_limits_context_output_tokens, it.window, it.maxOutput),
                            style = NoemaTypography.Micro, color = NoemaColors.InkMuted)
                    }
                }
            }
            NoemaSettingsGroup(stringResource(R.string.ui_api_credential)) {
                ModelFormSection {
                    if (draft.provider.compatible && origin != null) Text(origin, style = NoemaTypography.Code, color = NoemaColors.InkMuted)
                    if (editing != null && retainedBinding == null && origin != null) {
                        Text(stringResource(R.string.ui_check_the_service_domain_and_enter_its), style = NoemaTypography.BodySmall)
                    }
                    SecureCredentialField(keyField, enabled = !busy,
                        label = if (status is CredentialStatus.Available) labelContext.getString(R.string.label_new_api_key_leave_empty_to_keep) else labelContext.getString(R.string.label_paste_api_key))
                    if (status != null) CredentialStatusPill(status)
                    NoemaAction(if (operation == ModelSetupAction.Discover) labelContext.getString(R.string.label_fetching_models) else labelContext.getString(R.string.label_fetch_models_automatically),
                        onClick = ::discover, enabled = !busy)
                }
            }
            NoemaSettingsGroup {
                AdvancedHeader(advanced, enabled = !busy) { advanced = !advanced }
                if (advanced) {
                    NoemaSettingsDivider()
                    ModelFormSection {
                        if (!draft.provider.compatible) {
                            ModelField(labelContext.getString(R.string.label_model_id), draft.modelId, KeyboardType.Ascii, !busy) { id ->
                                val known = verifiedModelLimits(draft.provider, id.trim())
                                draft = draft.copy(modelId = id, supportsTools = known != null,
                                    supportsImages = known?.supportsImages == true)
                            }
                        }
                        ModelField(labelContext.getString(R.string.label_display_name_optional), draft.title, KeyboardType.Text, !busy) { draft = draft.copy(title = it) }
                        if (!draft.provider.compatible) {
                            ModelField(labelContext.getString(R.string.label_api_address), draft.apiBase, KeyboardType.Uri, !busy) { draft = draft.copy(apiBase = it) }
                        }
                        if (endpoint != null) Text(endpoint.toASCIIString(), style = NoemaTypography.Code, color = NoemaColors.InkMuted)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
                            ModelField(labelContext.getString(R.string.label_context_window), draft.window, KeyboardType.Number, !busy, Modifier.weight(1f)) {
                                draft = draft.copy(window = it)
                            }
                            ModelField(labelContext.getString(R.string.label_output_limit), draft.output, KeyboardType.Number, !busy, Modifier.weight(1f)) {
                                draft = draft.copy(output = it)
                            }
                        }
                        Text(stringResource(R.string.ui_the_budget_is_measured_in_tokens_output),
                            style = NoemaTypography.Micro, color = NoemaColors.InkMuted)
                        Text(stringResource(R.string.ui_storage_for_new_keys), style = NoemaTypography.Action, color = NoemaColors.Ink)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
                            ModelChoice(labelContext.getString(R.string.label_hardware_encryption), !memoryOnly, !busy, onClick = { memoryOnly = false })
                            ModelChoice(labelContext.getString(R.string.label_memory_only), memoryOnly, !busy, onClick = { memoryOnly = true })
                        }
                        val existing = (status as? CredentialStatus.Available)?.choice
                        val description = when {
                            memoryOnly && existing != null && existing != KeyStorageChoice.MemoryOnly ->
                                labelContext.getString(R.string.label_saving_a_new_key_disables_the_old)
                            memoryOnly -> labelContext.getString(R.string.label_cleared_when_the_process_exits)
                            else -> labelContext.getString(R.string.label_prefer_the_device_s_tee_or_strongbox)
                        }
                        Text(description, style = NoemaTypography.Micro, color = NoemaColors.InkMuted)
                        ConfigSwitch(labelContext.getString(R.string.label_tool_calls), draft.supportsTools, !busy) { draft = draft.copy(supportsTools = it) }
                        ConfigSwitch(labelContext.getString(R.string.label_image_input), draft.supportsImages, !busy && limits?.supportsImages != false) {
                            draft = draft.copy(supportsImages = it)
                        }
                        if (draft.provider.compatible) {
                            ConfigSwitch(labelContext.getString(R.string.label_send_openai_reasoning_effort), draft.compatibleReasoning, !busy) {
                                draft = draft.copy(compatibleReasoning = it)
                            }
                            ConfigSwitch(labelContext.getString(R.string.label_allow_in_temporary_chats), authorizedTemporary != null, !busy && endpoint != null) { grant ->
                                if (!grant) {
                                    authorizedTemporary = null
                                } else {
                                    when (val prepared = draft.prepareSave(editing, temporaryConfirmed = true,
                                        replacesCredential = replacesCredential)) {
                                        is ModelDraftValidation.Invalid -> error = labelContext.getString(prepared.message)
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
                    error = CredentialWriteFailure.ApprovalExpired.label(labelContext)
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
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.ui_select_provider_model)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
                OutlinedTextField(search, { search = it }, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text(stringResource(R.string.ui_search_model_ids)) })
                if (matching.isEmpty()) Text(stringResource(R.string.ui_no_matching_models), style = NoemaTypography.BodySmall, color = NoemaColors.InkMuted)
                else LazyColumn(Modifier.fillMaxWidth().heightIn(max = 300.dp)) {
                    items(matching, key = { it }) { id ->
                        NoemaSettingsRow(id, onClick = { onSelect(id) })
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.ui_close)) } },
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
    )
}

@Composable
private fun TemporaryModelConfirmation(profile: ModelProfile, onCancel: () -> Unit, onApprove: () -> Unit) {
    TrustedAlertDialog(
        challenge = profile,
        onInvalidated = onCancel,
        title = { Text(stringResource(R.string.ui_allow_in_temporary_chats)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
                Text(profile.modelId, style = NoemaTypography.Action)
                Text(profile.endpoint.toASCIIString(), style = NoemaTypography.Code)
                Text(stringResource(R.string.ui_this_permission_applies_to_this_model_configuration))
            }
        },
        confirmButton = { confirmation ->
            TextButton(onClick = { confirmation.approve(onApprove) }) { Text(stringResource(R.string.ui_authorize_configuration)) }
        },
        dismissButton = { confirmation ->
            TextButton(onClick = confirmation::invalidate) { Text(stringResource(R.string.ui_cancel)) }
        },
    )
}

@Composable
private fun modelCredentialStatus(store: AndroidCredentialStore, binding: CredentialBinding?, revision: String?): CredentialStatus? =
    key(binding, revision) {
        val status by produceState<CredentialStatus?>(null, store) {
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
        status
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
        ModelProvider.Gemini -> "G"
        ModelProvider.CompatibleChat -> "C"
        ModelProvider.CompatibleResponses -> "R"
    }
    val tone = when (provider) {
        ModelProvider.DeepSeek -> StatusTone.Active
        ModelProvider.OpenAi -> StatusTone.Ready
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
    val labelContext = androidx.compose.ui.platform.LocalContext.current
    Row(
        Modifier.fillMaxWidth().heightIn(min = NoemaSpacing.TouchTarget)
            .clickable(enabled = enabled, role = Role.Button, onClick = onToggle)
            .semantics { stateDescription = if (expanded) labelContext.getString(R.string.detail_expanded) else labelContext.getString(R.string.detail_collapsed) }
            .padding(horizontal = NoemaSpacing.Content, vertical = NoemaSpacing.Small),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Medium),
    ) {
        IconGlyph(NoemaIcon.Settings)
        Text(stringResource(R.string.ui_advanced_options), Modifier.weight(1f), style = NoemaTypography.Action, color = NoemaColors.Ink)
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
