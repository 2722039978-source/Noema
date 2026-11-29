package dev.noema.storage

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class WorkspaceRecoveryTest {
    @Test
    fun rechecksManagedTombstoneAndKeepsUncertainSafProofs() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "workspace-recovery-${UUID.randomUUID()}.db"
        val database = NoemaDatabase.open(context, name)
        try {
            val workspace = AndroidWorkspaceStore(context, database)
            val sessions = RoomPersistentSessionStore(database, workspace)
            val owner = sessions.open()
            val turnId = owner.turn.turnId
            val dao = database.workspaceDao()
            val root = workspace.addManaged("Recovery fixture")
            val hash = "a".repeat(64)
            val before = version(root.workspaceId, 1, hash)
            val after = version(root.workspaceId, 2, null)
            val managed = WorkspaceFileOpEntity("managed", turnId, root.workspaceId, 0, "Delete", "root/sample.txt",
                "sample.txt", "root", true, before, hash, hash, false, null, null, commitState = "Applying")
            dao.putFileOp(managed)
            dao.putHead(ManagedHeadEntity(root.workspaceId, "object", 2, false, null, "root", "sample.txt"))
            dao.putSlot(ManagedNameSlotEntity(root.workspaceId, "root", "sample.txt", 2, "object"))
            dao.putReceipt(ProviderReceiptEntity("managed-token", managed.opId, "$before/", "object", 1, 2, 2,
                false, null, after))

            val external = WorkspaceEntity("external", "SAF", "Remote", "content://fixture/tree/root", "fixture", "root",
                3, "Granted", "SafWritable", null, 0)
            val safOp = WorkspaceFileOpEntity("saf", turnId, external.workspaceId, 1, "Replace", "item", "item.txt", "root",
                true, null, hash, hash, true, "b".repeat(64), null, commitState = "Applying")
            val backup = SafOverwriteEntity(safOp.opId, "fixture", "root", "item", hash, requireNotNull(safOp.proposedHash),
                "first-proof", "second-proof", "verified-backup", hash, 4, "Applying")
            dao.putRoot(external)
            dao.putFileOp(safOp)
            dao.putOverwrite(backup)

            workspace.recoverInterruptedWorkspaceOperations()
            workspace.recoverInterruptedWorkspaceOperations()

            assertEquals("AppliedVerified", dao.fileOp(managed.opId)?.commitState)
            assertEquals(after, dao.fileOp(managed.opId)?.postVersion)
            assertEquals("EffectUnknown", dao.fileOp(safOp.opId)?.commitState)
            assertEquals(backup.copy(state = "EffectUnknown"), dao.overwrite(safOp.opId))
        } finally {
            database.close()
            context.deleteDatabase(name)
        }
    }

    private fun version(workspaceId: String, generation: Int, hash: String?) = buildJsonObject {
        put("workspaceId", workspaceId)
        put("parentId", "root")
        put("name", "sample.txt")
        put("slotGeneration", generation)
        put("objectId", "object")
        put("objectGeneration", generation)
        put("sha", hash)
    }.toString()
}
