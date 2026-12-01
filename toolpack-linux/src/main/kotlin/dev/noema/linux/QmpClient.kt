package dev.noema.linux

import android.net.LocalSocket
import android.net.LocalSocketAddress
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

internal class QmpClient private constructor(
    input: InputStream,
    private val output: OutputStream,
    private val closeTransport: () -> Unit,
) : Closeable {
    private val input = input.buffered()
    private var nextId = 0L
    private var closed = false

    @Synchronized
    fun execute(command: String, arguments: JsonObject = JsonObject(emptyMap())): JsonElement {
        if (closed) throw IOException("QMP connection is closed")
        val id = ++nextId
        val request = buildJsonObject {
            put("execute", command)
            if (arguments.isNotEmpty()) put("arguments", arguments)
            put("id", id)
        }
        val response = try {
            output.write("$request\r\n".toByteArray(Charsets.UTF_8))
            output.flush()
            readResponse(id)
        } catch (failure: IOException) {
            close()
            throw failure
        }
        if ("error" in response) {
            val info = response["error"] as? JsonObject
            val description = (info?.get("desc") as? JsonPrimitive)?.content?.take(160)
            throw QmpCommandException("QMP $command failed${description?.let { ": $it" }.orEmpty()}")
        }
        return response.getValue("return")
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        runCatching(closeTransport)
    }

    private fun readResponse(id: Long): JsonObject {
        repeat(MAX_MESSAGES) {
            val message = readMessage()
            if ("event" in message && "id" !in message) return@repeat
            if ((message["id"] as? JsonPrimitive)?.longOrNull != id ||
                ("return" in message) == ("error" in message)) {
                throw IOException("Invalid QMP command response")
            }
            return message
        }
        throw IOException("QMP response exceeded event limit")
    }

    private fun readMessage(): JsonObject {
        val line = ByteArrayOutputStream()
        repeat(MAX_LINE_BYTES) {
            when (val byte = input.read()) {
                -1 -> throw EOFException("QMP disconnected")
                '\n'.code -> return try {
                    Json.parseToJsonElement(line.toString(Charsets.UTF_8.name())) as? JsonObject
                        ?: throw IOException("QMP response must be an object")
                } catch (failure: IllegalArgumentException) {
                    throw IOException("Malformed QMP response", failure)
                }
                else -> line.write(byte)
            }
        }
        throw IOException("QMP response exceeded size limit")
    }

    companion object {
        private const val MAX_LINE_BYTES = 256 * 1024
        private const val MAX_MESSAGES = 128

        fun open(socketFile: File): QmpClient {
            val socket = LocalSocket()
            try {
                socket.connect(LocalSocketAddress(socketFile.path, LocalSocketAddress.Namespace.FILESYSTEM))
                socket.soTimeout = 4_000
                return connect(socket.inputStream, socket.outputStream, socket::close)
            } catch (failure: Throwable) {
                runCatching(socket::close)
                throw failure
            }
        }

        fun connect(
            input: InputStream,
            output: OutputStream,
            closeTransport: () -> Unit = { input.use { output.close() } },
        ): QmpClient {
            val client = QmpClient(input, output, closeTransport)
            try {
                val greeting = client.readMessage()["QMP"] as? JsonObject
                if (greeting?.get("version") !is JsonObject || greeting["capabilities"] !is JsonArray) {
                    throw IOException("Missing QMP greeting")
                }
                client.execute("qmp_capabilities")
                return client
            } catch (failure: Throwable) {
                client.close()
                throw failure
            }
        }
    }
}

internal class QmpCommandException(message: String) : IOException(message)

internal class QemuGuestNetwork(private val monitor: QmpClient) {
    fun startPausedGuest(): Int {
        setLink(false)
        val forwarding = monitor.execute("human-monitor-command", buildJsonObject {
            put("command-line", "info usernet")
        }) as? JsonPrimitive ?: throw IOException("QMP did not report SSH forwarding")
        val port = loopbackSshPort(forwarding.content)
        monitor.execute("cont")
        return port
    }

    suspend fun <T> withLease(
        approved: Boolean,
        updateLinkState: (Boolean) -> Unit,
        terminateGuest: (Throwable) -> Unit,
        action: suspend () -> T,
    ): T {
        if (!approved) return action()
        var actionFailure: Throwable? = null
        try {
            setLink(true)
            updateLinkState(true)
            return action()
        } catch (failure: Throwable) {
            actionFailure = failure
            throw failure
        } finally {
            withContext(NonCancellable) {
                try {
                    setLink(false)
                    updateLinkState(false)
                } catch (failure: Throwable) {
                    terminateGuest(failure)
                    if (actionFailure == null) throw failure
                    actionFailure.addSuppressed(failure)
                }
            }
        }
    }

    private fun setLink(up: Boolean) {
        monitor.execute("set_link", buildJsonObject {
            put("name", QemuCommandBuilder.NETWORK_NETDEV)
            put("up", up)
        })
    }

    private fun loopbackSshPort(table: String): Int {
        var context: String? = null
        var port: Int? = null
        for (rawLine in table.lineSequence()) {
            val line = rawLine.trim()
            HUB.matchEntire(line)?.let { context = it.groupValues[1] }
            if ("HOST_FORWARD" !in line) continue
            val found = FORWARD.matchEntire(line)?.groupValues?.get(1)?.toIntOrNull()
            if (context != "net0" || port != null || found == null || found !in 1024..65535) {
                throw IOException("Unsafe or unexpected Linux guest SSH forwarding")
            }
            port = found
        }
        return port ?: throw IOException("QMP did not report the loopback SSH forward")
    }

    companion object {
        private val HUB = Regex("Hub -?\\d+ \\(([^)]+)\\):")
        private val FORWARD = Regex("TCP\\[HOST_FORWARD]\\s+\\d+\\s+127\\.0\\.0\\.1\\s+(\\d+)\\s+10\\.0\\.2\\.15\\s+22\\s+\\d+\\s+\\d+")
    }
}
