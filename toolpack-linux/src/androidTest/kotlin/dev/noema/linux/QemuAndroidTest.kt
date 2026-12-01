package dev.noema.linux

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.jcraft.jsch.JSch
import java.io.File
import java.nio.file.Files
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class QemuAndroidTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun qmpUsesTheFilesystemUnixSocket() {
        val directory = Files.createTempDirectory(context.cacheDir.toPath(), "qmp-").toFile()
        val socket = directory.resolve("qmp.sock")
        try {
            LocalSocket().use { bound ->
                bound.bind(LocalSocketAddress(socket.path, LocalSocketAddress.Namespace.FILESYSTEM))
                LocalServerSocket(bound.fileDescriptor).use { listener ->
                    val server = FutureTask {
                        listener.accept().use { client ->
                            val read = client.inputStream.bufferedReader(Charsets.UTF_8)
                            val write = client.outputStream.bufferedWriter(Charsets.UTF_8)
                            write.appendLine("""{"QMP":{"version":{},"capabilities":[]}}""")
                            write.flush()
                            for ((id, expected) in listOf(1 to "qmp_capabilities", 2 to "query-status")) {
                                val request = Json.parseToJsonElement(read.readLine()).jsonObject
                                assertEquals(expected, request.getValue("execute").jsonPrimitive.content)
                                assertEquals(id.toString(), request.getValue("id").jsonPrimitive.content)
                                write.appendLine("""{"return":{"running":false},"id":$id}""")
                                write.flush()
                            }
                        }
                    }
                    thread(isDaemon = true, block = server::run)
                    QmpClient.open(socket).use { client ->
                        assertEquals("false", client.execute("query-status").jsonObject.getValue("running").jsonPrimitive.content)
                    }
                    server.get(5, TimeUnit.SECONDS)
                }
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun closingTheAppPipeStopsTheOwnedProcess() {
        val engine = QemuNativeRuntime(File(context.applicationInfo.nativeLibraryDir), context.cacheDir)
        val process = engine.start(listOf("/system/bin/sleep", "30"), context.cacheDir, QemuSerialOutput())
        try {
            assertTrue("The process must be executing before the pipe closes", !process.waitFor(200, TimeUnit.MILLISECONDS))
            process.outputStream.close()
            assertTrue("EOF must stop the watched process", process.waitFor(5, TimeUnit.SECONDS))
        } finally {
            engine.terminate(process)
        }
    }

    @Test
    fun guestKeyCanSignThroughTheAndroidProvider() {
        for (preferEd25519 in listOf(true, false)) {
            QemuGuestIdentity.generate(preferEd25519).use { identity ->
                val client = JSch()
                try {
                    identity.credentials.install(client, client.getSession("root", "127.0.0.1", 55_555))
                    val key = client.identityRepository.identities.single()
                    assertEquals(identity.publicKey.substringBefore(' '), key.algName)
                    assertTrue(key.getSignature(byteArrayOf(1, 2, 3))?.isNotEmpty() == true)
                } finally {
                    client.removeAllIdentity()
                }
            }
        }
    }

    @Test
    fun retireExportUnlinksGuestSymlinksAndKeepsTheNextExportEmpty() {
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "exchange-").toFile()
        try {
            val exchange = QemuWorkspaceExchange(root.resolve("exports"))
            val previous = exchange.create()
            val privateFile = root.resolve("outside").apply { writeText("private") }
            Files.createSymbolicLink(previous.resolve("guest-link").toPath(), privateFile.toPath())
            val current = exchange.create()
            assertTrue(current.list().orEmpty().isEmpty())
            exchange.retire(previous)
            assertFalse(previous.exists())
            assertEquals("private", privateFile.readText())
            assertTrue(current.exists())
        } finally {
            root.deleteRecursively()
        }
    }
}
