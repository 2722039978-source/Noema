package dev.noema.linux

import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Session
import com.jcraft.jsch.SocketFactory
import com.jcraft.jsch.UserInfo
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean

data class SshEndpoint(val host: String, val port: Int, val user: String) {
    init {
        require(host.matches(Regex("[A-Za-z0-9._:%-]{1,253}")) && port in 1..65_535)
        require(user.length in 1..128 && user.none { it.isWhitespace() || it.isISOControl() })
    }

    val authority: String get() = if (':' in host) "[$host]:$port" else "$host:$port"
}

data class SshHostKey(val algorithm: String, val fingerprint: String)

/** The caller transfers ownership of the supplied bytes and closes the credential after its last lease. */
sealed class SshCredentials(private val isCurrent: () -> Boolean) : AutoCloseable {
    private val closed = AtomicBoolean(false)

    internal fun current(): Boolean = !closed.get() && isCurrent()

    internal fun install(client: JSch, session: Session) = synchronized(this) {
        if (!current()) throw LinuxTransportException(LinuxTransportFailure.CredentialsRevoked)
        try {
            installSecret(client, session)
        } catch (_: JSchException) {
            throw LinuxTransportException(LinuxTransportFailure.Authentication)
        }
    }

    internal abstract fun installSecret(client: JSch, session: Session)
    internal abstract fun erase()

    final override fun close() = synchronized(this) {
        if (closed.compareAndSet(false, true)) erase()
    }

    class Password(private val bytes: ByteArray, isCurrent: () -> Boolean = { true }) : SshCredentials(isCurrent) {
        init { require(bytes.size in 1..4096) }

        override fun installSecret(client: JSch, session: Session) {
            session.setConfig("PreferredAuthentications", "password")
            session.setPassword(bytes)
        }

        override fun erase() = bytes.fill(0)
    }

    class PrivateKey(
        private val bytes: ByteArray,
        private val passphrase: ByteArray? = null,
        isCurrent: () -> Boolean = { true },
    ) : SshCredentials(isCurrent) {
        init { require(bytes.size in 1..64 * 1024 && (passphrase?.size ?: 0) <= 4096) }

        override fun installSecret(client: JSch, session: Session) {
            session.setConfig("PreferredAuthentications", "publickey")
            val key = bytes.copyOf()
            val password = passphrase?.copyOf()
            try {
                client.addIdentity("noema-memory-key", key, null, password)
            } finally {
                key.fill(0)
                password?.fill(0)
            }
        }

        override fun erase() {
            bytes.fill(0)
            passphrase?.fill(0)
        }
    }
}

class ExternalSshBackend(
    override val target: LinuxTarget,
    private val endpoint: SshEndpoint,
    private val pinnedFingerprint: String,
    private val credentials: suspend () -> SshCredentials?,
    private val connector: SshSessionConnector = SshSessionConnector(),
) : LinuxSandboxBackend {
    init { require(!target.builtIn) }

    suspend fun <T> withUserConsole(action: suspend (LinuxUserConsole) -> T): T =
        withGuest(false) { (it as SshGuestExecutor).withUserConsole(null, action) }

    override suspend fun <T> withGuest(network: Boolean, action: suspend (LinuxGuestExecutor) -> T): T {
        val credential = credentials() ?: throw LinuxTransportException(LinuxTransportFailure.CredentialsUnavailable)
        return credential.use { connector.withGuest(endpoint, pinnedFingerprint, it, action = action) }
    }
}

class SshSessionConnector {
    /** JSch calls the repository following signature verification and before the user-auth service. */
    suspend fun probe(endpoint: SshEndpoint): SshHostKey {
        val client = JSch()
        val socket = TrackedSshSocket { true }
        val session = session(client, endpoint.copy(user = "noema-probe"), socket)
        val keys = PinnedHostKeys(endpoint.authority, null) {}
        session.setHostKeyRepository(keys)
        try {
            connect(session, socket)
        } catch (failure: JSchException) {
            currentCoroutineContext().ensureActive()
            return keys.discovered ?: throw connectFailure(failure)
        } finally {
            releaseSession(session, socket)
        }
        throw LinuxTransportException(LinuxTransportFailure.Connection)
    }

    suspend fun <T> withGuest(
        endpoint: SshEndpoint,
        pinnedFingerprint: String,
        credentials: SshCredentials,
        workspaceRoot: String? = null,
        sharedWorkspaceRoot: File? = null,
        expectedHostKeyAlgorithm: String? = null,
        isCurrent: () -> Boolean = { true },
        action: suspend (LinuxGuestExecutor) -> T,
    ): T {
        val pin = decodeFingerprint(pinnedFingerprint)
        if (expectedHostKeyAlgorithm != null && expectedHostKeyAlgorithm !in HOST_KEY_ALGORITHMS) {
            throw LinuxTransportException(LinuxTransportFailure.InvalidRequest)
        }
        val current = { isCurrent() && credentials.current() }
        if (!current()) throw LinuxTransportException(LinuxTransportFailure.CredentialsRevoked)
        val client = JSch()
        val socket = TrackedSshSocket(current)
        val session = session(client, endpoint, socket, expectedHostKeyAlgorithm)
        val keys = PinnedHostKeys(endpoint.authority, pin) {
            if (!current()) throw LinuxTransportException(LinuxTransportFailure.CredentialsRevoked)
            credentials.install(client, session)
        }
        session.setHostKeyRepository(keys)
        try {
            try {
                connect(session, socket)
            } catch (failure: JSchException) {
                currentCoroutineContext().ensureActive()
                throw when {
                    !current() -> LinuxTransportException(LinuxTransportFailure.CredentialsRevoked)
                    keys.changed -> LinuxTransportException(LinuxTransportFailure.HostKeyChanged)
                    failure.cause is LinuxTransportException -> failure.cause as LinuxTransportException
                    else -> connectFailure(failure)
                }
            } finally {
                client.removeAllIdentity()
            }
            val connection = SshConnection(session, socket, current)
            connection.requireCurrent()
            return action(SshGuestExecutor(connection, workspaceRoot, sharedWorkspaceRoot))
        } finally {
            releaseSession(session, socket)
        }
    }

    private fun session(
        client: JSch,
        endpoint: SshEndpoint,
        socket: TrackedSshSocket,
        expectedHostKeyAlgorithm: String? = null,
    ): Session =
        client.getSession(endpoint.user, endpoint.host, endpoint.port).apply {
            setHostKeyAlias(endpoint.authority)
            setSocketFactory(socket)
            setDaemonThread(true)
            setServerAliveInterval(CONNECT_TIMEOUT_MILLIS)
            setServerAliveCountMax(2)
            setConfig("StrictHostKeyChecking", "yes")
            setConfig("server_host_key", expectedHostKeyAlgorithm ?: HOST_KEY_ALGORITHMS.joinToString(","))
            if (expectedHostKeyAlgorithm != null) {
                // A credential may supply a distinct user-auth signer through JSch's Identity API.
                setConfig("CheckSignatures", expectedHostKeyAlgorithm)
            }
            setConfig("PreferredAuthentications", "publickey")
        }

    private suspend fun connect(session: Session, socket: TrackedSshSocket) {
        val connected = withTimeoutOrNull(CONNECT_TIMEOUT_MILLIS.toLong()) {
            interruptibleSsh(socket::close) { session.connect(CONNECT_TIMEOUT_MILLIS) }
            true
        }
        if (connected != true) throw LinuxTransportException(LinuxTransportFailure.Timeout)
    }

    private suspend fun releaseSession(session: Session, socket: TrackedSshSocket) {
        socket.close()
        withContext(Dispatchers.IO + NonCancellable) { session.disconnect() }
    }

    private fun connectFailure(failure: JSchException): LinuxTransportException = LinuxTransportException(when {
        failure.cause is SocketTimeoutException -> LinuxTransportFailure.Timeout
        failure.message?.startsWith("Auth fail") == true -> LinuxTransportFailure.Authentication
        else -> LinuxTransportFailure.Connection
    })
}

private class PinnedHostKeys(
    private val authority: String,
    private val pin: ByteArray?,
    private val onTrusted: () -> Unit,
) : HostKeyRepository {
    var discovered: SshHostKey? = null
        private set
    var changed = false
        private set

    override fun check(host: String, key: ByteArray): Int {
        val digest = MessageDigest.getInstance("SHA-256").digest(key)
        if (host != authority || (pin != null && !MessageDigest.isEqual(pin, digest))) {
            changed = true
            return HostKeyRepository.CHANGED
        }
        if (pin == null) {
            discovered = SshHostKey(HostKey(host, key).type, encodeFingerprint(digest))
            return HostKeyRepository.NOT_INCLUDED
        }
        onTrusted()
        return HostKeyRepository.OK
    }

    override fun add(hostkey: HostKey, ui: UserInfo?) = error("Host keys are pinned by the caller")
    override fun remove(host: String?, type: String?) = Unit
    override fun remove(host: String?, type: String?, key: ByteArray?) = Unit
    override fun getKnownHostsRepositoryID(): String = "Noema SSH pin"
    override fun getHostKey(): Array<HostKey> = emptyArray()
    override fun getHostKey(host: String?, type: String?): Array<HostKey> = emptyArray()
}

private fun encodeFingerprint(digest: ByteArray): String =
    "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest)

private fun decodeFingerprint(value: String): ByteArray {
    if (!value.matches(Regex("SHA256:[A-Za-z0-9+/]{43}"))) {
        throw LinuxTransportException(LinuxTransportFailure.InvalidFingerprint)
    }
    val digest = Base64.getDecoder().decode(value.substring(7))
    if (encodeFingerprint(digest) != value) throw LinuxTransportException(LinuxTransportFailure.InvalidFingerprint)
    return digest
}

internal const val CONNECT_TIMEOUT_MILLIS = 10_000
private val HOST_KEY_ALGORITHMS = setOf(
    "ssh-ed25519", "ecdsa-sha2-nistp256", "ecdsa-sha2-nistp384", "ecdsa-sha2-nistp521", "rsa-sha2-512", "rsa-sha2-256",
)

internal class TrackedSshSocket(private val current: () -> Boolean) : SocketFactory, AutoCloseable {
    private var socket: Socket? = null
    private var aborted = false

    override fun createSocket(host: String, port: Int): Socket {
        val opened = synchronized(this) {
            if (aborted) throw SocketException("Connection cancelled")
            Socket().also { socket = it }
        }
        if (!current()) throw LinuxTransportException(LinuxTransportFailure.CredentialsRevoked)
        val address = InetSocketAddress(host, port)
        if (!current()) throw LinuxTransportException(LinuxTransportFailure.CredentialsRevoked)
        opened.connect(address, CONNECT_TIMEOUT_MILLIS)
        return opened
    }

    override fun getInputStream(socket: Socket) = socket.getInputStream()
    override fun getOutputStream(socket: Socket): OutputStream {
        val output = socket.getOutputStream()
        return object : OutputStream() {
            override fun write(value: Int) {
                if (!current()) throw LinuxTransportException(LinuxTransportFailure.CredentialsRevoked)
                output.write(value)
            }

            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                if (!current()) throw LinuxTransportException(LinuxTransportFailure.CredentialsRevoked)
                output.write(bytes, offset, length)
            }

            override fun close() = output.close()
        }
    }

    override fun close() {
        val opened = synchronized(this) {
            aborted = true
            socket.also { socket = null }
        }
        runCatching { opened?.close() }
    }
}

internal suspend fun <T> interruptibleSsh(abort: () -> Unit, action: () -> T): T = coroutineScope {
    val done = AtomicBoolean(false)
    val cancellation = launch(start = CoroutineStart.UNDISPATCHED) {
        try {
            awaitCancellation()
        } finally {
            if (!done.get()) abort()
        }
    }
    try {
        runInterruptible(Dispatchers.IO) {
            try {
                action()
            } finally {
                done.set(true)
            }
        }
    } finally {
        done.set(true)
        cancellation.cancel()
    }
}
