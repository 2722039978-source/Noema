package dev.noema.storage

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.UriPermission
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.io.ByteArrayOutputStream

data class WorkspaceEntry(
    val resourceId: String, val name: String, val directory: Boolean, val byteCount: Long?,
)

internal class AndroidSafWorkspace(context: Context) {
    private val app = context.applicationContext
    private val resolver: ContentResolver = app.contentResolver
    private val transientReads = mutableSetOf<Uri>()
    private val epochs = SafGrantEpochs()

    suspend fun register(uri: Uri, resultFlags: Int): WorkspaceEntity = withContext(Dispatchers.IO) {
        require(uri.scheme == ContentResolver.SCHEME_CONTENT && DocumentsContract.isTreeUri(uri))
        val flags = resultFlags and (READ or WRITE)
        require(flags and READ != 0)
        if (resultFlags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION != 0) {
            runCatching { resolver.takePersistableUriPermission(uri, flags) }
        }
        if (persistedFlags(uri) and READ == 0) synchronized(transientReads) { transientReads.add(uri) }
        val authority = requireNotNull(uri.authority)
        val root = DocumentsContract.getTreeDocumentId(uri)
        val info = documentInfo(DocumentsContract.buildDocumentUriUsingTree(uri, root))
        require(info.resourceId == root && info.directory)
        val effective = currentFlags(uri) and flags
        if (effective and READ == 0) throw SecurityException("Tree grant unavailable")

        WorkspaceEntity("", "SAF", info.name, uri.toString(), authority, root, effective,
            "Granted", capability(uri, root, effective), null, System.currentTimeMillis())
    }

    private fun capability(tree: Uri, documentId: String, flags: Int): String =
        safDirectoryCapability(flags) { documentFlags(DocumentsContract.buildDocumentUriUsingTree(tree, documentId)) }

    suspend fun capability(root: WorkspaceEntity, flags: Int): String = withContext(Dispatchers.IO) {
        try { capability(treeUri(root), requireNotNull(root.rootDocumentId), flags) }
        catch (_: IOException) { "ReadOnly" }
        catch (_: SecurityException) { "ReadOnly" }
    }

    suspend fun flags(root: WorkspaceEntity): Int = withContext(Dispatchers.IO) {
        val tree = treeUri(root)
        val flags = currentFlags(tree) and root.grantedFlags
        if (flags and READ == 0) return@withContext 0
        try {
            val info = documentInfo(DocumentsContract.buildDocumentUriUsingTree(tree, requireNotNull(root.rootDocumentId)))
            if (info.directory && info.resourceId == root.rootDocumentId) flags else 0
        } catch (_: IOException) {
            0
        } catch (_: SecurityException) {
            0
        }
    }

    fun invalidateGrant(workspaceId: String) = epochs.invalidate(workspaceId)

    suspend fun overwriteEpoch(root: WorkspaceEntity): Long? = withContext(Dispatchers.IO) {
        val stamp = try {
            overwriteGrant(root)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        epochs.observe(root.workspaceId, stamp)
    }

    private fun overwriteGrant(root: WorkspaceEntity): SafGrantStamp? {
        val tree = treeUri(root)
        val required = READ or WRITE
        val grant = persistedGrant(tree) ?: return null
        val flags = grant.flags() and root.grantedFlags
        if (flags and required != required || grant.persistedTime == UriPermission.INVALID_TIME) return null
        val authority = requireNotNull(root.authority)
        val provider = app.packageManager.resolveContentProvider(authority, 0) ?: return null
        val packageInfo = app.packageManager.getPackageInfo(provider.packageName, 0)
        val id = requireNotNull(root.rootDocumentId)
        val entry = documentInfo(DocumentsContract.buildDocumentUriUsingTree(tree, id))
        if (!entry.directory || entry.resourceId != id) return null
        return SafGrantStamp(tree.toString(), flags, grant.persistedTime, provider.packageName,
            provider.applicationInfo.uid, packageInfo.lastUpdateTime)
    }

    suspend fun list(root: WorkspaceEntity, directoryId: String): List<WorkspaceEntry> = withContext(Dispatchers.IO) {
        val tree = treeUri(root)
        val directory = resolve(root, directoryId, write = false)
        if (!documentInfo(directory).directory) throw IOException("Target is not a directory")
        children(tree, directoryId)
    }

    suspend fun parentOf(root: WorkspaceEntity, targetId: String): String = withContext(Dispatchers.IO) {
        val target = resolve(root, targetId, write = false)
        val path = DocumentsContract.findDocumentPath(resolver, target)?.path ?: throw IOException("Document path unavailable")
        if (path.lastOrNull() != targetId || path.size < 2 || root.rootDocumentId !in path) {
            throw IOException("Document ancestry changed")
        }
        path[path.lastIndex - 1]
    }

    suspend fun info(root: WorkspaceEntity, targetId: String): WorkspaceEntry = withContext(Dispatchers.IO) {
        documentInfo(resolve(root, targetId, write = false))
    }

    suspend fun read(root: WorkspaceEntity, document: SafDocument, requireWrite: Boolean = false): ByteArray =
        withContext(Dispatchers.IO) {
            ensureBinding(root, document)
            val uri = resolve(root, document.documentId, write = requireWrite)
            val info = documentInfo(uri)
            if (info.directory) throw IOException("Cannot open a directory as a file")
            if (requireWrite && documentFlags(uri) and Document.FLAG_SUPPORTS_WRITE == 0) {
                throw SecurityException("Document is read-only")
            }
            resolver.openInputStream(uri)?.use(::readWorkspaceBytes) ?: throw IOException("Document read failed")
        }

    suspend fun overwrite(
        root: WorkspaceEntity,
        document: SafDocument,
        bytes: ByteArray,
        authorizeOpening: suspend () -> Boolean = { true },
    ): Boolean =
        withContext(Dispatchers.IO) {
            ensureBinding(root, document)
            val uri = resolve(root, document.documentId, write = true)
            if (documentFlags(uri) and Document.FLAG_SUPPORTS_WRITE == 0) throw SecurityException("Document is read-only")
            if (!authorizeOpening()) return@withContext false
            write(uri, bytes)
            true
        }

    /** Only verified creatable providers may be used for save-as. Never open an existing doc for this operation. */
    suspend fun freshDestination(root: WorkspaceEntity, parent: SafDirectory, name: String, mime: String): SafDocument =
        withContext(Dispatchers.IO) {
            val document = SafDocument(parent.workspaceId, parent.authority, parent.rootId, parent.directoryId)
            ensureBinding(root, document)
            require(safeWorkspaceName(name))
            if (!hasVerifiedCreate(root)) throw UnsupportedOperationException("Provider creation semantics are unverified")
            val tree = treeUri(root)
            val directory = resolve(root, parent.directoryId, write = true)
            if (!documentInfo(directory).directory || documentFlags(directory) and Document.FLAG_DIR_SUPPORTS_CREATE == 0) {
                throw SecurityException("Directory cannot create documents")
            }
            val previous = children(tree, parent.directoryId).mapTo(mutableSetOf()) { it.resourceId }
            val returned = DocumentsContract.createDocument(resolver, directory, mime, name)
                ?: throw IOException("Provider did not return a new document identity")
            if (returned.authority != root.authority) throw IOException("Provider returned a different authority")
            val id = DocumentsContract.getDocumentId(returned)
            if (id in previous || id == parent.directoryId || children(tree, parent.directoryId).none { it.resourceId == id }) {
                throw IOException("New document identity cannot be verified")
            }
            val checked = resolve(root, id, write = true)
            val info = documentInfo(checked)
            if (info.directory || info.byteCount?.let { it != 0L } == true || resolver.openInputStream(checked)?.use { it.read() } != -1)
                throw IOException("New document is not an empty file")
            SafDocument(parent.workspaceId, parent.authority, parent.rootId, id)
        }

    fun hasVerifiedCreate(root: WorkspaceEntity): Boolean {
        if (root.authority != EXTERNAL_STORAGE_AUTHORITY) return root.backendKind == "SAF" &&
            root.grantState == "Granted" && root.capabilityClass == "SafCreate" && root.grantedFlags and WRITE != 0
        val provider = app.packageManager.resolveContentProvider(EXTERNAL_STORAGE_AUTHORITY, 0) ?: return false
        return verifiedExternalStorageCreate(
            root.authority, provider.packageName, provider.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM != 0,
        )
    }

    private fun write(uri: Uri, bytes: ByteArray) {
        val stream = resolver.openOutputStream(uri, "rwt") ?: throw IOException("Output handle unavailable")
        stream.use {
            it.write(bytes)
            it.flush()
        }
    }

    private fun resolve(root: WorkspaceEntity, id: String, write: Boolean): Uri {
        val tree = treeUri(root)
        val flags = currentFlags(tree) and root.grantedFlags
        if (flags and READ == 0 || write && flags and WRITE == 0) throw SecurityException("Tree grant revoked")
        val selected = requireNotNull(root.rootDocumentId)
        val uri = DocumentsContract.buildDocumentUriUsingTree(tree, id)
        if (id != selected) {
            val path = runCatching { DocumentsContract.findDocumentPath(resolver, uri)?.path }.getOrNull()
            if (path == null || selected !in path || path.lastOrNull() != id) {
                throw SecurityException("Document ancestry cannot be verified")
            }
        }
        if (documentInfo(uri).resourceId != id) throw IOException("Provider changed document identity")
        return uri
    }

    private fun treeUri(root: WorkspaceEntity): Uri {
        require(root.backendKind == "SAF")
        val uri = Uri.parse(requireNotNull(root.treeUri))
        require(uri.authority == root.authority && DocumentsContract.getTreeDocumentId(uri) == root.rootDocumentId)
        return uri
    }

    private fun ensureBinding(root: WorkspaceEntity, document: SafDocument) {
        if (root.workspaceId != document.workspaceId || root.authority != document.authority || root.rootDocumentId != document.rootId) {
            throw SecurityException("Document does not belong to this selection")
        }
    }

    private fun children(tree: Uri, parentId: String): List<WorkspaceEntry> {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
        val cursor = resolver.query(uri, projection, null, null, null) ?: throw IOException("Directory unavailable")
        return cursor.use {
            val items = mutableListOf<WorkspaceEntry>()
            while (it.moveToNext()) {
                if (items.size >= 2_000) throw IOException("Directory result limit reached")
                items += WorkspaceEntry(it.getString(0), it.getString(1), it.getString(2) == Document.MIME_TYPE_DIR,
                    if (it.isNull(3)) null else it.getLong(3))
            }
            if (items.distinctBy(WorkspaceEntry::resourceId).size != items.size) throw IOException("Duplicate document identities")
            items
        }
    }

    private fun documentInfo(uri: Uri): WorkspaceEntry {
        val cursor = resolver.query(uri, projection, null, null, null) ?: throw IOException("Document unavailable")
        return cursor.use {
            if (!it.moveToFirst()) throw IOException("Document does not exist")
            val result = WorkspaceEntry(it.getString(0), it.getString(1), it.getString(2) == Document.MIME_TYPE_DIR,
                if (it.isNull(3)) null else it.getLong(3))
            if (it.moveToNext()) throw IOException("Document identity is ambiguous")
            result
        }
    }

    private fun documentFlags(uri: Uri): Int = resolver.query(uri, arrayOf(Document.COLUMN_FLAGS), null, null, null)
        ?.use { if (it.moveToFirst()) it.getInt(0) else 0 } ?: 0

    private fun currentFlags(uri: Uri): Int {
        val flags = persistedFlags(uri)
        if (flags and READ != 0) return flags
        return if (synchronized(transientReads) { uri in transientReads } &&
            app.checkUriPermission(uri, Process.myPid(), Process.myUid(), READ) == PackageManager.PERMISSION_GRANTED) READ else 0
    }

    private fun persistedGrant(uri: Uri) = resolver.persistedUriPermissions.firstOrNull { it.uri == uri }

    private fun persistedFlags(uri: Uri) = persistedGrant(uri)?.flags() ?: 0

    private fun UriPermission.flags() = (if (isReadPermission) READ else 0) or (if (isWritePermission) WRITE else 0)

    private companion object {
        const val READ = Intent.FLAG_GRANT_READ_URI_PERMISSION
        const val WRITE = Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val projection = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE)
    }
}

private const val EXTERNAL_STORAGE_AUTHORITY = "com.android.externalstorage.documents"
private const val EXTERNAL_STORAGE_PACKAGE = "com.android.externalstorage"

internal inline fun safDirectoryCapability(grantFlags: Int, documentFlags: () -> Int): String = when {
    grantFlags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION == 0 -> "ReadOnly"
    documentFlags() and Document.FLAG_DIR_SUPPORTS_CREATE != 0 -> "SafCreate"
    else -> "SafWritable"
}

internal fun verifiedExternalStorageCreate(authority: String, packageName: String, system: Boolean) =
    authority == EXTERNAL_STORAGE_AUTHORITY && packageName == EXTERNAL_STORAGE_PACKAGE && system

internal fun safeWorkspaceName(name: String): Boolean =
    name.isNotBlank() && name.length <= 255 && name != "." && name != ".." && name.none { it == '/' || it == '\\' || it.isISOControl() }

internal fun readWorkspaceBytes(stream: InputStream): ByteArray {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(16 * 1024)
    while (true) {
        val count = stream.read(buffer)
        if (count < 0) return output.toByteArray()
        if (count == 0) throw IOException("Workspace stream returned an empty read")
        if (output.size() > 32 * 1024 * 1024 - count) throw IOException("Workspace file exceeds the active size limit")
        output.write(buffer, 0, count)
    }
}
