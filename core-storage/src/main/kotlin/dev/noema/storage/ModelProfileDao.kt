package dev.noema.storage

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.Flow
import java.util.UUID

/** Nonsecret model preferences. Credential material and approvals have separate stores. */
@kotlinx.serialization.Serializable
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
    @ColumnInfo(defaultValue = "0") val supportsImages: Boolean = false,
    @ColumnInfo(defaultValue = "0") val quickSelected: Boolean = false,
)

@Dao
abstract class ModelProfileDao {
    internal var snapshot: ModelProfileSnapshot? = null

    private suspend fun <T> publish(action: suspend () -> T): T {
        val target = snapshot ?: return action()
        return target.mutate(action) { observeAll().first().filter { it.enabled } }
    }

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

    @Query("DELETE FROM model_profile WHERE profileId = :id AND revision = :expectedRevision")
    protected abstract suspend fun deleteIfCurrentRows(id: String, expectedRevision: String): Int

    @Query("""UPDATE model_profile SET quickSelected = CASE WHEN profileId = :id THEN 1 ELSE 0 END
        WHERE (quickSelected = 1 OR profileId = :id) AND (:id IS NULL OR EXISTS (
            SELECT 1 FROM model_profile WHERE profileId = :id AND enabled = 1))""")
    protected abstract suspend fun selectQuickRows(id: String?): Int

    @Query("SELECT * FROM model_profile WHERE enabled AND quickSelected LIMIT 1")
    abstract suspend fun quick(): ModelProfileEntity?

    @Transaction
    protected open suspend fun putRows(profile: ModelProfileEntity, expectedRevision: String?): Boolean =
        putProfile(profile, expectedRevision, activate = false)

    private suspend fun putProfile(profile: ModelProfileEntity, expectedRevision: String?, activate: Boolean): Boolean {
        val current = find(profile.profileId)
        if (current?.revision != expectedRevision) return false
        if (current == null) {
            insert(profile.copy(enabled = true, selected = false))
        } else {
            if (current.origin != profile.origin) return false
            update(profile.copy(enabled = activate || current.enabled, selected = current.selected, quickSelected = current.quickSelected))
        }
        return true
    }

    @Transaction
    protected open suspend fun moveToOriginRows(previousId: String, expectedRevision: String, replacement: ModelProfileEntity): Boolean =
        replaceProfile(previousId, expectedRevision, replacement, activate = false)

    private suspend fun replaceProfile(
        previousId: String,
        expectedRevision: String,
        replacement: ModelProfileEntity,
        activate: Boolean,
    ): Boolean {
        val current = find(previousId) ?: return false
        if (current.revision != expectedRevision || (!activate && current.origin == replacement.origin) ||
            replacement.profileId == previousId || find(replacement.profileId) != null
        ) return false
        insert(replacement.copy(enabled = activate || current.enabled, selected = current.selected))
        check(deleteIfCurrentRows(previousId, expectedRevision) == 1)
        return true
    }

    @Transaction
    protected open suspend fun putAndSelectRows(profile: ModelProfileEntity, previous: ModelProfileEntity?): Boolean {
        val saved = if (previous != null && previous.profileId != profile.profileId) {
            replaceProfile(previous.profileId, previous.revision, profile, activate = true)
        } else {
            putProfile(profile, previous?.revision, activate = true)
        }
        if (!saved) return false
        check(selectRows(profile.profileId) > 0)
        return true
    }

    @Query(
        """
        UPDATE model_profile SET selected = CASE WHEN profileId = :id THEN 1 ELSE 0 END
        WHERE (selected = 1 OR profileId = :id)
          AND EXISTS (SELECT 1 FROM model_profile WHERE profileId = :id AND enabled = 1)
        """,
    )
    protected abstract suspend fun selectRows(id: String): Int

    @Query("""
        UPDATE model_profile SET enabled = :enabled, revision = :revision, temporaryApproval = NULL,
           selected = CASE WHEN :enabled THEN selected ELSE 0 END,
           quickSelected = CASE WHEN :enabled THEN quickSelected ELSE 0 END
        WHERE profileId = :id AND enabled != :enabled
    """)
    protected abstract suspend fun setEnabledRows(id: String, enabled: Boolean, revision: String): Int

    @Query("""
        UPDATE model_profile SET temporaryApproval = :approval, revision = :nextRevision
        WHERE profileId = :id AND revision = :expectedRevision AND enabled = 1
    """)
    protected abstract suspend fun setTemporaryApprovalRows(id: String, expectedRevision: String, nextRevision: String, approval: String?): Int

    open suspend fun deleteIfCurrent(id: String, expectedRevision: String): Int =
        publish { deleteIfCurrentRows(id, expectedRevision) }

    open suspend fun selectQuick(id: String?): Int =
        publish { selectQuickRows(id) }

    open suspend fun select(id: String): Int =
        publish { selectRows(id) }

    open suspend fun setEnabled(id: String, enabled: Boolean, revision: String = UUID.randomUUID().toString()): Int =
        publish { setEnabledRows(id, enabled, revision) }

    open suspend fun setTemporaryApproval(id: String, expectedRevision: String, nextRevision: String, approval: String?): Int =
        publish { setTemporaryApprovalRows(id, expectedRevision, nextRevision, approval) }

    open suspend fun put(profile: ModelProfileEntity, expectedRevision: String?): Boolean =
        publish { putRows(profile, expectedRevision) }

    open suspend fun putAndSelect(profile: ModelProfileEntity, previous: ModelProfileEntity?): Boolean =
        publish { putAndSelectRows(profile, previous) }

    open suspend fun moveToOrigin(previousId: String, expectedRevision: String, replacement: ModelProfileEntity): Boolean =
        publish { moveToOriginRows(previousId, expectedRevision, replacement) }
}
