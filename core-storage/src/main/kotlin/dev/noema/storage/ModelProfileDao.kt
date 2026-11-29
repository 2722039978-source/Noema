package dev.noema.storage

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import kotlinx.coroutines.flow.Flow
import java.util.UUID

/** Nonsecret model preferences. Credential material and approvals have separate stores. */
@Entity(tableName = "model_profile")
data class ModelProfileEntity(
    @PrimaryKey val profileId: String,
    val title: String,
    val provider: String,
    val modelId: String,
    val endpoint: String,
    val origin: String,
    val revision: String,
    val capabilityVersion: String,
    val reasoningMode: String,
    val windowTokens: Int?,
    val outputTokens: Int,
    val supportsTools: Boolean,
    val enabled: Boolean,
    val selected: Boolean,
    val updatedAt: Long,
    val temporaryApproval: String? = null,
)

@Dao
abstract class ModelProfileDao {
    @Query("SELECT * FROM model_profile ORDER BY selected DESC, title COLLATE NOCASE, profileId")
    abstract fun observeAll(): Flow<List<ModelProfileEntity>>

    @Query("SELECT * FROM model_profile WHERE profileId = :id")
    abstract fun observe(id: String): Flow<ModelProfileEntity?>

    @Query("SELECT * FROM model_profile WHERE enabled = 1 AND selected = 1 LIMIT 1")
    abstract fun observeSelected(): Flow<ModelProfileEntity?>

    @Query("SELECT * FROM model_profile WHERE profileId = :id")
    abstract suspend fun find(id: String): ModelProfileEntity?

    @Insert
    protected abstract suspend fun insert(profile: ModelProfileEntity)

    @Update
    protected abstract suspend fun update(profile: ModelProfileEntity)

    @Query("DELETE FROM model_profile WHERE profileId = :id")
    protected abstract suspend fun delete(id: String): Int

    @Transaction
    open suspend fun put(profile: ModelProfileEntity, expectedRevision: String?): Boolean {
        val current = find(profile.profileId)
        if (current?.revision != expectedRevision) return false
        if (current == null) {
            insert(profile.copy(enabled = true, selected = false))
        } else {
            if (current.origin != profile.origin) return false
            update(profile.copy(enabled = current.enabled, selected = current.selected))
        }
        return true
    }

    @Transaction
    open suspend fun moveToOrigin(previousId: String, expectedRevision: String, replacement: ModelProfileEntity): Boolean {
        val current = find(previousId) ?: return false
        if (current.revision != expectedRevision || current.origin == replacement.origin ||
            replacement.profileId == previousId || find(replacement.profileId) != null
        ) return false
        insert(replacement.copy(enabled = current.enabled, selected = current.selected))
        check(delete(previousId) == 1)
        return true
    }

    @Query(
        """
        UPDATE model_profile SET selected = CASE WHEN profileId = :id THEN 1 ELSE 0 END
        WHERE (selected = 1 OR profileId = :id)
          AND EXISTS (SELECT 1 FROM model_profile WHERE profileId = :id AND enabled = 1)
        """,
    )
    abstract suspend fun select(id: String): Int

    @Query("""
        UPDATE model_profile SET enabled = :enabled, revision = :revision, temporaryApproval = NULL,
           selected = CASE WHEN :enabled THEN selected ELSE 0 END
        WHERE profileId = :id AND enabled != :enabled
    """)
    abstract suspend fun setEnabled(id: String, enabled: Boolean, revision: String = UUID.randomUUID().toString()): Int

    @Query("""
        UPDATE model_profile SET temporaryApproval = :approval, revision = :nextRevision
        WHERE profileId = :id AND revision = :expectedRevision AND enabled = 1
    """)
    abstract suspend fun setTemporaryApproval(id: String, expectedRevision: String, nextRevision: String, approval: String?): Int
}
