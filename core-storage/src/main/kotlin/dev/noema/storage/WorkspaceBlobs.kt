package dev.noema.storage

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import dev.noema.skills.SessionScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

internal class WorkspaceBlobs(private val filesDir: File, private val dao: WorkspaceDao) {
    suspend fun save(bytes: ByteArray): Sha256 {
        val sha = workspaceSha256(bytes)
        val key = "blobs/sha256/${sha.hex.take(2)}/${sha.hex}"
        withContext(Dispatchers.IO) {
            val target = File(filesDir, key)
            if (!target.isFile) writeAtomically(target, bytes)
            if (workspaceSha256(target.inputStream().use(::readWorkspaceBytes)) != sha) throw IOException("Blob verification failed")
        }
        dao.addBlob(BlobEntity(sha.hex, bytes.size.toLong(), key, System.currentTimeMillis()))
        return sha
    }

    suspend fun read(sha: Sha256): ByteArray {
        val record = dao.blob(sha.hex) ?: throw IOException("Blob has no registered record")
        val exact = "blobs/sha256/${sha.hex.take(2)}/${sha.hex}"
        if (record.relativeBlobKey != exact) throw IOException("Blob storage identity mismatch")
        return withContext(Dispatchers.IO) {
            readVerified(File(filesDir, exact), sha).also { if (it.size.toLong() != record.byteCount) throw IOException("Blob size mismatch") }
        }
    }

    suspend fun stage(draft: DraftRef, bytes: ByteArray) = withContext(Dispatchers.IO) {
        val file = File(operationDirectory(draft.scope, draft.opId), "proposed-${draft.proposedHash.hex}")
        writeAtomically(file, bytes)
        readVerified(file, draft.proposedHash)
        Unit
    }

    suspend fun readDraft(draft: DraftRef): ByteArray = withContext(Dispatchers.IO) {
        readVerified(File(operationDirectory(draft.scope, draft.opId), "proposed-${draft.proposedHash.hex}"), draft.proposedHash)
    }

    suspend fun saveBackup(snapshot: BackupSnapshot, bytes: ByteArray) = withContext(Dispatchers.IO) {
        val target = backupFile(snapshot)
        writeAtomically(target, bytes)
        readVerified(target, snapshot.sha256)
        Unit
    }

    suspend fun readBackup(snapshot: BackupSnapshot): ByteArray = withContext(Dispatchers.IO) {
        readVerified(backupFile(snapshot), snapshot.sha256)
    }

    private fun backupFile(snapshot: BackupSnapshot): File {
        val draft = snapshot.intent.draft
        require(safeId(snapshot.backupId))
        return File(operationDirectory(draft.scope, draft.opId), "history/${snapshot.backupId}")
    }

    private fun operationDirectory(scope: SessionScope.Persistent, opId: String): File {
        require(safeId(scope.turn.turnId) && safeId(opId))
        return File(filesDir, "drafts/${scope.turn.turnId}/$opId")
    }

    private fun readVerified(file: File, sha: Sha256): ByteArray {
        val bytes = file.inputStream().use(::readWorkspaceBytes)
        if (workspaceSha256(bytes) != sha) throw IOException("File SHA-256 mismatch")
        return bytes
    }

    private fun writeAtomically(target: File, bytes: ByteArray) {
        val parent = target.parentFile ?: throw IOException("Missing private parent")
        if (!parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) throw IOException("Cannot create the private directory")
        val temporary = File.createTempFile(".pending-", ".blob", parent)
        try {
            FileOutputStream(temporary).use {
                it.write(bytes)
                it.flush()
                it.fd.sync()
            }
            Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            syncDirectory(parent)
        } finally {
            temporary.delete()
        }
    }

    private fun syncDirectory(directory: File) {
        try {
            val parent = Os.open(directory.path, OsConstants.O_RDONLY, 0)
            try { Os.fsync(parent) } finally { Os.close(parent) }
        } catch (failure: ErrnoException) {
            if (failure.errno != OsConstants.EINVAL && failure.errno != OsConstants.EOPNOTSUPP) {
                throw IOException("Directory metadata sync failed", failure)
            }
        }
    }

    private fun safeId(value: String) = value.matches(Regex("[a-zA-Z0-9_-]{1,128}"))
}
