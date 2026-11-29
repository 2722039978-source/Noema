package dev.noema.storage

import dev.noema.skills.SessionScope
import java.io.InputStream

data class Sha256(val hex: String) {
    init { require(hex.matches(Regex("[0-9a-f]{64}"))) }
}

data class DraftRef(val scope: SessionScope.Persistent, val opId: String, val proposedHash: Sha256)
data class ManagedSlot(val workspaceId: String, val parentId: String, val nameKey: String)

/** Includes a generation even for an empty name slot, so an ABA edit invalidates the old stamp. */
data class ManagedVersion(
    val slot: ManagedSlot, val slotGeneration: Long, val objectId: String?,
    val objectGeneration: Long?, val contentHash: Sha256?,
) {
    init {
        require(slotGeneration >= 0 && (objectGeneration == null || objectGeneration >= 0))
        require((objectId == null) == (objectGeneration == null))
        require(contentHash == null || objectId != null)
    }
}

sealed interface ManagedMutation {
    val expected: ManagedVersion
    data class Create(override val expected: ManagedVersion, val draft: DraftRef) : ManagedMutation {
        init { require(expected.contentHash == null) }
    }
    data class Replace(override val expected: ManagedVersion, val draft: DraftRef) : ManagedMutation {
        init { require(expected.contentHash != null) }
    }
    data class Delete(override val expected: ManagedVersion) : ManagedMutation {
        init { require(expected.contentHash != null) }
    }
}

data class ManagedCommit(
    val scope: SessionScope.Persistent, val opId: String, val mutation: ManagedMutation,
    val directionToken: String, val approvalRef: String,
) {
    init {
        val draft = when (mutation) {
            is ManagedMutation.Create -> mutation.draft
            is ManagedMutation.Replace -> mutation.draft
            is ManagedMutation.Delete -> null
        }
        require(draft == null || (draft.scope == scope && draft.opId == opId))
        require(directionToken.isNotBlank() && approvalRef.isNotBlank())
    }
}

data class SafDirectory(val workspaceId: String, val authority: String, val rootId: String, val directoryId: String)
data class SafDocument(val workspaceId: String, val authority: String, val rootId: String, val documentId: String)
data class SafCopyRequest(val draft: DraftRef, val parent: SafDirectory, val displayName: String, val approvalRef: String)

data class SafOverwriteIntent(
    val draft: DraftRef,
    val target: SafDocument,
    val expectedOriginal: Sha256,
    val treeUri: String,
) {
    init { require(treeUri.isNotBlank()) }
}
data class FirstOverwriteConfirmation(val id: String, val intent: SafOverwriteIntent, val epoch: Long, val expiresAtUtcMs: Long) {
    init { require(id.isNotBlank() && epoch > 0 && expiresAtUtcMs > 0) }
}
data class BackupSnapshot(val backupId: String, val intent: SafOverwriteIntent, val sha256: Sha256) {
    init { require(backupId.isNotBlank() && sha256 == intent.expectedOriginal) }
}
data class PreparedSafOverwrite(val first: FirstOverwriteConfirmation, val backup: BackupSnapshot) {
    init { require(first.intent == backup.intent) }
}
data class SecondOverwriteConfirmation(
    val id: String, val prepared: PreparedSafOverwrite, val epoch: Long, val expiresAtUtcMs: Long,
) {
    init {
        require(id.isNotBlank() && id != prepared.first.id)
        require(epoch == prepared.first.epoch && expiresAtUtcMs > 0)
    }
}

/** A prepared receipt represents a durably recorded, re-opened backup. Preparation never opens a write handle. */
sealed interface BackupPreparation {
    data class Ready(val prepared: PreparedSafOverwrite) : BackupPreparation
    data class Conflict(val observed: Sha256?) : BackupPreparation
    data class Refused(val reason: RefusalReason) : BackupPreparation
}

enum class RefusalReason { NoAccess, Unsupported, MissingTarget, StorageFull, VerificationFailed, InvalidApproval, ExpiredOrReplayed }
sealed interface CommitResult {
    sealed interface Managed : CommitResult
    sealed interface SafCopy : CommitResult
    sealed interface SafOverwrite : CommitResult

    data class ManagedApplied(val opId: String, val after: ManagedVersion, val receiptRef: String) : Managed
    data class SafCopyCreated(val opId: String, val fresh: SafDocument, val verified: Sha256) : SafCopy
    data class SafOverwritten(val second: SecondOverwriteConfirmation, val verified: Sha256, val receiptRef: String) : SafOverwrite {
        init { require(verified == second.prepared.first.intent.draft.proposedHash && receiptRef.isNotBlank()) }
    }
    data class Conflict(val opId: String, val observed: Sha256?, val backupId: String? = null) : Managed, SafCopy, SafOverwrite
    data class RefusedBeforeWrite(val opId: String, val reason: RefusalReason, val backupId: String? = null) : Managed, SafCopy, SafOverwrite
    data class ManagedEffectUnknown(val opId: String, val directionToken: String) : Managed
    data class IncompleteCopy(val opId: String, val fresh: SafDocument?) : SafCopy
    /** Original may already be changed. Both approvals and the verified backup are always available for reconciliation. */
    data class SafOverwriteUnknown(val second: SecondOverwriteConfirmation) : SafOverwrite
}

enum class UndoConflict { ExternalChange, IdentityChanged, LostAccess, MissingBaseline, Unsupported, EffectUnknown }
sealed interface UndoItem {
    val opId: String
    data class Restored(override val opId: String, val verified: ManagedVersion) : UndoItem
    data class Skipped(override val opId: String, val reason: UndoConflict) : UndoItem
    data class ManualRecovery(override val opId: String, val backupId: String?) : UndoItem
}
data class UndoConflictReport(val turnId: String, val items: List<UndoItem>) {
    init { require(items.distinctBy { it.opId }.size == items.size) }
}

interface DraftWorkspacePort {
    /** Caller owns the stream. The port snapshots immutable bytes before returning. */
    suspend fun stage(scope: SessionScope.Persistent, opId: String, content: InputStream): DraftRef
    suspend fun managedVersion(slot: ManagedSlot): ManagedVersion
    suspend fun observeSafOriginal(document: SafDocument): Sha256
    suspend fun commitManaged(request: ManagedCommit): CommitResult.Managed
    suspend fun saveSafCopy(request: SafCopyRequest): CommitResult.SafCopy
    suspend fun prepareSafOverwrite(first: FirstOverwriteConfirmation): BackupPreparation
    suspend fun backup(scope: SessionScope.Persistent, backupId: String): BackupSnapshot?
    /** Verify immutable backup bytes before producing a fresh draft for save-as or a new overwrite flow. */
    suspend fun stageFromBackup(scope: SessionScope.Persistent, newOpId: String, backup: BackupSnapshot): DraftRef

    /** Re-resolve both approvals and backup in trusted stores; check identity, epoch, expiry, and current SHA
     * immediately before opening the original. Consume authorizations once, record intent, then verify readback.
     * SAF cannot atomically compare and replace. Only a hash-verified readback may return SafOverwritten. */
    suspend fun overwriteSafOriginal(second: SecondOverwriteConfirmation): CommitResult.SafOverwrite

    /** Reverse managed items only. List conflicts and generic SAF effects individually, preserving external edits. */
    suspend fun undoTurn(scope: SessionScope.Persistent, directionToken: String, approvalRef: String): UndoConflictReport
}
