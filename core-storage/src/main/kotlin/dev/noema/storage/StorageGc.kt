package dev.noema.storage

import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/** File writers hold the workspace gate until their reference commits. GC keeps that gate through the disk sweep. */
class StorageGc(private val database: NoemaDatabase) {
    suspend fun collect() = database.workspaceGate.withLock {
        val base = database.privateFiles ?: return@withLock
        database.withTransaction {
            val dao = database.sessionDao()
            val hashes = dao.referencedHashes().toSet()
            val drafts = dao.draftKeys().toSet()
            val exports = dao.exportKeys().toSet()
            val blobs = hashes.mapTo(hashSetOf()) { "sha256/${it.take(2)}/$it" }
            for (hash in dao.blobHashes()) if (hash !in hashes) dao.deleteBlob(hash)
            listOf("blobs" to blobs, "drafts" to drafts, "exports/verified" to exports)
        }.let { retained ->
            withContext(Dispatchers.IO) {
                for ((directory, paths) in retained) sweep(base, directory, paths)
            }
        }
    }

    private fun sweep(base: File, directory: String, retained: Set<String>) {
        val root = File(base, directory)
        // Android may alias the app data directory. Only descendants of the trusted base must be real directories.
        var path = base.toPath()
        for (part in directory.split('/')) {
            path = path.resolve(part)
            if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) return
        }
        val ancestors = retained.flatMapTo(hashSetOf()) { path ->
            path.indices.filter { path[it] == '/' }.map { path.substring(0, it) }
        }
        fun visit(entry: File, name: String) {
            if (Files.isDirectory(entry.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                Files.newDirectoryStream(entry.toPath()).use { children ->
                    for (child in children) visit(child.toFile(), if (name.isEmpty()) child.fileName.toString() else "$name/${child.fileName}")
                }
            }
            if (name.isNotEmpty() && name !in retained && name !in ancestors) Files.deleteIfExists(entry.toPath())
        }
        visit(root, "")
    }
}
