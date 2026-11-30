package dev.noema.storage

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Upsert
import androidx.room.migration.AutoMigrationSpec
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow
import java.util.UUID

@Entity(tableName = "memory_block", indices = [Index(value = ["key"], unique = true)])
data class MemoryBlockEntity(
    @PrimaryKey val blockId: String,
    val key: String,
    val title: String,
    val content: String,
    val enabled: Boolean,
    val updatedAt: Long,
)

@Dao
interface MemoryBlockDao {
    @Query("SELECT * FROM memory_block ORDER BY updatedAt DESC, blockId")
    fun observe(): Flow<List<MemoryBlockEntity>>

    @Query("SELECT * FROM memory_block ORDER BY updatedAt DESC, blockId")
    suspend fun list(): List<MemoryBlockEntity>

    @Query("SELECT * FROM memory_block WHERE enabled = 1 ORDER BY updatedAt DESC, blockId")
    suspend fun enabled(): List<MemoryBlockEntity>

    @Query("SELECT * FROM memory_block WHERE `key` = :key")
    suspend fun byKey(key: String): MemoryBlockEntity?

    @Query("SELECT COUNT(*) FROM memory_block")
    suspend fun count(): Int

    @Upsert suspend fun put(block: MemoryBlockEntity)

    @Query("UPDATE memory_block SET enabled = :enabled, updatedAt = :updatedAt WHERE blockId = :id")
    suspend fun setEnabled(id: String, enabled: Boolean, updatedAt: Long): Int

    @Query("DELETE FROM memory_block WHERE `key` = :key")
    suspend fun delete(key: String): Int
}

/** This store is assembled only into ordinary, persistent conversations and their settings. */
class RoomMemoryBlockStore(private val database: NoemaDatabase, private val clock: () -> Long = System::currentTimeMillis) {
    private val dao = database.memoryBlockDao()
    val blocks: Flow<List<MemoryBlockEntity>> get() = dao.observe()

    suspend fun list(): List<MemoryBlockEntity> = dao.list()

    suspend fun enabled(): List<MemoryBlockEntity> = dao.enabled().filter { it.content.isNotBlank() }

    suspend fun upsert(key: String, title: String, content: String): MemoryBlockEntity? {
        val label = title.trim()
        if (!validKey(key) || label.isBlank() || label.length > MaxTitle || content.length > MaxContent) return null
        return database.withTransaction {
            val previous = dao.byKey(key)
            if (previous == null && dao.count() >= MaxBlocks) return@withTransaction null
            val block = MemoryBlockEntity(previous?.blockId ?: UUID.randomUUID().toString(), key, label, content,
                previous?.enabled ?: true, clock())
            dao.put(block)
            dao.byKey(key)?.takeIf { it == block } ?: error("Memory block readback failed")
        }
    }

    suspend fun setEnabled(blockId: String, enabled: Boolean): Boolean = dao.setEnabled(blockId, enabled, clock()) == 1

    suspend fun delete(key: String): Boolean = validKey(key) && database.withTransaction {
        dao.delete(key) == 1 && dao.byKey(key) == null
    }

    suspend fun <T> transaction(action: suspend () -> T): T = database.withTransaction(action)

    companion object {
        const val MaxBlocks = 32
        const val MaxTitle = 80
        const val MaxContent = 4_000
        private val Key = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")
        fun validKey(value: String): Boolean = Key.matches(value)
    }
}

class SeedMemoryMigration : AutoMigrationSpec {
    override fun onPostMigrate(db: SupportSQLiteDatabase) = seedMemoryBlocks(db)
}

internal object SeedMemoryOnCreate : RoomDatabase.Callback() {
    override fun onCreate(db: SupportSQLiteDatabase) = seedMemoryBlocks(db)
}

private fun seedMemoryBlocks(db: SupportSQLiteDatabase) {
    val now = System.currentTimeMillis()
    for ((key, title) in listOf("personal-preferences" to "个人偏好与习惯", "long-term-project" to "长期项目上下文")) {
        db.execSQL("INSERT OR IGNORE INTO memory_block (blockId, `key`, title, content, enabled, updatedAt) VALUES (?, ?, ?, '', 1, ?)",
            arrayOf<Any>(key, key, title, now))
    }
}
