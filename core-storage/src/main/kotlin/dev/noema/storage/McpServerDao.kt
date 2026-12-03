package dev.noema.storage

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

/** Local identity and non-secret settings only. Tokens and transport session handles live elsewhere. */
@Entity(tableName = "mcp_server")
data class McpServerEntity(
    @PrimaryKey val serverId: String,
    val displayName: String,
    val endpoint: String,
    val origin: String,
    val requiresCredential: Boolean,
    val allowLegacy: Boolean,
    val enabled: Boolean,
    val revision: Long,
    val credentialHeader: String? = null,
)

@Dao
interface McpServerDao {
    @Query("SELECT * FROM mcp_server ORDER BY displayName COLLATE NOCASE, serverId")
    fun observe(): Flow<List<McpServerEntity>>

    @Query("SELECT * FROM mcp_server WHERE serverId = :serverId")
    suspend fun get(serverId: String): McpServerEntity?

    @Upsert
    suspend fun put(entity: McpServerEntity)

    @Query("""
        UPDATE mcp_server SET enabled = :enabled, revision = revision + 1
        WHERE serverId = :serverId AND enabled != :enabled
    """)
    suspend fun setEnabled(serverId: String, enabled: Boolean): Int

    @Query("DELETE FROM mcp_server WHERE serverId = :serverId")
    suspend fun remove(serverId: String): Int

    @Transaction
    suspend fun replaceIdentity(previous: McpServerEntity, replacement: McpServerEntity): Boolean {
        if (previous.serverId == replacement.serverId || get(previous.serverId) != previous) return false
        if (remove(previous.serverId) != 1) return false
        put(replacement)
        return true
    }
}
