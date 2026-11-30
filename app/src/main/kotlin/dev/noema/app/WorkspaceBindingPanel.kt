package dev.noema.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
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
import dev.noema.storage.AndroidWorkspaceStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun WorkspaceBindingCapsule(
    store: AndroidWorkspaceStore,
    authorization: WorkspaceTurnAuthorization,
    page: VisibleConversationPage,
    onOpenWorkspaces: () -> Unit,
) {
    val roots by remember(store) { store.roots() }.collectAsStateWithLifecycle(emptyList())
    val bindings by authorization.managedBindings.collectAsStateWithLifecycle()
    val safSelection by authorization.safSelection.collectAsStateWithLifecycle()
    val binding = bindings[page.conversationId]
    val oneTurn = safSelection?.takeIf { it.matches(page) }?.root
    val managed = roots.firstOrNull { it.workspaceId == binding?.workspaceId && it.backendKind == "Managed" && it.grantState == "Granted" }
    val current = oneTurn ?: managed
    val tone = if (current == null) StatusTone.Neutral else StatusTone.Active
    var open by remember(page.id) { mutableStateOf(false) }
    Surface(
        onClick = { open = true },
        modifier = Modifier.widthIn(max = 170.dp).padding(horizontal = NoemaSpacing.ExtraSmall)
            .semantics { contentDescription = "工作区 · ${current?.displayName ?: "未挂载工作区"}" },
        shape = NoemaShapes.Pill,
        color = tone.background,
    ) {
        Row(
            Modifier.padding(horizontal = NoemaSpacing.Medium, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.ExtraSmall),
        ) {
            IconGlyph(NoemaIcon.Folder, Modifier.size(16.dp), color = tone.foreground)
            Text(current?.displayName ?: "未挂载工作区", Modifier.weight(1f, fill = false),
                maxLines = 1, overflow = TextOverflow.Ellipsis, style = NoemaTypography.Micro, color = tone.foreground)
            IconGlyph(NoemaIcon.ChevronRight, Modifier.size(14.dp), color = tone.foreground)
        }
    }
    if (!open) return

    val scope = rememberCoroutineScope()
    var create by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var feedback by remember { mutableStateOf<String?>(null) }
    var projectName by remember { mutableStateOf("") }
    var newAutomatic by remember { mutableStateOf(true) }
    val dismiss = { open = false }
    TrustedSettingsDialog(onDismiss = dismiss, onUntrusted = dismiss, busy = busy) { isTrusted ->
        Box(Modifier.fillMaxSize().safeDrawingPadding().padding(NoemaSpacing.Content), contentAlignment = Alignment.Center) {
            Surface(Modifier.widthIn(max = 520.dp).fillMaxWidth(), shape = NoemaShapes.Card, color = NoemaColors.Surface) {
                Column(Modifier.heightIn(max = 580.dp).verticalScroll(rememberScrollState()).padding(NoemaSpacing.Content),
                    verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Medium)) {
                    Text("挂载工作区", style = NoemaTypography.Title, color = NoemaColors.Ink)
                    NoemaSettingsGroup {
                        NoemaSettingsRow("自管工作区免逐次确认，保留一键撤销", "开启后，此对话可读写自管文件并向当前模型回传。", NoemaIcon.Shield) {
                            Switch(checked = binding?.autoApprove?.takeIf { managed != null } ?: newAutomatic, onCheckedChange = { enabled ->
                                if (!isTrusted()) dismiss()
                                else {
                                    newAutomatic = enabled
                                    if (managed != null) authorization.setAutomatic(page, enabled)
                                }
                            })
                        }
                    }
                    val managedRoots = roots.filter { it.backendKind == "Managed" && it.grantState == "Granted" }
                    NoemaSettingsGroup("自管项目") {
                        managedRoots.forEachIndexed { index, root ->
                            if (index > 0) NoemaSettingsDivider()
                            NoemaSettingsRow(root.displayName, "绑定后可多轮使用", NoemaIcon.Folder, onClick = {
                                if (isTrusted()) authorization.bindManaged(page, root, binding?.autoApprove ?: newAutomatic)
                                dismiss()
                            }) {
                                if (root.workspaceId == current?.workspaceId) StatusPill("当前", StatusTone.Active)
                            }
                        }
                        if (managedRoots.isEmpty()) NoemaSettingsRow("暂无项目", icon = NoemaIcon.Folder)
                    }
                    val externalRoots = roots.filter { it.backendKind == "SAF" && it.grantState == "Granted" }
                    if (externalRoots.isNotEmpty()) NoemaSettingsGroup("外部目录") {
                        externalRoots.forEachIndexed { index, root ->
                            if (index > 0) NoemaSettingsDivider()
                            NoemaSettingsRow(root.displayName, "仅下一轮可用，操作和回传需确认", NoemaIcon.Folder, onClick = {
                                if (isTrusted() && page.isVisible()) authorization.grant(page, root)
                                dismiss()
                            }) {
                                if (root.workspaceId == current?.workspaceId) StatusPill("下一轮", StatusTone.Pending)
                            }
                        }
                    }
                    if (create) {
                        OutlinedTextField(projectName, { if (it.length <= 64) projectName = it },
                            label = { Text("项目名称") }, singleLine = true, modifier = Modifier.fillMaxWidth(), enabled = !busy)
                        NoemaAction("创建并挂载", {
                            if (!isTrusted()) dismiss()
                            else {
                                busy = true
                                scope.launch {
                                    try {
                                        val created = store.addManaged(projectName)
                                        if (isTrusted()) authorization.bindManaged(page, created, binding?.autoApprove ?: newAutomatic)
                                        dismiss()
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (_: Exception) {
                                        feedback = "无法创建工作区，请检查名称和可用存储"
                                    } finally {
                                        busy = false
                                    }
                                }
                            }
                        }, NoemaActionVariant.Primary, enabled = projectName.isNotBlank() && !busy)
                    }
                    feedback?.let { Text(it, style = NoemaTypography.BodySmall, color = NoemaColors.InkMuted) }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small),
                        verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
                        if (!create) NoemaAction("新建项目", { create = true }, NoemaActionVariant.Primary)
                        if (current != null) NoemaAction("解绑", {
                            if (isTrusted()) authorization.unbind(page)
                            dismiss()
                        }, enabled = !busy)
                        NoemaAction("工作区管理", {
                            dismiss()
                            onOpenWorkspaces()
                        }, enabled = !busy)
                        NoemaAction("关闭", dismiss, enabled = !busy)
                    }
                }
            }
        }
    }
}
