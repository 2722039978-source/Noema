package dev.noema.linux

import kotlinx.coroutines.runBlocking
import com.jcraft.jsch.JSch
import com.jcraft.jsch.KeyPair
import dev.noema.skills.wire.parseWireJsonObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.apache.sshd.common.SshConstants
import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.digest.BuiltinDigests
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory
import org.apache.sshd.common.keyprovider.KeyPairProvider
import org.apache.sshd.server.Environment
import org.apache.sshd.server.ExitCallback
import org.apache.sshd.server.Signal
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.UserAuthNone
import org.apache.sshd.server.auth.UserAuthNoneFactory
import org.apache.sshd.server.auth.password.UserAuthPasswordFactory
import org.apache.sshd.server.auth.pubkey.UserAuthPublicKeyFactory
import org.apache.sshd.server.channel.ChannelSession
import org.apache.sshd.server.command.Command
import org.apache.sshd.server.session.ServerSession
import org.apache.sshd.sftp.server.SftpSubsystemFactory
import org.apache.sshd.sftp.server.SftpFileSystemAccessor
import org.apache.sshd.sftp.server.SftpSubsystemProxy
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.InputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.NavigableMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class SshTransportTest {
    @get:Rule val temporary = TemporaryFolder()
    private val connector = SshSessionConnector()

    @Test fun `probe verifies the signed key without starting user authentication`() = runBlocking {
        Peer(temporary.newFolder().toPath()).use { peer ->
            val probed = connector.probe(peer.endpoint)

            assertEquals("ecdsa-sha2-nistp256", probed.algorithm)
            assertEquals(peer.fingerprint, probed.fingerprint)
            assertEquals(0, peer.authAttempts.get())
        }
    }

    @Test fun `changed host key is rejected before any user authentication`() = runBlocking {
        Peer(temporary.newFolder().toPath()).use { peer ->
            val pin = connector.probe(peer.endpoint).fingerprint
            peer.rotateHostKey()
            val failure = expectFailure<LinuxTransportException> {
                password().use { connector.withGuest(peer.endpoint, pin, it) { error("unexpected connection") } }
            }

            assertEquals(LinuxTransportFailure.HostKeyChanged, failure.failure)
            assertFalse(failure.effectUnknown)
            assertEquals(0, peer.authAttempts.get())
        }
    }

    @Test fun `authenticates with a memory-only P256 private key and clears the credential buffer`() = runBlocking {
        val identity = KeyPair.genKeyPair(JSch(), KeyPair.ECDSA, 256)
        val publicDigest = MessageDigest.getInstance("SHA-256").digest(identity.publicKeyBlob)
        val fingerprint = "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(publicDigest)
        val privateKey = identity.forSSHAgent()
        identity.dispose()
        Peer(temporary.newFolder().toPath(), keyFingerprint = fingerprint).use { peer ->
            SshCredentials.PrivateKey(privateKey).use {
                val result = connector.withGuest(peer.endpoint, peer.fingerprint, it, expectedHostKeyAlgorithm = "ecdsa-sha2-nistp256") { guest ->
                    guest.exec("output", 5)
                }
                assertEquals(7, result.exitCode)
            }
        }
        assertTrue(privateKey.all { it == 0.toByte() })
    }

    @Test fun `a constrained host algorithm cannot fall back to a different offered algorithm`() = runBlocking {
        Peer(temporary.newFolder().toPath()).use { peer ->
            val failure = expectFailure<LinuxTransportException> {
                password().use {
                    connector.withGuest(peer.endpoint, peer.fingerprint, it, expectedHostKeyAlgorithm = "rsa-sha2-256") {
                        error("unexpected host algorithm")
                    }
                }
            }
            assertEquals(LinuxTransportFailure.Connection, failure.failure)
            assertEquals(0, peer.authAttempts.get())
        }
    }

    @Test fun `exec returns exit code and separately bounded output streams`() = runBlocking {
        Peer(temporary.newFolder().toPath()).use { peer ->
            val result = password().use {
                connector.withGuest(peer.endpoint, peer.fingerprint, it) { guest -> guest.exec("output", 5) }
            }

            assertEquals(7, result.exitCode)
            assertEquals(256 * 1024, result.stdout.size)
            assertTrue(result.stdoutTruncated)
            assertArrayEquals("separate diagnostic".encodeToByteArray(), result.stderr)
            assertFalse(result.stderrTruncated)
            assertTrue(peer.authAttempts.get() > 0)
        }
    }

    @Test fun `exec ending without an exit receipt keeps its effect unknown`() = runBlocking {
        Peer(temporary.newFolder().toPath()).use { peer ->
            val failure = password().use {
                connector.withGuest(peer.endpoint, peer.fingerprint, it) { guest ->
                    expectFailure<LinuxTransportException> { guest.exec("no-receipt", 5) }
                }
            }

            assertEquals(LinuxTransportFailure.MissingExitStatus, failure.failure)
            assertTrue(failure.effectUnknown)
        }
    }

    @Test fun `exec timeout attempts TERM and closes the channel`() = runBlocking {
        Peer(temporary.newFolder().toPath()).use { peer ->
            val failure = password().use {
                connector.withGuest(peer.endpoint, peer.fingerprint, it) { guest ->
                    expectFailure<LinuxTransportException> { guest.exec("wait", 1) }
                }
            }

            assertEquals(LinuxTransportFailure.Timeout, failure.failure)
            assertTrue(failure.effectUnknown)
            assertTrue(peer.terminated.await(2, TimeUnit.SECONDS))
            assertTrue(peer.destroyed.await(2, TimeUnit.SECONDS))
        }
    }

    @Test fun `SSH connection loss after dispatch has a distinct unknown effect`() = runBlocking {
        Peer(temporary.newFolder().toPath()).use { peer ->
            val failure = password().use {
                connector.withGuest(peer.endpoint, peer.fingerprint, it) { guest ->
                    expectFailure<LinuxTransportException> { guest.exec("connection-lost", 5) }
                }
            }

            assertEquals(LinuxTransportFailure.ConnectionLost, failure.failure)
            assertTrue(failure.effectUnknown)
        }
    }

    @Test fun `cancelling a running exec attempts TERM and closes the channel`() = runBlocking {
        Peer(temporary.newFolder().toPath()).use { peer ->
            val job = launch {
                password().use {
                    connector.withGuest(peer.endpoint, peer.fingerprint, it) { guest -> guest.exec("wait", 20) }
                }
            }
            assertTrue(withContext(Dispatchers.IO) { peer.commandReady.await(5, TimeUnit.SECONDS) })
            job.cancelAndJoin()
            assertTrue(peer.terminated.await(2, TimeUnit.SECONDS))
            assertTrue(peer.destroyed.await(2, TimeUnit.SECONDS))
        }
    }

    @Test fun `revoked credentials cannot open new channels on an existing session`() = runBlocking {
        Peer(temporary.newFolder().toPath()).use { peer ->
            var current = true
            SshCredentials.Password("fixture-password".encodeToByteArray(), isCurrent = { current }).use {
                connector.withGuest(peer.endpoint, peer.fingerprint, it) { guest ->
                    current = false
                    val failure = expectFailure<LinuxTransportException> { guest.exec("output", 5) }
                    assertEquals(LinuxTransportFailure.CredentialsRevoked, failure.failure)
                    assertFalse(failure.effectUnknown)
                }
            }
            assertEquals(0, peer.commands.get())
        }
    }

    @Test fun `sftp reads and writes only within the selected workspace and bounds file reads`() = runBlocking {
        val home = temporary.newFolder().toPath()
        Files.write(home.resolve("outside.txt"), "untouched".encodeToByteArray())
        Peer(home).use { peer ->
            password().use {
                connector.withGuest(peer.endpoint, peer.fingerprint, it) { guest ->
                    guest.withSftp("scope-1") { workspace ->
                        assertEquals("/.noema-workspace/scope-1", workspace.rootPath)
                        assertNull(workspace.stat(""))
                        assertFalse(Files.exists(home.resolve(".noema-workspace")))
                        workspace.mkdirs("nested")
                        workspace.put("nested/sample.txt", "data".encodeToByteArray())
                        assertEquals(4L, workspace.stat("nested/sample.txt")?.sizeBytes)
                        assertEquals(listOf("nested/sample.txt"), workspace.list("nested").map { it.path })
                        assertArrayEquals("data".encodeToByteArray(), workspace.read("nested/sample.txt", 4))
                        assertEquals(LinuxTransportFailure.LimitExceeded, expectFailure<LinuxTransportException> {
                            workspace.read("nested/sample.txt", 3)
                        }.failure)
                        for (path in listOf("../outside.txt", "/outside.txt", "nested/../../outside.txt", "nested/*.txt")) {
                            assertEquals(LinuxTransportFailure.InvalidWorkspacePath, expectFailure<LinuxTransportException> {
                                workspace.read(path, 64)
                            }.failure)
                        }
                        workspace.remove("nested/sample.txt")
                        assertNull(workspace.stat("nested/sample.txt"))
                    }
                }
            }
        }
        assertEquals("untouched", Files.readAllBytes(home.resolve("outside.txt")).decodeToString())
    }

    @Test fun `SFTP stops before following any reported symlink component`() = runBlocking {
        val home = temporary.newFolder().toPath()
        val subdirectory = Files.createDirectories(home.resolve(".noema-workspace").resolve("scope-1").resolve("redirect"))
        Files.write(subdirectory.resolve("secret.txt"), byteArrayOf(1, 2, 3))
        Peer(home, reportSymlink = true).use { peer ->
            password().use {
                connector.withGuest(peer.endpoint, peer.fingerprint, it) { guest ->
                    guest.withSftp("scope-1") { workspace ->
                        assertEquals(LinuxFileType.SymbolicLink, workspace.stat("redirect")?.type)
                        val read = expectFailure<LinuxTransportException> { workspace.read("redirect/secret.txt", 64) }
                        val write = expectFailure<LinuxTransportException> { workspace.put("redirect/changed.txt", byteArrayOf(0)) }
                        assertEquals(LinuxTransportFailure.InvalidWorkspacePath, read.failure)
                        assertEquals(LinuxTransportFailure.InvalidWorkspacePath, write.failure)
                        assertFalse(write.effectUnknown)
                    }
                }
            }
        }
        assertFalse(Files.exists(subdirectory.resolve("changed.txt")))
    }

    @Test fun `SFTP unlinks the final symlink and keeps its target`() = runBlocking {
        val home = temporary.newFolder().toPath()
        val directory = Files.createDirectories(home.resolve(".noema-workspace").resolve("scope-1"))
        val alias = directory.resolve("alias")
        val target = Files.write(home.resolve("keep.txt"), "retained".encodeToByteArray())
        val nativeLink = try {
            Files.createSymbolicLink(alias, directory.relativize(target))
            true
        } catch (failure: Exception) {
            if (failure !is IOException && failure !is UnsupportedOperationException) throw failure
            // A Windows developer token may lack symlink creation. The peer presents the wire link attribute.
            Files.createFile(alias)
            false
        }
        Peer(home, reportSymlink = !nativeLink).use { peer ->
            password().use {
                connector.withGuest(peer.endpoint, peer.fingerprint, it) { guest ->
                    guest.withSftp("scope-1") { workspace ->
                        assertEquals(LinuxFileType.SymbolicLink, workspace.stat("alias")?.type)
                        workspace.remove("alias")
                        assertNull(workspace.stat("alias"))
                    }
                }
            }
        }
        assertFalse(Files.exists(alias, NOFOLLOW_LINKS))
        assertEquals("retained", Files.readAllBytes(target).decodeToString())
    }

    @Test fun `MCP reads a live SSH stdout channel while stderr stays separate`() = runBlocking {
        Peer(temporary.newFolder().toPath()).use { peer ->
            password().use {
                connector.withGuest(peer.endpoint, peer.fingerprint, it) { guest ->
                    LinuxStdioMcpClient(guest.openStdio("mcp")).use { client ->
                        assertEquals(listOf("measure"), client.discover().tools.map { tool -> tool.name })
                        assertEquals("MCP startup diagnostic", client.stderrSnapshot().bytes.decodeToString())
                    }
                    assertEquals(7, guest.exec("output", 5).exitCode)
                }
            }
        }
    }

    private fun password() = SshCredentials.Password("fixture-password".encodeToByteArray())

    private class Peer(home: Path, keyFingerprint: String? = null, reportSymlink: Boolean = false) : AutoCloseable {
        val authAttempts = AtomicInteger()
        val commands = AtomicInteger()
        val commandReady = CountDownLatch(1)
        val terminated = CountDownLatch(1)
        val destroyed = CountDownLatch(1)
        private fun generateHostKey() = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()
        private val keyPair = generateHostKey()
        val fingerprint: String = KeyUtils.getFingerPrint(BuiltinDigests.sha256, keyPair.public)
        private val server = SshServer.setUpDefaultServer().apply {
            host = "127.0.0.1"
            port = 0
            keyPairProvider = KeyPairProvider.wrap(keyPair)
            userAuthFactories = listOf(object : UserAuthNoneFactory() {
                override fun createUserAuth(session: ServerSession): UserAuthNone {
                    authAttempts.incrementAndGet()
                    return super.createUserAuth(session)
                }
            }, UserAuthPasswordFactory.INSTANCE, UserAuthPublicKeyFactory.INSTANCE)
            passwordAuthenticator = org.apache.sshd.server.auth.password.PasswordAuthenticator { user, password, _ ->
                user == "fixture" && password == "fixture-password"
            }
            publickeyAuthenticator = org.apache.sshd.server.auth.pubkey.PublickeyAuthenticator { user, key, _ ->
                user == "fixture" && keyFingerprint == KeyUtils.getFingerPrint(BuiltinDigests.sha256, key)
            }
            fileSystemFactory = VirtualFileSystemFactory(home)
            subsystemFactories = listOf(SftpSubsystemFactory().apply {
                if (reportSymlink) setFileSystemAccessor(ReportedLink())
            })
            commandFactory = org.apache.sshd.server.command.CommandFactory { _, command ->
                commands.incrementAndGet()
                FixtureCommand(command, commandReady, terminated, destroyed)
            }
            start()
        }
        val endpoint = SshEndpoint("127.0.0.1", server.port, "fixture")

        fun rotateHostKey() { server.keyPairProvider = KeyPairProvider.wrap(generateHostKey()) }
        override fun close() = server.stop()
    }

    private class ReportedLink : SftpFileSystemAccessor {
        override fun resolveReportedFileAttributes(
            subsystem: SftpSubsystemProxy,
            path: Path,
            flags: Int,
            attributes: NavigableMap<String, Any>,
            vararg options: LinkOption,
        ): NavigableMap<String, Any> {
            if (path.fileName?.toString() in setOf("redirect", "alias")) {
                attributes["isSymbolicLink"] = true
                attributes["isDirectory"] = false
                attributes["isRegularFile"] = false
            }
            return attributes
        }
    }

    private class FixtureCommand(
        private val command: String,
        private val commandReady: CountDownLatch,
        private val terminated: CountDownLatch,
        private val destroyed: CountDownLatch,
    ) : Command {
        private lateinit var stdout: OutputStream
        private lateinit var stderr: OutputStream
        private lateinit var exit: ExitCallback
        private lateinit var stdin: InputStream

        override fun setInputStream(input: InputStream) { stdin = input }
        override fun setOutputStream(output: OutputStream) { stdout = output }
        override fun setErrorStream(error: OutputStream) { stderr = error }
        override fun setExitCallback(callback: ExitCallback) { exit = callback }

        override fun start(channel: ChannelSession, environment: Environment) {
            when (command) {
                "wait" -> {
                    environment.addSignalListener({ _, _ -> terminated.countDown() }, Signal.TERM)
                    Thread {
                        if (stdin.read() == -1) commandReady.countDown()
                    }.apply { isDaemon = true }.start()
                }
                "output" -> Thread {
                    stdout.write(ByteArray(256 * 1024 + 1) { 'A'.code.toByte() })
                    stderr.write("separate diagnostic".encodeToByteArray())
                    stdout.flush()
                    stderr.flush()
                    exit.onExit(7)
                }.start()
                "no-receipt" -> {
                    val message = channel.session.createBuffer(SshConstants.SSH_MSG_CHANNEL_CLOSE, Int.SIZE_BYTES)
                    message.putUInt(channel.recipient)
                    channel.session.writePacket(message)
                }
                "connection-lost" -> channel.session.ioSession.close(true)
                "mcp" -> Thread(::serveMcp).apply { isDaemon = true }.start()
                else -> error("Unexpected fixture command")
            }
        }

        private fun serveMcp() {
            stderr.write("MCP startup diagnostic".encodeToByteArray())
            stderr.flush()
            stdin.bufferedReader().useLines { lines ->
                for (line in lines) {
                    val request = parseWireJsonObject(line)
                    val result = when (request["method"].toString()) {
                        "\"initialize\"" -> """{"protocolVersion":"2025-11-25","capabilities":{"tools":{}},"serverInfo":{"name":"fixture","version":"1"}}"""
                        "\"tools/list\"" -> """{"tools":[{"name":"measure","inputSchema":{"type":"object"}}]}"""
                        else -> continue
                    }
                    stdout.write("""{"jsonrpc":"2.0","id":${request["id"]},"result":$result}""".plus('\n').encodeToByteArray())
                    stdout.flush()
                }
            }
        }

        override fun destroy(channel: ChannelSession) { destroyed.countDown() }
    }
}

internal inline fun <reified T : Throwable> expectFailure(block: () -> Unit): T {
    try {
        block()
    } catch (failure: Throwable) {
        if (failure is T) return failure
        throw failure
    }
    throw AssertionError("Expected ${T::class.simpleName}")
}
