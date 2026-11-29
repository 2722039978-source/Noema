package dev.noema.storage

import dev.noema.skills.SessionScope
import dev.noema.skills.TurnRef
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class SafOverwriteGuardTest {
    private val before = "before".toByteArray()
    private val after = "after".toByteArray()
    private val scope = SessionScope.Persistent(TurnRef("conversation", "turn", "run"))
    private val document = SafDocument("work", "documents", "root", "file")
    private val intent = SafOverwriteIntent(
        DraftRef(scope, "op", workspaceSha256(after)), document, workspaceSha256(before), "content://documents/tree/root",
    )
    private var live = before
    private var writes = 0
    private var failReadback = false
    private var changeAtJournalCommit = false
    private var grantEpoch: Long? = 4
    private var changeEpochAtJournalCommit = false
    private var revokeAtJournalCommit = false
    private var failDuringWrite = false
    private var recorded: CommitResult.SafOverwrite? = null
    private val savedBackups = mutableListOf<BackupSnapshot>()
    private val approvals = WorkspaceApprovalBook { 1_000L }
    private val guard = SafOverwriteGuard(
        approvals,
        currentEpoch = { grantEpoch },
        read = {
            if (failReadback && writes > 0) throw IOException()
            live.copyOf()
        },
        write = { _, bytes, authorizeOpen ->
            if (!authorizeOpen(grantEpoch)) false
            else {
                writes++
                live = bytes.copyOf()
                if (failDuringWrite) error("Provider changed bytes before raising a runtime exception")
                true
            }
        },
        candidate = { after.copyOf() },
        backup = { first, bytes ->
            assertArrayEquals(before, bytes)
            BackupSnapshot("backup-${savedBackups.size}", first.intent, workspaceSha256(bytes)).also(savedBackups::add)
        },
        verifyBackup = { it in savedBackups },
        begin = { second ->
            if (changeAtJournalCommit) live = "synchronized edit".toByteArray()
            if (changeEpochAtJournalCommit) grantEpoch = 5
            if (revokeAtJournalCommit) approvals.revoke(second.prepared.first.id)
            true
        },
        finish = { _, result -> recorded = result },
    )

    @Test fun firstConfirmationOnlyVerifiesBackupAndCannotBeReplayed() = runBlocking {
        val first = approvals.approveSafBackup(intent, 4)
        val prepared = (guard.prepare(first) as BackupPreparation.Ready).prepared
        assertEquals(0, writes)
        assertEquals(workspaceSha256(before), prepared.backup.sha256)
        assertTrue(guard.prepare(first) is BackupPreparation.Refused)
        val fake = SecondOverwriteConfirmation("forged", prepared, 4, 4_000)
        assertTrue(guard.overwrite(fake) is CommitResult.RefusedBeforeWrite)
        assertEquals(0, writes)
    }

    @Test fun changeAfterFirstConfirmationPreventsAnyWrite() = runBlocking {
        val first = approvals.approveSafBackup(intent, 4)
        val prepared = (guard.prepare(first) as BackupPreparation.Ready).prepared
        val second = approvals.approveSafOverwrite(prepared)
        live = "external edit".toByteArray()
        assertTrue(guard.overwrite(second) is CommitResult.Conflict)
        assertEquals(0, writes)
        assertEquals(prepared.backup, savedBackups.single())
    }

    @Test fun effectWithoutReadbackIsUnknownAndCannotBeAutomaticallyRetried() = runBlocking {
        val first = approvals.approveSafBackup(intent, 4)
        val prepared = (guard.prepare(first) as BackupPreparation.Ready).prepared
        val second = approvals.approveSafOverwrite(prepared)
        failReadback = true
        val result = guard.overwrite(second)
        assertEquals(CommitResult.SafOverwriteUnknown(second), result)
        assertEquals(result, recorded)
        assertTrue(guard.overwrite(second) is CommitResult.RefusedBeforeWrite)
        assertEquals(1, writes)
    }

    @Test fun contentChangedWhileRecordingIntentIsCheckedAgainBeforeWrite() = runBlocking {
        val first = approvals.approveSafBackup(intent, 4)
        val prepared = (guard.prepare(first) as BackupPreparation.Ready).prepared
        val second = approvals.approveSafOverwrite(prepared)
        changeAtJournalCommit = true
        val result = guard.overwrite(second)
        assertTrue(result is CommitResult.Conflict)
        assertEquals(result, recorded)
        assertEquals(0, writes)
    }

    @Test fun opensActualTargetAgainBeforeReportingVerifiedResult() = runBlocking {
        val first = approvals.approveSafBackup(intent, 4)
        val prepared = (guard.prepare(first) as BackupPreparation.Ready).prepared
        val result = guard.overwrite(approvals.approveSafOverwrite(prepared)) as CommitResult.SafOverwritten
        assertEquals(workspaceSha256(after), result.verified)
        assertArrayEquals(after, live)
        assertEquals(1, writes)
    }

    @Test fun runtimeFailureAfterProviderOpeningImmediatelyRecordsUnknown() = runBlocking {
        val first = approvals.approveSafBackup(intent, 4)
        val prepared = (guard.prepare(first) as BackupPreparation.Ready).prepared
        val second = approvals.approveSafOverwrite(prepared)
        failDuringWrite = true

        val result = guard.overwrite(second)

        assertEquals(CommitResult.SafOverwriteUnknown(second), result)
        assertEquals(result, recorded)
        assertArrayEquals(after, live)
        assertEquals(prepared.backup, savedBackups.single())
        assertTrue(guard.overwrite(second) is CommitResult.RefusedBeforeWrite)
        assertEquals(1, writes)
    }

    @Test fun grantChangedAfterFirstConfirmationCannotPrepareBackup() = runBlocking {
        val first = approvals.approveSafBackup(intent, 4)
        grantEpoch = null

        assertTrue(guard.prepare(first) is BackupPreparation.Refused)
        assertTrue(savedBackups.isEmpty())
        assertEquals(0, writes)
    }

    @Test fun grantChangedInsideJournalCommitCannotOpenOriginal() = runBlocking {
        val first = approvals.approveSafBackup(intent, 4)
        val prepared = (guard.prepare(first) as BackupPreparation.Ready).prepared
        val second = approvals.approveSafOverwrite(prepared)
        changeEpochAtJournalCommit = true

        val result = guard.overwrite(second)

        assertTrue(result is CommitResult.RefusedBeforeWrite)
        assertEquals(result, recorded)
        assertEquals(0, writes)
    }

    @Test fun screenRevocationInsideJournalCommitCannotOpenOriginal() = runBlocking {
        val first = approvals.approveSafBackup(intent, 4)
        val prepared = (guard.prepare(first) as BackupPreparation.Ready).prepared
        val second = approvals.approveSafOverwrite(prepared)
        revokeAtJournalCommit = true

        val result = guard.overwrite(second)

        assertTrue(result is CommitResult.RefusedBeforeWrite)
        assertEquals(result, recorded)
        assertEquals(0, writes)
    }

    @Test fun canceledAttemptKeepsHistoryAndCanStartIndependentAttempt() = runBlocking {
        val old = (guard.prepare(approvals.approveSafBackup(intent, 4)) as BackupPreparation.Ready).prepared
        val stale = approvals.approveSafOverwrite(old)
        approvals.revoke(old.first.id)

        val fresh = (guard.prepare(approvals.approveSafBackup(intent, 4)) as BackupPreparation.Ready).prepared
        assertNotEquals(old.first.id, fresh.first.id)
        assertNotEquals(old.backup.backupId, fresh.backup.backupId)
        assertEquals(listOf(old.backup, fresh.backup), savedBackups)
        assertTrue(guard.overwrite(stale) is CommitResult.RefusedBeforeWrite)
        assertTrue(guard.overwrite(approvals.approveSafOverwrite(fresh)) is CommitResult.SafOverwritten)
        assertEquals(1, writes)
    }
}
