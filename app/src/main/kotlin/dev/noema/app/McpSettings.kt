package dev.noema.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.noema.design.NoemaAction
import dev.noema.design.NoemaActionVariant
import dev.noema.design.NoemaColors
import dev.noema.design.NoemaIcon
import dev.noema.design.NoemaSettingsGroup
import dev.noema.design.NoemaSettingsRow
import dev.noema.design.NoemaSpacing
import dev.noema.design.NoemaTypography
import dev.noema.design.StatusPill
import dev.noema.design.StatusTone
import dev.noema.skills.Availability
import dev.noema.storage.AndroidCredentialStore
import dev.noema.storage.CredentialBinding
import dev.noema.storage.McpServerEntity
import kotlinx.coroutines.launch
import java.net.URI

internal data class McpServerDraft(
    val displayName: String,
    val endpoint: String,
    val requiresCredential: Boolean = false,
    val allowLegacy: Boolean = false,
) {
    fun validatedEndpoint(): URI? {
        val uri = runCatching { URI(endpoint.trim()) }.getOrNull() ?: return null
        return uri.takeIf {
            it.scheme.equals("https", true) && !it.host.isNullOrBlank() &&
                it.rawUserInfo == null && it.rawQuery == null && it.rawFragment == null &&
                (it.port == -1 || it.port in 1..65535) && it.normalize() == it
        }
    }
}

internal enum class McpSettingsStatus { Unprobed, Probing, Ready, NeedsCredential, Incompatible, Failed, Disabled }
internal data class McpSettingsTool(val name: String, val title: String, val availability: Availability)

internal data class McpSettingsServer(
    val profile: McpServerEntity,
    val status: McpSettingsStatus = McpSettingsStatus.Unprobed,
    val protocolVersion: String? = null,
    val tools: List<McpSettingsTool> = emptyList(),
    val error: String? = null,
)

@Composable
internal fun McpSettingsSection(
    servers: List<McpSettingsServer>,
    credentials: AndroidCredentialStore,
    onSave: suspend (serverId: String?, draft: McpServerDraft) -> Boolean,
    onProbe: (String) -> Unit,
    onSetEnabled: (String, Boolean) -> Unit,
    onRemove: suspend (String) -> Boolean,
    onCredentialChanged: (String) -> Unit,
) {
    var dialog by remember { mutableStateOf<McpSettingsDialog?>(null) }
    Column(verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Medium)) {
        NoemaSettingsGroup("远程 MCP") {
            NoemaSettingsRow(
                if (servers.isEmpty()) "暂无远程服务器" else "服务器连接",
                "手工探测只发送协议元数据。每次工具调用都需本机确认后才会发送参数。附件仅在另行授权后提供，本地 URI 由 Noema 保留。",
                NoemaIcon.Network,
            )
            NoemaAction(
                "添加服务器", { dialog = McpSettingsDialog.Edit(null) }, NoemaActionVariant.Primary,
                modifier = Modifier.padding(horizontal = NoemaSpacing.Content, vertical = NoemaSpacing.ExtraSmall),
            )
        }
        servers.forEach { server ->
            val id = server.profile.serverId
            McpServerCard(
                server = server,
                credentials = credentials,
                onProbe = { onProbe(id) },
                onSetEnabled = { enabled -> onSetEnabled(id, enabled) },
                onEdit = { dialog = McpSettingsDialog.Edit(server.profile) },
                onRemove = { dialog = McpSettingsDialog.Remove(server.profile) },
                onCredentialChanged = { onCredentialChanged(id) },
            )
        }
    }
    when (val current = dialog) {
        is McpSettingsDialog.Edit -> McpServerForm(
            current.profile,
            onSave = { draft -> onSave(current.profile?.serverId, draft) },
            onDismiss = { dialog = null },
        )
        is McpSettingsDialog.Remove -> McpRemoveDialog(
            current.profile,
            onRemove = { onRemove(current.profile.serverId) },
            onDismiss = { dialog = null },
        )
        null -> Unit
    }
}

private sealed interface McpSettingsDialog {
    data class Edit(val profile: McpServerEntity?) : McpSettingsDialog
    data class Remove(val profile: McpServerEntity) : McpSettingsDialog
}

@Composable
private fun McpServerCard(
    server: McpSettingsServer,
    credentials: AndroidCredentialStore,
    onProbe: () -> Unit,
    onSetEnabled: (Boolean) -> Unit,
    onEdit: () -> Unit,
    onRemove: () -> Unit,
    onCredentialChanged: () -> Unit,
) {
    val profile = server.profile
    var expanded by remember(profile.serverId) { mutableStateOf(false) }
    var showAllTools by remember(profile.serverId, server.tools) { mutableStateOf(false) }
    val state = if (profile.enabled) server.status else McpSettingsStatus.Disabled
    NoemaSettingsGroup {
        NoemaSettingsRow(profile.displayName, icon = NoemaIcon.Link) {
            Switch(
                checked = profile.enabled,
                onCheckedChange = onSetEnabled,
                modifier = Modifier.semantics { contentDescription = "启用 ${profile.displayName}" },
            )
        }
        Column(
            Modifier.padding(start = NoemaSpacing.Content, end = NoemaSpacing.Content, bottom = NoemaSpacing.Content),
            verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small),
        ) {
            Text(profile.endpoint, style = NoemaTypography.Hash, color = NoemaColors.InkMuted)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
                StatusPill(state.label(), state.tone())
                server.protocolVersion?.let { StatusPill(it, StatusTone.Neutral) }
            }
            server.error?.let { Text(it, style = NoemaTypography.Micro, color = NoemaColors.Attention) }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
                NoemaAction(
                    if (state == McpSettingsStatus.Probing) "正在探测" else "探测工具", onProbe,
                    NoemaActionVariant.Primary,
                    enabled = profile.enabled && state != McpSettingsStatus.Probing,
                )
                NoemaAction(if (expanded) "收起详情" else "查看详情", { expanded = !expanded })
            }
            if (expanded) {
                HorizontalDivider(color = NoemaColors.Hairline)
                if (profile.requiresCredential) {
                    val binding = remember(profile.serverId, profile.endpoint, profile.origin) {
                        runCatching { CredentialBinding.forMcp(profile.serverId, URI(profile.endpoint)) }
                            .getOrNull()?.takeIf { it.origin == profile.origin }
                    }
                    if (binding != null) {
                        Text("服务器专用密钥", style = NoemaTypography.Action, color = NoemaColors.Ink)
                        CredentialEditor(binding, credentials, onCredentialChanged = onCredentialChanged)
                    } else {
                        Text("端点身份无法核对，请检查服务器地址", style = NoemaTypography.Micro, color = NoemaColors.Danger)
                    }
                }
                if (server.tools.isNotEmpty()) {
                    Text("已发现工具 · ${server.tools.size}", style = NoemaTypography.Action, color = NoemaColors.Ink)
                    val displayed = if (showAllTools) server.tools else server.tools.take(8)
                    displayed.forEach { tool -> McpToolRow(tool) }
                    if (server.tools.size > 8) {
                        NoemaAction(if (showAllTools) "收起部分工具" else "查看全部工具", { showAllTools = !showAllTools })
                    }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
                    NoemaAction("编辑连接", onEdit)
                    NoemaAction("移除服务器", onRemove, NoemaActionVariant.Danger)
                }
            }
        }
    }
}

@Composable
private fun McpToolRow(tool: McpSettingsTool) {
    val (label, tone) = when (tool.availability) {
        Availability.Available -> "已桥接" to StatusTone.Ready
        Availability.UnsupportedOutput -> "输出未适配（UnsupportedOutput）" to StatusTone.Pending
        Availability.MissingPermission -> "缺少许可" to StatusTone.Pending
        Availability.Disabled -> "已停用" to StatusTone.Neutral
        Availability.ExcludedByFlavor -> "当前发行版不可用" to StatusTone.Neutral
    }
    NoemaSettingsRow(
        tool.title.ifBlank { tool.name },
        tool.name.takeIf { it != tool.title && tool.title.isNotBlank() },
        NoemaIcon.Code,
    ) {
        StatusPill(label, tone)
    }
}

@Composable
private fun McpServerForm(
    profile: McpServerEntity?,
    onSave: suspend (McpServerDraft) -> Boolean,
    onDismiss: () -> Unit,
) {
    var name by remember(profile) { mutableStateOf(profile?.displayName.orEmpty()) }
    var endpoint by remember(profile) { mutableStateOf(profile?.endpoint.orEmpty()) }
    var requiresKey by remember(profile) { mutableStateOf(profile?.requiresCredential ?: false) }
    var legacy by remember(profile) { mutableStateOf(profile?.allowLegacy ?: false) }
    var submitting by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val draft = McpServerDraft(name.trim(), endpoint.trim(), requiresKey, legacy)
    val validName = draft.displayName.safeMcpLabel(40)
    val validEndpoint = draft.validatedEndpoint()
    AlertDialog(
        onDismissRequest = { if (!submitting) onDismiss() },
        title = { Text(if (profile == null) "添加远程 MCP 服务器" else "编辑远程 MCP 服务器") },
        text = {
            Column(
                Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small),
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { if (it.codePointCount(0, it.length) <= 40) name = it },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !submitting,
                    label = { Text("连接名称") },
                    singleLine = true,
                    isError = name.isNotEmpty() && !validName,
                    supportingText = {
                        Text(if (draft.displayName.isNotEmpty() && !validName) "名称包含无效字符" else "最多 40 个字符")
                    },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                )
                OutlinedTextField(
                    value = endpoint,
                    onValueChange = { if (it.length <= 2048) endpoint = it },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !submitting,
                    label = { Text("服务器 HTTPS 地址") },
                    singleLine = true,
                    isError = endpoint.isNotBlank() && validEndpoint == null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                )
                if (endpoint.isNotBlank() && validEndpoint == null) {
                    Text("填写不含凭据、查询参数和片段的 HTTPS 地址", style = NoemaTypography.Micro, color = NoemaColors.Danger)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = requiresKey, onCheckedChange = { requiresKey = it }, enabled = !submitting)
                    Text("使用服务器专用 API Key", style = NoemaTypography.BodySmall)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = legacy, onCheckedChange = { legacy = it }, enabled = !submitting)
                    Text("允许已识别的旧版 HTTP + SSE", style = NoemaTypography.BodySmall)
                }
                if (failed) {
                    Text("无法保存服务器配置，请检查地址和本机存储。", style = NoemaTypography.Micro, color = NoemaColors.Danger)
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !submitting && validName && validEndpoint != null,
                onClick = {
                    submitting = true
                    failed = false
                    scope.launch {
                        if (onSave(draft)) onDismiss() else {
                            submitting = false
                            failed = true
                        }
                    }
                },
            ) { Text("保存配置") }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !submitting) { Text("取消") } },
    )
}

@Composable
private fun McpRemoveDialog(
    profile: McpServerEntity,
    onRemove: suspend () -> Boolean,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var working by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = { if (!working) onDismiss() },
        title = { Text("移除远程服务器") },
        text = {
            Text(if (failed) "无法移除连接，请重试。" else "移除 ${profile.displayName} 的本机连接配置，停止发现和调用其工具。")
        },
        confirmButton = {
            TextButton(
                enabled = !working,
                onClick = {
                    working = true
                    scope.launch {
                        if (onRemove()) onDismiss() else {
                            working = false
                            failed = true
                        }
                    }
                },
            ) { Text("移除", color = NoemaColors.Danger) }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !working) { Text("取消") } },
    )
}

private fun McpSettingsStatus.label(): String = when (this) {
    McpSettingsStatus.Unprobed -> "未探测"
    McpSettingsStatus.Probing -> "正在获取工具清单"
    McpSettingsStatus.Ready -> "工具清单已核验"
    McpSettingsStatus.NeedsCredential -> "需要有效的服务器凭据"
    McpSettingsStatus.Incompatible -> "协议不兼容"
    McpSettingsStatus.Failed -> "探测失败"
    McpSettingsStatus.Disabled -> "已停用"
}

private fun McpSettingsStatus.tone(): StatusTone = when (this) {
    McpSettingsStatus.Ready -> StatusTone.Ready
    McpSettingsStatus.Probing -> StatusTone.Active
    McpSettingsStatus.NeedsCredential -> StatusTone.Pending
    McpSettingsStatus.Incompatible, McpSettingsStatus.Failed -> StatusTone.Danger
    McpSettingsStatus.Unprobed, McpSettingsStatus.Disabled -> StatusTone.Neutral
}
