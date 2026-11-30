package dev.noema.agent

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

class DeepSeekOcrClientTest {
    @Test fun onlyTheApprovedMultipartBytesReachTheOfficialHttpsOcrPath() = runBlocking {
        proxy().use { server ->
            server.enqueue(tunnel())
            server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody(
                "\n\n" + """{"id":"ocr-fixture","object":"ocr.result","created":1762790000,"purpose":"rich_layout_recognition","page_count":2,"pages":[{"index":0,"text":"<table><tr><td>账目</td></tr></table>","finish_reason":"stop"},{"index":1,"text":"后续","finish_reason":"length"}]}""",
            ))
            val input = "%PDF-1.7\nlocal fixture".encodeToByteArray()
            val upload = DeepSeekOcrUpload.prepare("application/pdf", input, DeepSeekOcrPurpose.RichLayout)
            input.fill(0)
            var approvedSha: String? = null

            val result = client(server).recognize(official, upload) { endpoint, bodyDigest ->
                assertEquals(URI("https://api.deepseek.com/v1/tools/ocr"), endpoint)
                approvedSha = bodyDigest
                true
            }

            assertEquals(DeepSeekOcrResult.Recognized(listOf(
                DeepSeekOcrPage(0, "<table><tr><td>账目</td></tr></table>", complete = true),
                DeepSeekOcrPage(1, "后续", complete = false),
            )), result)
            val connect = requireNotNull(server.takeRequest(2, TimeUnit.SECONDS))
            assertEquals("CONNECT", connect.method)
            assertNull(connect.getHeader("Authorization"))
            val request = requireNotNull(server.takeRequest(2, TimeUnit.SECONDS))
            assertEquals("POST", request.method)
            assertEquals("/v1/tools/ocr", request.path)
            assertEquals("Bearer test-token", request.getHeader("Authorization"))
            val contentType = requireNotNull(request.getHeader("Content-Type"))
            assertTrue(contentType.startsWith("multipart/form-data; boundary="))
            val boundary = contentType.substringAfter("boundary=")
            val bytes = request.body.readByteArray()
            val multipart = bytes.decodeToString()
            assertEquals(approvedSha, MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) })
            val parts = multipart.split("--$boundary").filter { it.startsWith("\r\nContent-Disposition") }
            assertEquals(2, parts.size)
            assertTrue(parts[0].contains("name=\"purpose\"") && parts[0].endsWith("\r\nrich_layout_recognition\r\n"))
            assertTrue(parts[1].contains("name=\"file\"; filename=\"input.pdf\"") &&
                parts[1].endsWith("\r\n%PDF-1.7\nlocal fixture\r\n"))
        }
    }

    @Test fun wrongProfileAndDeniedOrRevokedGrantOpenNoConnection() = runBlocking {
        proxy().use { server ->
            val image = DeepSeekOcrUpload.prepare("image/png", byteArrayOf(1), DeepSeekOcrPurpose.Text)
            val client = client(server)
            val relay = official.copy(endpoint = URI("https://relay.example/chat/completions"))
            assertEquals(DeepSeekOcrResult.Failed(DeepSeekOcrFailure.Destination), client.recognize(relay, image) { _, _ ->
                error("An alternate DeepSeek host must fail before egress evaluation")
            })
            assertEquals(DeepSeekOcrResult.Failed(DeepSeekOcrFailure.Denied), client.recognize(official, image) { _, _ -> false })
            var current = true
            val revoked = client(server, object : ModelCredentialProvider {
                override suspend fun keyFor(profile: ModelProfile) = "test-token"
                override suspend fun credentialFor(profile: ModelProfile) = ModelCredential("test-token") { current }
            })
            assertEquals(DeepSeekOcrResult.Failed(DeepSeekOcrFailure.Credential),
                revoked.recognize(official, image) { _, _ -> current = false; true })
            assertEquals(0, server.requestCount)
        }
    }

    @Test fun serverErrorAndAmbiguousPageOrderReturnSafeFailures() = runBlocking {
        proxy().use { server ->
            server.enqueue(tunnel())
            server.enqueue(MockResponse().setBody("""{"error":{"message":"test-token private-text"}}"""))
            server.enqueue(MockResponse().setBody(
                """{"id":"ocr-fixture","object":"ocr.result","created":1762790000,"purpose":"text_recognition","page_count":1,"pages":[{"index":1,"text":"private-text","finish_reason":"stop"}]}""",
            ))
            val image = DeepSeekOcrUpload.prepare("image/png", byteArrayOf(1), DeepSeekOcrPurpose.Text)
            val client = client(server)
            val failed = client.recognize(official, image) { _, _ -> true }
            assertEquals(DeepSeekOcrResult.Failed(DeepSeekOcrFailure.Provider, 200), failed)
            assertFalse(failed.toString().contains("private-text") || failed.toString().contains("test-token"))
            assertEquals(DeepSeekOcrResult.Failed(DeepSeekOcrFailure.Malformed, 200),
                client.recognize(official, image) { _, _ -> true })
        }
    }

    private val official = ModelProfile("deepseek", "v1", "deepseek-flash",
        URI("https://api.deepseek.com/chat/completions"), LlmProtocol.DeepSeekChat)
    private val certificate = HeldCertificate.Builder().addSubjectAlternativeName("api.deepseek.com").build()

    private fun proxy() = MockWebServer().apply {
        useHttps(HandshakeCertificates.Builder().heldCertificate(certificate).build().sslSocketFactory(), true)
        start(InetAddress.getByName("127.0.0.1"), 0)
    }

    private fun tunnel() = MockResponse().setResponseCode(200).setSocketPolicy(SocketPolicy.UPGRADE_TO_SSL_AT_END)

    private fun client(
        server: MockWebServer,
        credentials: ModelCredentialProvider = ModelCredentialProvider { "test-token" },
    ): DeepSeekOcrClient {
        val tls = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
        val network = OkHttpClient.Builder()
            .sslSocketFactory(tls.sslSocketFactory(), tls.trustManager)
            .proxySelector(object : ProxySelector() {
                override fun select(uri: URI) = listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", server.port)))
                override fun connectFailed(uri: URI, sa: SocketAddress, error: java.io.IOException) = Unit
            }).build()
        return DeepSeekOcrClient(credentials, ModelDestinationPolicy(), network)
    }
}
