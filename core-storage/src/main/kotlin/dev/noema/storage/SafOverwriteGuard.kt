package dev.noema.storage

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException

/** Drives the same two-confirmation sequence against real SAF and deterministic test providers. */
internal class SafOverwriteGuard(
    private val approvals: WorkspaceApprovalBook,
    private val currentEpoch: suspend (SafOverwriteIntent) -> Long?,
    private val read: suspend (SafDocument) -> ByteArray,
    private val write: suspend (SecondOverwriteConfirmation, ByteArray, (Long?) -> Boolean) -> Boolean,
    private val candidate: suspend (DraftRef) -> ByteArray,
    private val backup: suspend (FirstOverwriteConfirmation, ByteArray) -> BackupSnapshot,
    private val verifyBackup: suspend (BackupSnapshot) -> Boolean,
    private val begin: suspend (SecondOverwriteConfirmation) -> Boolean,
    private val finish: suspend (SecondOverwriteConfirmation, CommitResult.SafOverwrite) -> Unit,
) {
    suspend fun prepare(first: FirstOverwriteConfirmation): BackupPreparation {
        if (!approvals.claimBackup(first, currentEpoch(first.intent))) {
            return BackupPreparation.Refused(RefusalReason.ExpiredOrReplayed)
        }
        var ready = false
        try {
            val original = try {
                read(first.intent.target)
            } catch (_: SecurityException) {
                return BackupPreparation.Refused(RefusalReason.NoAccess)
            } catch (_: IOException) {
                return BackupPreparation.Refused(RefusalReason.MissingTarget)
            }
            val actual = workspaceSha256(original)
            if (actual != first.intent.expectedOriginal) return BackupPreparation.Conflict(actual)
            val saved = try {
                backup(first, original)
            } catch (_: IOException) {
                return BackupPreparation.Refused(RefusalReason.VerificationFailed)
            }
            val prepared = PreparedSafOverwrite(first, saved)
            ready = currentEpoch(first.intent) == first.epoch && approvals.markPrepared(prepared)
            return if (ready) BackupPreparation.Ready(prepared)
            else BackupPreparation.Refused(RefusalReason.ExpiredOrReplayed)
        } finally {
            if (!ready) approvals.revoke(first.id)
        }
    }

    suspend fun overwrite(second: SecondOverwriteConfirmation): CommitResult.SafOverwrite {
        val (first, originalBackup) = second.prepared
        val intent = first.intent
        val opId = intent.draft.opId
        fun refused(reason: RefusalReason) = CommitResult.RefusedBeforeWrite(opId, reason, originalBackup.backupId)
        if (!approvals.permitsOverwrite(second, currentEpoch(intent))) return refused(RefusalReason.ExpiredOrReplayed)

        val unknown = CommitResult.SafOverwriteUnknown(second)
        var recordedStart = false
        var openedWritePath = false
        val result = try {
            if (!verifyBackup(originalBackup)) return refused(RefusalReason.VerificationFailed)
            val bytes = candidate(intent.draft)
            if (workspaceSha256(bytes) != intent.draft.proposedHash) return refused(RefusalReason.VerificationFailed)
            val live = workspaceSha256(read(intent.target))
            if (live != intent.expectedOriginal) return CommitResult.Conflict(opId, live, originalBackup.backupId)
            withContext(NonCancellable) { recordedStart = begin(second) }
            if (!recordedStart) return refused(RefusalReason.ExpiredOrReplayed)
            currentCoroutineContext().ensureActive()

            val prewrite = workspaceSha256(read(intent.target))
            if (prewrite != intent.expectedOriginal) {
                CommitResult.Conflict(opId, prewrite, originalBackup.backupId)
            } else if (write(second, bytes) { epoch ->
                    approvals.consumeOverwrite(second, epoch).also { openedWritePath = it }
                }
            ) {
                val actual = workspaceSha256(read(intent.target))
                if (actual == intent.draft.proposedHash) CommitResult.SafOverwritten(second, actual, second.id)
                else unknown
            } else {
                refused(RefusalReason.ExpiredOrReplayed)
            }
        } catch (cancelled: CancellationException) {
            if (recordedStart) withContext(NonCancellable) {
                record(second, if (openedWritePath) unknown else refused(RefusalReason.VerificationFailed))
            }
            throw cancelled
        } catch (_: SecurityException) {
            if (openedWritePath) unknown else refused(RefusalReason.NoAccess)
        } catch (_: Exception) {
            if (openedWritePath) unknown else refused(RefusalReason.VerificationFailed)
        } finally {
            approvals.revoke(first.id)
        }
        if (!recordedStart) return result
        return withContext(NonCancellable) {
            if (record(second, result)) result
            else {
                if (openedWritePath && result != unknown) record(second, unknown)
                if (openedWritePath) unknown else result
            }
        }
    }

    private suspend fun record(second: SecondOverwriteConfirmation, result: CommitResult.SafOverwrite): Boolean =
        try {
            finish(second, result)
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
}
