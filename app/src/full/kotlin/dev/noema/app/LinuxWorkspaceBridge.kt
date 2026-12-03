package dev.noema.app

import dev.noema.linux.LinuxFileType
import dev.noema.linux.LinuxSftpWorkspace
import dev.noema.linux.linuxQuote
import dev.noema.linux.linuxRelativePath
import dev.noema.skills.ChangeKind
import dev.noema.skills.DiffRepresentation
import dev.noema.skills.DiffStatus
import dev.noema.skills.ManagedWorkspaceTextLimit
import dev.noema.skills.SkillUiPayload
import dev.noema.skills.ToolWorkspaceAccess
import dev.noema.skills.WorkspaceContentSource
import dev.noema.skills.WorkspaceFileRef
import dev.noema.skills.managedWorkspaceIsText
import dev.noema.skills.managedWorkspacePathParts
import dev.noema.workspace.WorkspaceComparison
import dev.noema.workspace.WorkspaceDiff
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.UUID

internal data class LinuxWorkspaceInput(val ref: WorkspaceFileRef, val bytes: ByteArray, val sha256: String, val revision: String? = null)
internal data class LinuxWorkspaceSnapshot(val directories: List<String>, val files: Map<String, LinuxWorkspaceInput>) {
    companion object { val Empty = LinuxWorkspaceSnapshot(emptyList(), emptyMap()) }
}
internal data class LinuxExport(val path: String, val bytes: ByteArray)
internal data class LinuxWorkspaceChanges(
    val diffs: List<SkillUiPayload.CodeDiffSummary>,
    val files: List<LinuxExport>,
    val notes: List<String>,
)

internal class LinuxWorkspaceBridge(private val strings: FullStrings) {
    /** Make a complete bounded snapshot before sending any workspace bytes. */
    suspend fun capture(access: ToolWorkspaceAccess<*>, workspaceId: String, deletePaths: Set<String> = emptySet()): LinuxWorkspaceSnapshot {
        val files = linkedMapOf<String, LinuxWorkspaceInput>()
        val directories = ArrayDeque<Pair<String, String?>>()
        val seen = mutableSetOf<String>()
        val paths = mutableSetOf<String>()
        val folders = mutableListOf<String>()
        var total = 0
        directories.add("" to null)
        while (directories.isNotEmpty()) {
            val (parent, directoryId) = directories.removeFirst()
            for (entry in access.list(workspaceId, directoryId)) {
                val path = if (parent.isEmpty()) entry.name else "$parent/${entry.name}"
                if (!linuxRelativePath(path) || '/' in entry.name || entry.name.startsWith(PythonPrefix) ||
                    !paths.add(path) || !seen.add(entry.resourceId) || paths.size > MaxPaths
                ) throw IOException(strings.text(R.string.lin_input_paths))
                if (entry.directory) {
                    folders.add(path)
                    directories.add(path to entry.resourceId)
                } else {
                    currentCoroutineContext().ensureActive()
                    val ref = WorkspaceFileRef(workspaceId, entry.resourceId)
                    val revision = if (path in deletePaths) access.managedRevision(ref) else null
                    val bytes = access.read(ref).use { it.readLinuxBytes(minOf(MaxFileBytes, MaxWorkspaceBytes - total)) }
                    total += bytes.size
                    files[path] = LinuxWorkspaceInput(ref, bytes, bytes.linuxSha256(), revision)
                }
            }
        }
        return LinuxWorkspaceSnapshot(folders, files)
    }

    suspend fun materialize(
        remote: LinuxSftpWorkspace, directory: String, baseline: LinuxWorkspaceSnapshot,
        sharedRoot: File? = null,
        authorize: suspend () -> Unit,
    ) {
        authorize()
        val local = sharedRoot != null && directory.isNotEmpty() && stageVia9p(sharedRoot, remote, directory, baseline, authorize)
        if (!local) {
            remote.mkdirs(directory)
            for (folder in baseline.directories) {
                authorize()
                remote.mkdirs(under(directory, folder))
            }
        }
        for ((path, item) in baseline.files) {
            authorize()
            val target = under(directory, path)
            if (!local) {
                target.substringBeforeLast('/', "").takeIf(String::isNotEmpty)?.let { remote.mkdirs(it) }
                remote.put(target, item.bytes)
            }
            if (remote.read(target, item.bytes.size.coerceAtLeast(1)).linuxSha256() != item.sha256) {
                throw IOException(strings.text(R.string.lin_upload_hash))
            }
        }
    }

    /** Synchronize the current lease. The VM retires its whole tmpfs in finally even when listing or validation fails. */
    suspend fun synchronize(remote: LinuxSftpWorkspace, directory: String, baseline: LinuxWorkspaceSnapshot,
        authorize: suspend () -> Unit) {
        authorize()
        remote.mkdirs(directory)
        val folders = baseline.directories.toSet()
        val pending = ArrayDeque<String>().apply { add(directory) }
        val prune = mutableListOf<dev.noema.linux.LinuxFileInfo>()
        var visited = 0
        while (pending.isNotEmpty()) {
            val parent = pending.removeFirst()
            authorize()
            for (file in remote.list(parent, MaxPaths)) {
                if (++visited > MaxPaths || file.path.substringBeforeLast('/') != parent ||
                    !file.path.startsWith("$directory/")) throw IOException(strings.text(R.string.lin_sync_bounds))
                val path = file.path.removePrefix("$directory/")
                if (!linuxRelativePath(path)) throw IOException(strings.text(R.string.lin_sync_path))
                if (file.type == LinuxFileType.Directory) pending.add(file.path)
                val keep = (file.type == LinuxFileType.Directory && path in folders) ||
                    (file.type == LinuxFileType.File && path in baseline.files)
                if (!keep) prune += file
            }
        }
        for (stale in prune.asReversed()) { authorize(); remote.remove(stale.path) }
        for (folder in folders) { authorize(); remote.mkdirs(under(directory, folder)) }
        for ((path, expected) in baseline.files) {
            authorize()
            val target = under(directory, path)
            val stat = remote.stat(target)
            val limit = expected.bytes.size.coerceAtLeast(1)
            if (stat?.type == LinuxFileType.File && stat.sizeBytes == expected.bytes.size.toLong() &&
                remote.read(target, limit).linuxSha256() == expected.sha256) continue
            target.substringBeforeLast('/').let { remote.mkdirs(it) }
            remote.put(target, expected.bytes)
            if (remote.read(target, limit).linuxSha256() != expected.sha256) throw IOException(strings.text(R.string.lin_sync_hash))
        }
    }

    /** Only app-created paths are written on Android. Guest-side reads always use checked SFTP. */
    private suspend fun stageVia9p(
        sharedRoot: File, remote: LinuxSftpWorkspace, directory: String, snapshot: LinuxWorkspaceSnapshot,
        authorize: suspend () -> Unit,
    ): Boolean {
        val job = sharedJob(sharedRoot, remote, directory) ?: return false
        authorize()
        remote.mkdirs()
        check(Files.isDirectory(sharedRoot.toPath(), NOFOLLOW_LINKS) && Files.isDirectory(job.parent, NOFOLLOW_LINKS))
        val privateStaging = requireNotNull(sharedRoot.parentFile).resolve("versions-to-share").toPath()
        Files.createDirectories(privateStaging)
        val draft = Files.createTempDirectory(privateStaging, "job-")
        try {
            for (folder in snapshot.directories) Files.createDirectories(draft.resolve(folder))
            for ((path, item) in snapshot.files) {
                currentCoroutineContext().ensureActive()
                val file = draft.resolve(path)
                Files.createDirectories(file.parent)
                Files.write(file, item.bytes)
            }
            authorize()
            check(Files.notExists(job, NOFOLLOW_LINKS))
            try {
                Files.move(draft, job, ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                return false
            }
            if (remote.stat(directory)?.type != LinuxFileType.Directory) throw IOException(strings.text(R.string.lin_share_unmounted))
            return true
        } finally {
            draft.toFile().deleteRecursively()
        }
    }

    /** Detach the whole export before inspecting children. No guest path is followed on Android. */
    fun detach9p(sharedRoot: File, remote: LinuxSftpWorkspace, directory: String): Boolean {
        val job = sharedJob(sharedRoot, remote, directory) ?: return false
        check(Files.isDirectory(sharedRoot.toPath(), NOFOLLOW_LINKS))
        if (Files.notExists(job.parent, NOFOLLOW_LINKS)) return true
        check(Files.isDirectory(job.parent, NOFOLLOW_LINKS))
        if (Files.notExists(job, NOFOLLOW_LINKS)) return true
        val staging = requireNotNull(sharedRoot.parentFile).resolve("versions-to-share").toPath()
        Files.createDirectories(staging)
        val retired = Files.createTempDirectory(staging, "retired-")
        val detached = retired.resolve("work")
        try {
            try {
                Files.move(job, detached, ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                return false
            }
            Files.walkFileTree(detached, object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    Files.delete(file)
                    return FileVisitResult.CONTINUE
                }
                override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                    if (exc != null) throw exc
                    Files.delete(dir)
                    return FileVisitResult.CONTINUE
                }
            })
        } finally {
            if (Files.notExists(detached, NOFOLLOW_LINKS)) Files.deleteIfExists(retired)
        }
        return true
    }

    private fun sharedJob(sharedRoot: File, remote: LinuxSftpWorkspace, directory: String): Path? {
        val rootName = remote.rootPath.removePrefix("/workspace/").removePrefix("/mnt/noema-exchange/")
        if (!rootName.matches(Regex("w-[a-f0-9]{32}")) || !directory.matches(Regex("run-[a-f0-9]{16}"))) return null
        return sharedRoot.toPath().resolve(rootName).resolve(directory)
    }

    suspend fun collect(
        remote: LinuxSftpWorkspace, directory: String, baseline: LinuxWorkspaceSnapshot,
        access: ToolWorkspaceAccess<*>?, workspaceId: String?, managed: Boolean, callId: String,
        exportPaths: List<String>, applyChanges: Boolean, deletePaths: Set<String> = emptySet(), authorize: suspend () -> Unit,
    ): LinuxWorkspaceChanges {
        val diffs = mutableListOf<SkillUiPayload.CodeDiffSummary>()
        val exports = linkedMapOf<String, LinuxExport>()
        val notes = mutableListOf<String>()
        var exportedBytes = 0
        suspend fun export(path: String, bytes: ByteArray) {
            if (path in exports) return
            if (exports.size >= MaxExports || exportedBytes + bytes.size > MaxWorkspaceBytes) {
                notes += strings.text(R.string.lin_export_limit, path)
            } else {
                exports[path] = LinuxExport(path, bytes)
                exportedBytes += bytes.size
            }
        }
        for (path in exportPaths) {
            authorize()
            val file = remote.stat(under(directory, path))
            if (file?.type != LinuxFileType.File || file.sizeBytes !in 0..MaxFileBytes.toLong() ||
                path.substringAfterLast('/').startsWith(PythonPrefix)
            ) {
                notes += strings.text(R.string.lin_export_missing, path)
            } else {
                export(path, remote.read(under(directory, path), MaxFileBytes))
            }
        }
        if (!applyChanges && workspaceId != null) notes += strings.text(R.string.lin_nonzero)
        if (access == null || workspaceId == null) {
            return LinuxWorkspaceChanges(diffs, exports.values.toList(), notes)
        }
        val candidates = mutableMapOf<String, Long>()
        val queue = ArrayDeque<String>()
        queue.add(directory)
        var visited = 0
        while (queue.isNotEmpty()) {
            authorize()
            val parent = queue.removeFirst()
            for (file in remote.list(parent, maxEntries = MaxPaths)) {
                if (++visited > MaxPaths || !file.path.startsWith("$directory/") ||
                    file.path.substringBeforeLast('/') != parent) throw IOException(strings.text(R.string.lin_collect_path))
                val path = file.path.removePrefix("$directory/")
                if (!linuxRelativePath(path) || path.substringAfterLast('/').startsWith(PythonPrefix)) continue
                when (file.type) {
                    LinuxFileType.Directory -> queue.add(file.path)
                    LinuxFileType.File -> candidates[path] = file.sizeBytes
                    else -> notes += strings.text(R.string.lin_skip_link, path)
                }
            }
        }
        for (deleted in baseline.files.keys - candidates.keys) {
            val original = baseline.files.getValue(deleted)
            if (applyChanges && managed && deleted in deletePaths && original.revision != null && diffs.size < MaxDiffs &&
                remote.stat(under(directory, deleted)) == null) {
                authorize()
                val receipt = access.changeManagedPath(workspaceId, deleted, "delete", null, original.sha256,
                    "$callId:$deleted", original.revision)?.singleOrNull()
                if (receipt?.before == original.sha256 && receipt.after == null) {
                    diffs += SkillUiPayload.CodeDiffSummary(workspaceId, receipt.opId, ChangeKind.Delete, original.sha256,
                        null, null, null, DiffRepresentation.Binary, DiffStatus.AppliedVerified)
                    continue
                }
            }
            notes += strings.text(R.string.lin_delete_skipped, deleted)
        }
        var inspectedBytes = 0L
        for ((path, size) in candidates) {
            authorize()
            if (size !in 0..MaxFileBytes.toLong() || inspectedBytes + size > MaxWorkspaceBytes) {
                notes += strings.text(R.string.lin_file_limit, path)
                continue
            }
            val cap = minOf(MaxFileBytes.toLong(), MaxWorkspaceBytes - inspectedBytes).toInt().coerceAtLeast(1)
            val bytes = exports[path]?.bytes ?: remote.read(under(directory, path), cap)
            inspectedBytes += bytes.size
            if (inspectedBytes > MaxWorkspaceBytes) throw IOException(strings.text(R.string.lin_collect_size))
            val before = baseline.files[path]
            val sha = bytes.linuxSha256()
            if (before?.sha256 == sha) continue
            val validManagedText = managedWorkspacePathParts(path) != null &&
                bytes.size <= ManagedWorkspaceTextLimit && managedWorkspaceIsText(bytes) &&
                (before == null || before.bytes.size <= ManagedWorkspaceTextLimit && managedWorkspaceIsText(before.bytes))
            if (applyChanges && managed && validManagedText && diffs.size < MaxDiffs) {
                val receipt = access.writeTextIfUnchanged(workspaceId, path, bytes, "$callId:$path", before?.sha256)
                if (receipt?.sha256 == sha) {
                    diffs += diff(workspaceId, receipt.opId, receipt.baseHash, before, bytes, sha, DiffStatus.AppliedVerified)
                } else {
                    notes += strings.text(R.string.lin_local_changed, path)
                    export(path, bytes)
                }
            } else if ((!managed || !applyChanges) && before != null && diffs.size < MaxDiffs) {
                val draft = bytes.inputStream().use {
                    access.stageIfUnchanged(UUID.randomUUID().toString(), before.ref, it, before.sha256)
                }
                if (draft?.sha256 == sha) {
                    diffs += diff(workspaceId, draft.opId, before.sha256, before, bytes, sha, DiffStatus.Draft)
                } else {
                    notes += strings.text(R.string.lin_external_changed, path)
                    export(path, bytes)
                }
            } else {
                export(path, bytes)
            }
        }
        return LinuxWorkspaceChanges(diffs, exports.values.toList(), notes)
    }

    suspend fun cleanExternal(
        remote: LinuxSftpWorkspace, workspaceId: String, directory: String, execute: suspend (String) -> Int,
    ) {
        require(workspaceId.matches(Regex("w-[a-f0-9]{32}")) && directory.matches(Regex("run-[a-f0-9]{16}")))
        require(remote.rootPath.startsWith('/') && remote.rootPath.endsWith("/.noema-workspace/$workspaceId"))
        // stat checks the SFTP anchor and every parent without following links.
        if (remote.stat(directory) == null) return
        val command = "set -- " + listOf(remote.rootPath, workspaceId, directory).joinToString(" ", transform = ::linuxQuote) +
            "\n" + externalCleanupScript
        if (execute(command) != 0 || remote.stat(directory) != null) throw IOException(strings.text(R.string.lin_cleanup))
    }

    suspend fun clean(remote: LinuxSftpWorkspace, directory: String) {
        val root = remote.stat(directory) ?: return
        if (root.type != LinuxFileType.Directory) {
            remote.remove(directory)
            return
        }
        val ordered = ArrayDeque<String>()
        val queued = ArrayDeque<String>()
        queued.add(directory)
        while (queued.isNotEmpty()) {
            val parent = queued.removeFirst()
            ordered.addFirst(parent)
            for (entry in remote.list(parent, MaxPaths)) {
                if (!entry.path.startsWith("$directory/") || entry.path.substringBeforeLast('/') != parent ||
                    ordered.size + queued.size >= MaxPaths) throw IOException(strings.text(R.string.lin_cleanup_bounds))
                if (entry.type == LinuxFileType.Directory) queued.add(entry.path)
                else remote.remove(entry.path)
            }
        }
        for (path in ordered) remote.remove(path)
    }

    fun parents(baseline: LinuxWorkspaceSnapshot) = baseline.files.values.map {
        WorkspaceContentSource(it.ref, it.sha256)
    }

    private fun diff(
        workspaceId: String, opId: String, baseHash: String?, before: LinuxWorkspaceInput?, after: ByteArray, sha: String,
        status: DiffStatus,
    ): SkillUiPayload.CodeDiffSummary {
        val comparison = if (baseHash == before?.sha256) WorkspaceDiff.compare(before?.bytes, after) as? WorkspaceComparison.Text
            else null
        return SkillUiPayload.CodeDiffSummary(
            workspaceId, opId, if (baseHash == null) ChangeKind.Create else ChangeKind.Replace,
            baseHash, sha, comparison?.addedLines, comparison?.removedLines,
            if (comparison == null) DiffRepresentation.Binary else DiffRepresentation.Text, status,
        )
    }

    companion object {
        const val PythonPrefix = ".noema-script-"
        private const val MaxPaths = 1024
        private const val MaxExports = 8
        private const val MaxDiffs = 16
        private const val MaxFileBytes = 8 * 1024 * 1024
        private const val MaxWorkspaceBytes = 24 * 1024 * 1024

        fun under(directory: String, path: String) = if (directory.isEmpty()) path else "$directory/$path"
    }
}

private val externalCleanupScript by lazy {
    requireNotNull(LinuxWorkspaceBridge::class.java.getResourceAsStream("/dev/noema/app/retire-ssh-workspace.sh"))
        .bufferedReader().use { it.readLines().joinToString("\n") }
}

internal fun ByteArray.linuxSha256(): String =
    MessageDigest.getInstance("SHA-256").digest(this).joinToString("") { "%02x".format(it) }
