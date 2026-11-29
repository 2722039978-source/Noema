package dev.noema.storage

import dev.noema.skills.SessionScope
import dev.noema.skills.TurnRef
import org.junit.Assert.*
import org.junit.Test

class WorkspaceContractTest {
    private val scope = SessionScope.Persistent(TurnRef("conversation", "turn", "run"))
    private val sourceHash = Sha256("a".repeat(64))
    private val draft = DraftRef(scope, "op", Sha256("b".repeat(64)))
    private val target = SafDocument("ws", "authority", "root", "document")

    @Test fun overwriteBindsIndependentConfirmationsBackupTargetAndDraft() {
        val intent = SafOverwriteIntent(draft, target, sourceHash, "content://authority/tree/root")
        val first = FirstOverwriteConfirmation("first", intent, 2, 100L)
        val backup = BackupSnapshot("history", intent, sourceHash)
        val ready = PreparedSafOverwrite(first, backup)
        val second = SecondOverwriteConfirmation("second", ready, 2, 100L)
        assertEquals(sourceHash, second.prepared.backup.sha256)
        val success: CommitResult.SafOverwrite = CommitResult.SafOverwritten(second, draft.proposedHash, "receipt")
        val unknown: CommitResult.SafOverwrite = CommitResult.SafOverwriteUnknown(second)
        assertEquals("second", (success as CommitResult.SafOverwritten).second.id)
        assertEquals("history", (unknown as CommitResult.SafOverwriteUnknown).second.prepared.backup.backupId)
        assertThrows(IllegalArgumentException::class.java) { second.copy(id = first.id) }
        assertThrows(IllegalArgumentException::class.java) { second.copy(epoch = 3) }
        assertThrows(IllegalArgumentException::class.java) { backup.copy(sha256 = draft.proposedHash) }
        val other = intent.copy(target = target.copy(documentId = "elsewhere"))
        assertThrows(IllegalArgumentException::class.java) { ready.copy(backup = BackupSnapshot("history", other, sourceHash)) }
        val otherTree = intent.copy(treeUri = "content://authority/tree/encoded-selection")
        assertThrows(IllegalArgumentException::class.java) {
            ready.copy(backup = BackupSnapshot("history", otherTree, sourceHash))
        }
    }

    @Test fun weakKeyStorageRequiresAnExplicitRiskAcknowledgement() {
        assertThrows(IllegalArgumentException::class.java) { KeyStorageChoice.DebugDegraded("") }
        assertEquals("local-consent", KeyStorageChoice.DebugDegraded("local-consent").riskAcknowledgementId)
    }

    @Test fun managedRequestsDistinguishEmptySlotsFromExistingFilesAndPreserveUndoConflicts() {
        val slot = ManagedSlot("ws", "parent", "a.txt")
        val vacant = ManagedVersion(slot, 3, null, null, null)
        val occupied = ManagedVersion(slot, 4, "file", 1, sourceHash)
        assertThrows(IllegalArgumentException::class.java) { ManagedMutation.Create(occupied, draft) }
        assertThrows(IllegalArgumentException::class.java) { ManagedMutation.Replace(vacant, draft) }
        val replace = ManagedMutation.Replace(occupied, draft)
        val commit = ManagedCommit(scope, "op", replace, "forward", "approval")
        assertThrows(IllegalArgumentException::class.java) { commit.copy(opId = "other") }
        val conflict = UndoItem.Skipped("op", UndoConflict.ExternalChange)
        val report = UndoConflictReport(scope.turn.turnId, listOf(conflict))
        assertEquals(listOf(conflict), report.items)
        assertThrows(IllegalArgumentException::class.java) { report.copy(items = listOf(conflict, conflict)) }
    }
}
