package dev.noema.storage

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "workspace", indices = [Index("treeUri", unique = true)])
data class WorkspaceEntity(
    @PrimaryKey val workspaceId: String,
    val backendKind: String,
    val displayName: String,
    val treeUri: String?,
    val authority: String?,
    val rootDocumentId: String?,
    val grantedFlags: Int,
    val grantState: String,
    val capabilityClass: String,
    val adapterVersion: String?,
    val lastCheckedAt: Long,
)

@Entity(tableName = "blob")
data class BlobEntity(
    @PrimaryKey val sha256: String,
    val byteCount: Long,
    val relativeBlobKey: String,
    val createdAt: Long,
)

@Entity(
    tableName = "file_op",
    foreignKeys = [
        ForeignKey(TurnEntity::class, ["turnId"], ["turnId"]),
        ForeignKey(WorkspaceEntity::class, ["workspaceId"], ["workspaceId"]),
    ],
    indices = [Index(value = ["turnId", "workspaceId", "locator"], unique = true), Index("workspaceId")],
)
data class WorkspaceFileOpEntity(
    @PrimaryKey val opId: String,
    val turnId: String,
    val workspaceId: String,
    val ordinal: Int,
    val kind: String,
    val locator: String,
    val displayName: String,
    val parentId: String,
    val baseExists: Boolean,
    val baseVersion: String?,
    val baseHash: String?,
    val baseBlob: String?,
    val proposedExists: Boolean,
    val proposedHash: String?,
    val proposedBlob: String?,
    val postVersion: String? = null,
    val postHash: String? = null,
    val commitState: String = "Draft",
    val undoState: String? = null,
)

@Entity(
    tableName = "batch",
    foreignKeys = [ForeignKey(TurnEntity::class, ["turnId"], ["turnId"])],
    indices = [Index("turnId")],
)
data class WorkspaceBatchEntity(
    @PrimaryKey val batchId: String,
    val turnId: String,
    val direction: String,
    val state: String,
    val createdAt: Long,
    val finishedAt: Long? = null,
)

@Entity(
    tableName = "batch_item",
    primaryKeys = ["batchId", "opId"],
    foreignKeys = [
        ForeignKey(WorkspaceBatchEntity::class, ["batchId"], ["batchId"]),
        ForeignKey(WorkspaceFileOpEntity::class, ["opId"], ["opId"]),
    ],
    indices = [Index(value = ["batchId", "ordinal"]), Index("opId"), Index("directionToken", unique = true)],
)
data class WorkspaceBatchItemEntity(
    val batchId: String,
    val opId: String,
    val ordinal: Int,
    val directionToken: String,
    val state: String,
    val expectedVersion: String?,
    val returnedDocId: String? = null,
    val returnedUri: String? = null,
    val observedHash: String? = null,
    val failureCode: String? = null,
    val updatedAt: Long,
)

@Entity(
    tableName = "saf_overwrite",
    foreignKeys = [ForeignKey(WorkspaceFileOpEntity::class, ["opId"], ["opId"])],
    indices = [Index("opId")],
)
data class SafOverwriteEntity(
    val opId: String,
    val authority: String,
    val rootId: String,
    val documentId: String,
    val originalHash: String,
    val proposedHash: String,
    val firstId: String,
    val secondId: String?,
    @PrimaryKey val backupId: String,
    val backupHash: String,
    val epoch: Long,
    val state: String,
    val treeUri: String? = null,
)

@Entity(
    tableName = "document_head",
    primaryKeys = ["workspaceId", "objectId"],
    foreignKeys = [ForeignKey(WorkspaceEntity::class, ["workspaceId"], ["workspaceId"])],
    indices = [Index(value = ["workspaceId", "parentId", "nameKey"])],
)
data class ManagedHeadEntity(
    val workspaceId: String,
    val objectId: String,
    val generation: Long,
    val present: Boolean,
    val blobHash: String?,
    val parentId: String,
    val nameKey: String,
)

@Entity(
    tableName = "name_slot",
    primaryKeys = ["workspaceId", "parentId", "nameKey"],
    foreignKeys = [ForeignKey(WorkspaceEntity::class, ["workspaceId"], ["workspaceId"])],
)
data class ManagedNameSlotEntity(
    val workspaceId: String,
    val parentId: String,
    val nameKey: String,
    val slotGeneration: Long,
    val occupantId: String?,
)

@Entity(
    tableName = "provider_receipt",
    foreignKeys = [ForeignKey(WorkspaceFileOpEntity::class, ["opId"], ["opId"])],
    indices = [Index("opId")],
)
data class ProviderReceiptEntity(
    @PrimaryKey val directionToken: String,
    val opId: String,
    val expectedFingerprint: String,
    val objectId: String,
    val preGeneration: Long?,
    val postGeneration: Long,
    val slotGeneration: Long,
    val postExists: Boolean,
    val postHash: String?,
    val postVersion: String,
)

@Entity(
    tableName = "standalone_draft", primaryKeys = ["turnId", "opId", "proposedHash"],
    foreignKeys = [ForeignKey(TurnEntity::class, ["turnId"], ["turnId"], onDelete = ForeignKey.CASCADE)],
)
data class StandaloneDraftEntity(val turnId: String, val opId: String, val proposedHash: String)

@Dao
interface WorkspaceDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun retainDraft(draft: StandaloneDraftEntity)

    @Query("SELECT * FROM workspace WHERE grantState != 'Deleted' ORDER BY displayName, workspaceId")
    fun roots(): Flow<List<WorkspaceEntity>>

    @Query("SELECT * FROM workspace WHERE workspaceId = :id")
    suspend fun root(id: String): WorkspaceEntity?

    @Query("SELECT * FROM workspace WHERE treeUri = :uri")
    suspend fun rootForUri(uri: String): WorkspaceEntity?

    @Query("SELECT EXISTS(SELECT 1 FROM file_op WHERE workspaceId = :id AND (commitState IN ('Applying','Undoing','EffectUnknown') OR undoState IN ('Applying','Undoing','EffectUnknown')))")
    suspend fun workspaceUnsettled(id: String): Boolean

    @Query("DELETE FROM name_slot WHERE workspaceId = :id")
    suspend fun deleteSlots(id: String)

    @Query("DELETE FROM document_head WHERE workspaceId = :id")
    suspend fun deleteHeads(id: String)

    @Query("DELETE FROM conversation_workspace WHERE workspaceId = :id")
    suspend fun unbindWorkspace(id: String)

    @Upsert suspend fun putRoot(root: WorkspaceEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun addBlob(blob: BlobEntity)

    @Query("SELECT * FROM blob WHERE sha256 = :hash")
    suspend fun blob(hash: String): BlobEntity?

    @Query("SELECT * FROM file_op WHERE opId = :id")
    suspend fun fileOp(id: String): WorkspaceFileOpEntity?

    @Query("SELECT * FROM file_op WHERE turnId = :turnId AND workspaceId = :workspaceId AND locator = :locator")
    suspend fun fileOpForTarget(turnId: String, workspaceId: String, locator: String): WorkspaceFileOpEntity?

    @Query("SELECT * FROM file_op WHERE workspaceId = :workspaceId ORDER BY ordinal, opId")
    fun workspaceOps(workspaceId: String): Flow<List<WorkspaceFileOpEntity>>

    @Query("SELECT * FROM file_op WHERE turnId = :turnId ORDER BY ordinal, opId")
    suspend fun turnOps(turnId: String): List<WorkspaceFileOpEntity>

    @Query("SELECT COALESCE(MAX(ordinal) + 1, 0) FROM file_op WHERE turnId = :turnId")
    suspend fun nextOrdinal(turnId: String): Int

    @Upsert suspend fun putFileOp(operation: WorkspaceFileOpEntity)
    @Upsert suspend fun putBatch(batch: WorkspaceBatchEntity)
    @Upsert suspend fun putBatchItem(item: WorkspaceBatchItemEntity)
    @Upsert suspend fun putOverwrite(overwrite: SafOverwriteEntity)

    @Query("SELECT * FROM batch_item WHERE directionToken = :token")
    suspend fun batchItem(token: String): WorkspaceBatchItemEntity?

    @Query("SELECT * FROM file_op WHERE commitState = 'Applying' OR undoState = 'Undoing' ORDER BY turnId, ordinal")
    suspend fun interruptedOperations(): List<WorkspaceFileOpEntity>

    @Query("SELECT * FROM batch_item WHERE opId = :opId AND state IN ('Applying', 'Undoing')")
    suspend fun interruptedItems(opId: String): List<WorkspaceBatchItemEntity>

    @Query("SELECT * FROM batch WHERE batchId = :batchId")
    suspend fun batch(batchId: String): WorkspaceBatchEntity?

    @Query("SELECT * FROM batch_item WHERE batchId = :batchId ORDER BY ordinal")
    suspend fun batchItems(batchId: String): List<WorkspaceBatchItemEntity>

    @Query("SELECT * FROM saf_overwrite WHERE opId = :opId ORDER BY rowid DESC LIMIT 1")
    suspend fun overwrite(opId: String): SafOverwriteEntity?

    @Query("SELECT * FROM saf_overwrite WHERE opId = :opId AND state = 'Applying'")
    suspend fun applyingOverwrites(opId: String): List<SafOverwriteEntity>

    @Query("SELECT * FROM saf_overwrite WHERE backupId = :backupId")
    suspend fun overwriteByBackup(backupId: String): SafOverwriteEntity?

    @Query("SELECT * FROM document_head WHERE workspaceId = :workspaceId AND objectId = :objectId")
    suspend fun head(workspaceId: String, objectId: String): ManagedHeadEntity?

    @Query("SELECT * FROM document_head WHERE workspaceId = :workspaceId AND parentId = :parentId AND present ORDER BY nameKey")
    suspend fun files(workspaceId: String, parentId: String): List<ManagedHeadEntity>

    @Query("SELECT DISTINCT parentId FROM document_head WHERE workspaceId = :workspaceId AND present AND substr(parentId, 1, length(:prefix)) = :prefix ORDER BY parentId")
    suspend fun managedParentPaths(workspaceId: String, prefix: String): List<String>

    @Query("SELECT EXISTS(SELECT 1 FROM document_head WHERE workspaceId = :workspaceId AND present AND (parentId = :directory OR substr(parentId, 1, length(:prefix)) = :prefix))")
    suspend fun managedDirectoryExists(workspaceId: String, directory: String, prefix: String): Boolean

    @Query("SELECT EXISTS(SELECT 1 FROM provider_receipt WHERE opId = :opId AND postHash = :hash)")
    suspend fun operationHasVersion(opId: String, hash: String): Boolean

    @Query("SELECT * FROM name_slot WHERE workspaceId = :workspaceId AND parentId = :parentId AND nameKey = :nameKey")
    suspend fun slot(workspaceId: String, parentId: String, nameKey: String): ManagedNameSlotEntity?

    @Upsert suspend fun putHead(head: ManagedHeadEntity)
    @Upsert suspend fun putSlot(slot: ManagedNameSlotEntity)
    @Insert suspend fun putReceipt(receipt: ProviderReceiptEntity)

    @Query("SELECT * FROM provider_receipt WHERE directionToken = :token")
    suspend fun receipt(token: String): ProviderReceiptEntity?

    @Query("SELECT * FROM provider_receipt WHERE opId = :opId AND expectedFingerprint = :fingerprint LIMIT 2")
    suspend fun recoveryReceipts(opId: String, fingerprint: String): List<ProviderReceiptEntity>
}
