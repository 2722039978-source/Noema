package dev.noema.storage

import dev.noema.skills.SessionScope
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

/** In-process, single-use authorizations issued by the local confirmation screen. */
class WorkspaceApprovalBook(private val now: () -> Long = System::currentTimeMillis) {
    private data class Permit(val value: Any, val expiresAt: Long)
    private data class BackupPermit(
        val first: FirstOverwriteConfirmation,
        var inProgress: Boolean = false,
        var prepared: PreparedSafOverwrite? = null,
        var second: SecondOverwriteConfirmation? = null,
    )
    private data class Undo(val scope: SessionScope.Persistent, val token: String, val operations: List<WorkspaceFileOpEntity>)

    private val permits = mutableMapOf<String, Permit>()
    private val backups = mutableMapOf<String, BackupPermit>()

    @Synchronized
    fun approveManaged(
        scope: SessionScope.Persistent, opId: String, mutation: ManagedMutation, directionToken: String,
    ): ManagedCommit {
        expire()
        val request = ManagedCommit(scope, opId, mutation, directionToken, id())
        permits[request.approvalRef] = Permit(request, expires())
        return request
    }

    @Synchronized
    fun approveCopy(draft: DraftRef, parent: SafDirectory, displayName: String): SafCopyRequest {
        expire()
        val request = SafCopyRequest(draft, parent, displayName, id())
        permits[request.approvalRef] = Permit(request, expires())
        return request
    }

    @Synchronized
    fun approveUndo(scope: SessionScope.Persistent, directionToken: String, operations: List<WorkspaceFileOpEntity>): String {
        expire()
        require(operations.all { it.turnId == scope.turn.turnId })
        return id().also { permits[it] = Permit(Undo(scope, directionToken, operations.toList()), expires()) }
    }

    @Synchronized
    fun approveSafBackup(intent: SafOverwriteIntent, epoch: Long): FirstOverwriteConfirmation {
        expire()
        backups.values.removeAll {
            it.first.intent.draft.scope == intent.draft.scope && it.first.intent.draft.opId == intent.draft.opId
        }
        val first = FirstOverwriteConfirmation(id(), intent, epoch, expires())
        backups[first.id] = BackupPermit(first)
        return first
    }

    @Synchronized
    fun approveSafOverwrite(prepared: PreparedSafOverwrite): SecondOverwriteConfirmation {
        expire()
        val first = prepared.first
        val permit = backups[first.id]
        require(permit != null && permit.prepared == prepared && permit.second == null) {
            "Verified first confirmation is no longer active"
        }
        return SecondOverwriteConfirmation(id(), prepared, first.epoch, expires()).also { permit.second = it }
    }

    @Synchronized
    fun revoke(approvalId: String) {
        permits.remove(approvalId)
        backups.remove(approvalId)
        backups.values.removeAll { it.second?.id == approvalId }
    }

    @Synchronized
    internal fun claimBackup(first: FirstOverwriteConfirmation, epoch: Long?): Boolean {
        expire()
        val permit = backups[first.id] ?: return false
        if (first.epoch != epoch || permit.first != first || permit.inProgress) return false
        permit.inProgress = true
        return true
    }

    @Synchronized
    internal fun markPrepared(prepared: PreparedSafOverwrite): Boolean {
        expire()
        val permit = backups[prepared.first.id] ?: return false
        if (permit.first != prepared.first || !permit.inProgress || permit.prepared != null) return false
        permit.prepared = prepared
        return true
    }

    @Synchronized
    internal fun permitsOverwrite(second: SecondOverwriteConfirmation, epoch: Long?): Boolean {
        expire()
        return second.epoch == epoch && second.expiresAtUtcMs > now() &&
            backups[second.prepared.first.id]?.second == second
    }

    @Synchronized
    internal fun consumeOverwrite(second: SecondOverwriteConfirmation, epoch: Long?): Boolean {
        if (!permitsOverwrite(second, epoch)) return false
        backups.remove(second.prepared.first.id)
        return true
    }

    @Synchronized
    internal fun consumeManaged(request: ManagedCommit) = consume(request.approvalRef, request)

    @Synchronized
    internal fun consumeCopy(request: SafCopyRequest) = consume(request.approvalRef, request)

    @Synchronized
    internal fun consumeUndo(
        scope: SessionScope.Persistent, token: String, approvalId: String, operations: List<WorkspaceFileOpEntity>,
    ) = consume(approvalId, Undo(scope, token, operations))

    private fun consume(id: String, expected: Any): Boolean {
        expire()
        if (permits[id]?.value != expected) return false
        permits.remove(id)
        return true
    }

    private fun expire() {
        val timestamp = now()
        permits.values.removeAll { it.expiresAt <= timestamp }
        backups.values.removeAll { it.first.expiresAtUtcMs <= timestamp }
    }

    private fun id() = UUID.randomUUID().toString()
    private fun expires() = now() + 120_000L
}

internal fun workspaceSha256(bytes: ByteArray) = Sha256(MessageDigest.getInstance("SHA-256")
    .digest(bytes).joinToString("") { "%02x".format(Locale.ROOT, it) })
