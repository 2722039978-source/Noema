package dev.noema.app

import androidx.compose.ui.platform.LocalContext

import androidx.compose.ui.res.stringResource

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
    onDeleteManaged: (suspend (String) -> Boolean)? = null,
) {
    val labelContext = LocalContext.current
    val scope = rememberCoroutineScope()
    var pending by remember { mutableStateOf<WorkspaceRootItem?>(null) }
    var blocked by remember { mutableStateOf(false) }
    val target = pending
    if (target != null) WorkspaceConfirmation(
        WorkspaceApprovalPrompt(target.workspaceId, labelContext.getString(R.string.label_delete_managed_workspace), listOf(target.name, labelContext.getString(R.string.label_this_removes_the_workspace_s_current_files)), labelContext.getString(R.string.label_delete)),
        onApprove = { id ->
            pending = null
            scope.launch { blocked = onDeleteManaged?.invoke(id) != true }
        },
        onCancel = { pending = null },
    )
    WorkspacePage(labelContext.getString(R.string.label_workspace), onBack) {
        item {
            NoemaSettingsGroup(stringResource(R.string.ui_add_workspace)) {
                ActionRow(Modifier.padding(NoemaSpacing.Medium)) {
                    NoemaAction(stringResource(R.string.ui_new_managed_workspace), onCreateManaged, NoemaActionVariant.Primary)
                    NoemaAction(stringResource(R.string.ui_choose_system_folder), onChooseSaf)
                }
            }
        }
        item { WorkspaceSection(labelContext.getString(R.string.label_projects_and_folders)) }
        if (blocked) item { WorkspaceMessage(labelContext.getString(R.string.label_reconcile_the_pending_workspace_operations_before_deleting)) }
        if (roots.isEmpty()) item { WorkspaceMessage(labelContext.getString(R.string.label_no_authorized_workspaces)) }
        items(roots, key = WorkspaceRootItem::workspaceId) { root ->
            NoemaSettingsGroup {
                NoemaSettingsRow(root.name, root.grantLabel, NoemaIcon.Folder, onClick = { onOpenRoot(root.workspaceId) }) {
                    WorkspaceAccessPill(root.capability)
                }
                if (root.capability == WorkspaceRootCapability.Managed && onDeleteManaged != null) {
                    ActionRow(Modifier.padding(horizontal = NoemaSpacing.Content)) {
                        NoemaAction(stringResource(R.string.ui_delete_workspace), { blocked = false; pending = root })
                    }
                }
                if (root.canReauthorize) {
                    ActionRow(Modifier.padding(horizontal = NoemaSpacing.Content)) {
                        NoemaAction(stringResource(R.string.ui_reauthorize), { onReauthorize(root.workspaceId) }, NoemaActionVariant.Primary)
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
        title = { Text(stringResource(R.string.ui_new_managed_workspace)) },
        text = {
            OutlinedTextField(name, {
                if (it.length <= 64) {
                    name = it
                    error = false
                }
            },
                label = { Text(stringResource(R.string.ui_project_name)) }, singleLine = true, enabled = !working, isError = error,
                supportingText = if (error) ({ Text(stringResource(R.string.ui_could_not_create_workspace_check_its_name)) }) else null,
            )
        },
        confirmButton = {
            TextButton(onClick = {
                working = true
                scope.launch {
                    try { error = !onCreate(name) } finally { working = false }
                }
            }, enabled = name.isNotBlank() && !working) { Text(stringResource(R.string.ui_create)) }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !working) { Text(stringResource(R.string.ui_cancel)) } },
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
    val labelContext = LocalContext.current
    val canCreate = model?.root?.capability == WorkspaceRootCapability.Managed && onCreateDraft != null
    var editingDraft by remember(model?.root?.workspaceId, canCreate) { mutableStateOf(false) }
    WorkspacePage(model?.root?.name ?: labelContext.getString(R.string.label_files_and_drafts), onBack) {
        if (model == null) {
            item { WorkspaceMessage(labelContext.getString(R.string.label_workspace_removed_or_inaccessible), NoemaIcon.Warning) }
            return@WorkspacePage
        }
        item {
            NoemaSettingsGroup(stringResource(R.string.ui_permissions)) {
                NoemaSettingsRow(model.root.grantLabel, icon = NoemaIcon.Shield) {
                    WorkspaceAccessPill(model.root.capability)
                }
                model.feedback?.let { WorkspaceHint(it, Modifier.padding(horizontal = NoemaSpacing.Content)) }
                if (onUseForNextTask != null || model.root.canReauthorize || canCreate) {
                    ActionRow(Modifier.padding(NoemaSpacing.Medium)) {
                        if (onUseForNextTask != null) NoemaAction(stringResource(R.string.ui_bind_this_folder_to_this_chat), onUseForNextTask)
                        if (model.root.canReauthorize) NoemaAction(stringResource(R.string.ui_reauthorize), onReauthorize, NoemaActionVariant.Primary)
                        if (canCreate) NoemaAction(stringResource(R.string.ui_new_text_draft), { editingDraft = true }, NoemaActionVariant.Primary)
                    }
                }
            }
        }
        if (model.breadcrumbs.isNotEmpty()) {
            item {
                NoemaSettingsGroup(stringResource(R.string.ui_current_location)) {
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
            item { WorkspaceSection(labelContext.getString(R.string.label_drafts_and_changes)) }
            items(model.drafts, key = { "draft:${it.summary.opId}" }) { draft ->
                DraftRow(draft, onOpenDraft, onOpenAudit, onDraftAction)
            }
        }
        item { WorkspaceSection(labelContext.getString(R.string.label_folder_files)) }
        if (model.entries.isEmpty()) item { WorkspaceMessage(labelContext.getString(R.string.label_no_files_to_show)) }
        items(model.entries, key = { "file:${it.resourceId}" }) { file ->
            val subtitle = if (file.isDirectory) labelContext.getString(R.string.label_folder) else file.byteCount?.let { labelContext.getString(R.string.detail_bytes, it) } ?: labelContext.getString(R.string.label_file)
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
    val labelContext = LocalContext.current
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
        title = { Text(stringResource(R.string.ui_new_text_draft)) },
        text = {
            Column(
                Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small),
            ) {
                WorkspaceHint(labelContext.getString(R.string.label_an_existing_file_with_this_name_receives))
                OutlinedTextField(
                    value = name,
                    onValueChange = { if (it.length <= 255) name = it },
                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = labelContext.getString(R.string.label_draft_filename) },
                    enabled = !saving,
                    label = { Text(stringResource(R.string.ui_file_name)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                    isError = name.isNotEmpty() && !validName,
                )
                OutlinedTextField(
                    value = content,
                    onValueChange = { if (it.length <= WorkspaceDiff.MaxTextBytes) content = it },
                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = labelContext.getString(R.string.label_draft_content) },
                    enabled = !saving,
                    label = { Text(stringResource(R.string.ui_text_content)) },
                    minLines = 3,
                    maxLines = 8,
                    isError = !fits,
                )
                if (!fits) WorkspaceHint(labelContext.getString(R.string.label_draft_exceeds_512_kib))
                if (failed) WorkspaceHint(labelContext.getString(R.string.label_unable_to_save_the_draft_check_the))
            }
        },
        confirmButton = {
            TextButton(onClick = { save() }, enabled = validName && fits && !saving) {
                Text(if (saving) labelContext.getString(R.string.label_saving_draft) else labelContext.getString(R.string.label_save_draft))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !saving) { Text(stringResource(R.string.ui_cancel)) }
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
            StatusPill(diffStatus(LocalContext.current, status), diffTone(status))
        }
        ActionRow(Modifier.padding(horizontal = NoemaSpacing.Medium, vertical = NoemaSpacing.ExtraSmall)) {
            if (WorkspaceDraftAction.Publish in draft.actions) {
                NoemaAction(stringResource(R.string.ui_commit_draft), { onDraftAction(opId, WorkspaceDraftAction.Publish) }, NoemaActionVariant.Primary)
            }
            if (WorkspaceDraftAction.SaveCopy in draft.actions) {
                NoemaAction(stringResource(R.string.ui_save_a_new_copy), { onDraftAction(opId, WorkspaceDraftAction.SaveCopy) }, NoemaActionVariant.Primary)
            }
            if (WorkspaceDraftAction.Undo in draft.actions) {
                NoemaAction(stringResource(R.string.ui_undo_this_turn), { onDraftAction(opId, WorkspaceDraftAction.Undo) })
            }
            NoemaAction(stringResource(R.string.ui_turn_audit), { onOpenAudit(draft.turnId) })
            if (WorkspaceDraftAction.Overwrite in draft.actions) {
                if (more) {
                    NoemaAction(stringResource(R.string.ui_replace_original_file), { onDraftAction(opId, WorkspaceDraftAction.Overwrite) }, NoemaActionVariant.Danger)
                } else {
                    NoemaAction(stringResource(R.string.ui_more), { more = true })
                }
            }
        }
    }
}

@Composable
internal fun WorkspaceDiffScreen(model: WorkspaceDiffModel?, onBack: () -> Unit) {
    val labelContext = LocalContext.current
    var view by remember(model) { mutableStateOf(DiffView.Changes) }
    var limit by remember(model, view) { mutableIntStateOf(200) }
    WorkspacePage(labelContext.getString(R.string.label_line_by_line_diff), onBack) {
        if (model == null) {
            item { WorkspaceMessage(labelContext.getString(R.string.label_change_record_unavailable), NoemaIcon.Warning) }
            return@WorkspacePage
        }
        val comparison = model.comparison
        item {
            NoemaSettingsGroup(stringResource(R.string.ui_change_summary)) {
                NoemaSettingsRow(model.name, icon = NoemaIcon.Diff)
                Column(
                    Modifier.padding(start = NoemaSpacing.Content, end = NoemaSpacing.Content, bottom = NoemaSpacing.Content),
                    verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small),
                ) {
                    DigestLine(labelContext.getString(R.string.label_original), comparison.before)
                    DigestLine(labelContext.getString(R.string.label_proposed), comparison.after)
                }
            }
        }
        if (comparison is WorkspaceComparison.Summary) {
            item {
                WorkspaceMessage(when (comparison.reason) {
                    DiffPreviewLimit.NonText -> labelContext.getString(R.string.label_binary_file_or_unknown_encoding_compare_byte)
                    DiffPreviewLimit.Size -> labelContext.getString(R.string.label_changes_exceed_the_line_preview_limit_compare)
                }, NoemaIcon.Code)
            }
            return@WorkspacePage
        }
        comparison as WorkspaceComparison.Text
        item {
            NoemaSettingsGroup(stringResource(R.string.ui_preview)) {
                Column(
                    Modifier.padding(NoemaSpacing.Medium),
                    verticalArrangement = Arrangement.spacedBy(NoemaSpacing.ExtraSmall),
                ) {
                    Text("+${comparison.addedLines}  −${comparison.removedLines}", style = NoemaTypography.Code)
                    if (comparison.addedLines == 0 && comparison.removedLines == 0 &&
                        comparison.before != null && comparison.after != null && comparison.before != comparison.after
                    ) WorkspaceHint(labelContext.getString(R.string.label_text_matches_but_the_original_bytes_differ))
                    ActionRow {
                        DiffView.entries.forEach { option ->
                            val variant = if (option == view) NoemaActionVariant.Primary else NoemaActionVariant.Outlined
                            NoemaAction(stringResource(option.label), { view = option }, variant)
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
            NoemaAction(labelContext.getString(R.string.detail_show_more_lines, minOf(200, lines.size - limit)), { limit += 200 })
        }
    }
}

@Composable
private fun DiffRow(line: WorkspaceDiffLine, view: DiffView) {
    val labelContext = LocalContext.current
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
        LineEnding.None -> labelContext.getString(R.string.label_no_line_ending)
    }
    Row(
        Modifier.fillMaxWidth().background(background, NoemaShapes.Control).padding(NoemaSpacing.Small),
        horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Small),
    ) {
        Text(numbers, style = NoemaTypography.Hash, color = NoemaColors.InkMuted)
        Text("$mark ${line.text}$suffix", style = NoemaTypography.Code, color = ink)
    }
}

private enum class DiffView(val label: Int) { Changes(R.string.diff_changes), Base(R.string.diff_before), Candidate(R.string.diff_after) }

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
    val labelContext = LocalContext.current
    WorkspacePage(labelContext.getString(R.string.label_turn_audit_and_undo), onBack) {
        if (model == null) {
            item { WorkspaceMessage(labelContext.getString(R.string.label_audit_record_inaccessible), NoemaIcon.Warning) }
            return@WorkspacePage
        }
        if (model.modelId != null || model.modelOrigin != null) {
            item {
                NoemaSettingsGroup(stringResource(R.string.ui_model_for_this_turn)) {
                    NoemaSettingsRow(model.modelId ?: labelContext.getString(R.string.label_request_destination), icon = NoemaIcon.Model)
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
                NoemaSettingsGroup(stringResource(R.string.ui_undo)) {
                    Column(Modifier.padding(NoemaSpacing.Content), verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
                        model.feedback?.let { WorkspaceHint(it) }
                        if (model.undoableCount > 0) {
                            NoemaAction(labelContext.getString(R.string.detail_undo_file_changes_items, model.undoableCount), onUndo, NoemaActionVariant.Danger)
                            WorkspaceHint(labelContext.getString(R.string.label_undo_checks_identity_version_and_sha_256))
                        }
                    }
                }
            }
        }
        item { WorkspaceSection(labelContext.getString(R.string.label_operation_receipt)) }
        if (model.items.isEmpty()) item { WorkspaceMessage(labelContext.getString(R.string.label_no_file_operations_in_this_turn)) }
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
                        entry.beforeSha?.let { Text(labelContext.getString(R.string.detail_before, it), style = NoemaTypography.Hash, color = NoemaColors.InkMuted) }
                        entry.afterSha?.let { Text(labelContext.getString(R.string.detail_verified, it), style = NoemaTypography.Hash, color = NoemaColors.InkMuted) }
                        entry.details?.let { WorkspaceHint(it) }
                    }
                }
                if (restoreId != null || calendarRef != null) {
                    ActionRow(Modifier.padding(horizontal = NoemaSpacing.Content)) {
                        if (restoreId != null) NoemaAction(stringResource(R.string.ui_save_backup_as_draft), { onRestoreBackup(restoreId) })
                        if (calendarRef != null) NoemaAction(stringResource(R.string.ui_view_in_calendar), { onOpenCalendar(calendarRef) })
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
            TextButton(onClick = confirmation::invalidate) { Text(stringResource(R.string.ui_cancel)) }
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
    val labelContext = LocalContext.current
    val (label, tone) = when (capability) {
        WorkspaceRootCapability.Managed -> labelContext.getString(R.string.label_managed) to StatusTone.Ready
        WorkspaceRootCapability.SafReadOnly -> labelContext.getString(R.string.label_read_only) to StatusTone.Neutral
        WorkspaceRootCapability.SafWritable -> labelContext.getString(R.string.label_writable) to StatusTone.Ready
        WorkspaceRootCapability.Revoked -> labelContext.getString(R.string.label_permission_expired) to StatusTone.Danger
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
    val labelContext = LocalContext.current
    val value = digest?.let { labelContext.getString(R.string.detail_bytes_db875a, it.byteCount, it.sha256) } ?: labelContext.getString(R.string.label_missing)
    Text("$label  $value", style = NoemaTypography.Hash, color = NoemaColors.InkMuted)
}

private fun diffStatus(context: android.content.Context, status: DiffStatus): String = when (status) {
    DiffStatus.Draft -> context.getString(R.string.state_draft)
    DiffStatus.ReadyForApproval -> context.getString(R.string.state_awaiting_approval)
    DiffStatus.Applying -> context.getString(R.string.state_writing)
    DiffStatus.AppliedVerified -> context.getString(R.string.state_verified_after_write)
    DiffStatus.Conflict -> context.getString(R.string.state_conflict_detected)
    DiffStatus.Skipped -> context.getString(R.string.state_skipped)
    DiffStatus.Undone -> context.getString(R.string.state_undone)
    DiffStatus.EffectUnknown -> context.getString(R.string.state_reconciliation_required)
}

private fun diffTone(status: DiffStatus): StatusTone = when (status) {
    DiffStatus.Draft, DiffStatus.Skipped, DiffStatus.Undone -> StatusTone.Neutral
    DiffStatus.ReadyForApproval, DiffStatus.EffectUnknown -> StatusTone.Pending
    DiffStatus.Applying -> StatusTone.Active
    DiffStatus.AppliedVerified -> StatusTone.Ready
    DiffStatus.Conflict -> StatusTone.Danger
}
