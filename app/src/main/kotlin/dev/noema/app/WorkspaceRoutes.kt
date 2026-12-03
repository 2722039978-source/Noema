package dev.noema.app

import dev.noema.storage.RefusalReason

import dev.noema.skills.CalendarOutcome

import dev.noema.skills.CalendarOperation

import dev.noema.skills.ToolEffectState

import androidx.compose.ui.res.stringResource

import android.app.Activity
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.noema.design.NoemaColors
import dev.noema.design.NoemaSettingsGroup
import dev.noema.design.NoemaSpacing
import dev.noema.design.NoemaTypography
import dev.noema.agent.AgentEvent
import dev.noema.agent.AgentTurnState
import dev.noema.agent.JournalUpdate
import dev.noema.agent.PauseReason
import dev.noema.agent.ReasoningEffort
import dev.noema.agent.ResumeStage
import dev.noema.agent.RunCheckpoint
import dev.noema.agent.ScopedEvent
import dev.noema.agent.httpsOrigin
import dev.noema.skills.ChangeKind
import dev.noema.skills.CardReadResult
import dev.noema.skills.DeepLinkTarget
import dev.noema.skills.DiffRepresentation
import dev.noema.skills.DiffStatus
import dev.noema.skills.SkillUiPayload
import dev.noema.storage.AndroidWorkspaceStore
import dev.noema.storage.BackupPreparation
import dev.noema.storage.CommitResult
import dev.noema.storage.DraftRef
import dev.noema.storage.FirstOverwriteConfirmation
import dev.noema.storage.ManagedMutation
import dev.noema.storage.PersistentTurnInput
import dev.noema.storage.Sha256
import dev.noema.storage.UndoItem
import dev.noema.storage.WorkspaceEntity
import dev.noema.storage.WorkspaceFileOpEntity
import dev.noema.workspace.WorkspaceComparison
import dev.noema.workspace.WorkspaceDiff
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

@Composable
internal fun AuthorizedWorkspaceList(store: AndroidWorkspaceStore, onBack: () -> Unit, onOpen: (String) -> Unit) {
    val labelContext = LocalContext.current
    val scope = rememberCoroutineScope()
    val roots by remember(store) { store.roots() }.collectAsStateWithLifecycle(initialValue = emptyList())
    var refreshed by remember { mutableStateOf<List<WorkspaceEntity>?>(null) }
    var createManaged by remember { mutableStateOf(false) }
    LaunchedEffect(roots) { refreshed = roots }
    LifecycleResumeEffect(store) {
        val check = scope.launch { refreshed = store.roots().first() }
        onPauseOrDispose { check.cancel() }
    }
    val choose = workspaceTreePicker(store) { refreshed = null }
    WorkspacesScreen(
        roots = (refreshed ?: roots).map { workspaceItem(labelContext, it) },
        onBack = onBack,
        onOpenRoot = onOpen,
        onChooseSaf = choose,
        onCreateManaged = { createManaged = true },
        onReauthorize = { choose() },
        onDeleteManaged = store::deleteManaged,
    )
    if (createManaged) ManagedWorkspaceNameDialog(onDismiss = { createManaged = false }, onCreate = { name ->
        attemptWorkspace { store.addManaged(name) }.fold(onSuccess = { root ->
            createManaged = false
            onOpen(root.workspaceId)
            true
        }, onFailure = { false })
    })
}

@Composable
internal fun WorkspaceFilesRoute(
    destination: DeepLinkTarget.WorkspaceFiles, app: NoemaApplication, onBack: () -> Unit, onOpen: (DeepLinkTarget) -> Unit,
    onUseForNextTask: (suspend (WorkspaceEntity) -> Boolean)?,
) {
    val labelContext = LocalContext.current
    val store = app.workspaces
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val ops by remember(destination.workspaceId) { store.operations(destination.workspaceId) }
        .collectAsStateWithLifecycle(initialValue = emptyList())
    var breadcrumbs by remember(destination.workspaceId) { mutableStateOf<List<WorkspaceBreadcrumb>>(emptyList()) }
    var generation by remember { mutableIntStateOf(0) }
    var feedback by remember { mutableStateOf<String?>(null) }
    var loaded by remember(destination) { mutableStateOf(false) }
    var model by remember(destination) { mutableStateOf<WorkspaceFilesModel?>(null) }
    var pending by remember(destination) { mutableStateOf<WorkspaceAction?>(null) }
    var running by remember(destination) { mutableStateOf<WorkspaceAction?>(null) }
    var previewFile by remember(destination) { mutableStateOf<WorkspaceEntryItem?>(null) }
    val choose = workspaceTreePicker(store) { generation++ }
    LifecycleResumeEffect(destination.workspaceId) {
        generation++
        onPauseOrDispose {
            pending?.cancel()
            running?.cancel()
            pending = null
            running = null
        }
    }
    LaunchedEffect(ops, generation, breadcrumbs, destination) {
        val root = store.root(destination.workspaceId)
        if (root == null) {
            model = null
            loaded = true
            return@LaunchedEffect
        }
        val directoryId = breadcrumbs.lastOrNull()?.resourceId
        val files = attemptWorkspace {
            store.files(destination.workspaceId, directoryId)
        }.getOrElse { feedback = labelContext.getString(R.string.label_unable_to_read_this_folder_check_access); emptyList() }
        val rootItem = workspaceItem(labelContext, root)
        val drafts = ops.filter { destination.turnId == null || it.turnId == destination.turnId }
            .map { operation ->
                val comparison = attemptWorkspace {
                    val turn = app.persistentSessions.turnAudit(operation.turnId) ?: error("Unregistered turn")
                    val snapshot = store.snapshotDraft(turn.scope, operation.opId)
                    withContext(Dispatchers.Default) { WorkspaceDiff.compare(snapshot.before, snapshot.after) }
                }.getOrNull() as? WorkspaceComparison.Text
                val actions = if (rootItem.capability == WorkspaceRootCapability.Managed &&
                    operation.commitState == "AppliedVerified" && operation.undoState == null
                ) setOf(WorkspaceDraftAction.Undo) else if (operation.commitState != "Draft") emptySet() else when (rootItem.capability) {
                    WorkspaceRootCapability.Managed -> setOf(WorkspaceDraftAction.Publish)
                    WorkspaceRootCapability.SafWritable -> buildSet {
                        if (store.canCreateCopy(root)) add(WorkspaceDraftAction.SaveCopy)
                        if (operation.baseHash != null && operation.proposedHash != null) add(WorkspaceDraftAction.Overwrite)
                    }
                    else -> emptySet()
                }
                WorkspaceDraftItem(
                    SkillUiPayload.CodeDiffSummary(
                        operation.workspaceId, operation.opId, ChangeKind.valueOf(operation.kind),
                        operation.baseHash, operation.proposedHash, comparison?.addedLines, comparison?.removedLines,
                        if (comparison == null) DiffRepresentation.Binary else DiffRepresentation.Text,
                        operation.diffStatus(),
                    ),
                    operation.turnId, operation.displayName, actions,
                )
            }
        model = WorkspaceFilesModel(rootItem, files.map { WorkspaceEntryItem(it.resourceId, it.name, it.directory, it.byteCount) },
            drafts, if (breadcrumbs.isEmpty()) emptyList() else listOf(WorkspaceBreadcrumb(null, rootItem.name)) + breadcrumbs)
        loaded = true
    }
    if (!loaded) { RouteLoading(onBack); return }
    previewFile?.let { file ->
        WorkspaceFilePreviewRoute(store, destination.workspaceId, file, onBack = { previewFile = null })
        return
    }
    WorkspaceFilesScreen(
        model = model?.copy(feedback = feedback),
        onBack = onBack,
        onSelectDirectory = { id ->
            val current = breadcrumbs.indexOfFirst { it.resourceId == id }
            breadcrumbs = when {
                id == null -> emptyList()
                current >= 0 -> breadcrumbs.take(current + 1)
                else -> model?.entries?.firstOrNull { it.resourceId == id && it.isDirectory }
                    ?.let { breadcrumbs + WorkspaceBreadcrumb(it.resourceId, it.name) } ?: breadcrumbs
            }
        },
        onOpenFile = { file -> previewFile = file },
        onOpenDraft = { onOpen(DeepLinkTarget.Diff(it)) },
        onOpenAudit = { onOpen(DeepLinkTarget.TurnAudit(it)) },
        onDraftAction = { opId, action ->
            val openedAt = generation
            if (running == null) scope.launch {
                attemptWorkspace { initialWorkspaceAction(labelContext, app, opId, action) }.fold(
                    onSuccess = {
                        if (openedAt == generation && lifecycle.currentState == Lifecycle.State.RESUMED && running == null) {
                            pending?.cancel()
                            pending = it
                        } else it.cancel()
                    },
                    onFailure = { feedback = labelContext.getString(R.string.label_the_draft_or_permission_changed_prepare_the) },
                )
            }
        },
        onReauthorize = choose,
        approval = pending?.prompt,
        onApprove = { id ->
            val action = pending?.takeIf { it.prompt.id == id }
            if (action != null) {
                pending = null
                running = action
                scope.launch {
                    try {
                        if (running !== action) return@launch
                        attemptWorkspace { action.confirm() }.fold(
                            onSuccess = { result ->
                                if (running === action) {
                                    pending = result.next
                                    feedback = result.feedback
                                } else result.next?.cancel()
                            },
                            onFailure = {
                                action.cancel()
                                if (running === action) feedback = labelContext.getString(R.string.label_no_verifiable_result_read_the_turn_audit)
                            },
                        )
                    } finally {
                        if (running === action) {
                            running = null
                            generation++
                        }
                    }
                }
            }
        },
        onCancel = { id ->
            pending?.takeIf { it.prompt.id == id }?.let {
                it.cancel()
                pending = null
            }
        },
        onCreateDraft = if (destination.turnId == null && model?.root?.capability == WorkspaceRootCapability.Managed) {
            { name, content ->
                attemptWorkspace {
                    val turn = app.persistentSessions.openTurn(PersistentTurnInput(null, labelContext.getString(R.string.detail_workspace_draft, name.take(100)),
                        labelContext.getString(R.string.detail_create_draft, name), ReasoningEffort(), null))
                    val draft = store.newManagedDraft(turn, destination.workspaceId, name, content.toByteArray(Charsets.UTF_8))
                    val state = AgentTurnState.Paused(PauseReason.User, ResumeStage.Executing, draft.opId)
                    app.persistentSessions.append(JournalUpdate(turn, 0,
                        listOf(ScopedEvent(turn, AgentEvent.StateChanged(state))), RunCheckpoint(turn, state, draft.opId)))
                    generation++
                }.fold(
                    onSuccess = { feedback = labelContext.getString(R.string.label_private_draft_saved); true },
                    onFailure = { feedback = labelContext.getString(R.string.label_could_not_create_the_draft_check_the); false },
                )
            }
        } else null,
        onUseForNextTask = if (onUseForNextTask != null &&
            model?.root?.capability in setOf(WorkspaceRootCapability.SafReadOnly, WorkspaceRootCapability.SafWritable)
        ) {
            {
                scope.launch {
                    val granted = attemptWorkspace { store.root(destination.workspaceId) }.getOrNull()
                    if (granted?.grantState != "Granted" || !onUseForNextTask(granted)) {
                        feedback = labelContext.getString(R.string.label_the_originating_chat_closed_or_the_folder)
                    }
                }
            }
        } else null,
    )
}

@Composable
private fun WorkspaceFilePreviewRoute(
    store: AndroidWorkspaceStore, workspaceId: String, file: WorkspaceEntryItem, onBack: () -> Unit,
) {
    val labelContext = LocalContext.current
    var loading by remember(workspaceId, file.resourceId) { mutableStateOf(true) }
    var text by remember(workspaceId, file.resourceId) { mutableStateOf<String?>(null) }
    BackHandler(onBack = onBack)
    LaunchedEffect(workspaceId, file.resourceId) {
        text = attemptWorkspace {
            val bytes = store.readPreview(workspaceId, file.resourceId, SourceFilePreviewMaxBytes)
            withContext(Dispatchers.Default) { bytes?.let(WorkspaceDiff::readText) }
        }.getOrNull()
        loading = false
    }
    DestinationPage(file.name, onBack) {
        LazyColumn(Modifier.fillMaxWidth().weight(1f), contentPadding = PaddingValues(NoemaSpacing.Content),
            verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Medium)) {
            item {
                val source = text
                if (source != null) NoemaSettingsGroup(stringResource(R.string.ui_file_preview_label)) { SourceFilePreview(file.name, source, isHtmlPreview(file.name)) }
                else Text(when {
                    loading -> labelContext.getString(R.string.label_reading_file)
                    file.byteCount?.let { it > SourceFilePreviewMaxBytes } == true -> labelContext.getString(R.string.label_the_file_exceeds_the_512_kib_preview)
                    else -> labelContext.getString(R.string.label_the_file_is_not_previewable_text_or)
                }, Modifier.padding(NoemaSpacing.Small), color = NoemaColors.InkMuted, style = NoemaTypography.BodySmall)
            }
        }
    }
}

@Composable
internal fun WorkspaceDiffRoute(destination: DeepLinkTarget.Diff, app: NoemaApplication, onBack: () -> Unit) {
    var loaded by remember(destination) { mutableStateOf(false) }
    var model by remember(destination) { mutableStateOf<WorkspaceDiffModel?>(null) }
    LaunchedEffect(destination) {
        model = attemptWorkspace {
            val operation = app.workspaces.operation(destination.opId) ?: return@attemptWorkspace null
            val turn = app.persistentSessions.turnAudit(operation.turnId) ?: return@attemptWorkspace null
            val snapshot = app.workspaces.snapshotDraft(turn.scope, destination.opId)
            val diff = withContext(Dispatchers.Default) { WorkspaceDiff.compare(snapshot.before, snapshot.after) }
            WorkspaceDiffModel(operation.displayName, diff)
        }.getOrNull()
        loaded = true
    }
    if (!loaded) { RouteLoading(onBack); return }
    WorkspaceDiffScreen(model, onBack)
}

@Composable
internal fun WorkspaceAuditRoute(
    destination: DeepLinkTarget.TurnAudit, app: NoemaApplication, onBack: () -> Unit, onOpen: (DeepLinkTarget) -> Unit,
) {
    val labelContext = LocalContext.current
    val scope = rememberCoroutineScope()
    val local = LocalContext.current
    val locale = LocalConfiguration.current.locales[0]
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var generation by remember { mutableIntStateOf(0) }
    var pending by remember(destination) { mutableStateOf<WorkspaceAction?>(null) }
    var feedback by remember { mutableStateOf<String?>(null) }
    var loaded by remember(destination) { mutableStateOf(false) }
    var model by remember(destination) { mutableStateOf<WorkspaceAuditModel?>(null) }
    LifecycleResumeEffect(destination) { onPauseOrDispose { pending = null } }
    LaunchedEffect(destination, generation, locale) {
        model = attemptWorkspace {
            val turn = app.persistentSessions.turnAudit(destination.turnId) ?: return@attemptWorkspace null
            val ops = app.workspaces.turnOperations(turn.scope)
            val records = turn.events.mapNotNull { timed ->
                when (val event = timed.entry.event) {
                    is AgentEvent.Usage -> event.tokens.let { tokens ->
                        val counts = listOfNotNull(tokens.inputTokens?.let { labelContext.getString(R.string.detail_input, it) }, tokens.outputTokens?.let { labelContext.getString(R.string.detail_output, it) },
                            tokens.cachedTokens?.let { labelContext.getString(R.string.detail_cached, it) }, tokens.reasoningTokens?.let { labelContext.getString(R.string.detail_reasoning, it) })
                        WorkspaceAuditItem(null, labelContext.getString(R.string.detail_model_request, event.attempt), counts.joinToString(" · "),
                            details = tokens.estimatedUsd?.let { String.format(java.util.Locale.ROOT, labelContext.getString(R.string.label_estimated_6f_usd), it) })
                    }.takeIf { destination.focusCallId == null }
                    is AgentEvent.EffectRecorded -> WorkspaceAuditItem(null, labelContext.getString(R.string.detail_call, event.callId), labelContext.getString(R.string.label_receipt_recorded),
                        details = event.receiptRef).takeIf { destination.focusCallId == null || event.callId == destination.focusCallId }
                    is AgentEvent.ToolFailed -> WorkspaceAuditItem(null, labelContext.getString(R.string.detail_call, event.callId), labelContext.localizedRunDiagnostic(event.failure.userMessage),
                        details = labelContext.getString(effectLabel(event.failure.effectState))).takeIf { destination.focusCallId == null || event.callId == destination.focusCallId }
                    else -> null
                }
            }
            val calendarRecords = turn.cards.filterIsInstance<CardReadResult.Available>().flatMap { result ->
                val card = result.card
                val calendar = card.payload as? SkillUiPayload.CalendarReceipt ?: return@flatMap emptyList()
                if (destination.focusCallId != null && card.callId != destination.focusCallId) return@flatMap emptyList()
                calendar.entries.map { event ->
                    val start = java.time.Instant.ofEpochMilli(event.startUtc).atZone(java.time.ZoneId.of(event.zoneId))
                    val end = java.time.Instant.ofEpochMilli(event.endUtc).atZone(java.time.ZoneId.of(event.zoneId))
                    WorkspaceAuditItem(
                        null, event.title, listOf(labelContext.getString(calendarLabel(calendar.operation)),
                            labelContext.getString(outcomeLabel(calendar.outcome))).joinToString(" · "),
                        details = java.time.format.DateTimeFormatter.ofLocalizedDateTime(java.time.format.FormatStyle.MEDIUM)
                            .withLocale(locale).let { formatter ->
                                "${formatter.format(start)} → ${formatter.format(end)} · ${event.zoneId}"
                            },
                        calendarEventRef = event.eventRef.takeIf { calendar.canOpenInCalendar() },
                    )
                }
            }
            WorkspaceAuditModel(ops.map { operation ->
                val backup = if (operation.baseVersion == null) app.workspaces.backupForOperation(turn.scope, operation.opId) else null
                WorkspaceAuditItem(operation.opId, operation.displayName, operation.auditLabel(labelContext),
                    operation.baseHash, operation.postHash, when {
                        backup != null -> labelContext.getString(R.string.detail_verified_backup, backup.backupId, backup.sha256.hex)
                        operation.baseVersion == null && operation.commitState != "Draft" -> labelContext.getString(R.string.label_this_saf_operation_requires_manual_recovery)
                        else -> null
                    }, canRestoreBackup = backup != null)
            } + calendarRecords + records, ops.count { it.baseVersion != null && it.commitState == "AppliedVerified" && it.undoState == null },
                modelId = turn.modelProfile?.modelId, modelOrigin = turn.modelProfile?.endpoint?.let(::httpsOrigin))
        }.getOrNull()
        loaded = true
    }
    if (!loaded) { RouteLoading(onBack); return }
    WorkspaceAuditScreen(
        model = model?.copy(feedback = feedback),
        onBack = onBack,
        onOpenDraft = { onOpen(DeepLinkTarget.Diff(it)) },
        onUndo = {
            scope.launch {
                pending = attemptWorkspace { initialUndoAction(labelContext, app, destination.turnId) }.getOrElse {
                    feedback = labelContext.getString(R.string.label_unable_to_verify_the_changes_to_undo)
                    null
                }
            }
        },
        approval = pending?.prompt,
        onApprove = { id ->
            val action = pending?.takeIf { it.prompt.id == id }
            pending = null
            if (action != null) scope.launch {
                feedback = attemptWorkspace { action.confirm().feedback }.getOrElse { labelContext.getString(R.string.label_unable_to_verify_every_undo_result) }
                generation++
            }
        },
        onCancel = { id -> if (pending?.prompt?.id == id) pending = null },
        onRestoreBackup = { opId ->
            scope.launch {
                pending = attemptWorkspace { initialBackupAction(labelContext, app, destination.turnId, opId) }.getOrElse {
                    feedback = labelContext.getString(R.string.label_the_backup_could_not_be_read_or)
                    null
                }
            }
        },
        onOpenCalendar = { eventRef ->
            scope.launch {
                feedback = attemptWorkspace {
                    if (lifecycle.currentState != Lifecycle.State.RESUMED) return@attemptWorkspace null
                    val turn = app.persistentSessions.turnAudit(destination.turnId) ?: return@attemptWorkspace labelContext.getString(R.string.label_audit_record_unavailable)
                    val intent = app.calendarCardIntent(turn, turn.scope.turn.conversationId, eventRef)
                        ?: return@attemptWorkspace labelContext.getString(CalendarCardExpired)
                    if (lifecycle.currentState != Lifecycle.State.RESUMED) return@attemptWorkspace null
                    local.startActivity(intent)
                    null
                }.getOrElse { labelContext.getString(CalendarCardExpired) }
            }
        },
    )
}

private class WorkspaceAction(
    title: String,
    details: List<String>,
    approveLabel: String,
    val cancel: () -> Unit = {},
    val confirm: suspend () -> WorkspaceActionResult,
) {
    val prompt = WorkspaceApprovalPrompt(UUID.randomUUID().toString(), title, details, approveLabel)
}

private data class WorkspaceActionResult(val feedback: String, val next: WorkspaceAction? = null)

private suspend fun initialBackupAction(labelContext: android.content.Context, app: NoemaApplication, turnId: String, opId: String): WorkspaceAction? {
    val turn = app.persistentSessions.turnAudit(turnId) ?: return null
    val operation = app.workspaces.operation(opId) ?: return null
    val backup = app.workspaces.backupForOperation(turn.scope, opId) ?: return null
    val name = operation.displayName.copyName()
    return WorkspaceAction(labelContext.getString(R.string.detail_save_backup_as_a_draft), listOf(labelContext.getString(R.string.detail_original_backup_sha_256, backup.sha256.hex), labelContext.getString(R.string.detail_managed_workspace_recovery_copies, name)), labelContext.getString(R.string.detail_confirm_save_as)) {
        val store = app.workspaces
        val recoveryName = labelContext.getString(R.string.recovery_workspace)
        val existingNames = listOf(java.util.Locale.ENGLISH, java.util.Locale.SIMPLIFIED_CHINESE).map { locale ->
            val config = android.content.res.Configuration(labelContext.resources.configuration).apply { setLocale(locale) }
            labelContext.createConfigurationContext(config).getString(R.string.recovery_workspace)
        }
        val root = store.roots().first().firstOrNull { it.backendKind == "Managed" && it.displayName in existingNames }
            ?: store.addManaged(recoveryName)
        val copy = app.persistentSessions.openTurn(PersistentTurnInput(null, labelContext.getString(R.string.detail_recovery_copy, name.take(100)),
            labelContext.getString(R.string.detail_create_draft_from_verified_original_backup), ReasoningEffort(), null))
        val draft = store.newManagedDraftFromBackup(copy, root.workspaceId, name, backup)
        val state = AgentTurnState.Paused(PauseReason.User, ResumeStage.Executing, draft.opId)
        app.persistentSessions.append(JournalUpdate(copy, 0,
            listOf(ScopedEvent(copy, AgentEvent.StateChanged(state))), RunCheckpoint(copy, state, draft.opId)))
        WorkspaceActionResult(labelContext.getString(R.string.detail_backup_added_to_the_recovery_workspace_draft_que))
    }
}

private suspend fun initialUndoAction(labelContext: android.content.Context, app: NoemaApplication, turnId: String): WorkspaceAction? {
    val turn = app.persistentSessions.turnAudit(turnId) ?: return null
    val operations = app.workspaces.turnOperations(turn.scope)
    val managed = operations.filter { it.baseVersion != null && it.commitState == "AppliedVerified" && it.undoState == null }
    if (managed.isEmpty()) return null
    val details = listOf(labelContext.getString(R.string.detail_review_committed_managed_files, managed.size), labelContext.getString(R.string.detail_newer_file_versions_are_preserved_saf_and_device)) +
        managed.map { "${it.displayName} · ${it.postHash ?: labelContext.getString(R.string.audit_removed)}" }
    return WorkspaceAction(labelContext.getString(R.string.detail_undo_this_turn_s_file_changes), details, labelContext.getString(R.string.detail_confirm_undo)) {
        val token = UUID.randomUUID().toString()
        val approvals = app.workspaces.approvals
        val result = app.workspaces.undoTurn(turn.scope, token, approvals.approveUndo(turn.scope, token, operations))
        val restored = result.items.count { it is UndoItem.Restored }
        val skipped = result.items.count { it is UndoItem.Skipped }
        val manual = result.items.count { it is UndoItem.ManualRecovery }
        WorkspaceActionResult(labelContext.getString(R.string.detail_verified_restores_skipped_manual, restored, skipped, manual))
    }
}

private suspend fun initialWorkspaceAction(labelContext: android.content.Context, app: NoemaApplication, opId: String, action: WorkspaceDraftAction): WorkspaceAction {
    val store = app.workspaces
    val entry = store.operation(opId) ?: error("Draft unavailable")
    val scope = app.persistentSessions.turnAudit(entry.turnId)?.scope ?: error("Turn unavailable")
    val digests = listOf(entry.displayName, labelContext.getString(R.string.detail_original_sha_256, entry.baseHash ?: labelContext.getString(R.string.audit_missing)), labelContext.getString(R.string.detail_candidate_sha_256, entry.proposedHash ?: labelContext.getString(R.string.audit_delete)))
    val approvals = store.approvals
    return when (action) {
        WorkspaceDraftAction.Undo -> checkNotNull(initialUndoAction(labelContext, app, entry.turnId))
        WorkspaceDraftAction.Publish -> {
            val mutation = store.managedMutation(scope, opId)
            val proposed = when (mutation) {
                is ManagedMutation.Create -> mutation.draft.proposedHash.hex
                is ManagedMutation.Replace -> mutation.draft.proposedHash.hex
                is ManagedMutation.Delete -> null
            }
            require(mutation.expected.contentHash?.hex == entry.baseHash && proposed == entry.proposedHash)
            WorkspaceAction(labelContext.getString(R.string.detail_publish_draft), digests, labelContext.getString(R.string.detail_confirm_publication)) {
                val request = approvals.approveManaged(scope, opId, mutation, UUID.randomUUID().toString())
                WorkspaceActionResult(store.commitManaged(request).message(labelContext))
            }
        }
        WorkspaceDraftAction.SaveCopy -> {
            val draft = DraftRef(scope, opId, Sha256(requireNotNull(entry.proposedHash)))
            val parent = store.copyParent(scope, opId)
            val name = entry.displayName.copyName()
            WorkspaceAction(labelContext.getString(R.string.detail_save_as_a_new_file), digests + labelContext.getString(R.string.detail_create_a_new_document_named, name), labelContext.getString(R.string.detail_confirm_save_as)) {
                WorkspaceActionResult(store.saveSafCopy(approvals.approveCopy(draft, parent, name)).message(labelContext))
            }
        }
        WorkspaceDraftAction.Overwrite -> {
            val intent = store.safOverwriteIntent(scope, opId)
            require(intent.expectedOriginal.hex == entry.baseHash && intent.draft.proposedHash.hex == entry.proposedHash)
            val epoch = store.safOverwriteEpoch(intent) ?: error("Tree authorization unavailable")
            var first: FirstOverwriteConfirmation? = null
            val cancel = { first?.let { approvals.revoke(it.id) }; Unit }
            val details = digests + listOf(
                labelContext.getString(R.string.detail_provider, intent.target.authority), labelContext.getString(R.string.detail_folder, intent.target.rootId), labelContext.getString(R.string.detail_original_document_id, intent.target.documentId),
            )
            WorkspaceAction(labelContext.getString(R.string.detail_back_up_original), details + labelContext.getString(R.string.detail_changes_to_a_saf_document_may_race_with_this_ove), labelContext.getString(R.string.detail_confirm_backup), cancel) {
                val ticket = approvals.approveSafBackup(intent, epoch).also { first = it }
                when (val result = store.prepareSafOverwrite(ticket)) {
                    is BackupPreparation.Conflict -> {
                        cancel()
                        WorkspaceActionResult(labelContext.getString(R.string.detail_the_original_digest_changed_current_file_preserv))
                    }
                    is BackupPreparation.Refused -> {
                        cancel()
                        WorkspaceActionResult(labelContext.getString(R.string.detail_unable_to_verify_original_backup, labelContext.getString(refusalLabel(result.reason))))
                    }
                    is BackupPreparation.Ready -> WorkspaceActionResult(labelContext.getString(R.string.detail_original_backup_reopened_and_verified), WorkspaceAction(
                        labelContext.getString(R.string.detail_overwrite_original), details + listOf(
                            labelContext.getString(R.string.detail_verified_backup_6629d0, result.prepared.backup.backupId),
                            labelContext.getString(R.string.detail_the_candidate_contents_will_replace_the_original),
                        ), labelContext.getString(R.string.detail_confirm_overwrite), cancel,
                    ) {
                        try {
                            val second = approvals.approveSafOverwrite(result.prepared)
                            WorkspaceActionResult(store.overwriteSafOriginal(second).message(labelContext))
                        } finally {
                            cancel()
                        }
                    })
                }
            }
        }
    }
}

@Composable
private fun workspaceTreePicker(store: AndroidWorkspaceStore, onUpdate: () -> Unit): () -> Unit {
    val scope = rememberCoroutineScope()
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val data = result.data
        val tree = data?.data
        if (result.resultCode == Activity.RESULT_OK && tree != null) scope.launch {
            attemptWorkspace { store.grantTree(tree, data.flags) }
            onUpdate()
        }
    }
    return {
        launcher.launch(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION,
        ))
    }
}


private fun workspaceItem(labelContext: android.content.Context, entry: WorkspaceEntity): WorkspaceRootItem {
    val capability = when {
        entry.backendKind == "Managed" -> WorkspaceRootCapability.Managed
        entry.grantState != "Granted" -> WorkspaceRootCapability.Revoked
        entry.capabilityClass == "SafWritable" -> WorkspaceRootCapability.SafWritable
        else -> WorkspaceRootCapability.SafReadOnly
    }
    val label = when (capability) {
        WorkspaceRootCapability.Managed -> labelContext.getString(R.string.label_managed_folder_version_checked_commits_and_safe)
        WorkspaceRootCapability.Revoked -> labelContext.getString(R.string.label_saf_permission_expired)
        WorkspaceRootCapability.SafWritable -> labelContext.getString(R.string.label_saf_access_granted_confirmation_required_before_write)
        WorkspaceRootCapability.SafReadOnly -> labelContext.getString(R.string.label_read_only_saf_private_drafts_supported)
    }
    return WorkspaceRootItem(entry.workspaceId, entry.displayTitle(labelContext), capability, label, capability == WorkspaceRootCapability.Revoked)
}

internal fun WorkspaceEntity.displayTitle(context: android.content.Context): String =
    if (workspaceId == "managed-default" && backendKind == "Managed")
        context.getString(dev.noema.storage.R.string.default_managed_workspace) else displayName

private fun WorkspaceFileOpEntity.diffStatus() = when {
    undoState == "Undone" -> DiffStatus.Undone
    undoState == "EffectUnknown" -> DiffStatus.EffectUnknown
    else -> DiffStatus.entries.firstOrNull { it.name == commitState } ?: DiffStatus.Draft
}

private fun WorkspaceFileOpEntity.auditLabel(labelContext: android.content.Context) = when (diffStatus()) {
    DiffStatus.AppliedVerified -> labelContext.getString(R.string.detail_verified_after_writing)
    DiffStatus.Undone -> labelContext.getString(R.string.detail_undo_verified)
    DiffStatus.EffectUnknown, DiffStatus.Applying -> labelContext.getString(R.string.detail_reconciliation_pending)
    DiffStatus.Conflict -> labelContext.getString(R.string.detail_target_changed)
    else -> labelContext.getString(R.string.detail_draft)
}

private fun CommitResult.message(labelContext: android.content.Context) = when (this) {
    is CommitResult.ManagedApplied, is CommitResult.SafCopyCreated, is CommitResult.SafOverwritten -> labelContext.getString(R.string.detail_read_back_and_sha_256_verified)
    is CommitResult.Conflict -> labelContext.getString(R.string.detail_the_target_changed_current_file_preserved)
    is CommitResult.RefusedBeforeWrite -> labelContext.getString(R.string.detail_write_prevented, labelContext.getString(refusalLabel(reason)))
    is CommitResult.ManagedEffectUnknown, is CommitResult.SafOverwriteUnknown, is CommitResult.IncompleteCopy -> labelContext.getString(R.string.detail_write_outcome_unverified_manual_reconciliation_r)
}

private fun String.copyName(): String {
    val dot = lastIndexOf('.')
    return if (dot <= 0) "${take(240)}-Noema" else "${take(dot).take(220)}-Noema${substring(dot).take(24)}"
}

private suspend fun <T> attemptWorkspace(block: suspend () -> T): Result<T> = try {
    Result.success(block())
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (error: Exception) {
    Result.failure(error)
}

private fun effectLabel(value: ToolEffectState) = when (value) {
    ToolEffectState.NotDispatched -> R.string.audit_not_dispatched
    ToolEffectState.Dispatched -> R.string.audit_dispatched
    ToolEffectState.Verified -> R.string.audit_verified
    ToolEffectState.HandedToUser -> R.string.audit_handed_to_user
    ToolEffectState.EffectUnknown -> R.string.audit_awaiting_reconciliation
}

private fun calendarLabel(value: CalendarOperation) = when (value) {
    CalendarOperation.Query -> R.string.audit_calendar_query
    CalendarOperation.Create -> R.string.audit_create_event
    CalendarOperation.Update -> R.string.audit_update_event
    CalendarOperation.Delete -> R.string.audit_delete_event
}

private fun outcomeLabel(value: CalendarOutcome) = when (value) {
    CalendarOutcome.Observed -> R.string.audit_observed
    CalendarOutcome.Verified -> R.string.audit_verified
    CalendarOutcome.Mismatch -> R.string.audit_verification_mismatch
    CalendarOutcome.EffectUnknown -> R.string.audit_awaiting_reconciliation
}

private fun refusalLabel(value: RefusalReason) = when (value) {
    RefusalReason.NoAccess -> R.string.audit_access_denied
    RefusalReason.Unsupported -> R.string.audit_unsupported_operation
    RefusalReason.MissingTarget -> R.string.audit_target_missing
    RefusalReason.StorageFull -> R.string.audit_storage_full
    RefusalReason.VerificationFailed -> R.string.audit_verification_failed
    RefusalReason.InvalidApproval -> R.string.audit_invalid_approval
    RefusalReason.ExpiredOrReplayed -> R.string.audit_expired_or_used_approval
}
