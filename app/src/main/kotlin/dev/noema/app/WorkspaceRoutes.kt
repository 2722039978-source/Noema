package dev.noema.app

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
        roots = (refreshed ?: roots).map(::workspaceItem),
        onBack = onBack,
        onOpenRoot = onOpen,
        onChooseSaf = choose,
        onCreateManaged = { createManaged = true },
        onReauthorize = { choose() },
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
    onUseForNextTask: ((WorkspaceEntity) -> Boolean)?,
) {
    val store = app.workspaces
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val ops by remember(destination.workspaceId) { store.operations(destination.workspaceId) }
        .collectAsStateWithLifecycle(initialValue = emptyList())
    var breadcrumbs by remember(destination.workspaceId) { mutableStateOf<List<WorkspaceBreadcrumb>>(emptyList()) }
    var generation by remember { mutableIntStateOf(0) }
    var feedback by remember { mutableStateOf<String?>(null) }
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
            return@LaunchedEffect
        }
        val directoryId = breadcrumbs.lastOrNull()?.resourceId
        val files = attemptWorkspace {
            store.files(destination.workspaceId, directoryId)
        }.getOrElse { feedback = "无法读取所选目录，检查当前授权"; emptyList() }
        val rootItem = workspaceItem(root)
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
    }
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
                attemptWorkspace { initialWorkspaceAction(app, opId, action) }.fold(
                    onSuccess = {
                        if (openedAt == generation && lifecycle.currentState == Lifecycle.State.RESUMED && running == null) {
                            pending?.cancel()
                            pending = it
                        } else it.cancel()
                    },
                    onFailure = { feedback = "无法准备此操作，草稿或授权已改变" },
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
                                if (running === action) feedback = "操作未得到可核验结果，请查看整轮审计"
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
                    val turn = app.persistentSessions.openTurn(PersistentTurnInput(null, "工作区草稿 · ${name.take(100)}",
                        "创建草稿 $name", ReasoningEffort(), null))
                    val draft = store.newManagedDraft(turn, destination.workspaceId, name, content.toByteArray(Charsets.UTF_8))
                    val state = AgentTurnState.Paused(PauseReason.User, ResumeStage.Executing, draft.opId)
                    app.persistentSessions.append(JournalUpdate(turn, 0,
                        listOf(ScopedEvent(turn, AgentEvent.StateChanged(state))), RunCheckpoint(turn, state, draft.opId)))
                    generation++
                }.fold(
                    onSuccess = { feedback = "私有草稿已保存"; true },
                    onFailure = { feedback = "无法创建草稿，请检查名称和存储"; false },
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
                        feedback = "已离开发起对话或目录授权失效"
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
                if (source != null) NoemaSettingsGroup("文件预览") { SourceFilePreview(file.name, source, isHtmlPreview(file.name)) }
                else Text(when {
                    loading -> "正在读取文件"
                    file.byteCount?.let { it > SourceFilePreviewMaxBytes } == true -> "文件超过 512 KiB 的本地预览上限"
                    else -> "当前文件不是可预览的文本，或访问权限已失效"
                }, Modifier.padding(NoemaSpacing.Small), color = NoemaColors.InkMuted, style = NoemaTypography.BodySmall)
            }
        }
    }
}

@Composable
internal fun WorkspaceDiffRoute(destination: DeepLinkTarget.Diff, app: NoemaApplication, onBack: () -> Unit) {
    var model by remember(destination) { mutableStateOf<WorkspaceDiffModel?>(null) }
    LaunchedEffect(destination) {
        model = attemptWorkspace {
            val operation = app.workspaces.operation(destination.opId) ?: return@attemptWorkspace null
            val turn = app.persistentSessions.turnAudit(operation.turnId) ?: return@attemptWorkspace null
            val snapshot = app.workspaces.snapshotDraft(turn.scope, destination.opId)
            val diff = withContext(Dispatchers.Default) { WorkspaceDiff.compare(snapshot.before, snapshot.after) }
            WorkspaceDiffModel(operation.displayName, diff)
        }.getOrNull()
    }
    WorkspaceDiffScreen(model, onBack)
}

@Composable
internal fun WorkspaceAuditRoute(
    destination: DeepLinkTarget.TurnAudit, app: NoemaApplication, onBack: () -> Unit, onOpen: (DeepLinkTarget) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val local = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var generation by remember { mutableIntStateOf(0) }
    var pending by remember(destination) { mutableStateOf<WorkspaceAction?>(null) }
    var feedback by remember { mutableStateOf<String?>(null) }
    var model by remember(destination) { mutableStateOf<WorkspaceAuditModel?>(null) }
    LifecycleResumeEffect(destination) { onPauseOrDispose { pending = null } }
    LaunchedEffect(destination, generation) {
        model = attemptWorkspace {
            val turn = app.persistentSessions.turnAudit(destination.turnId) ?: return@attemptWorkspace null
            val ops = app.workspaces.turnOperations(turn.scope)
            val records = turn.events.mapNotNull { timed ->
                when (val event = timed.entry.event) {
                    is AgentEvent.EffectRecorded -> WorkspaceAuditItem(null, "调用 ${event.callId}", "已登记回执",
                        details = event.receiptRef).takeIf { destination.focusCallId == null || event.callId == destination.focusCallId }
                    is AgentEvent.ToolFailed -> WorkspaceAuditItem(null, "调用 ${event.callId}", event.failure.userMessage,
                        details = event.failure.effectState.name).takeIf { destination.focusCallId == null || event.callId == destination.focusCallId }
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
                        null, event.title, "${calendar.operation} · ${calendar.outcome}",
                        details = "$start → $end",
                        calendarEventRef = event.eventRef.takeIf { calendar.canOpenInCalendar() },
                    )
                }
            }
            WorkspaceAuditModel(ops.map { operation ->
                val backup = if (operation.baseVersion == null) app.workspaces.backupForOperation(turn.scope, operation.opId) else null
                WorkspaceAuditItem(operation.opId, operation.displayName, operation.auditLabel(),
                    operation.baseHash, operation.postHash, when {
                        backup != null -> "已核验备份 ${backup.backupId} · ${backup.sha256.hex}"
                        operation.baseVersion == null && operation.commitState != "Draft" -> "此 SAF 操作使用人工恢复"
                        else -> null
                    }, canRestoreBackup = backup != null)
            } + calendarRecords + records, ops.count { it.baseVersion != null && it.commitState == "AppliedVerified" && it.undoState == null },
                modelId = turn.modelProfile?.modelId, modelOrigin = turn.modelProfile?.endpoint?.let(::httpsOrigin))
        }.getOrNull()
    }
    WorkspaceAuditScreen(
        model = model?.copy(feedback = feedback),
        onBack = onBack,
        onOpenDraft = { onOpen(DeepLinkTarget.Diff(it)) },
        onUndo = {
            scope.launch {
                pending = attemptWorkspace { initialUndoAction(app, destination.turnId) }.getOrElse {
                    feedback = "无法核对本轮撤销范围"
                    null
                }
            }
        },
        approval = pending?.prompt,
        onApprove = { id ->
            val action = pending?.takeIf { it.prompt.id == id }
            pending = null
            if (action != null) scope.launch {
                feedback = attemptWorkspace { action.confirm().feedback }.getOrElse { "无法核验全部撤销结果" }
                generation++
            }
        },
        onCancel = { id -> if (pending?.prompt?.id == id) pending = null },
        onRestoreBackup = { opId ->
            scope.launch {
                pending = attemptWorkspace { initialBackupAction(app, destination.turnId, opId) }.getOrElse {
                    feedback = "原件备份不可读取或无法核验"
                    null
                }
            }
        },
        onOpenCalendar = { eventRef ->
            scope.launch {
                feedback = attemptWorkspace {
                    if (lifecycle.currentState != Lifecycle.State.RESUMED) return@attemptWorkspace null
                    val turn = app.persistentSessions.turnAudit(destination.turnId) ?: return@attemptWorkspace "审计记录不可用"
                    val intent = app.calendarCardIntent(turn, turn.scope.turn.conversationId, eventRef)
                        ?: return@attemptWorkspace CalendarCardExpired
                    if (lifecycle.currentState != Lifecycle.State.RESUMED) return@attemptWorkspace null
                    local.startActivity(intent)
                    null
                }.getOrElse { CalendarCardExpired }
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

private suspend fun initialBackupAction(app: NoemaApplication, turnId: String, opId: String): WorkspaceAction? {
    val turn = app.persistentSessions.turnAudit(turnId) ?: return null
    val operation = app.workspaces.operation(opId) ?: return null
    val backup = app.workspaces.backupForOperation(turn.scope, opId) ?: return null
    val name = operation.displayName.copyName()
    return WorkspaceAction("将备份另存为草稿", listOf("原件备份 SHA-256 ${backup.sha256.hex}", "自管工作区 · 恢复副本 · $name"), "确认另存") {
        val store = app.workspaces
        val root = store.roots().first().firstOrNull { it.backendKind == "Managed" && it.displayName == "恢复副本" }
            ?: store.addManaged("恢复副本")
        val copy = app.persistentSessions.openTurn(PersistentTurnInput(null, "恢复副本 · ${name.take(100)}",
            "从已核验原件备份创建草稿", ReasoningEffort(), null))
        val draft = store.newManagedDraftFromBackup(copy, root.workspaceId, name, backup)
        val state = AgentTurnState.Paused(PauseReason.User, ResumeStage.Executing, draft.opId)
        app.persistentSessions.append(JournalUpdate(copy, 0,
            listOf(ScopedEvent(copy, AgentEvent.StateChanged(state))), RunCheckpoint(copy, state, draft.opId)))
        WorkspaceActionResult("已将备份保存到自管工作区「恢复副本」的草稿队列")
    }
}

private suspend fun initialUndoAction(app: NoemaApplication, turnId: String): WorkspaceAction? {
    val turn = app.persistentSessions.turnAudit(turnId) ?: return null
    val operations = app.workspaces.turnOperations(turn.scope)
    val managed = operations.filter { it.baseVersion != null && it.commitState == "AppliedVerified" && it.undoState == null }
    if (managed.isEmpty()) return null
    val details = listOf("复核已提交的 ${managed.size} 项自管文件", "较新的文件版本会保留。SAF 与设备操作需人工处理。") +
        managed.map { "${it.displayName} · ${it.postHash ?: "已删除"}" }
    return WorkspaceAction("撤销本轮文件", details, "确认撤销") {
        val token = UUID.randomUUID().toString()
        val approvals = app.workspaces.approvals
        val result = app.workspaces.undoTurn(turn.scope, token, approvals.approveUndo(turn.scope, token, operations))
        val restored = result.items.count { it is UndoItem.Restored }
        val skipped = result.items.count { it is UndoItem.Skipped }
        val manual = result.items.count { it is UndoItem.ManualRecovery }
        WorkspaceActionResult("已核验恢复 $restored 项 · 跳过 $skipped 项 · 人工恢复 $manual 项")
    }
}

private suspend fun initialWorkspaceAction(app: NoemaApplication, opId: String, action: WorkspaceDraftAction): WorkspaceAction {
    val store = app.workspaces
    val entry = store.operation(opId) ?: error("Draft unavailable")
    val scope = app.persistentSessions.turnAudit(entry.turnId)?.scope ?: error("Turn unavailable")
    val digests = listOf(entry.displayName, "原 SHA-256 ${entry.baseHash ?: "不存在"}", "候选 SHA-256 ${entry.proposedHash ?: "删除"}")
    val approvals = store.approvals
    return when (action) {
        WorkspaceDraftAction.Undo -> checkNotNull(initialUndoAction(app, entry.turnId))
        WorkspaceDraftAction.Publish -> {
            val mutation = store.managedMutation(scope, opId)
            val proposed = when (mutation) {
                is ManagedMutation.Create -> mutation.draft.proposedHash.hex
                is ManagedMutation.Replace -> mutation.draft.proposedHash.hex
                is ManagedMutation.Delete -> null
            }
            require(mutation.expected.contentHash?.hex == entry.baseHash && proposed == entry.proposedHash)
            WorkspaceAction("发布草稿", digests, "确认发布") {
                val request = approvals.approveManaged(scope, opId, mutation, UUID.randomUUID().toString())
                WorkspaceActionResult(store.commitManaged(request).message())
            }
        }
        WorkspaceDraftAction.SaveCopy -> {
            val draft = DraftRef(scope, opId, Sha256(requireNotNull(entry.proposedHash)))
            val parent = store.copyParent(scope, opId)
            val name = entry.displayName.copyName()
            WorkspaceAction("另存新文件", digests + "以 $name 创建新文档", "确认另存") {
                WorkspaceActionResult(store.saveSafCopy(approvals.approveCopy(draft, parent, name)).message())
            }
        }
        WorkspaceDraftAction.Overwrite -> {
            val intent = store.safOverwriteIntent(scope, opId)
            require(intent.expectedOriginal.hex == entry.baseHash && intent.draft.proposedHash.hex == entry.proposedHash)
            val epoch = store.safOverwriteEpoch(intent) ?: error("Tree authorization unavailable")
            var first: FirstOverwriteConfirmation? = null
            val cancel = { first?.let { approvals.revoke(it.id) }; Unit }
            val details = digests + listOf(
                "提供方 ${intent.target.authority}", "目录 ${intent.target.rootId}", "原件标识 ${intent.target.documentId}",
            )
            WorkspaceAction("备份原文件", details + "通用 SAF 覆盖存在非原子竞争窗口", "确认备份", cancel) {
                val ticket = approvals.approveSafBackup(intent, epoch).also { first = it }
                when (val result = store.prepareSafOverwrite(ticket)) {
                    is BackupPreparation.Conflict -> {
                        cancel()
                        WorkspaceActionResult("原件摘要已改变，保留当前文件")
                    }
                    is BackupPreparation.Refused -> {
                        cancel()
                        WorkspaceActionResult("无法验证原件备份 · ${result.reason}")
                    }
                    is BackupPreparation.Ready -> WorkspaceActionResult("原件备份已重新打开并核验", WorkspaceAction(
                        "覆盖原文件", details + listOf(
                            "已核验备份 ${result.prepared.backup.backupId}",
                            "原件将写入候选内容。此操作需要人工恢复。",
                        ), "确认覆盖", cancel,
                    ) {
                        try {
                            val second = approvals.approveSafOverwrite(result.prepared)
                            WorkspaceActionResult(store.overwriteSafOriginal(second).message())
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


private fun workspaceItem(entry: WorkspaceEntity): WorkspaceRootItem {
    val capability = when {
        entry.backendKind == "Managed" -> WorkspaceRootCapability.Managed
        entry.grantState != "Granted" -> WorkspaceRootCapability.Revoked
        entry.capabilityClass == "SafWritable" -> WorkspaceRootCapability.SafWritable
        else -> WorkspaceRootCapability.SafReadOnly
    }
    val label = when (capability) {
        WorkspaceRootCapability.Managed -> "自管目录 · 支持条件提交与安全撤销"
        WorkspaceRootCapability.Revoked -> "SAF 授权已失效"
        WorkspaceRootCapability.SafWritable -> "SAF 已授权 · 写回需明确确认"
        WorkspaceRootCapability.SafReadOnly -> "SAF 只读 · 支持私有草稿"
    }
    return WorkspaceRootItem(entry.workspaceId, entry.displayName, capability, label, capability == WorkspaceRootCapability.Revoked)
}

private fun WorkspaceFileOpEntity.diffStatus() = when {
    undoState == "Undone" -> DiffStatus.Undone
    undoState == "EffectUnknown" -> DiffStatus.EffectUnknown
    else -> DiffStatus.entries.firstOrNull { it.name == commitState } ?: DiffStatus.Draft
}

private fun WorkspaceFileOpEntity.auditLabel() = when (diffStatus()) {
    DiffStatus.AppliedVerified -> "写后核验通过"
    DiffStatus.Undone -> "已核验撤销"
    DiffStatus.EffectUnknown, DiffStatus.Applying -> "等待对账"
    DiffStatus.Conflict -> "目标发生变化"
    else -> "草稿"
}

private fun CommitResult.message() = when (this) {
    is CommitResult.ManagedApplied, is CommitResult.SafCopyCreated, is CommitResult.SafOverwritten -> "写后回读与 SHA-256 核验通过"
    is CommitResult.Conflict -> "目标已变化，保留实际文件"
    is CommitResult.RefusedBeforeWrite -> "因 ${reason.name} 未打开写句柄"
    is CommitResult.ManagedEffectUnknown, is CommitResult.SafOverwriteUnknown, is CommitResult.IncompleteCopy -> "未能核验写入结果，需人工对账"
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
