package dev.noema.app

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.noema.agent.EffortTier
import dev.noema.agent.ModelCapabilities
import dev.noema.agent.ReasoningEffort
import dev.noema.agent.httpsOrigin
import dev.noema.design.NoemaColors
import dev.noema.design.NoemaShapes
import dev.noema.design.NoemaSpacing
import dev.noema.design.NoemaTypography
import dev.noema.storage.AndroidCredentialStore
import dev.noema.storage.CredentialBinding
import dev.noema.storage.ModelProfileEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun ModelSettingsContent(store: ModelProfileStore, onOpenModel: (String) -> Unit) {
    val profiles by store.profiles.collectAsStateWithLifecycle(emptyList())
    var addOpen by remember { mutableStateOf(false) }
    Text("模型", style = NoemaTypography.Title, color = NoemaColors.Ink)
    if (profiles.isEmpty()) {
        Text("尚未配置模型", style = NoemaTypography.BodySmall, color = NoemaColors.InkMuted)
    }
    profiles.forEach { profile ->
        val state = when {
            !profile.enabled -> "已停用"
            profile.selected -> "当前模型"
            else -> null
        }
        Column(
            Modifier.fillMaxWidth().heightIn(min = NoemaSpacing.TouchTarget).clip(NoemaShapes.Card)
                .background(NoemaColors.Surface).clickable(role = Role.Button) { onOpenModel(profile.profileId) }
                .padding(NoemaSpacing.Medium),
            verticalArrangement = Arrangement.spacedBy(NoemaSpacing.ExtraSmall),
        ) {
            Text(profile.title, style = NoemaTypography.Body, color = NoemaColors.Ink)
            Text(
                listOfNotNull(profile.origin, state).joinToString(" · "),
                style = NoemaTypography.Micro,
                color = NoemaColors.InkMuted,
            )
        }
    }
    Button(onClick = { addOpen = true }) { Text("添加模型") }
    if (addOpen) {
        ModelProfileEditorDialog(store, editing = null, onDismiss = { addOpen = false }) { row ->
            addOpen = false
            onOpenModel(row.profileId)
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
) {
    val profiles = remember(store, profileId) { store.profile(profileId) }
    val profile by profiles.collectAsStateWithLifecycle(null)
    val row = profile
    val capabilities = remember(row) { row?.capabilities() }
    var editing by remember(profileId) { mutableStateOf<ModelProfileEntity?>(null) }
    SettingsPage("模型与推理参数", onBack) {
        if (row == null || capabilities == null) {
            Text("模型配置已移除或需要重新核对", style = NoemaTypography.BodySmall, color = NoemaColors.InkMuted)
            return@SettingsPage
        }
        ModelDetailContent(row, capabilities, store, credentials, effort, onEdit = { editing = row })
    }
    editing?.let { initial ->
        ModelProfileEditorDialog(store, initial, onDismiss = { editing = null }) { saved ->
            editing = null
            if (saved.profileId != initial.profileId) onProfileReplaced(saved.profileId)
        }
    }
}

@Composable
private fun ModelDetailContent(
    row: ModelProfileEntity,
    capabilities: ModelCapabilities,
    store: ModelProfileStore,
    credentials: AndroidCredentialStore,
    effort: ReasoningEffort,
    onEdit: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var error by remember { mutableStateOf<String?>(null) }
    var confirmTemporary by remember(row.revision) { mutableStateOf(false) }
    val provider = ModelProvider.valueOf(row.provider)
    val binding = remember(capabilities.profile) { CredentialBinding.forModel(capabilities.profile) }
    Column(
        Modifier.fillMaxWidth().background(NoemaColors.Surface, NoemaShapes.Card).padding(NoemaSpacing.Content),
        verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small),
    ) {
        Text(row.title, style = NoemaTypography.Title, color = NoemaColors.Ink)
        Text("${provider.label} · ${row.modelId}", style = NoemaTypography.BodySmall, color = NoemaColors.Ink)
        Text(row.endpoint, style = NoemaTypography.Code, color = NoemaColors.InkMuted)
        Text(
            "上下文 ${row.windowTokens} tokens · 输出上限 ${row.outputTokens} tokens",
            style = NoemaTypography.Micro,
            color = NoemaColors.InkMuted,
        )
        Text(
            if (row.supportsTools) "已配置标准工具调用" else "当前档案仅使用文本",
            style = NoemaTypography.Micro,
            color = NoemaColors.InkMuted,
        )
    }
    retiredDeepSeekHint(provider, row.modelId)?.let { Text(it, color = NoemaColors.Danger, style = NoemaTypography.BodySmall) }
    if (provider.compatible) {
        val approved = row.hasTemporaryApproval(capabilities.profile)
        Text(
            if (approved) "此版本可用于临时对话" else "此兼容端点的临时对话授权已关闭",
            style = NoemaTypography.BodySmall, color = NoemaColors.InkMuted,
        )
        TextButton(enabled = row.enabled, onClick = {
            if (!approved) confirmTemporary = true
            else scope.launch {
                if (!settingsWrite { store.setTemporaryApproval(row, false) }) error = "无法撤回授权，请重新加载此配置"
            }
        }) { Text(if (approved) "撤回临时对话授权" else "授权临时对话使用") }
        if (confirmTemporary) {
            TrustedAlertDialog(
                challenge = row.revision,
                onInvalidated = { confirmTemporary = false },
                title = { Text("授权此端点用于临时对话") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
                        Text(row.origin)
                        Text(row.endpoint, style = NoemaTypography.Code)
                        Text("${capabilities.profile.protocol.name} · 配置版本 ${row.revision}")
                        Text("仅授权此模型配置。服务端可能按自己的政策保存请求与回复。")
                    }
                },
                confirmButton = { confirmation ->
                    TextButton(onClick = { confirmation.approve {
                        confirmTemporary = false
                        scope.launch {
                            if (!settingsWrite { store.setTemporaryApproval(row, true) }) error = "此模型配置已改变，请重新确认"
                        }
                    } }) { Text("授权此版本") }
                },
                dismissButton = { confirmation ->
                    TextButton(onClick = confirmation::invalidate) { Text("取消") }
                },
            )
        }
    }
    CredentialEditor(binding, credentials)
    HorizontalDivider(color = NoemaColors.Hairline)
    ReasoningPreview(capabilities, effort)
    error?.let { Text(it, style = NoemaTypography.Micro, color = NoemaColors.Danger) }
    Button(
        enabled = row.enabled && !row.selected,
        onClick = {
            error = null
            scope.launch {
                if (!settingsWrite { store.select(row.profileId) }) error = "无法选择此模型，请检查配置"
            }
        },
    ) {
        Text(if (row.selected) "当前模型" else "设为当前模型")
    }
    TextButton(onClick = onEdit) { Text("编辑模型配置") }
    TextButton(onClick = {
        error = null
        scope.launch {
            if (!settingsWrite { store.setEnabled(row.profileId, !row.enabled) }) error = "未能更新模型状态"
        }
    }) {
        Text(if (row.enabled) "停用模型" else "启用模型")
    }
}

@Composable
private fun ReasoningPreview(model: ModelCapabilities, effort: ReasoningEffort) {
    Text("推理参数", style = NoemaTypography.Title, color = NoemaColors.Ink)
    val value = model.effective(effort)?.let(::reasoningLabel) ?: "当前输出预算不足"
    Text(
        "${effort.tier.name} · $value",
        style = NoemaTypography.Action,
        color = NoemaColors.Focus,
    )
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ModelProfileEditorDialog(
    store: ModelProfileStore,
    editing: ModelProfileEntity?,
    onDismiss: () -> Unit,
    onSaved: (ModelProfileEntity) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var draft by remember(editing?.revision) { mutableStateOf(editing?.editDraft() ?: ModelProfileDraft()) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val limits = verifiedModelLimits(draft.provider, draft.modelId.trim())
    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        properties = DialogProperties(dismissOnBackPress = !saving, dismissOnClickOutside = !saving),
        title = { Text(if (editing == null) "添加模型" else "编辑模型配置") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small),
            ) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.ExtraSmall)) {
                    ModelProvider.entries.forEach { provider ->
                        FilterChip(
                            selected = draft.provider == provider,
                            enabled = !saving,
                            onClick = {
                                if (draft.provider != provider) draft = ModelProfileDraft(provider)
                                error = null
                            },
                            label = { Text(provider.label) },
                        )
                    }
                }
                if (draft.provider.compatible || draft.provider == ModelProvider.DeepSeek) {
                    ModelField("API 基础地址", draft.apiBase, KeyboardType.Uri, !saving) { draft = draft.copy(apiBase = it) }
                }
                val endpoint = draft.endpoint()
                if (endpoint != null) {
                    Text(endpoint.toString(), style = NoemaTypography.Code, color = NoemaColors.InkMuted)
                    if (editing != null && httpsOrigin(endpoint) != editing.origin) {
                        Text("更换服务域名后，需为新的配置重新录入 API Key。", style = NoemaTypography.BodySmall)
                    }
                }
                ModelField("模型 ID", draft.modelId, KeyboardType.Ascii, !saving) {
                    draft = draft.copy(modelId = it, supportsTools = false, manualThinking = false)
                }
                retiredDeepSeekHint(draft.provider, draft.modelId.trim())?.let {
                    Text(it, style = NoemaTypography.BodySmall, color = NoemaColors.Danger)
                }
                ModelField("显示名称", draft.title, KeyboardType.Text, !saving) { draft = draft.copy(title = it) }
                if (limits == null) {
                    ModelField("上下文窗口 · tokens", draft.window, KeyboardType.Number, !saving) { draft = draft.copy(window = it) }
                    ConfigCheck("此模型支持标准工具调用", draft.supportsTools, !saving) { draft = draft.copy(supportsTools = it) }
                } else {
                    Text("上下文窗口 ${limits.window} tokens", style = NoemaTypography.Micro, color = NoemaColors.InkMuted)
                }
                ModelField("输出上限 · tokens", draft.output, KeyboardType.Number, !saving) { draft = draft.copy(output = it) }
                if (limits?.manualThinking == true) {
                    ConfigCheck("使用手工推理预算", draft.manualThinking, !saving) { draft = draft.copy(manualThinking = it) }
                }
                error?.let { Text(it, style = NoemaTypography.Micro, color = NoemaColors.Danger) }
            }
        },
        confirmButton = {
            TextButton(enabled = !saving, onClick = {
                val snapshot = draft
                saving = true
                error = null
                scope.launch {
                    try {
                        when (val result = store.save(snapshot, editing)) {
                            is ModelDraftValidation.Invalid -> error = result.message
                            is ModelDraftValidation.Valid -> onSaved(result.profile)
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        error = "无法保存模型配置"
                    } finally {
                        saving = false
                    }
                }
            }) { Text("保存配置") }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !saving) { Text("取消") } },
    )
}

@Composable
private fun ModelField(label: String, value: String, keyboard: KeyboardType, enabled: Boolean, edit: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = edit,
        modifier = Modifier.fillMaxWidth(),
        label = { Text(label) },
        singleLine = true,
        enabled = enabled,
        keyboardOptions = KeyboardOptions(keyboardType = keyboard, autoCorrectEnabled = false),
    )
}

@Composable
private fun ConfigCheck(label: String, checked: Boolean, enabled: Boolean, change: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).border(NoemaSpacing.Hairline, NoemaColors.Hairline, NoemaShapes.Control)
            .toggleable(value = checked, enabled = enabled, role = Role.Checkbox, onValueChange = change),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked, onCheckedChange = null, enabled = enabled, modifier = Modifier.padding(NoemaSpacing.Small))
        Text(label, Modifier.padding(end = NoemaSpacing.Small), style = NoemaTypography.BodySmall)
    }
}

private suspend fun settingsWrite(operation: suspend () -> Boolean): Boolean = try {
    operation()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    false
}
