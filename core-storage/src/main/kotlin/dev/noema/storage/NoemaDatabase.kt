package dev.noema.storage

import android.content.Context
import androidx.room.withTransaction
import kotlinx.coroutines.sync.withLock
import androidx.room.AutoMigration
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import dev.noema.skills.SessionScope

@Database(
    version = 9,
    exportSchema = true,
    autoMigrations = [
        AutoMigration(from = 1, to = 2), AutoMigration(from = 2, to = 3),
        AutoMigration(from = 3, to = 4), AutoMigration(from = 5, to = 6), AutoMigration(from = 6, to = 7),
        AutoMigration(from = 8, to = 9, spec = SearchMigration::class),
        AutoMigration(from = 7, to = 8, spec = SeedMemoryMigration::class),
    ],
    entities = [
        ConversationEntity::class, TurnEntity::class, RunEntity::class, RunEventEntity::class,
        MessageEntity::class, ContextSummaryEntity::class, InvocationEntity::class, ApprovalEntity::class,
        CardEntity::class, EffectReceiptEntity::class, WorkspaceEntity::class, BlobEntity::class,
        WorkspaceFileOpEntity::class, WorkspaceBatchEntity::class, WorkspaceBatchItemEntity::class,
        SafOverwriteEntity::class, ManagedHeadEntity::class, ManagedNameSlotEntity::class, ProviderReceiptEntity::class,
        ArtifactEntity::class, ModelProfileEntity::class, McpServerEntity::class, CuaAuditEntity::class, TurnImageEntity::class,
        MemoryBlockEntity::class, TurnImageBlobEntity::class, WorkspaceBindingEntity::class,
        ConversationFts::class, MessageFts::class, MemoryBlockFts::class, ArtifactFts::class, StandaloneDraftEntity::class,
    ],
)
abstract class NoemaDatabase : RoomDatabase() {
    abstract fun bindingDao(): WorkspaceBindingDao
    abstract fun searchDao(): SearchDao
    abstract fun sessionDao(): SessionDao
    abstract fun workspaceDao(): WorkspaceDao
    abstract fun artifactDao(): ArtifactDao
    protected abstract fun profilesDao(): ModelProfileDao
    private var profileSnapshot: ModelProfileSnapshot? = null
    fun modelProfileDao(): ModelProfileDao = profilesDao().also { it.snapshot = profileSnapshot }
    abstract fun mcpServerDao(): McpServerDao
    abstract fun cuaAuditDao(): CuaAuditDao
    abstract fun memoryBlockDao(): MemoryBlockDao

    suspend fun ownsPersistentTurn(scope: SessionScope.Persistent): Boolean = scope.turn.let { turn ->
        sessionDao().ownedRun(turn.conversationId, turn.turnId, turn.runId) != null
    }

    internal val workspaceGate = kotlinx.coroutines.sync.Mutex()
    internal suspend fun <T> fileTransaction(action: suspend () -> T): T =
        workspaceGate.withLock { withTransaction(action) }

    internal var privateFiles: java.io.File? = null
        private set

    companion object {
        const val DefaultName = "noema.db"

        fun open(context: Context, name: String = DefaultName): NoemaDatabase {
            val snapshot = ModelProfileSnapshot.forDatabase(context.getDatabasePath(name))
            return Room.databaseBuilder(context.applicationContext, NoemaDatabase::class.java, name)
                .addMigrations(KeepSafBackupHistory)
                .addCallback(SeedMemoryOnCreate)
                .addCallback(SearchOnCreate)
                .addCallback(snapshot.onPersistentOpen)
                .build().also {
                    it.profileSnapshot = snapshot
                    val root = context.applicationContext.filesDir
                    it.privateFiles = if (name == DefaultName) root else
                        java.io.File(root, "database-stores/${workspaceSha256(name.encodeToByteArray()).hex}")
                }
        }
    }
}

private object KeepSafBackupHistory : Migration(4, 5) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE saf_overwrite_v5 (
                opId TEXT NOT NULL, authority TEXT NOT NULL, rootId TEXT NOT NULL, documentId TEXT NOT NULL,
                originalHash TEXT NOT NULL, proposedHash TEXT NOT NULL, firstId TEXT NOT NULL, secondId TEXT,
                backupId TEXT NOT NULL PRIMARY KEY, backupHash TEXT NOT NULL, epoch INTEGER NOT NULL,
                state TEXT NOT NULL, treeUri TEXT,
                FOREIGN KEY (opId) REFERENCES file_op (opId)
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            INSERT INTO saf_overwrite_v5 (opId, authority, rootId, documentId, originalHash, proposedHash,
                firstId, secondId, backupId, backupHash, epoch, state, treeUri)
            SELECT old.opId, old.authority, old.rootId, old.documentId, old.originalHash, old.proposedHash,
                old.firstId, old.secondId, old.backupId, old.backupHash, old.epoch, old.state, workspace.treeUri
            FROM saf_overwrite AS old
            JOIN file_op ON file_op.opId = old.opId
            JOIN workspace ON workspace.workspaceId = file_op.workspaceId
            """.trimIndent(),
        )
        db.execSQL("DROP TABLE saf_overwrite")
        db.execSQL("ALTER TABLE saf_overwrite_v5 RENAME TO saf_overwrite")
        db.execSQL("CREATE INDEX index_saf_overwrite_opId ON saf_overwrite (opId)")
    }
}
