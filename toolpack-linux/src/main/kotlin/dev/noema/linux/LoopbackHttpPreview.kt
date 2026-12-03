package dev.noema.linux

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URI
import java.net.Socket
import java.util.Locale

internal data class PreviewPage(val mime: String, val bytes: ByteArray)

private fun InputStream.asciiLine(limit: Int): String {
    val output = ByteArrayOutputStream()
    while (output.size() <= limit) {
        val value = read()
        if (value == 10) return output.toString(Charsets.US_ASCII.name()).removeSuffix("\r")
        require(value == 13 || value in 32..126)
        output.write(value)
    }
    throw IllegalArgumentException("Preview header is too large")
}

internal fun previewRequest(input: InputStream, localPort: Int, token: String): String {
    val origin = "127.0.0.1:" + localPort
    val parts = input.asciiLine(2048).split(" ")
    require(parts.size == 3 && parts[0] in setOf("GET", "HEAD") && parts[2] == "HTTP/1.1")
    val path = parts[1]
    require(path.startsWith("/") && !path.startsWith("//") && '\\' !in path && '#' !in path)
    val prefix = "/$token/"
    require(path.startsWith(prefix))
    val target = "/" + path.removePrefix(prefix)
    val decodedPath = URI(target).path
    require(!target.startsWith("//") && decodedPath != null && !decodedPath.startsWith("//") &&
        decodedPath.split('/').none { it == ".." || it == "." } &&
        decodedPath.none { it == '\\' || it == '%' || it.isISOControl() })
    val headers = mutableMapOf<String, String>()
    var bytes = 0
    while (true) {
        val line = input.asciiLine(2048)
        if (line.isEmpty()) break
        bytes += line.length + 2
        require(bytes <= 8192 && headers.size < 48 && line.indexOf(':') > 0)
        val key = line.substringBefore(':').lowercase(Locale.ROOT)
        require(key.matches(Regex("[a-z0-9-]+")) && headers.put(key, line.substringAfter(':').trim()) == null)
    }
    require(headers["host"] == origin && (headers["origin"] ?: "http://" + origin) == "http://" + origin)
    require(headers["sec-fetch-site"] in setOf(null, "none", "same-origin") && headers["upgrade"] == null && headers["transfer-encoding"] == null)
    require((headers["content-length"] ?: "0") == "0")
    return parts[0] + " " + target
}

internal fun readPreviewPage(input: InputStream): PreviewPage {
    val parts = input.asciiLine(128).split(" ")
    require(parts.size == 2 && parts[0] in previewTypes)
    val length = requireNotNull(parts[1].toIntOrNull())
    require(length in 0..2 * 1024 * 1024)
    return PreviewPage(parts[0], ByteArray(length).also { DataInputStream(input).readFully(it) })
}

private val previewTypes = setOf("text/html", "text/plain", "text/css", "text/javascript", "application/javascript",
    "application/json", "image/png", "image/jpeg", "image/webp", "image/gif", "image/x-icon", "font/woff", "font/woff2")

/** One local listener per visible, approved console. Requests are serialized and bounded on both sides. */
internal class LoopbackHttpPreview(
    scope: CoroutineScope,
    private val fetch: suspend (String) -> PreviewPage,
) : AutoCloseable {
    private val listener = ServerSocket().apply {
        try { bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 4) }
        catch (failure: Exception) { close(); throw failure }
    }
    val port: Int = listener.localPort
    private val token = java.util.UUID.randomUUID().toString()
    val url = "http://127.0.0.1:$port/$token/"
    private val requests = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
    private val oneRequest = Mutex()
    init {
        requests.launch(Dispatchers.IO) {
            while (!listener.isClosed) {
                val client = try { interruptibleSsh(listener::close) { listener.accept() } }
                    catch (failure: CancellationException) { throw failure }
                    catch (_: Exception) { break }
                client.use {
                    try {
                        withTimeoutOrNull(12_000L) { serve(it) }
                    } catch (failure: CancellationException) { throw failure }
                    catch (_: Exception) {
                        runCatching { it.getOutputStream().write("HTTP/1.1 403 Forbidden\r\nConnection: close\r\nContent-Length: 0\r\n\r\n".toByteArray()) }
                    }
                }
            }
        }
    }

    private suspend fun serve(client: Socket) {
        client.soTimeout = 4000
        val request = interruptibleSsh(client::close) { previewRequest(client.getInputStream().buffered(), port, token) }
        val page = oneRequest.withLock { fetch(request) }
        interruptibleSsh(client::close) {
            val headers = "HTTP/1.1 200 OK\r\nContent-Type: " + page.mime + "\r\nContent-Length: " + page.bytes.size +
                "\r\nConnection: close\r\nCache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\n" +
                "Referrer-Policy: no-referrer\r\nContent-Security-Policy: default-src 'self'; script-src 'self'; " +
                "style-src 'self'; object-src 'none'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'\r\n\r\n"
            client.getOutputStream().apply { write(headers.toByteArray()); write(page.bytes); flush() }
        }
    }

    suspend fun readRootText(): LinuxPreviewText? {
        check(!listener.isClosed)
        val page = requests.async { withTimeoutOrNull(12_000L) { oneRequest.withLock { fetch("GET /") } } }.await() ?: return null
        if (page.mime !in setOf("text/html", "text/plain", "application/json")) return null
        return LinuxPreviewText(page.mime, page.bytes.decodeToString(0, minOf(page.bytes.size, 65_536)))
    }

    override fun close() {
        listener.close()
        requests.cancel()
    }
}
