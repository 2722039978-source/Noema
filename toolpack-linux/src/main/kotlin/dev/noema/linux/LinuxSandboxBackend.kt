package dev.noema.linux

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

data class LinuxTarget(
    val id: String,
    val label: String,
    val endpoint: String,
    val builtIn: Boolean,
    val loopback: Boolean,
)

interface LinuxSandboxBackend {
    val target: LinuxTarget

    /** For the built-in guest, [network] controls virtual NIC egress for this lease. */
    suspend fun <T> withGuest(network: Boolean, action: suspend (LinuxGuestExecutor) -> T): T
}

interface LinuxGuestExecutor {
    val sharedWorkspaceRoot: File? get() = null

    suspend fun exec(command: String, timeoutSec: Int): LinuxExecResult
    suspend fun openStdio(command: String): LinuxStdioChannel
    suspend fun <T> withSftp(workspaceId: String, action: suspend (LinuxSftpWorkspace) -> T): T
}

data class LinuxExecResult(
    val stdout: ByteArray,
    val stderr: ByteArray,
    val exitCode: Int,
    val stdoutTruncated: Boolean,
    val stderrTruncated: Boolean,
)

data class LinuxOutput(val bytes: ByteArray, val truncated: Boolean)

interface LinuxStdioChannel : AutoCloseable {
    val stdin: OutputStream
    val stdout: InputStream
    fun stderrSnapshot(): LinuxOutput
}

interface LinuxSftpWorkspace {
    val rootPath: String

    suspend fun stat(path: String = ""): LinuxFileInfo?
    suspend fun list(path: String = "", maxEntries: Int = 256): List<LinuxFileInfo>
    suspend fun read(path: String, maxBytes: Int): ByteArray
    suspend fun put(path: String, bytes: ByteArray)
    suspend fun mkdirs(path: String = "")
    /** Unlink a file or final symbolic link, or remove an empty directory. */
    suspend fun remove(path: String)
}

enum class LinuxFileType { File, Directory, SymbolicLink, Other }

data class LinuxFileInfo(val path: String, val type: LinuxFileType, val sizeBytes: Long, val modifiedEpochSeconds: Long)

enum class LinuxTransportFailure {
    InvalidRequest,
    InvalidFingerprint,
    HostKeyChanged,
    CredentialsUnavailable,
    CredentialsRevoked,
    Authentication,
    Connection,
    ConnectionLost,
    ChannelRejected,
    Timeout,
    MissingExitStatus,
    InvalidWorkspacePath,
    MissingFile,
    UnsupportedFileType,
    LimitExceeded,
    SftpRejected,
    NoIpv4Dns,
}

class LinuxTransportException(
    val failure: LinuxTransportFailure,
    val effectUnknown: Boolean = false,
) : IOException(if (failure == LinuxTransportFailure.NoIpv4Dns) "当前网络没有可用的 IPv4 DNS，内置 Linux 无法联网" else failure.name)
