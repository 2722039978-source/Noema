package dev.noema.app

import androidx.compose.ui.platform.LocalContext

import androidx.compose.ui.res.stringResource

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
    val credentialHeader: String? = null,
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
    @param:androidx.annotation.StringRes val error: Int? = null,
    val rejectedCount: Int = 0,
    val progress: dev.noema.mcp.McpProgress? = null,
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
    val labelContext = LocalContext.current
    var dialog by remember { mutableStateOf<McpSettingsDialog?>(null) }
    Column(verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Medium)) {
        NoemaSettingsGroup(stringResource(R.string.ui_remote_mcp)) {
            NoemaSettingsRow(
                if (servers.isEmpty()) labelContext.getString(R.string.label_no_remote_servers) else labelContext.getString(R.string.label_server_connection),
                labelContext.getString(R.string.label_enabled_servers_discover_protocol_metadata_automatically_approve),
                NoemaIcon.Network,
            )
            NoemaAction(
                stringResource(R.string.ui_add_server), { dialog = McpSettingsDialog.Edit(null) }, NoemaActionVariant.Primary,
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
    val labelContext = LocalContext.current
    val profile = server.profile
    var expanded by remember(profile.serverId) { mutableStateOf(false) }
    var showAllTools by remember(profile.serverId, server.tools) { mutableStateOf(false) }
    val state = if (profile.enabled) server.status else McpSettingsStatus.Disabled
    NoemaSettingsGroup {
        NoemaSettingsRow(profile.displayName, icon = NoemaIcon.Link) {
            Switch(
                checked = profile.enabled,
                onCheckedChange = onSetEnabled,
                modifier = Modifier.semantics { contentDescription = labelContext.getString(R.string.detail_enable, profile.displayName) },
            )
        }
        Column(
            Modifier.padding(start = NoemaSpacing.Content, end = NoemaSpacing.Content, bottom = NoemaSpacing.Content),
            verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small),
        ) {
            Text(profile.endpoint, style = NoemaTypography.Hash, color = NoemaColors.InkMuted)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
                StatusPill(state.label(labelContext), state.tone())
                server.protocolVersion?.let { StatusPill(it, StatusTone.Neutral) }
            }
            server.error?.let { Text(labelContext.getString(it, server.rejectedCount), style = NoemaTypography.Micro, color = NoemaColors.Attention) }
            server.progress?.let { Text(stringResource(R.string.ui_latest_progress) + it.completed + (it.total?.let { total -> " / " + total } ?: "")) }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
                NoemaAction(
                    if (state == McpSettingsStatus.Probing) labelContext.getString(R.string.label_discovering) else labelContext.getString(R.string.label_discover_tools), onProbe,
                    NoemaActionVariant.Primary,
                    enabled = profile.enabled && state != McpSettingsStatus.Probing,
                )
                NoemaAction(if (expanded) labelContext.getString(R.string.label_hide_details) else labelContext.getString(R.string.label_view_details), { expanded = !expanded })
            }
            if (expanded) {
                HorizontalDivider(color = NoemaColors.Hairline)
                if (profile.requiresCredential) {
                    val binding = remember(profile.serverId, profile.endpoint, profile.origin) {
                        runCatching { CredentialBinding.forMcp(profile.serverId, URI(profile.endpoint)) }
                            .getOrNull()?.takeIf { it.origin == profile.origin }
                    }
                    if (binding != null) {
                        Text(stringResource(R.string.ui_server_specific_key), style = NoemaTypography.Action, color = NoemaColors.Ink)
                        CredentialEditor(binding, credentials, onCredentialChanged = onCredentialChanged)
                    } else {
                        Text(stringResource(R.string.ui_could_not_verify_the_endpoint_check_the), style = NoemaTypography.Micro, color = NoemaColors.Danger)
                    }
                }
                if (server.tools.isNotEmpty()) {
                    Text(labelContext.getString(R.string.detail_discovered_tools, server.tools.size), style = NoemaTypography.Action, color = NoemaColors.Ink)
                    val displayed = if (showAllTools) server.tools else server.tools.take(8)
                    displayed.forEach { tool -> McpToolRow(tool) }
                    if (server.tools.size > 8) {
                        NoemaAction(if (showAllTools) labelContext.getString(R.string.label_show_fewer_tools) else labelContext.getString(R.string.label_show_all_tools), { showAllTools = !showAllTools })
                    }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
                    NoemaAction(stringResource(R.string.ui_edit_connection), onEdit)
                    NoemaAction(stringResource(R.string.ui_remove_server), onRemove, NoemaActionVariant.Danger)
                }
            }
        }
    }
}

@Composable
private fun McpToolRow(tool: McpSettingsTool) {
    val labelContext = LocalContext.current
    val (label, tone) = when (tool.availability) {
        Availability.Available -> labelContext.getString(R.string.label_bridged) to StatusTone.Ready
        Availability.UnsupportedOutput -> labelContext.getString(R.string.label_unsupported_output_unsupportedoutput) to StatusTone.Pending
        Availability.MissingPermission -> labelContext.getString(R.string.label_permission_missing) to StatusTone.Pending
        Availability.Disabled -> labelContext.getString(R.string.label_disabled) to StatusTone.Neutral
        Availability.ExcludedByFlavor -> labelContext.getString(R.string.label_unavailable_in_this_edition) to StatusTone.Neutral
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
    val labelContext = LocalContext.current
    var name by remember(profile) { mutableStateOf(profile?.displayName.orEmpty()) }
    var endpoint by remember(profile) { mutableStateOf(profile?.endpoint.orEmpty()) }
    var requiresKey by remember(profile) { mutableStateOf(profile?.requiresCredential ?: false) }
    var legacy by remember(profile) { mutableStateOf(profile?.allowLegacy ?: false) }
    var header by remember(profile) { mutableStateOf(profile?.credentialHeader.orEmpty()) }
    var submitting by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val draft = McpServerDraft(name.trim(), endpoint.trim(), requiresKey, legacy,
        header.trim().takeIf { requiresKey && it.isNotEmpty() })
    val validName = draft.displayName.safeMcpLabel(40)
    val validEndpoint = draft.validatedEndpoint()
    AlertDialog(
        onDismissRequest = { if (!submitting) onDismiss() },
        title = { Text(if (profile == null) labelContext.getString(R.string.label_add_remote_mcp_server) else labelContext.getString(R.string.label_edit_remote_mcp_server)) },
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
                    label = { Text(stringResource(R.string.ui_connection_name)) },
                    singleLine = true,
                    isError = name.isNotEmpty() && !validName,
                    supportingText = {
                        Text(if (draft.displayName.isNotEmpty() && !validName) labelContext.getString(R.string.label_the_name_contains_invalid_characters) else labelContext.getString(R.string.label_up_to_40_characters))
                    },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                )
                OutlinedTextField(
                    value = endpoint,
                    onValueChange = { if (it.length <= 2048) endpoint = it },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !submitting,
                    label = { Text(stringResource(R.string.ui_server_https_address)) },
                    singleLine = true,
                    isError = endpoint.isNotBlank() && validEndpoint == null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                )
                if (endpoint.isNotBlank() && validEndpoint == null) {
                    Text(stringResource(R.string.ui_enter_an_https_address_without_credentials_query), style = NoemaTypography.Micro, color = NoemaColors.Danger)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = requiresKey, onCheckedChange = { requiresKey = it }, enabled = !submitting)
                    Text(stringResource(R.string.ui_use_a_dedicated_server_api_key), style = NoemaTypography.BodySmall)
                }
                if (requiresKey) OutlinedTextField(header, { header = it.take(64) }, singleLine = true,
                    label = { Text(stringResource(R.string.ui_authentication_header_leave_empty_for_bearer)) },
                    isError = header.isNotBlank() && !validMcpCredentialHeader(header))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = legacy, onCheckedChange = { legacy = it }, enabled = !submitting)
                    Text(stringResource(R.string.ui_allow_recognized_legacy_http_sse), style = NoemaTypography.BodySmall)
                }
                if (failed) {
                    Text(stringResource(R.string.ui_could_not_save_server_settings_check_the), style = NoemaTypography.Micro, color = NoemaColors.Danger)
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !submitting && validName && validEndpoint != null &&
                    (draft.credentialHeader == null || validMcpCredentialHeader(draft.credentialHeader)),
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
            ) { Text(stringResource(R.string.ui_save_configuration)) }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !submitting) { Text(stringResource(R.string.ui_cancel)) } },
    )
}

@Composable
private fun McpRemoveDialog(
    profile: McpServerEntity,
    onRemove: suspend () -> Boolean,
    onDismiss: () -> Unit,
) {
    val labelContext = LocalContext.current
    val scope = rememberCoroutineScope()
    var working by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = { if (!working) onDismiss() },
        title = { Text(stringResource(R.string.ui_remove_remote_server)) },
        text = {
            Text(if (failed) labelContext.getString(R.string.label_unable_to_remove_the_connection_try_again) else labelContext.getString(R.string.detail_remove_the_local_configuration_for_and_stop_disc, profile.displayName))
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
            ) { Text(stringResource(R.string.ui_remove), color = NoemaColors.Danger) }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !working) { Text(stringResource(R.string.ui_cancel)) } },
    )
}

private fun McpSettingsStatus.label(context: android.content.Context): String = when (this) {
    McpSettingsStatus.Unprobed -> context.getString(R.string.state_not_checked)
    McpSettingsStatus.Probing -> context.getString(R.string.state_reading_tool_catalog)
    McpSettingsStatus.Ready -> context.getString(R.string.state_catalog_verified)
    McpSettingsStatus.NeedsCredential -> context.getString(R.string.state_valid_server_credentials_required)
    McpSettingsStatus.Incompatible -> context.getString(R.string.state_incompatible_protocol)
    McpSettingsStatus.Failed -> context.getString(R.string.state_server_check_failed)
    McpSettingsStatus.Disabled -> context.getString(R.string.state_disabled)
}

private fun McpSettingsStatus.tone(): StatusTone = when (this) {
    McpSettingsStatus.Ready -> StatusTone.Ready
    McpSettingsStatus.Probing -> StatusTone.Active
    McpSettingsStatus.NeedsCredential -> StatusTone.Pending
    McpSettingsStatus.Incompatible, McpSettingsStatus.Failed -> StatusTone.Danger
    McpSettingsStatus.Unprobed, McpSettingsStatus.Disabled -> StatusTone.Neutral
}
