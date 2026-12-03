package dev.noema.linux

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.net.Socket

class LoopbackHttpPreviewTest {
    @Test fun guestOnlyReceivesReadMethodAndPath() {
        val request = "GET /cap/image?q=one HTTP/1.1\r\nHost: 127.0.0.1:5000\r\nCookie: secret\r\nAuthorization: Bearer x\r\n\r\n"
        assertEquals("GET /image?q=one", previewRequest(request.byteInputStream(), 5000, "cap"))
        for (bad in listOf(
            request.replace("GET ", "POST "), request.replace("Host: 127.0.0.1", "Host: example.com"),
            request.replace("/image", "//other"), request.replace("cap/", ""), request.replace("/image", "/../image"),
            request.replace("/image", "/%2e%2e/image"), request.replace("Cookie: secret", "Sec-Fetch-Site: same-site"), request.replace("Cookie:", "Upgrade:"),
            request.replace("Cookie: secret", "Sec-Fetch-Site: cross-site"),
            request.replace("Cookie: secret", "Origin: https://example.com"),
        )) assertTrue(runCatching { previewRequest(bad.byteInputStream(), 5000, "cap") }.isFailure)
    }

    @Test fun foreignOversizedAndIncompleteGuestFramesAreRejected() {
        for (frame in listOf("text/html 2097153\n", "message/http 0\n", "image/svg+xml 0\n", "text/html -1\n", "text/plain 3\nx")) {
            assertTrue(runCatching { readPreviewPage(frame.byteInputStream()) }.isFailure)
        }
    }

    @Test fun listenerClosesWhenTheConsoleEnds() = runBlocking {
        val server = LoopbackHttpPreview(this) { request ->
            check(request == "GET /page")
            PreviewPage("text/plain", "page".toByteArray())
        }
        val port = server.port
        server.use {
            Socket("127.0.0.1", port).use { client ->
                client.soTimeout = 4000
                client.getOutputStream().write(("GET " + java.net.URI(server.url).path + "page HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\n\r\n").toByteArray())
                val response = client.getInputStream().bufferedReader().readText()
                assertTrue(response.startsWith("HTTP/1.1 200 OK"))
                assertTrue(response.endsWith("\r\n\r\npage"))
            }
        }
        assertTrue(runCatching { Socket("127.0.0.1", port).use { } }.isFailure)
    }
}
