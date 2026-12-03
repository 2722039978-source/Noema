package dev.noema.storage

import android.content.Context
import android.util.AtomicFile
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.withTransaction
import dev.noema.skills.ArtifactWriter
import dev.noema.skills.LocationState
import dev.noema.skills.PreviewKind
import dev.noema.skills.SessionScope
import dev.noema.skills.SkillUiPayload
import dev.noema.skills.ToolExecutionContext
import dev.noema.skills.Verification
import dev.noema.skills.WorkspaceContentSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.util.UUID

@Entity(
    tableName = "artifact",
    foreignKeys = [ForeignKey(TurnEntity::class, ["turnId"], ["turnId"])],
    indices = [Index("turnId"), Index("galleryId")],
)
data class ArtifactEntity(
    @PrimaryKey val artifactId: String,
    val turnId: String,
    val callId: String,
    val blobHash: String,
    val name: String,
    val mime: String,
    val byteCount: Long,
    val sha256: String,
    val previewKind: String,
    val locationState: String,
    val verification: String,
    val createdAt: Long,
    val galleryId: String? = null,
    val thumbnailId: String? = null,
    val opId: String? = null,
    val parentSourcesJson: String? = null,
)

@Serializable
data class WorkspaceArtifactParents(
    val workspaceId: String,
    val files: List<WorkspaceContentSource>,
    val modelInputs: List<String>,
) {
    init {
        require(workspaceId.isNotBlank() && files.size <= 1024)
        require(files.all { it.file.workspaceId == workspaceId })
        require(modelInputs.none(String::isBlank))
    }
}

data class LibraryFileRow(@androidx.room.Embedded val entry: ArtifactEntity, val taskTitle: String)

@Dao
interface ArtifactDao {
    @Query("""SELECT artifact.*, conversation.title AS taskTitle FROM artifact JOIN turn ON turn.turnId = artifact.turnId
        JOIN conversation ON conversation.conversationId = turn.conversationId WHERE artifact.galleryId IS NULL AND conversation.archivedAt IS NULL
        ORDER BY artifact.createdAt DESC, artifact.artifactId""")
    fun libraryFiles(): Flow<List<LibraryFileRow>>

    @Query("DELETE FROM artifact WHERE artifactId = :id AND sha256 = :sha")
    suspend fun removeFile(id: String, sha: String): Int
    @Insert suspend fun add(record: ArtifactEntity)

    @Query("SELECT * FROM artifact WHERE artifactId = :id")
    suspend fun byId(id: String): ArtifactEntity?

    @Query("SELECT * FROM artifact WHERE galleryId = :galleryId AND artifactId = :assetId")
    suspend fun galleryAsset(galleryId: String, assetId: String): ArtifactEntity?

    @Query("SELECT * FROM artifact WHERE galleryId IS NULL ORDER BY createdAt DESC LIMIT 200")
    fun recentFiles(): Flow<List<ArtifactEntity>>
}

data class VerifiedArtifact(val entry: ArtifactEntity, val bytes: ByteArray)

/** Ordinary-file implementation. Temporary turns are assembled with a separate in-memory writer. */
class PersistentArtifactRepository(
    context: Context,
    private val database: NoemaDatabase,
    private val verifyFormat: suspend (String, ByteArray) -> Boolean,
) : ArtifactWriter {
    private val baseDirectory = database.privateFiles ?: context.applicationContext.filesDir
    private val dao = database.artifactDao()
    private val blobs = WorkspaceBlobs(baseDirectory, database.workspaceDao())

    fun recentFiles(): Flow<List<ArtifactEntity>> = dao.recentFiles()
    fun libraryFiles(): Flow<List<LibraryFileRow>> = dao.libraryFiles()

    override suspend fun write(
        context: ToolExecutionContext<*>, name: String, mime: String, previewKind: PreviewKind, bytes: ByteArray,
    ): SkillUiPayload.DeliverableFile {
        val scope = context.scope as? SessionScope.Persistent ?: throw SecurityException("Temporary turn cannot write persistent artifacts")
        return writeOwned(scope, context.callId, name, mime, previewKind, bytes).fileCard()
    }

    suspend fun writeOwned(
        scope: SessionScope.Persistent, callId: String, name: String, mime: String,
        previewKind: PreviewKind, bytes: ByteArray, galleryId: String? = null, thumbnailId: String? = null,
        parents: WorkspaceArtifactParents? = null,
    ): ArtifactEntity = database.fileTransaction {
        writeRecord(scope, callId, name, mime, previewKind, bytes, galleryId, thumbnailId, parents)
    }

    private suspend fun writeRecord(
        scope: SessionScope.Persistent, callId: String, name: String, mime: String,
        previewKind: PreviewKind, bytes: ByteArray, galleryId: String?, thumbnailId: String?, parents: WorkspaceArtifactParents?,
    ): ArtifactEntity {
        if (!database.ownsPersistentTurn(scope)) throw SecurityException("Unregistered turn")
        require(callId.isNotBlank() && safeWorkspaceName(name) && Mime.matches(mime) && bytes.size <= maxBytes)
        val immutable = bytes.copyOf()
        val digest = blobs.save(immutable)
        val reopened = blobs.read(digest)
        if (!verifyFormat(mime, reopened)) throw IOException("Artifact could not be re-opened")
        val artifact = ArtifactEntity(
            UUID.randomUUID().toString(), scope.turn.turnId, callId, digest.hex, name, mime, reopened.size.toLong(),
            digest.hex, previewKind.name, LocationState.Draft.name, Verification.Verified.name, System.currentTimeMillis(),
            galleryId = galleryId, thumbnailId = thumbnailId,
            parentSourcesJson = parents?.let { Json.encodeToString(it) },
        )
        dao.add(artifact)
        return artifact
    }

    suspend fun writeGallery(
        scope: SessionScope.Persistent, callId: String, galleryId: String, images: List<Pair<String, ByteArray>>,
        parents: WorkspaceArtifactParents? = null,
    ): List<ArtifactEntity> {
        require(Uuid.matches(galleryId) && images.size in 1..8 && images.sumOf { it.second.size.toLong() } <= maxBytes)
        return database.fileTransaction {
            images.map { (name, data) ->
                writeRecord(scope, callId, name, "image/png", PreviewKind.Image, data, galleryId, null, parents)
            }
        }
    }

    suspend fun open(artifactId: String): VerifiedArtifact? = dao.byId(artifactId)?.let { verified(it) }

    suspend fun deletePrivateFile(id: String, expectedSha: String): Boolean {
        val removed = database.withTransaction { dao.removeFile(id, expectedSha) == 1 }
        if (removed) StorageGc(database).collect()
        return removed
    }

    suspend fun openForTurn(artifactId: String, turnId: String): VerifiedArtifact? =
        dao.byId(artifactId)?.takeIf { it.turnId == turnId }?.let { verified(it) }

    suspend fun galleryImage(galleryId: String, assetId: String, thumbnailId: String?): VerifiedArtifact? {
        val asset = dao.galleryAsset(galleryId, assetId) ?: return null
        if (thumbnailId == null || (thumbnailId == assetId && asset.thumbnailId == null)) return verified(asset)
        if (asset.thumbnailId != thumbnailId) return null
        val thumbnail = dao.byId(thumbnailId)?.takeIf {
            it.turnId == asset.turnId && it.callId == asset.callId && it.galleryId == galleryId
        } ?: return null
        return verified(thumbnail)
    }

    suspend fun exportVerified(artifactId: String): Pair<File, String>? = database.fileTransaction {
        val artifact = open(artifactId) ?: return@fileTransaction null
        withContext(Dispatchers.IO) {
            val record = artifact.entry
            val directory = File(baseDirectory, "exports/verified/${record.artifactId}")
            if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) throw IOException("Export folder unavailable")
            val file = File(directory, record.name)
            val atomic = AtomicFile(file)
            val output = atomic.startWrite()
            try {
                output.write(artifact.bytes)
                output.fd.sync()
                atomic.finishWrite(output)
            } catch (failure: IOException) {
                atomic.failWrite(output)
                throw failure
            }
            if (atomic.openRead().use { workspaceSha256(readWorkspaceBytes(it)).hex } != record.sha256) {
                throw IOException("Verified export no longer matches artifact")
            }
            file to record.mime
        }
    }

    private suspend fun verified(record: ArtifactEntity): VerifiedArtifact? {
        if (record.verification != Verification.Verified.name || record.blobHash != record.sha256 ||
            !Uuid.matches(record.artifactId) || !safeWorkspaceName(record.name) || !Mime.matches(record.mime)
        ) return null
        val bytes = blobs.read(Sha256(record.blobHash))
        return if (bytes.size.toLong() == record.byteCount) VerifiedArtifact(record, bytes) else null
    }

    private companion object {
        const val maxBytes = 32 * 1024 * 1024
        val Uuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        val Mime = Regex("[a-z0-9][a-z0-9.+-]{0,90}/[a-z0-9][a-z0-9.+-]{0,110}")
    }
}

fun ArtifactEntity.fileCard() = SkillUiPayload.DeliverableFile(
    artifactId, name, mime, byteCount, sha256, LocationState.valueOf(locationState),
    Verification.valueOf(verification), PreviewKind.valueOf(previewKind),
)
