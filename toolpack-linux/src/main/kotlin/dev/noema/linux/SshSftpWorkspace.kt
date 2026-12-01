package dev.noema.linux

import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.SftpATTRS
import com.jcraft.jsch.SftpException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.UUID

internal class SshSftpWorkspace(
    private val connection: SshConnection,
    private val channel: ChannelSftp,
    workspaceRoot: String?,
    workspaceId: String,
) : LinuxSftpWorkspace {
    private val gate = Mutex()
    private val anchor = (workspaceRoot ?: channel.realpath(".")).also(::requireAbsoluteDirectoryPath)
    private val scopedDirectories = if (workspaceRoot == null) listOf(".noema-workspace", workspaceId) else listOf(workspaceId)
    override val rootPath = pathOf(anchor, scopedDirectories)

    init { walk(emptyList(), directory = true) }

    override suspend fun stat(path: String): LinuxFileInfo? = operation {
        val parts = relativeParts(path)
        walk(parts)?.asFileInfo(path)
    }

    override suspend fun list(path: String, maxEntries: Int): List<LinuxFileInfo> = operation {
        if (maxEntries !in 1..LIST_ENTRIES) fail(LinuxTransportFailure.InvalidRequest)
        val parts = relativeParts(path)
        if (walk(parts, directory = true) == null) fail(LinuxTransportFailure.MissingFile)
        val entries = mutableListOf<LinuxFileInfo>()
        var error: LinuxTransportFailure? = null
        channel.ls(absolute(parts)) { entry ->
            when {
                entry.filename == "." || entry.filename == ".." -> ChannelSftp.LsEntrySelector.CONTINUE
                !validPart(entry.filename) -> {
                    error = LinuxTransportFailure.InvalidWorkspacePath
                    ChannelSftp.LsEntrySelector.BREAK
                }
                entries.size == maxEntries -> {
                    error = LinuxTransportFailure.LimitExceeded
                    ChannelSftp.LsEntrySelector.BREAK
                }
                else -> {
                    entries += entry.attrs.asFileInfo(pathOf(path, listOf(entry.filename)))
                    ChannelSftp.LsEntrySelector.CONTINUE
                }
            }
        }
        error?.let(::fail)
        entries.sortedBy { it.path }
    }

    override suspend fun read(path: String, maxBytes: Int): ByteArray = operation {
        if (maxBytes !in 0..FILE_BYTES) fail(LinuxTransportFailure.InvalidRequest)
        val parts = relativeParts(path, allowRoot = false)
        val info = walk(parts) ?: fail(LinuxTransportFailure.MissingFile)
        if (!info.isReg || info.isLink) fail(LinuxTransportFailure.UnsupportedFileType)
        if (info.size > maxBytes) fail(LinuxTransportFailure.LimitExceeded)
        val output = ByteArrayOutputStream(minOf(maxBytes, 8192))
        channel.get(absolute(parts)).use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val read = input.read(buffer, 0, minOf(buffer.size, maxBytes - output.size() + 1))
                if (read < 0) break
                if (read > maxBytes - output.size()) fail(LinuxTransportFailure.LimitExceeded)
                output.write(buffer, 0, read)
            }
        }
        output.toByteArray()
    }

    override suspend fun put(path: String, bytes: ByteArray) {
        if (bytes.size > FILE_BYTES) fail(LinuxTransportFailure.LimitExceeded)
        val payload = bytes.copyOf()
        operation { startingMutation ->
            val parts = relativeParts(path, allowRoot = false)
            val parent = parts.dropLast(1)
            if (walk(parent, directory = true) == null) fail(LinuxTransportFailure.MissingFile)
            val target = absolute(parts)
            ensureWritableFile(lstat(target))
            val temporary = pathOf(absolute(parent), listOf(".noema-upload-${UUID.randomUUID()}"))
            startingMutation()
            channel.put(payload.inputStream(), temporary, ChannelSftp.OVERWRITE)
            try {
                if (walk(parent, directory = true) == null) fail(LinuxTransportFailure.MissingFile)
                ensureWritableFile(lstat(target))
                startingMutation()
                channel.rename(temporary, target)
            } catch (failure: SftpException) {
                if (failure.cause == null && channel.isConnected && failure.id in NON_TRANSPORT_STATUS) {
                    discardTemporary(parent, temporary, startingMutation)
                }
                throw failure
            } catch (failure: LinuxTransportException) {
                if (failure.failure != LinuxTransportFailure.CredentialsRevoked) {
                    discardTemporary(parent, temporary, startingMutation)
                }
                throw failure
            }
        }
    }

    override suspend fun mkdirs(path: String): Unit = operation { startingMutation ->
        walk(relativeParts(path), directory = true, create = startingMutation)
    }

    override suspend fun remove(path: String): Unit = operation { startingMutation ->
        val parts = relativeParts(path, allowRoot = false)
        val attributes = walk(parts) ?: fail(LinuxTransportFailure.MissingFile)
        if (!attributes.isDir && !attributes.isReg && !attributes.isLink) fail(LinuxTransportFailure.UnsupportedFileType)
        startingMutation()
        if (attributes.isDir) channel.rmdir(absolute(parts)) else channel.rm(absolute(parts))
    }

    private fun absolute(parts: List<String>): String = pathOf(rootPath, parts)

    /** Check each existing component without following its final link, then recheck the resolved path. */
    private fun walk(parts: List<String>, directory: Boolean = false, create: (() -> Unit)? = null): SftpATTRS? {
        val anchorAttributes = lstat(anchor) ?: fail(LinuxTransportFailure.MissingFile)
        if (anchorAttributes.isLink || !anchorAttributes.isDir || channel.realpath(anchor) != anchor) {
            fail(LinuxTransportFailure.InvalidWorkspacePath)
        }
        val components = scopedDirectories + parts
        var path = anchor
        var attributes: SftpATTRS? = null
        for ((index, component) in components.withIndex()) {
            path = pathOf(path, listOf(component))
            attributes = lstat(path)
            if (attributes == null && create != null) {
                create()
                channel.mkdir(path)
                attributes = lstat(path) ?: fail(LinuxTransportFailure.MissingFile)
            }
            if (attributes == null) return null
            if ((index != components.lastIndex || directory || parts.isEmpty()) && (!attributes.isDir || attributes.isLink)) {
                fail(LinuxTransportFailure.InvalidWorkspacePath)
            }
        }
        val resolved = if (attributes?.isLink == true) path.substringBeforeLast('/').ifEmpty { "/" } else path
        if (channel.realpath(resolved) != resolved) fail(LinuxTransportFailure.InvalidWorkspacePath)
        return attributes
    }

    private fun lstat(path: String): SftpATTRS? = try {
        channel.lstat(path)
    } catch (failure: SftpException) {
        if (failure.id != ChannelSftp.SSH_FX_NO_SUCH_FILE) throw failure
        null
    }

    private fun ensureWritableFile(attributes: SftpATTRS?) {
        if (attributes != null && (attributes.isLink || !attributes.isReg)) fail(LinuxTransportFailure.UnsupportedFileType)
    }

    private fun discardTemporary(parent: List<String>, temporary: String, startingMutation: () -> Unit) {
        runCatching {
            if (walk(parent, directory = true) != null && lstat(temporary)?.isReg == true) {
                startingMutation()
                channel.rm(temporary)
            }
        }
    }

    private suspend fun <T> operation(action: (() -> Unit) -> T): T = gate.withLock {
        connection.requireCurrent()
        if (!channel.isConnected) fail(LinuxTransportFailure.ConnectionLost)
        var mutationAttempted = false
        try {
            val result = withTimeoutOrNull(30_000) {
                OperationResult(interruptibleSsh(connection::abort) {
                    action {
                        connection.requireCurrent(mutationAttempted)
                        mutationAttempted = true
                    }
                })
            } ?: throw LinuxTransportException(LinuxTransportFailure.Timeout, mutationAttempted)
            result.value
        } catch (failure: SftpException) {
            currentCoroutineContext().ensureActive()
            connection.requireCurrent(mutationAttempted)
            throw sftpFailure(failure, channel.isConnected, mutationAttempted)
        } catch (failure: LinuxTransportException) {
            if (mutationAttempted && !failure.effectUnknown) throw LinuxTransportException(failure.failure, effectUnknown = true)
            throw failure
        } catch (_: IOException) {
            currentCoroutineContext().ensureActive()
            throw LinuxTransportException(LinuxTransportFailure.ConnectionLost, mutationAttempted)
        }
    }

    private class OperationResult<T>(val value: T)
}

internal fun requireWorkspaceId(workspaceId: String) {
    if (!workspaceId.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}"))) fail(LinuxTransportFailure.InvalidWorkspacePath)
}

private fun requireAbsoluteDirectoryPath(path: String) {
    if (path == "/") return
    if (!path.startsWith('/')) fail(LinuxTransportFailure.InvalidWorkspacePath)
    relativeParts(path.removePrefix("/"), allowRoot = false)
}

private fun relativeParts(path: String, allowRoot: Boolean = true): List<String> {
    if (path.isEmpty() && allowRoot) return emptyList()
    if (path.length > 4096 || path.encodeToByteArray().size > 4096) fail(LinuxTransportFailure.InvalidWorkspacePath)
    val parts = path.split('/')
    if (parts.size > 64 || parts.any { !validPart(it) }) fail(LinuxTransportFailure.InvalidWorkspacePath)
    return parts
}

private fun validPart(part: String): Boolean = part.length in 1..255 && part.encodeToByteArray().size <= 255 &&
    part != "." && part != ".." && part.none { it.isISOControl() || it in "/\\*?" }

private fun pathOf(base: String, parts: List<String>): String =
    if (parts.isEmpty()) base else base.trimEnd('/') + (if (base.isEmpty()) "" else "/") + parts.joinToString("/")

private fun SftpATTRS.asFileInfo(path: String): LinuxFileInfo {
    val type = when {
        isLink -> LinuxFileType.SymbolicLink
        isDir -> LinuxFileType.Directory
        isReg -> LinuxFileType.File
        else -> LinuxFileType.Other
    }
    return LinuxFileInfo(path, type, size, mTime.toUInt().toLong())
}

internal fun sftpFailure(failure: SftpException, connected: Boolean, attempted: Boolean): LinuxTransportException {
    val kind = when {
        !connected || failure.id == ChannelSftp.SSH_FX_NO_CONNECTION || failure.id == ChannelSftp.SSH_FX_CONNECTION_LOST ->
            LinuxTransportFailure.ConnectionLost
        failure.id == ChannelSftp.SSH_FX_NO_SUCH_FILE -> LinuxTransportFailure.MissingFile
        else -> LinuxTransportFailure.SftpRejected
    }
    return LinuxTransportException(kind, effectUnknown = attempted)
}

private fun fail(failure: LinuxTransportFailure): Nothing = throw LinuxTransportException(failure)

private const val FILE_BYTES = 32 * 1024 * 1024
private const val LIST_ENTRIES = 1024
private val NON_TRANSPORT_STATUS = setOf(ChannelSftp.SSH_FX_FAILURE, ChannelSftp.SSH_FX_NO_SUCH_FILE,
    ChannelSftp.SSH_FX_PERMISSION_DENIED, ChannelSftp.SSH_FX_OP_UNSUPPORTED)
