package dev.noema.linux

import com.jcraft.jsch.Channel
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Session
import com.jcraft.jsch.SftpException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.EmptyCoroutineContext

internal class SshConnection(
    val session: Session,
    private val socket: TrackedSshSocket,
    private val current: () -> Boolean,
) {
    fun requireCurrent(effectUnknown: Boolean = false) {
        if (!current()) throw LinuxTransportException(LinuxTransportFailure.CredentialsRevoked, effectUnknown)
        if (!session.isConnected) throw LinuxTransportException(LinuxTransportFailure.ConnectionLost, effectUnknown)
    }

    fun abort() = socket.close()

    suspend fun closeChannel(channel: Channel, terminate: Boolean = false) {
        withContext(NonCancellable) {
            withTimeoutOrNull(500) {
                interruptibleSsh(::abort) {
                    try {
                        if (terminate && channel.isConnected && !channel.isClosed) channel.sendSignal("TERM")
                    } catch (_: Exception) {
                        // Delivering a signal has no process-exit receipt.
                    } finally {
                        channel.disconnect()
                    }
                }
            }
        }
    }
}

internal class SshGuestExecutor(
    private val connection: SshConnection,
    private val workspaceRoot: String?,
    override val sharedWorkspaceRoot: File?,
) : LinuxGuestExecutor {
    override suspend fun exec(command: String, timeoutSec: Int): LinuxExecResult {
        if (timeoutSec !in 1..300) throw LinuxTransportException(LinuxTransportFailure.InvalidRequest)
        val payload = commandBytes(command)
        val stdout = LimitedSshOutput(EXEC_OUTPUT_BYTES)
        val stderr = LimitedSshOutput(EXEC_OUTPUT_BYTES)
        val channel = newChannel("exec") as ChannelExec
        var attempted = false
        var terminate = false
        try {
            val result = withTimeoutOrNull(timeoutSec * 1_000L) {
                interruptibleSsh(connection::abort) {
                    connection.requireCurrent()
                    channel.setCommand(payload)
                    channel.setOutputStream(stdout)
                    channel.setErrStream(stderr)
                    attempted = true
                    channel.connect(CONNECT_TIMEOUT_MILLIS)
                    channel.outputStream.close()
                }
                while (!channel.isClosed) {
                    connection.requireCurrent(effectUnknown = true)
                    delay(25)
                }
                connection.requireCurrent(effectUnknown = true)
                val exit = channel.exitStatus
                if (exit < 0) throw LinuxTransportException(LinuxTransportFailure.MissingExitStatus, effectUnknown = true)
                val output = stdout.snapshot()
                val diagnostic = stderr.snapshot()
                LinuxExecResult(output.bytes, diagnostic.bytes, exit, output.truncated, diagnostic.truncated)
            }
            if (result != null) return result
            terminate = true
            throw LinuxTransportException(LinuxTransportFailure.Timeout, effectUnknown = attempted)
        } catch (failure: CancellationException) {
            terminate = true
            throw failure
        } catch (failure: LinuxTransportException) {
            terminate = terminate || failure.failure == LinuxTransportFailure.CredentialsRevoked
            throw failure
        } catch (_: JSchException) {
            throw channelFailure(attempted)
        } catch (_: IOException) {
            throw channelFailure(attempted)
        } finally {
            connection.closeChannel(channel, terminate && attempted)
        }
    }

    override suspend fun openStdio(command: String): LinuxStdioChannel {
        val payload = commandBytes(command)
        val channel = newChannel("exec") as ChannelExec
        var established = false
        var attempted = false
        try {
            val stream = withTimeoutOrNull(CONNECT_TIMEOUT_MILLIS.toLong()) {
                interruptibleSsh(connection::abort) {
                    connection.requireCurrent()
                    channel.setCommand(payload)
                    val stdout = channel.inputStream
                    val stderr = LimitedSshOutput(MCP_DIAGNOSTIC_BYTES)
                    channel.setErrStream(stderr)
                    attempted = true
                    channel.connect(CONNECT_TIMEOUT_MILLIS)
                    SshStdioChannel(connection, channel, stdout, channel.outputStream, stderr)
                }
            } ?: throw LinuxTransportException(LinuxTransportFailure.Timeout, effectUnknown = attempted)
            established = true
            return stream
        } catch (_: JSchException) {
            throw channelFailure(attempted)
        } catch (failure: LinuxTransportException) {
            throw failure
        } catch (_: IOException) {
            throw channelFailure(attempted)
        } finally {
            if (!established) connection.closeChannel(channel, terminate = attempted)
        }
    }

    override suspend fun <T> withSftp(workspaceId: String, action: suspend (LinuxSftpWorkspace) -> T): T {
        requireWorkspaceId(workspaceId)
        val channel = newChannel("sftp") as ChannelSftp
        try {
            val workspace = try {
                withTimeoutOrNull(CONNECT_TIMEOUT_MILLIS.toLong()) {
                    interruptibleSsh(connection::abort) {
                        connection.requireCurrent()
                        channel.setBulkRequests(4)
                        channel.connect(CONNECT_TIMEOUT_MILLIS)
                        SshSftpWorkspace(connection, channel, workspaceRoot, workspaceId)
                    }
                } ?: throw LinuxTransportException(LinuxTransportFailure.Timeout)
            } catch (_: JSchException) {
                throw channelFailure(false)
            } catch (failure: SftpException) {
                currentCoroutineContext().ensureActive()
                connection.requireCurrent()
                throw sftpFailure(failure, channel.isConnected, false)
            }
            return action(workspace)
        } finally {
            connection.closeChannel(channel)
        }
    }

    private fun newChannel(type: String): Channel {
        connection.requireCurrent()
        return try {
            connection.session.openChannel(type)
        } catch (_: JSchException) {
            connection.requireCurrent()
            throw LinuxTransportException(LinuxTransportFailure.ChannelRejected)
        }
    }

    private suspend fun channelFailure(attempted: Boolean): LinuxTransportException {
        currentCoroutineContext().ensureActive()
        connection.requireCurrent(effectUnknown = attempted)
        return LinuxTransportException(LinuxTransportFailure.ChannelRejected, effectUnknown = attempted)
    }

    private fun commandBytes(command: String): ByteArray {
        if (command.isBlank() || command.length > COMMAND_BYTES || '\u0000' in command) {
            throw LinuxTransportException(LinuxTransportFailure.InvalidRequest)
        }
        val bytes = try {
            command.encodeToByteArray(throwOnInvalidSequence = true)
        } catch (_: java.nio.charset.CharacterCodingException) {
            throw LinuxTransportException(LinuxTransportFailure.InvalidRequest)
        }
        if (bytes.size > COMMAND_BYTES) throw LinuxTransportException(LinuxTransportFailure.LimitExceeded)
        return bytes
    }
}

internal class SshStdioChannel(
    private val connection: SshConnection,
    private val channel: ChannelExec,
    override val stdout: InputStream,
    output: OutputStream,
    private val stderr: LimitedSshOutput,
) : LinuxStdioChannel {
    private val closed = AtomicBoolean(false)

    override val stdin: OutputStream = object : OutputStream() {
        override fun write(value: Int) {
            requireWritable()
            output.write(value)
        }

        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            requireWritable()
            output.write(bytes, offset, length)
        }

        override fun flush() {
            requireWritable()
            output.flush()
        }

        override fun close() = output.close()
    }

    fun requireWritable() {
        connection.requireCurrent()
        if (closed.get() || channel.isClosed) throw LinuxTransportException(LinuxTransportFailure.ConnectionLost)
    }

    override fun stderrSnapshot() = stderr.snapshot()

    fun abort() {
        connection.abort()
        close()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { stdout.close() }
        Dispatchers.IO.dispatch(EmptyCoroutineContext) { channel.disconnect() }
    }
}

internal class LimitedSshOutput(private val limit: Int) : OutputStream() {
    private val buffer = ByteArrayOutputStream(minOf(limit, 4096))
    private var truncated = false

    @Synchronized
    override fun write(value: Int) {
        if (buffer.size() < limit) buffer.write(value) else truncated = true
    }

    @Synchronized
    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        val remaining = minOf(limit - buffer.size(), length)
        if (remaining > 0) buffer.write(bytes, offset, remaining)
        if (remaining < length) truncated = true
    }

    @Synchronized
    fun snapshot() = LinuxOutput(buffer.toByteArray(), truncated)
}

private const val COMMAND_BYTES = 64 * 1024
private const val EXEC_OUTPUT_BYTES = 256 * 1024
private const val MCP_DIAGNOSTIC_BYTES = 64 * 1024
