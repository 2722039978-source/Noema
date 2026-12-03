package dev.noema.storage

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.room.withTransaction
import dev.noema.skills.WorkspacePathChange
import dev.noema.skills.ManagedWorkspaceTextLimit
import dev.noema.skills.ManagedWorkspaceWriteReceipt
import dev.noema.skills.SessionScope
import dev.noema.skills.ToolDraftRef
import dev.noema.skills.ToolWorkspaceAccess
import dev.noema.skills.WorkspaceFileRef
import dev.noema.skills.WorkspaceContentSource
import dev.noema.skills.WorkspaceTreeEntry
import dev.noema.skills.managedWorkspaceIsText
import dev.noema.skills.managedWorkspacePathParts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.IOException
import java.io.InputStream
import java.util.UUID

data class WorkspaceDraftSnapshot(
    val operation: WorkspaceFileOpEntity,
    val before: ByteArray?,
    val after: ByteArray?,
)

class AndroidWorkspaceStore(
    context: Context,
    private val database: NoemaDatabase,
    val approvals: WorkspaceApprovalBook = WorkspaceApprovalBook(),
    private val displayContext: () -> Context = { context },
) : DraftWorkspacePort {
    private val dao = database.workspaceDao()
    private val blobs = WorkspaceBlobs(database.privateFiles ?: context.applicationContext.filesDir, dao)
    private val saf = AndroidSafWorkspace(context)
    private val gate = database.workspaceGate
    private val overwrites = SafOverwriteGuard(
        approvals = approvals,
        currentEpoch = ::safOverwriteEpoch,
        read = { target -> saf.read(safRoot(target.workspaceId), target, requireWrite = true) },
        write = { second, bytes, authorizeOpening ->
            val intent = second.prepared.first.intent
            val root = safRoot(intent.target.workspaceId)
            saf.overwrite(root, intent.target, bytes) { authorizeOpening(safOverwriteEpoch(intent)) }
        },
        candidate = { draft -> blobs.readDraft(draft) },
        backup = ::recordBackup,
        verifyBackup = ::checkBackup,
        begin = ::beginOverwrite,
        finish = ::finishOverwrite,
    )

    fun roots(): Flow<List<WorkspaceEntity>> = dao.roots().map { entries -> entries.map { refresh(it) } }

    suspend fun root(id: String): WorkspaceEntity? = dao.root(id)?.takeUnless { it.grantState == "Deleted" }?.let { refresh(it) }

    suspend fun ensureDefaultManaged(): WorkspaceEntity = gate.withLock {
        dao.root(DEFAULT_MANAGED_ID) ?: managedWorkspace(DEFAULT_MANAGED_ID, displayContext().getString(R.string.default_managed_workspace))
            .also { dao.putRoot(it) }
    }

    suspend fun addManaged(displayName: String): WorkspaceEntity = gate.withLock {
        require(displayName.isNotBlank() && displayName.length <= 64)
        managedWorkspace(id(), displayName.trim()).also { dao.putRoot(it) }
    }

    suspend fun deleteManaged(id: String): Boolean {
        val deleted = gate.withLock {
            database.withTransaction {
                val root = dao.root(id) ?: return@withTransaction false
                if (root.backendKind != "Managed" || root.grantState != "Granted" || dao.workspaceUnsettled(id)) {
                    return@withTransaction false
                }
                dao.deleteSlots(id)
                dao.deleteHeads(id)
                dao.unbindWorkspace(id)
                dao.putRoot(root.copy(grantState = "Deleted"))
                true
            }
        }
        if (deleted) StorageGc(database).collect()
        return deleted
    }

    suspend fun grantTree(uri: Uri, flags: Int): WorkspaceEntity = gate.withLock {
        val existing = dao.rootForUri(uri.toString())
        existing?.let { saf.invalidateGrant(it.workspaceId) }
        val selected = saf.register(uri, flags)
        val workspaceId = existing?.workspaceId ?: id()
        selected.copy(workspaceId = workspaceId, lastCheckedAt = maxOf(selected.lastCheckedAt, (existing?.lastCheckedAt ?: 0L) + 1)).also { dao.putRoot(it) }
    }

    suspend fun files(workspaceId: String, directoryId: String?): List<WorkspaceEntry> {
        val root = root(workspaceId) ?: return emptyList()
        if (root.grantState != "Granted") return emptyList()
        if (root.backendKind == "SAF") {
            return saf.list(root, directoryId ?: requireNotNull(root.rootDocumentId))
        }
        val directory = directoryId ?: MANAGED_ROOT
        val parts = managedDirectoryParts(directory) ?: return emptyList()
        val prefix = if (directory == MANAGED_ROOT) MANAGED_DIRECTORY else "$directory/"
        val folders = dao.managedParentPaths(workspaceId, prefix)
            .map { it.removePrefix(prefix).substringBefore('/') }.distinct()
            .map { WorkspaceEntry(managedDirectoryId(parts + it), it, true, null) }
        val documents = dao.files(workspaceId, directory).filter { it.nameKey != DIRECTORY_ENTRY }.map {
            WorkspaceEntry(it.objectId, it.nameKey, false, it.blobHash?.let { hash -> dao.blob(hash)?.byteCount })
        }
        return folders + documents
    }

    /** Local file preview after a direct in-app selection. Returns only bytes of the named member. */
    suspend fun readPreview(workspaceId: String, resourceId: String, maxBytes: Int): ByteArray? {
        require(maxBytes in 1..512 * 1024)
        val workspace = root(workspaceId)?.takeIf { it.grantState == "Granted" } ?: return null
        val size = if (workspace.backendKind == "Managed") {
            val head = dao.head(workspaceId, resourceId)?.takeIf { it.present && it.nameKey != DIRECTORY_ENTRY } ?: return null
            head.blobHash?.let { dao.blob(it)?.byteCount }
        } else saf.info(workspace, resourceId).takeUnless { it.directory }?.byteCount
        if (size != null && size > maxBytes) return null
        return readCurrent(WorkspaceFileRef(workspaceId, resourceId)).takeIf { it.size <= maxBytes }
    }

    suspend fun describeFile(scope: SessionScope.Persistent, ref: WorkspaceFileRef): WorkspaceEntry? {
        ensureOwner(scope)
        val workspace = root(ref.workspaceId)?.takeIf { it.grantState == "Granted" } ?: return null
        if (workspace.backendKind == "SAF") return saf.info(workspace, ref.resourceId).takeUnless { it.directory }
        val head = dao.head(ref.workspaceId, ref.resourceId)?.takeIf { it.present && it.nameKey != DIRECTORY_ENTRY } ?: return null
        return WorkspaceEntry(head.objectId, head.nameKey, false, head.blobHash?.let { dao.blob(it)?.byteCount })
    }

    /** A disclosed source refers to the specific bytes observed under the original tree grant. */
    suspend fun verifiesSource(scope: SessionScope.Persistent, authorized: WorkspaceEntity, source: WorkspaceContentSource): Boolean {
        ensureOwner(scope)
        val file = source.file
        if (file.workspaceId != authorized.workspaceId || root(file.workspaceId) != authorized) return false
        val expected = source.sha256 ?: return describeFile(scope, file) != null
        if (authorized.backendKind == "Managed") {
            val head = dao.head(file.workspaceId, file.resourceId) ?: return false
            if (!head.present) return false
            if (head.blobHash == expected) return true
            val slot = ManagedSlot(head.workspaceId, head.parentId, head.nameKey)
            val operation = dao.fileOpForTarget(scope.turn.turnId, slot.workspaceId, managedLocator(slot)) ?: return false
            if (operation.commitState != "AppliedVerified" || operation.undoState != null ||
                operation.postVersion != encodeVersion(managedVersion(slot)) ||
                (operation.baseHash != expected && !dao.operationHasVersion(operation.opId, expected))
            ) return false
            // A previous read from this turn still has an immutable, verified local snapshot after our own edit.
            blobs.read(Sha256(expected))
            return true
        }
        return workspaceSha256(saf.read(authorized, authorized.document(file.resourceId))).hex == expected
    }

    fun operations(workspaceId: String): Flow<List<WorkspaceFileOpEntity>> = dao.workspaceOps(workspaceId)

    suspend fun turnOperations(scope: SessionScope.Persistent): List<WorkspaceFileOpEntity> {
        ensureOwner(scope)
        return dao.turnOps(scope.turn.turnId)
    }

    suspend fun operation(opId: String): WorkspaceFileOpEntity? = dao.fileOp(opId)

    /** Reconcile existing effects once the database opens. This path never calls a write provider. */
    suspend fun recoverInterruptedWorkspaceOperations() = gate.withLock {
        for (operation in dao.interruptedOperations()) {
            val undo = operation.undoState == "Undoing"
            val receipt = recoveryReceipt(operation, undo)
            val verified = receipt != null && verifyRecoveredManagedVersion(receipt)
            val state = when {
                !verified -> "EffectUnknown"
                undo -> "Undone"
                else -> "AppliedVerified"
            }
            database.withTransaction {
                val current = dao.fileOp(operation.opId) ?: return@withTransaction
                if (current != operation) return@withTransaction
                val reconciled = if (undo) current.copy(undoState = state) else current.copy(
                    commitState = state, postVersion = receipt?.postVersion ?: current.postVersion,
                    postHash = if (receipt != null) receipt.postHash else current.postHash,
                )
                dao.putFileOp(reconciled)
                if (operation.baseVersion == null) {
                    for (backup in dao.applyingOverwrites(operation.opId)) {
                        dao.putOverwrite(backup.copy(state = "EffectUnknown"))
                    }
                }
                settleRecoveredBatchItems(operation.opId, state, receipt?.postHash)
            }
        }
    }

    private suspend fun recoveryReceipt(operation: WorkspaceFileOpEntity, undo: Boolean): ProviderReceiptEntity? {
        val baseline = operation.baseVersion ?: return null
        val fingerprint = if (undo) operation.postVersion ?: return null else "$baseline/${operation.proposedHash.orEmpty()}"
        val receipt = dao.recoveryReceipts(operation.opId, fingerprint).singleOrNull() ?: return null
        val expectedHash = if (undo) operation.baseHash else operation.proposedHash
        val restored = try { decodeVersion(receipt.postVersion) } catch (_: IllegalArgumentException) { return null }
        return receipt.takeIf {
            restored.slot.workspaceId == operation.workspaceId && restored.slot.parentId == operation.parentId &&
                managedLocator(restored.slot) == operation.locator && restored.objectId == receipt.objectId &&
                restored.slotGeneration == receipt.slotGeneration && restored.objectGeneration == receipt.postGeneration &&
                restored.contentHash?.hex == expectedHash && receipt.postHash == expectedHash &&
                receipt.postExists == (expectedHash != null)
        }
    }

    private suspend fun verifyRecoveredManagedVersion(receipt: ProviderReceiptEntity): Boolean {
        val expected = decodeVersion(receipt.postVersion)
        return try {
            if (managedVersion(expected.slot) != expected) return false
            expected.contentHash?.let { blobs.read(it) }
            true
        } catch (_: IOException) {
            false
        }
    }

    private suspend fun settleRecoveredBatchItems(opId: String, state: String, observedHash: String?) {
        val now = now()
        for (item in dao.interruptedItems(opId)) {
            val proven = state == "AppliedVerified" || state == "Undone"
            dao.putBatchItem(item.copy(
                state = state, observedHash = if (proven) observedHash else item.observedHash,
                failureCode = if (proven) null else "InterruptedBeforeReadback", updatedAt = now,
            ))
            val batch = dao.batch(item.batchId) ?: continue
            val items = dao.batchItems(item.batchId)
            if (items.any { it.state == "Applying" || it.state == "Undoing" }) continue
            val overall = if (items.any { it.state == "EffectUnknown" }) "EffectUnknown" else state
            dao.putBatch(batch.copy(state = overall, finishedAt = now))
        }
    }

    suspend fun snapshotDraft(scope: SessionScope.Persistent, opId: String): WorkspaceDraftSnapshot {
        val operation = ownedOperation(scope, opId)
        return WorkspaceDraftSnapshot(
            operation,
            operation.baseBlob?.let { blobs.read(Sha256(it)) },
            operation.proposedBlob?.let { blobs.read(Sha256(it)) },
        )
    }

    suspend fun newManagedDraft(
        scope: SessionScope.Persistent, workspaceId: String, name: String, bytes: ByteArray,
    ): DraftRef = gate.withLock {
        require(safeWorkspaceName(name))
        stageManaged(scope, id(), ManagedSlot(workspaceId, MANAGED_ROOT, name), bytes)
    }

    suspend fun newManagedDraftFromBackup(
        scope: SessionScope.Persistent, workspaceId: String, name: String, backup: BackupSnapshot,
    ): DraftRef = gate.withLock {
        ensureOwner(scope)
        ensureOwner(backup.intent.draft.scope)
        require(scope != backup.intent.draft.scope && safeWorkspaceName(name) && checkBackup(backup))
        stageManaged(scope, id(), ManagedSlot(workspaceId, MANAGED_ROOT, name), blobs.readBackup(backup))
    }

    fun access(
        scope: SessionScope.Persistent,
        selectedRootIds: Set<String>,
        authorizedRoot: WorkspaceEntity? = null,
        isAuthorized: () -> Boolean = { true },
    ): ToolWorkspaceAccess<SessionScope.Persistent> {
        val selected = selectedRootIds.toSet()
        val owner = scope
        return object : ToolWorkspaceAccess<SessionScope.Persistent> {
            override val scope = owner

            override suspend fun read(file: WorkspaceFileRef): InputStream {
                requireCurrentGrant(file.workspaceId)
                return readCurrent(file).inputStream()
            }

            override suspend fun stage(opId: String, target: WorkspaceFileRef, content: InputStream): ToolDraftRef = gate.withLock {
                val bytes = withContext(Dispatchers.IO) { readWorkspaceBytes(content) }
                val workspace = requireCurrentGrant(target.workspaceId)
                val draft = if (workspace.backendKind == "Managed") {
                    val head = dao.head(workspace.workspaceId, target.resourceId)?.takeIf { it.present && it.nameKey != DIRECTORY_ENTRY }
                        ?: throw IOException("Target no longer exists")
                    stageManaged(scope, opId, ManagedSlot(head.workspaceId, head.parentId, head.nameKey), bytes)
                } else {
                    requireNotNull(stageSaf(scope, opId, workspace, target.resourceId, bytes))
                }
                ToolDraftRef(draft.opId, draft.proposedHash.hex, draft.opId)
            }

            override suspend fun list(workspaceId: String, directoryId: String?): List<WorkspaceTreeEntry> {
                val root = requireCurrentGrant(workspaceId)
                val parents = if (root.backendKind == "Managed") managedDirectoryParts(directoryId ?: MANAGED_ROOT) else null
                return files(workspaceId, directoryId).map { entry ->
                    val path = parents?.let { (it + entry.name).joinToString("/") }
                    WorkspaceTreeEntry(entry.resourceId, entry.name, entry.directory, entry.byteCount, path)
                }
            }

            override suspend fun writeText(
                workspaceId: String, path: String, bytes: ByteArray, callId: String,
            ): ManagedWorkspaceWriteReceipt? = conditionalWrite(workspaceId, path, bytes, callId, null)

            override suspend fun writeTextIfUnchanged(
                workspaceId: String, path: String, bytes: ByteArray, callId: String, expectedSha256: String?,
            ): ManagedWorkspaceWriteReceipt? =
                conditionalWrite(workspaceId, path, bytes, callId, BaseHash(expectedSha256?.let(::Sha256)))

            private suspend fun conditionalWrite(
                workspaceId: String, path: String, bytes: ByteArray, callId: String, expected: BaseHash?,
            ): ManagedWorkspaceWriteReceipt? = gate.withLock {
                val root = requireCurrentGrant(workspaceId)
                if (authorizedRoot != root || root.backendKind != "Managed") {
                    throw SecurityException("Text writes require an explicitly selected managed workspace")
                }
                writeManagedText(scope, workspaceId, path, bytes, callId, isAuthorized, expected)
            }

            override suspend fun managedRevision(file: WorkspaceFileRef): String? {
                val root = requireCurrentGrant(file.workspaceId)
                if (root.backendKind != "Managed") return null
                val head = dao.head(root.workspaceId, file.resourceId)?.takeIf { it.present && it.nameKey != DIRECTORY_ENTRY } ?: return null
                val slot = ManagedSlot(root.workspaceId, head.parentId, head.nameKey)
                val current = managedVersion(slot)
                if (current.objectId != head.objectId) return null
                return workspaceSha256(encodeVersion(current).encodeToByteArray()).hex
            }

            override suspend fun changeManagedPath(
                workspaceId: String, path: String, operation: String, destination: String?, expectedSha256: String?, callId: String, expectedRevision: String?,
            ): List<WorkspacePathChange>? = gate.withLock {
                val root = requireCurrentGrant(workspaceId)
                if (root.backendKind != "Managed" || authorizedRoot != root) throw SecurityException("Managed workspace required")
                val parts = requireNotNull(managedWorkspacePathParts(path))
                val slot = ManagedSlot(workspaceId, managedDirectoryId(parts.dropLast(1)), parts.last())
                require(operation in setOf("delete", "rename", "mkdir") && (destination != null) == (operation == "rename"))
                val group = workspaceSha256("${scope.turn.turnId}\u0000$callId".encodeToByteArray()).hex
                database.withTransaction {
                    checkManagedBinding(isAuthorized)
                    val source = version(slot)
                    val targets = when (operation) {
                        "mkdir" -> {
                            if (source.contentHash != null || !managedPathAvailable(slot)) return@withTransaction null
                            val marker = ManagedSlot(workspaceId, managedDirectoryId(parts), DIRECTORY_ENTRY)
                            listOf(Triple(version(marker), blobs.save(byteArrayOf()), path))
                        }
                        else -> {
                            if (workspaceSha256(encodeVersion(source).encodeToByteArray()).hex != expectedRevision) return@withTransaction null
                            val hash = source.contentHash?.takeIf { it.hex == expectedSha256 } ?: return@withTransaction null
                            blobs.read(hash)
                            val remove = Triple(source, null as Sha256?, path)
                            if (destination == null) listOf(remove) else {
                                val names = requireNotNull(managedWorkspacePathParts(destination))
                                val dest = ManagedSlot(workspaceId, managedDirectoryId(names.dropLast(1)), names.last())
                                val before = version(dest)
                                if (before.contentHash != null || !managedPathAvailable(dest) || destination.startsWith("$path/"))
                                    return@withTransaction null
                                listOf(remove, Triple(before, hash, destination))
                            }
                        }
                    }
                    if (targets.any { dao.fileOpForTarget(scope.turn.turnId, workspaceId, managedLocator(it.first.slot)) != null })
                        return@withTransaction null
                    val result = targets.mapIndexed { index, (before, proposed, label) ->
                        val opId = "$operation-$group-$index"
                        val op = managedOperation(scope, opId, before, proposed)
                        val after = replaceVersion(before, proposed, preserveObject = before.contentHash != null)
                        dao.putFileOp(op.copy(displayName = label, postVersion = encodeVersion(after), postHash = proposed?.hex,
                            commitState = "AppliedVerified"))
                        dao.putReceipt(receipt("path:$opId", opId, "${encodeVersion(before)}/${proposed?.hex.orEmpty()}", before, after))
                        check(version(before.slot) == after)
                        WorkspacePathChange(opId, before.contentHash?.hex, proposed?.hex, label)
                    }
                    checkManagedBinding(isAuthorized)
                    result
                }
            }

            override suspend fun stageIfUnchanged(
                opId: String, target: WorkspaceFileRef, content: InputStream, expectedSha256: String,
            ): ToolDraftRef? = gate.withLock {
                val bytes = withContext(Dispatchers.IO) { readWorkspaceBytes(content) }
                val workspace = requireCurrentGrant(target.workspaceId)
                val expected = Sha256(expectedSha256)
                val draft = if (workspace.backendKind == "Managed") {
                    val head = dao.head(workspace.workspaceId, target.resourceId)?.takeIf { it.present && it.nameKey != DIRECTORY_ENTRY } ?: return@withLock null
                    val slot = ManagedSlot(head.workspaceId, head.parentId, head.nameKey)
                    val version = managedVersion(slot)
                    if (version.contentHash != expected || !isAuthorized()) return@withLock null
                    val existing = dao.fileOpForTarget(scope.turn.turnId, slot.workspaceId, managedLocator(slot))
                    if (existing != null && decodeVersion(existing.baseVersion ?: return@withLock null) != version) return@withLock null
                    stageManaged(scope, opId, slot, bytes)
                } else stageSaf(scope, opId, workspace, target.resourceId, bytes, expected, isAuthorized)
                    ?: return@withLock null
                ToolDraftRef(draft.opId, draft.proposedHash.hex, draft.opId)
            }

            private suspend fun requireCurrentGrant(workspaceId: String): WorkspaceEntity {
                ensureOwner(scope)
                val root = root(workspaceId) ?: throw IOException("Workspace unavailable")
                if (workspaceId !in selected || !isAuthorized() || root.grantState != "Granted" ||
                    (authorizedRoot != null && authorizedRoot != root)
                ) {
                    throw SecurityException("Workspace grant changed")
                }
                return root
            }
        }
    }

    private data class BaseHash(val value: Sha256?)

    private suspend fun writeManagedText(
        scope: SessionScope.Persistent, workspaceId: String, path: String, bytes: ByteArray, callId: String,
        isAuthorized: () -> Boolean, expected: BaseHash? = null,
    ): ManagedWorkspaceWriteReceipt? {
        val parts = requireNotNull(managedWorkspacePathParts(path))
        require(callId.isNotBlank() && bytes.size <= ManagedWorkspaceTextLimit && managedWorkspaceIsText(bytes))
        val slot = ManagedSlot(workspaceId, managedDirectoryId(parts.dropLast(1)), parts.last())
        val proposed = workspaceSha256(bytes)
        val token = "agent-write:${workspaceSha256("${scope.turn.turnId}\u0000$callId".encodeToByteArray()).hex}"
        dao.receipt(token)?.let { replay ->
            val operation = ownedOperation(scope, replay.opId)
            if (replay.postHash != proposed.hex || decodeVersion(replay.postVersion).slot != slot) {
                throw SecurityException("Workspace write replay has a different target or content")
            }
            blobs.read(proposed)
            checkManagedBinding(isAuthorized)
            return ManagedWorkspaceWriteReceipt(replay.opId, token, proposed.hex, operation.baseHash)
        }
        val before = managedVersion(slot)
        if (expected != null && before.contentHash != expected.value) return null
        val previous = dao.fileOpForTarget(scope.turn.turnId, workspaceId, managedLocator(slot))
        if (previous != null && (previous.undoState != null || when (previous.commitState) {
                "Draft" -> previous.baseVersion != encodeVersion(before)
                "AppliedVerified" -> previous.postVersion != encodeVersion(before)
                else -> true
            })) return null
        val beforeBytes = before.contentHash?.let { blobs.read(it) }
        require(beforeBytes == null || beforeBytes.size <= ManagedWorkspaceTextLimit && managedWorkspaceIsText(beforeBytes))
        if (blobs.save(bytes) != proposed) throw IOException("Workspace candidate failed SHA-256 verification")

        return database.withTransaction {
            ensureOwner(scope)
            if (version(slot) != before || !managedPathAvailable(slot)) return@withTransaction null
            checkManagedBinding(isAuthorized)
            val operation = previous ?: managedOperation(scope, id(), before, proposed)
            val after = replaceVersion(before, proposed, preserveObject = before.contentHash != null)
            dao.putFileOp(operation.copy(
                proposedExists = true, proposedHash = proposed.hex, proposedBlob = proposed.hex,
                postVersion = encodeVersion(after), postHash = proposed.hex, commitState = "AppliedVerified",
            ))
            dao.putReceipt(receipt(token, operation.opId, "${encodeVersion(before)}/${proposed.hex}", before, after))
            if (version(slot) != after) throw IOException("Workspace version failed readback")
            checkManagedBinding(isAuthorized)
            ManagedWorkspaceWriteReceipt(operation.opId, token, proposed.hex, operation.baseHash)
        }
    }

    private suspend fun checkManagedBinding(isAuthorized: () -> Boolean) {
        currentCoroutineContext().ensureActive()
        if (!isAuthorized()) throw SecurityException("Managed workspace binding was withdrawn")
    }

    override suspend fun stage(scope: SessionScope.Persistent, opId: String, content: InputStream): DraftRef = gate.withLock {
        ensureOwner(scope)
        val bytes = withContext(Dispatchers.IO) { readWorkspaceBytes(content) }
        stageStandalone(scope, opId, bytes)
    }

    override suspend fun managedVersion(slot: ManagedSlot): ManagedVersion = database.withTransaction { version(slot) }

    override suspend fun observeSafOriginal(document: SafDocument): Sha256 =
        workspaceSha256(saf.read(safRoot(document.workspaceId), document))

    suspend fun managedMutation(scope: SessionScope.Persistent, opId: String): ManagedMutation {
        val operation = ownedOperation(scope, opId)
        val baseline = decodeVersion(operation.baseVersion ?: throw IOException("No managed version"))
        val proposed = operation.proposedHash?.let { DraftRef(scope, opId, Sha256(it)) }
        return if (proposed == null) ManagedMutation.Delete(baseline)
        else if (baseline.contentHash == null) ManagedMutation.Create(baseline, proposed)
        else ManagedMutation.Replace(baseline, proposed)
    }

    override suspend fun commitManaged(request: ManagedCommit): CommitResult.Managed = gate.withLock {
        ensureOwner(request.scope)
        val mutation = request.mutation
        val expected = mutation.expected
        val input = when (mutation) {
            is ManagedMutation.Create -> mutation.draft
            is ManagedMutation.Replace -> mutation.draft
            is ManagedMutation.Delete -> null
        }
        val fingerprint = encodeVersion(expected) + "/" + input?.proposedHash?.hex.orEmpty()
        dao.receipt(request.directionToken)?.let { receipt ->
            if (receipt.opId != request.opId || receipt.expectedFingerprint != fingerprint) {
                return@withLock CommitResult.RefusedBeforeWrite(request.opId, RefusalReason.InvalidApproval)
            }
            val previous = dao.fileOp(request.opId)?.takeIf { it.turnId == request.scope.turn.turnId }
                ?: return@withLock CommitResult.RefusedBeforeWrite(request.opId, RefusalReason.InvalidApproval)
            return@withLock verifyManaged(previous, receipt)
        }
        val current = managedVersion(expected.slot)
        if (current != expected) return@withLock CommitResult.Conflict(request.opId, current.contentHash)
        val proposed = try {
            expected.contentHash?.let { blobs.read(it) }
            input?.let { blobs.save(blobs.readDraft(it)) }
        } catch (_: IOException) {
            return@withLock CommitResult.RefusedBeforeWrite(request.opId, RefusalReason.VerificationFailed)
        }
        if (!approvals.consumeManaged(request)) return@withLock CommitResult.RefusedBeforeWrite(request.opId, RefusalReason.InvalidApproval)

        val applied = database.withTransaction {
            val fresh = version(expected.slot)
            if (fresh != expected || (proposed != null && !managedPathAvailable(expected.slot))) return@withTransaction null
            val previous = dao.fileOp(request.opId)
            val operation = previous ?: managedOperation(request.scope, request.opId, expected, proposed)
            if (operation.turnId != request.scope.turn.turnId || operation.baseVersion != encodeVersion(expected) ||
                operation.proposedHash != proposed?.hex || operation.commitState != "Draft"
            ) return@withTransaction null
            dao.putFileOp(operation.copy(commitState = "Applying"))
            val after = replaceVersion(expected, proposed, preserveObject = expected.contentHash != null)
            val receipt = receipt(request.directionToken, request.opId, fingerprint, expected, after)
            dao.putReceipt(receipt)
            operation to receipt
        } ?: return@withLock CommitResult.Conflict(request.opId, managedVersion(expected.slot).contentHash)
        withContext(NonCancellable) { verifyManaged(applied.first, applied.second) }
    }

    suspend fun safOverwriteIntent(scope: SessionScope.Persistent, opId: String): SafOverwriteIntent {
        val operation = ownedOperation(scope, opId)
        val draft = DraftRef(scope, opId, Sha256(requireNotNull(operation.proposedHash)))
        val workspace = safRoot(operation.workspaceId)
        return SafOverwriteIntent(draft, workspace.document(operation.locator), Sha256(requireNotNull(operation.baseHash)),
            requireNotNull(workspace.treeUri))
    }

    suspend fun safOverwriteEpoch(intent: SafOverwriteIntent): Long? {
        val root = dao.root(intent.target.workspaceId) ?: return null
        if (root.backendKind != "SAF" || root.treeUri != intent.treeUri ||
            root.authority != intent.target.authority || root.rootDocumentId != intent.target.rootId
        ) return null
        return saf.overwriteEpoch(root)
    }

    suspend fun copyParent(scope: SessionScope.Persistent, opId: String): SafDirectory {
        val operation = ownedOperation(scope, opId)
        val workspace = safRoot(operation.workspaceId)
        require(saf.hasVerifiedCreate(workspace))
        return SafDirectory(workspace.workspaceId, requireNotNull(workspace.authority), requireNotNull(workspace.rootDocumentId), operation.parentId)
    }

    fun canCreateCopy(workspace: WorkspaceEntity): Boolean = saf.hasVerifiedCreate(workspace)

    override suspend fun saveSafCopy(request: SafCopyRequest): CommitResult.SafCopy = gate.withLock {
        val draft = request.draft
        ensureOwner(draft.scope)
        val existing = dao.fileOp(draft.opId)
        if (existing != null && existing.turnId != draft.scope.turn.turnId) {
            return@withLock CommitResult.RefusedBeforeWrite(draft.opId, RefusalReason.InvalidApproval)
        }
        val workspace = safRoot(request.parent.workspaceId)
        if (!safeWorkspaceName(request.displayName) || !saf.hasVerifiedCreate(workspace)) {
            return@withLock CommitResult.RefusedBeforeWrite(draft.opId, RefusalReason.Unsupported)
        }
        val bytes = try { blobs.readDraft(draft) } catch (_: IOException) {
            return@withLock CommitResult.RefusedBeforeWrite(draft.opId, RefusalReason.VerificationFailed)
        }
        if ((existing != null && (existing.commitState != "Draft" || existing.proposedHash != draft.proposedHash.hex)) ||
            !approvals.consumeCopy(request)
        ) {
            return@withLock CommitResult.RefusedBeforeWrite(draft.opId, RefusalReason.InvalidApproval)
        }
        val operation = existing ?: run {
            val proposed = blobs.save(bytes)
            WorkspaceFileOpEntity(draft.opId, draft.scope.turn.turnId, workspace.workspaceId, dao.nextOrdinal(draft.scope.turn.turnId),
                "Create", "new-copy:${draft.opId}", request.displayName, request.parent.directoryId,
                false, null, null, null, true, proposed.hex, proposed.hex).also { dao.putFileOp(it) }
        }
        val batch = beginBatch(operation, request.approvalRef, "Commit")
        var fresh: SafDocument? = null
        val result = try {
            fresh = saf.freshDestination(workspace, request.parent, request.displayName, mime(request.displayName))
            val original = dao.root(operation.workspaceId)
            if (original?.authority == fresh.authority && operation.locator == fresh.documentId) {
                throw IOException("Provider returned the original document for a new-file operation")
            }
            dao.putBatchItem(batch.copy(returnedDocId = fresh.documentId, updatedAt = now()))
            saf.overwrite(workspace, fresh, bytes)
            val actual = workspaceSha256(saf.read(workspace, fresh))
            if (actual == draft.proposedHash) CommitResult.SafCopyCreated(draft.opId, fresh, actual)
            else CommitResult.IncompleteCopy(draft.opId, fresh)
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) { finishCopy(operation, batch, CommitResult.IncompleteCopy(draft.opId, fresh)) }
            throw cancelled
        } catch (_: Exception) {
            CommitResult.IncompleteCopy(draft.opId, fresh)
        }
        withContext(NonCancellable) { finishCopy(operation, batch, result) }
        result
    }

    override suspend fun prepareSafOverwrite(first: FirstOverwriteConfirmation): BackupPreparation = gate.withLock {
        val intent = first.intent
        val operation = ownedOperation(intent.draft.scope, intent.draft.opId)
        if (operation.workspaceId != intent.target.workspaceId || operation.locator != intent.target.documentId ||
            operation.baseHash != intent.expectedOriginal.hex || operation.proposedHash != intent.draft.proposedHash.hex ||
            operation.commitState != "Draft"
        ) return@withLock BackupPreparation.Refused(RefusalReason.InvalidApproval)
        overwrites.prepare(first)
    }

    override suspend fun backup(scope: SessionScope.Persistent, backupId: String): BackupSnapshot? {
        ensureOwner(scope)
        val record = dao.overwriteByBackup(backupId) ?: return null
        val operation = dao.fileOp(record.opId)?.takeIf { it.turnId == scope.turn.turnId } ?: return null
        val tree = record.treeUri ?: dao.root(operation.workspaceId)?.treeUri ?: return null
        val intent = SafOverwriteIntent(
            DraftRef(scope, record.opId, Sha256(record.proposedHash)),
            SafDocument(operation.workspaceId, record.authority, record.rootId, record.documentId),
            Sha256(record.originalHash),
            tree,
        )
        val snapshot = BackupSnapshot(backupId, intent, Sha256(record.backupHash))
        return snapshot.takeIf { checkBackup(it) }
    }

    suspend fun backupForOperation(scope: SessionScope.Persistent, opId: String): BackupSnapshot? {
        ownedOperation(scope, opId)
        return dao.overwrite(opId)?.backupId?.let { backup(scope, it) }
    }

    override suspend fun stageFromBackup(
        scope: SessionScope.Persistent, newOpId: String, backup: BackupSnapshot,
    ): DraftRef = gate.withLock {
        ensureOwner(scope)
        ensureOwner(backup.intent.draft.scope)
        require(scope != backup.intent.draft.scope && newOpId != backup.intent.draft.opId && checkBackup(backup))
        stageStandalone(scope, newOpId, blobs.readBackup(backup))
    }

    override suspend fun overwriteSafOriginal(second: SecondOverwriteConfirmation): CommitResult.SafOverwrite = gate.withLock {
        val draft = second.prepared.first.intent.draft
        ensureOwner(draft.scope)
        overwrites.overwrite(second)
    }

    override suspend fun undoTurn(
        scope: SessionScope.Persistent, directionToken: String, approvalRef: String,
    ): UndoConflictReport = gate.withLock {
        ensureOwner(scope)
        val snapshot = dao.turnOps(scope.turn.turnId)
        val operations = snapshot.asReversed()
        if (!approvals.consumeUndo(scope, directionToken, approvalRef, snapshot)) {
            return@withLock UndoConflictReport(scope.turn.turnId, operations.map { UndoItem.Skipped(it.opId, UndoConflict.LostAccess) })
        }
        val items = mutableListOf<UndoItem>()
        val handled = mutableSetOf<String>()
        for (operation in operations) {
            if (!handled.add(operation.opId)) continue
            if (operation.opId.startsWith("rename-")) {
                val prefix = operation.opId.substringBeforeLast('-') + "-"
                val pair = operations.filter { it.opId.startsWith(prefix) }
                val changes = try {
                    database.withTransaction {
                        if (pair.size != 2) throw RenameUndoConflict()
                        pair.map { half ->
                            val item = undoOne(half, "$directionToken/${half.opId}")
                            if (item !is UndoItem.Restored) throw RenameUndoConflict()
                            item
                        }
                    }
                } catch (_: RenameUndoConflict) { pair.map { UndoItem.Skipped(it.opId, UndoConflict.ExternalChange) } }
                items.addAll(changes)
                handled.addAll(pair.map { it.opId })
                continue
            }
            val result = undoOne(operation, "$directionToken/${operation.opId}")
            items.add(result)
            if (result is UndoItem.Skipped && result.reason == UndoConflict.EffectUnknown) break
        }
        UndoConflictReport(scope.turn.turnId, items)
    }

    private suspend fun stageManaged(scope: SessionScope.Persistent, opId: String, slot: ManagedSlot, bytes: ByteArray): DraftRef {
        ensureOwner(scope)
        val expected = managedVersion(slot)
        val old = dao.fileOpForTarget(scope.turn.turnId, slot.workspaceId, managedLocator(slot))
        if (old != null && old.commitState != "Draft") throw IOException("Committed operation cannot be modified")
        val baseline = old?.baseVersion?.let(::decodeVersion) ?: expected
        baseline.contentHash?.let { blobs.read(it) }
        val draft = stageBytes(scope, old?.opId ?: opId, bytes)
        val proposed = blobs.save(bytes)
        dao.putFileOp((old ?: managedOperation(scope, draft.opId, baseline, proposed)).copy(
            proposedExists = true, proposedHash = proposed.hex, proposedBlob = proposed.hex,
        ))
        return draft
    }

    private suspend fun stageSaf(
        scope: SessionScope.Persistent, opId: String, workspace: WorkspaceEntity, targetId: String, bytes: ByteArray,
        expected: Sha256? = null,
        isAuthorized: (() -> Boolean)? = null,
    ): DraftRef? {
        val existing = dao.fileOpForTarget(scope.turn.turnId, workspace.workspaceId, targetId)
        if (existing != null && existing.commitState != "Draft") throw IOException("Committed operation cannot be modified")
        val document = workspace.document(targetId)
        val previousBaseline = existing?.baseHash?.let(::Sha256)
        val current = if (expected != null || previousBaseline == null) saf.read(workspace, document) else null
        if (expected != null && (workspaceSha256(requireNotNull(current)) != expected ||
                previousBaseline?.let { it != expected } == true)) return null
        val baseline = previousBaseline ?: blobs.save(requireNotNull(current))
        val parent = saf.parentOf(workspace, targetId)
        val entry = saf.list(workspace, parent).singleOrNull { it.resourceId == targetId && !it.directory }
            ?: throw IOException("Target metadata unavailable")
        suspend fun publishDraft(): DraftRef {
            if (isAuthorized != null) {
                ensureOwner(scope)
                checkManagedBinding(isAuthorized)
            }
            val draft = stageBytes(scope, existing?.opId ?: opId, bytes)
            val proposed = blobs.save(bytes)
            if (isAuthorized != null) checkManagedBinding(isAuthorized)
            dao.putFileOp((existing ?: WorkspaceFileOpEntity(
                draft.opId, scope.turn.turnId, workspace.workspaceId, dao.nextOrdinal(scope.turn.turnId), "Replace",
                targetId, entry.name, parent, true, null, baseline.hex, baseline.hex, true, proposed.hex, proposed.hex,
            )).copy(proposedExists = true, proposedHash = proposed.hex, proposedBlob = proposed.hex))
            if (isAuthorized != null) checkManagedBinding(isAuthorized)
            return draft
        }
        return if (isAuthorized == null) publishDraft() else database.withTransaction { publishDraft() }
    }

    private suspend fun stageStandalone(scope: SessionScope.Persistent, opId: String, bytes: ByteArray): DraftRef {
        val draft = stageBytes(scope, opId, bytes)
        dao.retainDraft(StandaloneDraftEntity(scope.turn.turnId, opId, draft.proposedHash.hex))
        return draft
    }

    private suspend fun stageBytes(scope: SessionScope.Persistent, opId: String, bytes: ByteArray): DraftRef {
        val draft = DraftRef(scope, opId, workspaceSha256(bytes))
        blobs.stage(draft, bytes)
        return draft
    }

    private suspend fun readCurrent(file: WorkspaceFileRef): ByteArray {
        val workspace = root(file.workspaceId) ?: throw IOException("Workspace unavailable")
        return if (workspace.backendKind == "SAF") saf.read(workspace, workspace.document(file.resourceId))
        else {
            val head = dao.head(file.workspaceId, file.resourceId)?.takeIf { it.present && it.nameKey != DIRECTORY_ENTRY }
                ?: throw IOException("File missing")
            blobs.read(Sha256(requireNotNull(head.blobHash)))
        }
    }

    private suspend fun managedOperation(
        scope: SessionScope.Persistent, opId: String, version: ManagedVersion, proposed: Sha256?,
    ) = WorkspaceFileOpEntity(
        opId, scope.turn.turnId, version.slot.workspaceId, dao.nextOrdinal(scope.turn.turnId),
        if (proposed == null) "Delete" else if (version.contentHash == null) "Create" else "Replace",
        managedLocator(version.slot), (managedDirectoryParts(version.slot.parentId).orEmpty() + version.slot.nameKey).joinToString("/"),
        version.slot.parentId,
        version.contentHash != null, encodeVersion(version), version.contentHash?.hex, version.contentHash?.hex,
        proposed != null, proposed?.hex, proposed?.hex,
    )

    private suspend fun version(slot: ManagedSlot): ManagedVersion {
        require(safeWorkspaceName(slot.nameKey) && managedDirectoryParts(slot.parentId) != null)
        if (dao.root(slot.workspaceId)?.takeIf { it.grantState == "Granted" }?.backendKind != "Managed") throw IOException("Managed workspace unavailable")
        val binding = dao.slot(slot.workspaceId, slot.parentId, slot.nameKey)
        val head = binding?.occupantId?.let { dao.head(slot.workspaceId, it) ?: throw IOException("Invalid managed binding") }
        return ManagedVersion(
            slot, binding?.slotGeneration ?: 0, head?.objectId, head?.generation, head?.blobHash?.let(::Sha256),
        )
    }

    private suspend fun managedPathAvailable(slot: ManagedSlot): Boolean {
        val directories = requireNotNull(managedDirectoryParts(slot.parentId))
        for ((index, name) in directories.withIndex()) {
            val ancestor = ManagedSlot(slot.workspaceId, managedDirectoryId(directories.take(index)), name)
            if (version(ancestor).contentHash != null) return false
        }
        val directory = managedDirectoryId(directories + slot.nameKey)
        return !dao.managedDirectoryExists(slot.workspaceId, directory, "$directory/")
    }

    private suspend fun replaceVersion(before: ManagedVersion, hash: Sha256?, preserveObject: Boolean): ManagedVersion {
        val slot = before.slot
        val objectId = if (preserveObject) requireNotNull(before.objectId) else id()
        val objectGeneration = if (preserveObject) Math.addExact(requireNotNull(before.objectGeneration), 1) else 1
        val slotGeneration = Math.addExact(before.slotGeneration, 1)
        dao.putHead(ManagedHeadEntity(slot.workspaceId, objectId, objectGeneration, hash != null, hash?.hex, slot.parentId, slot.nameKey))
        dao.putSlot(ManagedNameSlotEntity(slot.workspaceId, slot.parentId, slot.nameKey, slotGeneration, objectId))
        return ManagedVersion(slot, slotGeneration, objectId, objectGeneration, hash)
    }

    private fun receipt(
        token: String, opId: String, fingerprint: String, before: ManagedVersion, after: ManagedVersion,
    ) = ProviderReceiptEntity(token, opId, fingerprint, requireNotNull(after.objectId), before.objectGeneration,
        requireNotNull(after.objectGeneration), after.slotGeneration, after.contentHash != null, after.contentHash?.hex, encodeVersion(after))

    private suspend fun verifyManaged(operation: WorkspaceFileOpEntity, receipt: ProviderReceiptEntity): CommitResult.Managed {
        val after = decodeVersion(receipt.postVersion)
        val valid = runCatching {
            managedVersion(after.slot) == after && (after.contentHash?.let { blobs.read(it); true } ?: true)
        }.getOrDefault(false)
        val current = dao.fileOp(operation.opId) ?: operation
        if (current.commitState != "AppliedVerified") {
            dao.putFileOp(current.copy(postVersion = receipt.postVersion, postHash = receipt.postHash,
                commitState = if (valid) "AppliedVerified" else "EffectUnknown"))
        }
        return if (valid) CommitResult.ManagedApplied(operation.opId, after, receipt.directionToken)
        else CommitResult.ManagedEffectUnknown(operation.opId, receipt.directionToken)
    }

    private suspend fun undoOne(operation: WorkspaceFileOpEntity, token: String): UndoItem {
        val id = operation.opId
        if (operation.baseVersion == null) {
            val saf = dao.overwrite(id)
            return if (operation.commitState == "Draft" && saf == null) UndoItem.Skipped(id, UndoConflict.Unsupported)
            else UndoItem.ManualRecovery(id, saf?.backupId)
        }
        if (operation.commitState != "AppliedVerified" || operation.postVersion == null) {
            return UndoItem.Skipped(id, if (operation.commitState == "EffectUnknown") UndoConflict.EffectUnknown else UndoConflict.Unsupported)
        }
        if (operation.undoState == "Undone") return UndoItem.Skipped(id, UndoConflict.Unsupported)
        if (operation.undoState == "Undoing" || operation.undoState == "EffectUnknown") {
            return UndoItem.Skipped(id, UndoConflict.EffectUnknown)
        }
        val expected = decodeVersion(operation.postVersion)
        val baseline = decodeVersion(operation.baseVersion)
        if (expected.slot.nameKey == DIRECTORY_ENTRY && (dao.files(expected.slot.workspaceId, expected.slot.parentId)
                .any { it.nameKey != DIRECTORY_ENTRY } || dao.managedParentPaths(expected.slot.workspaceId, expected.slot.parentId + "/").isNotEmpty()))
            return UndoItem.Skipped(id, UndoConflict.ExternalChange)
        val current = managedVersion(expected.slot)
        if (current != expected) return UndoItem.Skipped(id, UndoConflict.ExternalChange)
        try { baseline.contentHash?.let { blobs.read(it) } } catch (_: IOException) {
            return UndoItem.Skipped(id, UndoConflict.MissingBaseline)
        }
        val undoReceipt = database.withTransaction {
            if (version(expected.slot) != expected || (baseline.contentHash != null && !managedPathAvailable(expected.slot))) {
                return@withTransaction null
            }
            val restored = replaceVersion(expected, baseline.contentHash, preserveObject = true)
            val receipt = receipt(token, id, operation.postVersion, expected, restored)
            dao.putReceipt(receipt)
            dao.putFileOp(operation.copy(undoState = "Undoing"))
            receipt
        } ?: return UndoItem.Skipped(id, UndoConflict.ExternalChange)
        return withContext(NonCancellable) {
            val restored = decodeVersion(undoReceipt.postVersion)
            val verified = runCatching {
                managedVersion(restored.slot) == restored && (restored.contentHash?.let { blobs.read(it); true } ?: true)
            }.getOrDefault(false)
            dao.putFileOp(operation.copy(undoState = if (verified) "Undone" else "EffectUnknown"))
            if (verified) UndoItem.Restored(id, restored) else UndoItem.Skipped(id, UndoConflict.EffectUnknown)
        }
    }

    private suspend fun recordBackup(first: FirstOverwriteConfirmation, bytes: ByteArray): BackupSnapshot = withContext(NonCancellable) {
        val intent = first.intent
        val snapshot = BackupSnapshot(id(), intent, workspaceSha256(bytes))
        blobs.saveBackup(snapshot, bytes)
        val target = intent.target
        dao.putOverwrite(SafOverwriteEntity(intent.draft.opId, target.authority, target.rootId, target.documentId,
            intent.expectedOriginal.hex, intent.draft.proposedHash.hex, first.id, null, snapshot.backupId, snapshot.sha256.hex,
            first.epoch, "BackupVerified", intent.treeUri))
        snapshot
    }

    private suspend fun checkBackup(snapshot: BackupSnapshot): Boolean {
        val record = dao.overwriteByBackup(snapshot.backupId) ?: return false
        val intent = snapshot.intent
        return record.opId == intent.draft.opId && record.backupHash == snapshot.sha256.hex &&
            (record.treeUri == null || record.treeUri == intent.treeUri) &&
            record.authority == intent.target.authority && record.rootId == intent.target.rootId &&
            record.documentId == intent.target.documentId && record.originalHash == intent.expectedOriginal.hex &&
            record.proposedHash == intent.draft.proposedHash.hex && try {
                blobs.readBackup(snapshot)
                true
            } catch (_: IOException) {
                false
            }
    }

    private suspend fun beginOverwrite(second: SecondOverwriteConfirmation): Boolean = database.withTransaction {
        val first = second.prepared.first
        val draft = first.intent.draft
        val record = dao.overwriteByBackup(second.prepared.backup.backupId) ?: return@withTransaction false
        val operation = dao.fileOp(draft.opId) ?: return@withTransaction false
        if (record.firstId != first.id || record.opId != draft.opId || record.treeUri != first.intent.treeUri ||
            record.state != "BackupVerified" || operation.commitState != "Draft" || record.epoch != second.epoch ||
            operation.workspaceId != first.intent.target.workspaceId || operation.locator != first.intent.target.documentId ||
            operation.turnId != draft.scope.turn.turnId || operation.baseHash != first.intent.expectedOriginal.hex ||
            operation.proposedHash != draft.proposedHash.hex
        ) return@withTransaction false
        dao.putOverwrite(record.copy(secondId = second.id, state = "Applying"))
        dao.putFileOp(operation.copy(commitState = "Applying"))
        true
    }

    private suspend fun finishOverwrite(second: SecondOverwriteConfirmation, result: CommitResult.SafOverwrite) {
        val id = second.prepared.first.intent.draft.opId
        database.withTransaction {
            val operation = dao.fileOp(id) ?: throw IOException("Operation no longer registered")
            val record = dao.overwriteByBackup(second.prepared.backup.backupId)
                ?.takeIf { it.secondId == second.id && it.state == "Applying" }
                ?: throw IOException("Backup attempt no longer applying")
            val verified = result as? CommitResult.SafOverwritten
            val state = when (result) {
                is CommitResult.SafOverwritten -> "AppliedVerified"
                is CommitResult.Conflict -> "Conflict"
                is CommitResult.RefusedBeforeWrite -> "Skipped"
                is CommitResult.SafOverwriteUnknown -> "EffectUnknown"
            }
            dao.putOverwrite(record.copy(state = state))
            dao.putFileOp(operation.copy(
                commitState = if (result is CommitResult.RefusedBeforeWrite) "Draft" else state,
                postHash = verified?.verified?.hex,
            ))
        }
    }

    private suspend fun beginBatch(operation: WorkspaceFileOpEntity, token: String, direction: String) = database.withTransaction {
        val batch = WorkspaceBatchEntity(id(), operation.turnId, direction, "Applying", now())
        val item = WorkspaceBatchItemEntity(batch.batchId, operation.opId, operation.ordinal, token, "Applying", operation.baseVersion, updatedAt = now())
        dao.putBatch(batch)
        dao.putBatchItem(item)
        dao.putFileOp(operation.copy(commitState = "Applying"))
        item
    }

    private suspend fun finishCopy(operation: WorkspaceFileOpEntity, item: WorkspaceBatchItemEntity, result: CommitResult.SafCopy) {
        val created = result as? CommitResult.SafCopyCreated
        val incomplete = result as? CommitResult.IncompleteCopy
        val updated = if (created != null) "AppliedVerified" else "EffectUnknown"
        val time = now()
        database.withTransaction {
            dao.putBatch(WorkspaceBatchEntity(item.batchId, operation.turnId, "Commit", updated, item.updatedAt, time))
            dao.putBatchItem(item.copy(state = updated, returnedDocId = created?.fresh?.documentId ?: incomplete?.fresh?.documentId,
                observedHash = created?.verified?.hex, updatedAt = time))
            dao.putFileOp(operation.copy(commitState = updated, postHash = created?.verified?.hex))
        }
    }

    private suspend fun ownedOperation(scope: SessionScope.Persistent, opId: String): WorkspaceFileOpEntity {
        ensureOwner(scope)
        return dao.fileOp(opId)?.takeIf { it.turnId == scope.turn.turnId } ?: throw SecurityException("Unknown operation")
    }

    private suspend fun ensureOwner(scope: SessionScope.Persistent) {
        if (!database.ownsPersistentTurn(scope)) throw SecurityException("Unregistered persistent turn")
    }

    private suspend fun safRoot(id: String): WorkspaceEntity =
        dao.root(id)?.takeIf { it.backendKind == "SAF" } ?: throw SecurityException("Unknown SAF workspace")

    private suspend fun refresh(root: WorkspaceEntity): WorkspaceEntity {
        if (root.backendKind != "SAF") return root
        val flags = saf.flags(root)
        if (flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION == 0) saf.invalidateGrant(root.workspaceId)
        val state = if (flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0) "Granted" else "Revoked"
        val capability = saf.capability(root, flags)
        return root.copy(grantState = state, capabilityClass = capability)
    }

    private fun WorkspaceEntity.document(id: String) = SafDocument(workspaceId, requireNotNull(authority), requireNotNull(rootDocumentId), id)
    private fun managedLocator(slot: ManagedSlot) = "${slot.parentId}/${slot.nameKey}"

    private fun managedDirectoryId(parts: List<String>) =
        if (parts.isEmpty()) MANAGED_ROOT else MANAGED_DIRECTORY + parts.joinToString("/")

    private fun managedDirectoryParts(id: String): List<String>? = when {
        id == MANAGED_ROOT -> emptyList()
        id.startsWith(MANAGED_DIRECTORY) -> managedWorkspacePathParts(id.removePrefix(MANAGED_DIRECTORY))
        else -> null
    }

    private fun managedWorkspace(id: String, name: String) =
        WorkspaceEntity(id, "Managed", name, null, null, null, 0, "Granted", "ConditionalAtomic", "1", now())

    private fun id() = UUID.randomUUID().toString()
    private fun now() = System.currentTimeMillis()

    private fun mime(fileName: String): String = android.webkit.MimeTypeMap.getSingleton()
        .getMimeTypeFromExtension(fileName.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"

    companion object {
        const val MANAGED_ROOT = "root"
        private const val DEFAULT_MANAGED_ID = "managed-default"
        private const val MANAGED_DIRECTORY = "dir:"
        private const val DIRECTORY_ENTRY = ":" // unreachable via managedWorkspacePathParts
    }
}

@Serializable
private data class StoredManagedVersion(
    val workspaceId: String, val parentId: String, val name: String, val slotGeneration: Long,
    val objectId: String?, val objectGeneration: Long?, val sha: String?,
)

private fun encodeVersion(version: ManagedVersion): String = Json.encodeToString(StoredManagedVersion(
    version.slot.workspaceId, version.slot.parentId, version.slot.nameKey, version.slotGeneration,
    version.objectId, version.objectGeneration, version.contentHash?.hex,
))

private fun decodeVersion(value: String): ManagedVersion = Json.decodeFromString<StoredManagedVersion>(value).let {
    ManagedVersion(ManagedSlot(it.workspaceId, it.parentId, it.name), it.slotGeneration,
        it.objectId, it.objectGeneration, it.sha?.let(::Sha256))
}

private class RenameUndoConflict : RuntimeException()
