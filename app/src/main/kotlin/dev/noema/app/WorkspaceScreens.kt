package dev.noema.app

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import dev.noema.design.NoemaColors
import dev.noema.design.NoemaShapes
import dev.noema.design.NoemaSpacing
import dev.noema.design.NoemaTypography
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
internal enum class WorkspaceDraftAction { Publish, SaveCopy, Overwrite }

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
    WorkspacePage("授权工作区", onBack) {
        item {
            ActionRow {
                Button(onClick = onChooseSaf) { Text("选择目录") }
                TextButton(onClick = onCreateManaged) { Text("新建自管工作区") }
            }
        }
        if (roots.isEmpty()) item { WorkspaceHint("暂无已授权的工作区") }
        items(roots, key = WorkspaceRootItem::workspaceId) { root ->
            WorkspaceRow(root.name, root.grantLabel) { onOpenRoot(root.workspaceId) }
            if (root.canReauthorize) {
                TextButton(onClick = { onReauthorize(root.workspaceId) }) { Text("重新授权") }
            }
        }
    }
}

@Composable
internal fun WorkspaceFilesScreen(
    model: WorkspaceFilesModel?,
    onBack: () -> Unit,
    onSelectDirectory: (String?) -> Unit,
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
            item { WorkspaceHint("工作区已移除或当前无权访问") }
            return@WorkspacePage
        }
        item {
            WorkspaceHint(model.root.grantLabel)
            model.feedback?.let { WorkspaceHint(it) }
            if (onUseForNextTask != null) {
                TextButton(onClick = onUseForNextTask) { Text("下一轮使用此工作区") }
            }
            if (model.root.canReauthorize) {
                TextButton(onClick = onReauthorize) { Text("重新授权") }
            }
            if (canCreate) {
                Button(onClick = { editingDraft = true }) { Text("新建文本草稿") }
            }
        }
        if (model.breadcrumbs.isNotEmpty()) {
            item {
                ActionRow {
                    model.breadcrumbs.forEach { directory ->
                        TextButton(onClick = { onSelectDirectory(directory.resourceId) }) { Text(directory.name) }
                    }
                }
            }
        }
        if (model.drafts.isNotEmpty()) {
            item { Text("草稿队列", style = NoemaTypography.Title) }
            items(model.drafts, key = { "draft:${it.summary.opId}" }) { draft ->
                DraftRow(draft, onOpenDraft, onOpenAudit, onDraftAction)
            }
        }
        item { Text("目录文件", style = NoemaTypography.Title) }
        if (model.entries.isEmpty()) item { WorkspaceHint("暂无可查看的文件") }
        items(model.entries, key = { "file:${it.resourceId}" }) { file ->
            val subtitle = if (file.isDirectory) "目录" else file.byteCount?.let { "$it 字节" } ?: "文件"
            val open = file.takeIf(WorkspaceEntryItem::isDirectory)?.let { directory ->
                { onSelectDirectory(directory.resourceId) }
            }
            WorkspaceRow(file.name, subtitle, open)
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
        " · +${draft.summary.addedLines} −${draft.summary.removedLines}"
    } else ""
    WorkspaceRow(draft.name, diffStatus(draft.summary.status) + counts) { onOpenDraft(opId) }
    ActionRow {
        TextButton(onClick = { onOpenAudit(draft.turnId) }) { Text("本轮审计") }
        if (WorkspaceDraftAction.Publish in draft.actions) {
            TextButton(onClick = { onDraftAction(opId, WorkspaceDraftAction.Publish) }) { Text("提交草稿") }
        }
        if (WorkspaceDraftAction.SaveCopy in draft.actions) {
            TextButton(onClick = { onDraftAction(opId, WorkspaceDraftAction.SaveCopy) }) { Text("另存新文件") }
        }
        if (WorkspaceDraftAction.Overwrite in draft.actions) {
            if (more) {
                TextButton(onClick = { onDraftAction(opId, WorkspaceDraftAction.Overwrite) }) {
                    Text("覆盖原文件", color = NoemaColors.Danger)
                }
            } else {
                TextButton(onClick = { more = true }) { Text("更多") }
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
            item { WorkspaceHint("变更记录不可访问") }
            return@WorkspacePage
        }
        val comparison = model.comparison
        item {
            Text(model.name, style = NoemaTypography.Title)
            DigestLine("基线", comparison.before)
            DigestLine("候选", comparison.after)
        }
        if (comparison is WorkspaceComparison.Summary) {
            item {
                WorkspaceHint(when (comparison.reason) {
                    DiffPreviewLimit.NonText -> "二进制或未知编码。可以对照字节数与 SHA-256。"
                    DiffPreviewLimit.Size -> "变更超过逐行预览上限。可以对照字节数与 SHA-256。"
                })
            }
            return@WorkspacePage
        }
        comparison as WorkspaceComparison.Text
        item {
            Text("+${comparison.addedLines}  −${comparison.removedLines}", style = NoemaTypography.Code)
            if (comparison.addedLines == 0 && comparison.removedLines == 0 &&
                comparison.before != null && comparison.after != null && comparison.before != comparison.after
            ) WorkspaceHint("文本相同，原始字节不同")
            ActionRow {
                DiffView.entries.forEach { option ->
                    if (option == view) Button(onClick = { view = option }) { Text(option.label) }
                    else TextButton(onClick = { view = option }) { Text(option.label) }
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
            TextButton(onClick = { limit += 200 }) { Text("再显示 ${minOf(200, lines.size - limit)} 行") }
        }
    }
}

@Composable
private fun DiffRow(line: WorkspaceDiffLine, view: DiffView) {
    val kind = if (view == DiffView.Changes) line.kind else DiffLineKind.Context
    val (background, ink, mark) = when (kind) {
        DiffLineKind.Context -> Triple(NoemaColors.Surface, NoemaColors.Ink, " ")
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
            item { WorkspaceHint("审计记录不可访问") }
            return@WorkspacePage
        }
        item {
            model.feedback?.let { WorkspaceHint(it) }
            if (model.undoableCount > 0) {
                Button(onClick = onUndo) { Text("撤销本轮文件 · ${model.undoableCount} 项") }
                WorkspaceHint("撤销逐项复核身份、版本与 SHA-256。SAF 副本与覆盖回执可供人工处理。")
            }
        }
        if (model.items.isEmpty()) item { WorkspaceHint("本轮暂无文件操作记录") }
        items(model.items) { entry ->
            val open: (() -> Unit)? = entry.opId?.let { id -> { onOpenDraft(id) } }
            WorkspaceRow(entry.name, entry.state, open)
            entry.beforeSha?.let { WorkspaceHint("修改前 $it") }
            entry.afterSha?.let { WorkspaceHint("核验后 $it") }
            entry.details?.let { WorkspaceHint(it) }
            if (entry.canRestoreBackup && entry.opId != null) {
                TextButton(onClick = { onRestoreBackup(entry.opId) }) { Text("将备份另存为草稿") }
            }
            entry.calendarEventRef?.let { ref ->
                TextButton(onClick = { onOpenCalendar(ref) }) { Text("在日历中看") }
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
    Column(
        Modifier.fillMaxSize().background(NoemaColors.Canvas).windowInsetsPadding(WindowInsets.safeDrawing),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(
            Modifier.widthIn(max = NoemaSpacing.ReadingWidth).fillMaxWidth()
                .heightIn(min = 56.dp).padding(horizontal = NoemaSpacing.Small),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack, modifier = Modifier.semantics { contentDescription = "返回" }) {
                NavIcon(NavShape.Back)
            }
            Text(title, Modifier.weight(1f), style = NoemaTypography.Title, color = NoemaColors.Ink)
        }
        HorizontalDivider(color = NoemaColors.Hairline)
        LazyColumn(
            Modifier.widthIn(max = NoemaSpacing.ReadingWidth).fillMaxWidth(),
            contentPadding = PaddingValues(NoemaSpacing.Content),
            verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small),
            content = content,
        )
    }
}

@Composable
private fun WorkspaceRow(title: String, subtitle: String, onClick: (() -> Unit)? = null) {
    val body: @Composable () -> Unit = {
        Column(
            Modifier.fillMaxWidth().heightIn(min = NoemaSpacing.TouchTarget).padding(NoemaSpacing.Medium),
            verticalArrangement = Arrangement.spacedBy(NoemaSpacing.ExtraSmall),
        ) {
            Text(title, style = NoemaTypography.Body, color = NoemaColors.Ink)
            WorkspaceHint(subtitle)
        }
    }
    if (onClick == null) Surface(shape = NoemaShapes.Card, color = NoemaColors.Surface, content = body)
    else Surface(onClick, shape = NoemaShapes.Card, color = NoemaColors.Surface, content = body)
}

@Composable
private fun ActionRow(content: @Composable () -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) { content() }
}

@Composable
private fun WorkspaceHint(text: String) {
    Text(text, style = NoemaTypography.Micro, color = NoemaColors.InkMuted)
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
