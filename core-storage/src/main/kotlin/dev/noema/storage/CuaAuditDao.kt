package dev.noema.storage

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query

/** The stored record has no node handle, geometry, window identity or approval proof. */
@Entity(
    tableName = "cua_audit",
    foreignKeys = [ForeignKey(TurnEntity::class, ["turnId"], ["turnId"])],
    indices = [Index("turnId")],
)
data class CuaAuditEntity(
    @PrimaryKey val snapshotId: String,
    val turnId: String,
    val actionClass: String,
    val decision: String,
    val targetLabel: String,
    val capturedAt: Long,
    val redactedBranches: Int,
    val truncated: Boolean,
    val redactedTree: String,
)

@Dao
interface CuaAuditDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun put(record: CuaAuditEntity): Long

    @Query("SELECT * FROM cua_audit WHERE snapshotId = :id")
    suspend fun byId(id: String): CuaAuditEntity?
}
