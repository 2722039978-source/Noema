package dev.noema.app

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import dev.noema.design.NoemaAction
import dev.noema.design.NoemaActionVariant
import dev.noema.design.NoemaColors
import dev.noema.design.NoemaIcon
import dev.noema.design.NoemaSettingsGroup
import dev.noema.design.NoemaSettingsRow
import dev.noema.design.NoemaShapes
import dev.noema.design.NoemaSpacing
import dev.noema.design.NoemaTypography
import dev.noema.design.StatusPill
import dev.noema.design.StatusTone
import dev.noema.skills.DiffStatus
import dev.noema.skills.SkillUiPayload
import dev.noema.workspace.DiffLineKind
import dev.noema.workspace.DiffPreviewLimit
import dev.noema.workspace.FileDigest
import dev.noema.workspace.LineEnding
import dev.noema.workspace.WorkspaceComparison
import dev.noema.workspace.WorkspaceDiff
import dev.noema.workspace.WorkspaceDiffLine
import kotlinx.coroutines.launch

internal enum class WorkspaceRootCapability { Managed, SafReadOnly, SafWritable, Revoked }
internal enum class WorkspaceDraftAction { Publish, SaveCopy, Overwrite, Undo }

internal data class WorkspaceRootItem(
    val workspaceId: String,
    val name: String,
    val capability: WorkspaceRootCapability,
    val grantLabel: String,
    val canReauthorize: Boolean = false,
)

internal data class WorkspaceEntryItem(
    val resourceId: String,
    val name: String,
    val isDirectory: Boolean,
    val byteCount: Long? = null,
)

internal data class WorkspaceBreadcrumb(val resourceId: String?, val name: String)

internal data class WorkspaceDraftItem(
    val summary: SkillUiPayload.CodeDiffSummary,
    val turnId: String,
    val name: String,
    val actions: Set<WorkspaceDraftAction>,
)

internal data class WorkspaceFilesModel(
    val root: WorkspaceRootItem,
    val entries: List<WorkspaceEntryItem>,
    val drafts: List<WorkspaceDraftItem>,
    val breadcrumbs: List<WorkspaceBreadcrumb> = emptyList(),
    val feedback: String? = null,
)

internal data class WorkspaceDiffModel(val name: String, val comparison: WorkspaceComparison)

internal data class WorkspaceAuditItem(
    val opId: String?,
    val name: String,
    val state: String,
    val beforeSha: String? = null,
    val afterSha: String? = null,
    val details: String? = null,
    val canRestoreBackup: Boolean = false,
    val calendarEventRef: String? = null,
)

internal data class WorkspaceAuditModel(
    val items: List<WorkspaceAuditItem>,
    val undoableCount: Int,
    val feedback: String? = null,
    val modelId: String? = null,
    val modelOrigin: String? = null,
)

internal data class WorkspaceApprovalPrompt(
    val id: String,
    val title: String,
    val details: List<String>,
    val approveLabel: String,
)

@Composable
internal fun WorkspacesScreen(
    roots: List<WorkspaceRootItem>,
    onBack: () -> Unit,
    onOpenRoot: (String) -> Unit,
    onChooseSaf: () -> Unit,
    onCreateManaged: () -> Unit,
    onReauthorize: (String) -> Unit,
) {
    WorkspacePage("工作区", onBack) {
        item {
            NoemaSettingsGroup("添加工作区") {
                ActionRow(Modifier.padding(NoemaSpacing.Medium)) {
                    NoemaAction("新建自管工作区", onCreateManaged, NoemaActionVariant.Primary)
                    NoemaAction("选择系统目录", onChooseSaf)
                }
            }
        }
        item { WorkspaceSection("项目与目录") }
        if (roots.isEmpty()) item { WorkspaceMessage("暂无已授权的工作区") }
        items(roots, key = WorkspaceRootItem::workspaceId) { root ->
            NoemaSettingsGroup {
                NoemaSettingsRow(root.name, root.grantLabel, NoemaIcon.Folder, onClick = { onOpenRoot(root.workspaceId) }) {
                    WorkspaceAccessPill(root.capability)
                }
                if (root.canReauthorize) {
                    ActionRow(Modifier.padding(horizontal = NoemaSpacing.Content)) {
                        NoemaAction("重新授权", { onReauthorize(root.workspaceId) }, NoemaActionVariant.Primary)
                    }
                }
            }
        }
    }
}

@Composable
internal fun ManagedWorkspaceNameDialog(onDismiss: () -> Unit, onCreate: suspend (String) -> Boolean) {
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf("") }
    var working by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = { if (!working) onDismiss() },
        title = { Text("新建自管工作区") },
        text = {
            OutlinedTextField(name, {
                if (it.length <= 64) {
                    name = it
                    error = false
                }
            },
                label = { Text("项目名称") }, singleLine = true, enabled = !working, isError = error,
                supportingText = if (error) ({ Text("无法创建工作区，请检查名称和可用存储") }) else null,
            )
        },
        confirmButton = {
            TextButton(onClick = {
                working = true
                scope.launch {
                    try { error = !onCreate(name) } finally { working = false }
                }
            }, enabled = name.isNotBlank() && !working) { Text("创建") }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !working) { Text("取消") } },
    )
}

@Composable
internal fun WorkspaceFilesScreen(
    model: WorkspaceFilesModel?,
    onBack: () -> Unit,
    onSelectDirectory: (String?) -> Unit,
    onOpenFile: (WorkspaceEntryItem) -> Unit = {},
    onOpenDraft: (String) -> Unit,
    onOpenAudit: (String) -> Unit,
    onDraftAction: (String, WorkspaceDraftAction) -> Unit,
    onReauthorize: () -> Unit,
    approval: WorkspaceApprovalPrompt?,
    onApprove: (String) -> Unit,
    onCancel: (String) -> Unit,
    onCreateDraft: (suspend (name: String, content: String) -> Boolean)? = null,
    onUseForNextTask: (() -> Unit)? = null,
) {
    val canCreate = model?.root?.capability == WorkspaceRootCapability.Managed && onCreateDraft != null
    var editingDraft by remember(model?.root?.workspaceId, canCreate) { mutableStateOf(false) }
    WorkspacePage(model?.root?.name ?: "文件与草稿", onBack) {
        if (model == null) {
            item { WorkspaceMessage("工作区已移除或当前无权访问", NoemaIcon.Warning) }
            return@WorkspacePage
        }
        item {
            NoemaSettingsGroup("访问权限") {
                NoemaSettingsRow(model.root.grantLabel, icon = NoemaIcon.Shield) {
                    WorkspaceAccessPill(model.root.capability)
                }
                model.feedback?.let { WorkspaceHint(it, Modifier.padding(horizontal = NoemaSpacing.Content)) }
                if (onUseForNextTask != null || model.root.canReauthorize || canCreate) {
                    ActionRow(Modifier.padding(NoemaSpacing.Medium)) {
                        if (onUseForNextTask != null) NoemaAction("下一轮使用此目录（一次）", onUseForNextTask)
                        if (model.root.canReauthorize) NoemaAction("重新授权", onReauthorize, NoemaActionVariant.Primary)
                        if (canCreate) NoemaAction("新建文本草稿", { editingDraft = true }, NoemaActionVariant.Primary)
                    }
                }
            }
        }
        if (model.breadcrumbs.isNotEmpty()) {
            item {
                NoemaSettingsGroup("当前位置") {
                    ActionRow(Modifier.padding(NoemaSpacing.Medium)) {
                        model.breadcrumbs.forEachIndexed { index, directory ->
                            if (index == model.breadcrumbs.lastIndex) {
                                NoemaAction(directory.name, { onSelectDirectory(directory.resourceId) }, NoemaActionVariant.Primary)
                            } else {
                                NoemaAction(directory.name, { onSelectDirectory(directory.resourceId) })
                            }
                        }
                    }
                }
            }
        }
        if (model.drafts.isNotEmpty()) {
            item { WorkspaceSection("草稿与改动") }
            items(model.drafts, key = { "draft:${it.summary.opId}" }) { draft ->
                DraftRow(draft, onOpenDraft, onOpenAudit, onDraftAction)
            }
        }
        item { WorkspaceSection("目录文件") }
        if (model.entries.isEmpty()) item { WorkspaceMessage("暂无可查看的文件") }
        items(model.entries, key = { "file:${it.resourceId}" }) { file ->
            val subtitle = if (file.isDirectory) "目录" else file.byteCount?.let { "$it 字节" } ?: "文件"
            val open = {
                if (file.isDirectory) onSelectDirectory(file.resourceId) else onOpenFile(file)
            }
            NoemaSettingsGroup {
                NoemaSettingsRow(
                    file.name, subtitle,
                    if (file.isDirectory) NoemaIcon.Folder else NoemaIcon.Document,
                    onClick = open,
                )
            }
        }
    }
    WorkspaceConfirmation(approval, onApprove, onCancel)
    if (editingDraft && canCreate) {
        ManagedDraftEditor(onCreateDraft, onDismiss = { editingDraft = false })
    }
}

@Composable
private fun ManagedDraftEditor(
    onCreate: suspend (name: String, content: String) -> Boolean,
    onDismiss: () -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var content by remember { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val targetName = name.trim()
    val validName = targetName.isNotEmpty() && targetName != "." && targetName != ".." &&
        targetName.none { it == '/' || it == '\\' || it.isISOControl() }
    val fits = remember(content) { content.encodeToByteArray().size <= WorkspaceDiff.MaxTextBytes }
    val save = {
        saving = true
        failed = false
        scope.launch {
            if (onCreate(targetName, content)) onDismiss()
            else {
                saving = false
                failed = true
            }
        }
    }
    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text("新建文本草稿") },
        text = {
            Column(
                Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small),
            ) {
                WorkspaceHint("如果自管工作区已有同名文件，会为该文件暂存候选版本。")
                OutlinedTextField(
                    value = name,
                    onValueChange = { if (it.length <= 255) name = it },
                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = "草稿文件名" },
                    enabled = !saving,
                    label = { Text("文件名") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                    isError = name.isNotEmpty() && !validName,
                )
                OutlinedTextField(
                    value = content,
                    onValueChange = { if (it.length <= WorkspaceDiff.MaxTextBytes) content = it },
                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = "草稿内容" },
                    enabled = !saving,
                    label = { Text("文本内容") },
                    minLines = 3,
                    maxLines = 8,
                    isError = !fits,
                )
                if (!fits) WorkspaceHint("草稿文本超过 512 KiB")
                if (failed) WorkspaceHint("未能保存草稿，检查文件名或存储空间后重试。")
            }
        },
        confirmButton = {
            TextButton(onClick = { save() }, enabled = validName && fits && !saving) {
                Text(if (saving) "正在保存草稿" else "保存草稿")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !saving) { Text("取消") }
        },
    )
}

@Composable
private fun DraftRow(
    draft: WorkspaceDraftItem,
    onOpenDraft: (String) -> Unit,
    onOpenAudit: (String) -> Unit,
    onDraftAction: (String, WorkspaceDraftAction) -> Unit,
) {
    val opId = draft.summary.opId
    var more by remember(opId) { mutableStateOf(false) }
    val counts = if (draft.summary.addedLines != null && draft.summary.removedLines != null) {
        "+${draft.summary.addedLines} −${draft.summary.removedLines}"
    } else null
    NoemaSettingsGroup {
        val status = draft.summary.status
        NoemaSettingsRow(draft.name, counts, NoemaIcon.Diff, onClick = { onOpenDraft(opId) }) {
            StatusPill(diffStatus(status), diffTone(status))
        }
        ActionRow(Modifier.padding(horizontal = NoemaSpacing.Medium, vertical = NoemaSpacing.ExtraSmall)) {
            if (WorkspaceDraftAction.Publish in draft.actions) {
                NoemaAction("提交草稿", { onDraftAction(opId, WorkspaceDraftAction.Publish) }, NoemaActionVariant.Primary)
            }
            if (WorkspaceDraftAction.SaveCopy in draft.actions) {
                NoemaAction("另存新文件", { onDraftAction(opId, WorkspaceDraftAction.SaveCopy) }, NoemaActionVariant.Primary)
            }
            if (WorkspaceDraftAction.Undo in draft.actions) {
                NoemaAction("撤销本轮改动", { onDraftAction(opId, WorkspaceDraftAction.Undo) })
            }
            NoemaAction("本轮审计", { onOpenAudit(draft.turnId) })
            if (WorkspaceDraftAction.Overwrite in draft.actions) {
                if (more) {
                    NoemaAction("覆盖原文件", { onDraftAction(opId, WorkspaceDraftAction.Overwrite) }, NoemaActionVariant.Danger)
                } else {
                    NoemaAction("更多", { more = true })
                }
            }
        }
    }
}

@Composable
internal fun WorkspaceDiffScreen(model: WorkspaceDiffModel?, onBack: () -> Unit) {
    var view by remember(model) { mutableStateOf(DiffView.Changes) }
    var limit by remember(model, view) { mutableIntStateOf(200) }
    WorkspacePage("逐行差异", onBack) {
        if (model == null) {
            item { WorkspaceMessage("变更记录不可访问", NoemaIcon.Warning) }
            return@WorkspacePage
        }
        val comparison = model.comparison
        item {
            NoemaSettingsGroup("变更概览") {
                NoemaSettingsRow(model.name, icon = NoemaIcon.Diff)
                Column(
                    Modifier.padding(start = NoemaSpacing.Content, end = NoemaSpacing.Content, bottom = NoemaSpacing.Content),
                    verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small),
                ) {
                    DigestLine("基线", comparison.before)
                    DigestLine("候选", comparison.after)
                }
            }
        }
        if (comparison is WorkspaceComparison.Summary) {
            item {
                WorkspaceMessage(when (comparison.reason) {
                    DiffPreviewLimit.NonText -> "二进制或未知编码。可以对照字节数与 SHA-256。"
                    DiffPreviewLimit.Size -> "变更超过逐行预览上限。可以对照字节数与 SHA-256。"
                }, NoemaIcon.Code)
            }
            return@WorkspacePage
        }
        comparison as WorkspaceComparison.Text
        item {
            NoemaSettingsGroup("预览") {
                Column(
                    Modifier.padding(NoemaSpacing.Medium),
                    verticalArrangement = Arrangement.spacedBy(NoemaSpacing.ExtraSmall),
                ) {
                    Text("+${comparison.addedLines}  −${comparison.removedLines}", style = NoemaTypography.Code)
                    if (comparison.addedLines == 0 && comparison.removedLines == 0 &&
                        comparison.before != null && comparison.after != null && comparison.before != comparison.after
                    ) WorkspaceHint("文本相同，原始字节不同")
                    ActionRow {
                        DiffView.entries.forEach { option ->
                            val variant = if (option == view) NoemaActionVariant.Primary else NoemaActionVariant.Outlined
                            NoemaAction(option.label, { view = option }, variant)
                        }
                    }
                }
            }
        }
        val lines = when (view) {
            DiffView.Changes -> comparison.lines
            DiffView.Base -> comparison.lines.filter { it.oldNumber != null }
            DiffView.Candidate -> comparison.lines.filter { it.newNumber != null }
        }
        items(lines.take(limit)) { line -> DiffRow(line, view) }
        if (limit < lines.size) item {
            NoemaAction("再显示 ${minOf(200, lines.size - limit)} 行", { limit += 200 })
        }
    }
}

@Composable
private fun DiffRow(line: WorkspaceDiffLine, view: DiffView) {
    val kind = if (view == DiffView.Changes) line.kind else DiffLineKind.Context
    val (background, ink, mark) = when (kind) {
        DiffLineKind.Context -> Triple(NoemaColors.Canvas, NoemaColors.Ink, " ")
        DiffLineKind.Added -> Triple(NoemaColors.DiffAddSurface, NoemaColors.DiffAddInk, "+")
        DiffLineKind.Removed -> Triple(NoemaColors.DiffRemoveSurface, NoemaColors.DiffRemoveInk, "−")
    }
    val old = line.oldNumber?.toString() ?: " "
    val new = line.newNumber?.toString() ?: " "
    val numbers = when (view) {
        DiffView.Changes -> "$old / $new"
        DiffView.Base -> old
        DiffView.Candidate -> new
    }
    val suffix = when (line.ending) {
        LineEnding.Lf -> ""
        LineEnding.CrLf -> " ␍↵"
        LineEnding.Cr -> " ␍"
        LineEnding.None -> " · 无行尾"
    }
    Row(
        Modifier.fillMaxWidth().background(background, NoemaShapes.Control).padding(NoemaSpacing.Small),
        horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small),
    ) {
        Text(numbers, style = NoemaTypography.Hash, color = NoemaColors.InkMuted)
        Text("$mark ${line.text}$suffix", style = NoemaTypography.Code, color = ink)
    }
}

private enum class DiffView(val label: String) { Changes("差异"), Base("基线"), Candidate("候选") }

@Composable
internal fun WorkspaceAuditScreen(
    model: WorkspaceAuditModel?,
    onBack: () -> Unit,
    onOpenDraft: (String) -> Unit,
    onUndo: () -> Unit,
    approval: WorkspaceApprovalPrompt?,
    onApprove: (String) -> Unit,
    onCancel: (String) -> Unit,
    onRestoreBackup: (String) -> Unit = {},
    onOpenCalendar: (String) -> Unit = {},
) {
    WorkspacePage("整轮审计与撤销", onBack) {
        if (model == null) {
            item { WorkspaceMessage("审计记录不可访问", NoemaIcon.Warning) }
            return@WorkspacePage
        }
        if (model.modelId != null || model.modelOrigin != null) {
            item {
                NoemaSettingsGroup("本轮模型") {
                    NoemaSettingsRow(model.modelId ?: "请求域名", icon = NoemaIcon.Model)
                    model.modelOrigin?.let {
                        Text(
                            it,
                            Modifier.padding(start = NoemaSpacing.Content, end = NoemaSpacing.Content, bottom = NoemaSpacing.Medium),
                            style = NoemaTypography.Hash,
                            color = NoemaColors.InkMuted,
                        )
                    }
                }
            }
        }
        if (model.feedback != null || model.undoableCount > 0) {
            item {
                NoemaSettingsGroup("撤销") {
                    Column(Modifier.padding(NoemaSpacing.Content), verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
                        model.feedback?.let { WorkspaceHint(it) }
                        if (model.undoableCount > 0) {
                            NoemaAction("撤销本轮文件 · ${model.undoableCount} 项", onUndo, NoemaActionVariant.Danger)
                            WorkspaceHint("撤销逐项复核身份、版本与 SHA-256。SAF 副本与覆盖回执可供人工处理。")
                        }
                    }
                }
            }
        }
        item { WorkspaceSection("操作回执") }
        if (model.items.isEmpty()) item { WorkspaceMessage("本轮暂无文件操作记录") }
        items(model.items) { entry ->
            val open: (() -> Unit)? = entry.opId?.let { id -> { onOpenDraft(id) } }
            val restoreId = entry.opId?.takeIf { entry.canRestoreBackup }
            val calendarRef = entry.calendarEventRef
            NoemaSettingsGroup {
                val icon = if (calendarRef != null) NoemaIcon.Calendar else NoemaIcon.Clipboard
                NoemaSettingsRow(entry.name, entry.state, icon, onClick = open)
                if (entry.beforeSha != null || entry.afterSha != null || entry.details != null) {
                    Column(
                        Modifier.padding(start = NoemaSpacing.Content, end = NoemaSpacing.Content, bottom = NoemaSpacing.Medium),
                        verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small),
                    ) {
                        entry.beforeSha?.let { Text("修改前 $it", style = NoemaTypography.Hash, color = NoemaColors.InkMuted) }
                        entry.afterSha?.let { Text("核验后 $it", style = NoemaTypography.Hash, color = NoemaColors.InkMuted) }
                        entry.details?.let { WorkspaceHint(it) }
                    }
                }
                if (restoreId != null || calendarRef != null) {
                    ActionRow(Modifier.padding(horizontal = NoemaSpacing.Content)) {
                        if (restoreId != null) NoemaAction("将备份另存为草稿", { onRestoreBackup(restoreId) })
                        if (calendarRef != null) NoemaAction("在日历中看", { onOpenCalendar(calendarRef) })
                    }
                }
            }
        }
    }
    WorkspaceConfirmation(approval, onApprove, onCancel)
}

@Composable
private fun WorkspaceConfirmation(
    prompt: WorkspaceApprovalPrompt?,
    onApprove: (String) -> Unit,
    onCancel: (String) -> Unit,
) {
    if (prompt == null) return
    TrustedAlertDialog(
        challenge = prompt.id,
        onInvalidated = { onCancel(prompt.id) },
        title = { Text(prompt.title) },
        text = {
            Column(
                Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small),
            ) {
                prompt.details.forEach { Text(it, style = NoemaTypography.BodySmall) }
            }
        },
        confirmButton = { confirmation ->
            TextButton(onClick = { confirmation.approve { onApprove(prompt.id) } }) { Text(prompt.approveLabel) }
        },
        dismissButton = { confirmation ->
            TextButton(onClick = confirmation::invalidate) { Text("取消") }
        },
    )
}

@Composable
private fun WorkspacePage(title: String, onBack: () -> Unit, content: LazyListScope.() -> Unit) {
    DestinationPage(title, onBack) {
        LazyColumn(
            Modifier.fillMaxWidth().weight(1f),
            contentPadding = PaddingValues(NoemaSpacing.Content),
            verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small),
            content = content,
        )
    }
}

@Composable
private fun WorkspaceMessage(text: String, icon: NoemaIcon = NoemaIcon.Folder) {
    NoemaSettingsGroup {
        NoemaSettingsRow(text, icon = icon)
    }
}

@Composable
private fun WorkspaceSection(title: String) {
    Text(
        title,
        Modifier.padding(start = NoemaSpacing.ExtraSmall, top = NoemaSpacing.Small).semantics { heading() },
        style = NoemaTypography.Action,
        color = NoemaColors.Ink,
    )
}

@Composable
private fun WorkspaceAccessPill(capability: WorkspaceRootCapability) {
    val (label, tone) = when (capability) {
        WorkspaceRootCapability.Managed -> "自管" to StatusTone.Ready
        WorkspaceRootCapability.SafReadOnly -> "只读" to StatusTone.Neutral
        WorkspaceRootCapability.SafWritable -> "可写" to StatusTone.Ready
        WorkspaceRootCapability.Revoked -> "授权已失效" to StatusTone.Danger
    }
    StatusPill(label, tone)
}

@Composable
private fun ActionRow(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    FlowRow(
        modifier,
        horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small),
        verticalArrangement = Arrangement.spacedBy(NoemaSpacing.ExtraSmall),
    ) { content() }
}

@Composable
private fun WorkspaceHint(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier, style = NoemaTypography.Micro, color = NoemaColors.InkMuted)
}

@Composable
private fun DigestLine(label: String, digest: FileDigest?) {
    val value = digest?.let { "${it.byteCount} 字节 · ${it.sha256}" } ?: "不存在"
    Text("$label  $value", style = NoemaTypography.Hash, color = NoemaColors.InkMuted)
}

private fun diffStatus(status: DiffStatus): String = when (status) {
    DiffStatus.Draft -> "草稿"
    DiffStatus.ReadyForApproval -> "待确认"
    DiffStatus.Applying -> "正在写入"
    DiffStatus.AppliedVerified -> "写后已核验"
    DiffStatus.Conflict -> "检测到冲突"
    DiffStatus.Skipped -> "已跳过"
    DiffStatus.Undone -> "已撤销"
    DiffStatus.EffectUnknown -> "等待对账"
}

private fun diffTone(status: DiffStatus): StatusTone = when (status) {
    DiffStatus.Draft, DiffStatus.Skipped, DiffStatus.Undone -> StatusTone.Neutral
    DiffStatus.ReadyForApproval, DiffStatus.EffectUnknown -> StatusTone.Pending
    DiffStatus.Applying -> StatusTone.Active
    DiffStatus.AppliedVerified -> StatusTone.Ready
    DiffStatus.Conflict -> StatusTone.Danger
}
