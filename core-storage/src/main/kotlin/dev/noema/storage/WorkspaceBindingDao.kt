package dev.noema.storage

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Upsert

@Entity(tableName = "conversation_workspace", foreignKeys = [
    ForeignKey(ConversationEntity::class, ["conversationId"], ["conversationId"], onDelete = ForeignKey.CASCADE),
    ForeignKey(WorkspaceEntity::class, ["workspaceId"], ["workspaceId"], onDelete = ForeignKey.CASCADE),
], indices = [Index("workspaceId")])
data class WorkspaceBindingEntity(
    @PrimaryKey val conversationId: String,
    val workspaceId: String,
    val autoApprove: Boolean,
    val safGeneration: Long?,
)

@Dao
interface WorkspaceBindingDao {
    @Query("SELECT * FROM conversation_workspace")
    suspend fun list(): List<WorkspaceBindingEntity>

    @Upsert suspend fun put(binding: WorkspaceBindingEntity)

    @Query("DELETE FROM conversation_workspace WHERE conversationId = :conversationId")
    suspend fun remove(conversationId: String)

    @Query("""INSERT OR IGNORE INTO conversation_workspace(conversationId, workspaceId, autoApprove, safGeneration)
        SELECT c.conversationId, w.workspaceId, :automatic, NULL FROM conversation c, workspace w
        WHERE c.conversationId = :chat AND w.workspaceId = :root AND w.backendKind = 'Managed'""")
    suspend fun importManaged(chat: String, root: String, automatic: Boolean)
}
