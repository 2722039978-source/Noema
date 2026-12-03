package dev.noema.app

import dev.noema.agent.*
import dev.noema.skills.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.*
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.*
import java.util.concurrent.TimeUnit

class PdfOcrPagingIntegrationTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun pdfUploadRequiresApprovalAndSearchReopensTextBeyondTheOcrExcerpt() = runBlocking {
        val pdf = requireNotNull(javaClass.getResourceAsStream("/tool-workflows/source.pdf")).use { it.readBytes() }
        val owner = SessionScope.Persistent(TurnRef("chat", "turn", "run"))
        val files = ReopenedTestFiles(folder.root)
        val cert = HeldCertificate.Builder().addSubjectAlternativeName("api.deepseek.com").build()
        val tls = HandshakeCertificates.Builder().addTrustedCertificate(cert.certificate).build()
        MockWebServer().use { server ->
            server.useHttps(HandshakeCertificates.Builder().heldCertificate(cert).build().sslSocketFactory(), true)
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val network = OkHttpClient.Builder().sslSocketFactory(tls.sslSocketFactory(), tls.trustManager)
                .proxySelector(object : ProxySelector() {
                    override fun select(uri: URI) = listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", server.port)))
                    override fun connectFailed(uri: URI, sa: SocketAddress, error: java.io.IOException) = Unit
                }).build()
            val text = "readable ".repeat(450) + "FINAL 🌟"
            server.enqueue(MockResponse().setResponseCode(200).setSocketPolicy(SocketPolicy.UPGRADE_TO_SSL_AT_END))
            server.enqueue(MockResponse().setHeader("Content-Type", "application/json").setBody(
                """{"object":"ocr.result","purpose":"text_recognition","page_count":1,"pages":[{"index":0,"text":"$text","finish_reason":"stop"}]}"""))
            val profile = ModelProfile("ds", "rev", "deepseek-flash", URI("https://api.deepseek.com/chat/completions"), LlmProtocol.DeepSeekChat)
            val connection = ConversationModelConnection(ModelCapabilities(profile, 8192, 2048, true), ModelCredentialProvider { "test-only" },
                networkClient = network)
            val attachment = ModelAttachment("pdf-input", "application/pdf", setOf("user-input"))
            val labels = toolTestStrings()
            val vision = VisionOcrTurn(owner, connection, profile.endpoint, listOf(attachment), { scope, file ->
                pdf.takeIf { scope == owner && file == attachment }
            }, null, emptySet(), labels) { null }
            val tools = AppSkillRuntime().apply {
                installVisionOcr(labels) { ctx, bytes, _ -> files.write(ctx, "readback.txt", "text/plain", PreviewKind.Text, bytes) }
                installArtifactRead(toolTestStrings()) { id, turn -> files.open(id, turn) }
            }
            val disclosure = ModelDisclosureScope(owner, profile) { 0 }.apply { register("user-input", ModelDisclosure.AlreadyAuthorized) }
            val session = tools.session(owner, "vision.ocr artifact.read", disclosure, emptySet(), null, visionOcr = vision) { 0 }
            requireNotNull(session.systemMessage())
            val gates = LocalPermissionEngine(PermissionFactsProvider { vision.permissionFacts(it) ?: session.permissionFacts(it) })
            vision.bindPermissions(gates)
            val ocr = session.prepareFixtureCall(owner, "vision.ocr", "recognize", buildJsonObject {
                put("attachmentIndex", 1); put("purpose", "text_recognition")
            }) as ToolPreparation.Valid
            assertTrue(folder.root.listFiles()!!.isEmpty())
            assertEquals(0, server.requestCount)
            val result = gates.runApproved(ocr) as SkillResult.Success
            assertFalse(result.modelResult.facts.contains("FINAL"))
            assertEquals("CONNECT", server.takeRequest(2, TimeUnit.SECONDS)?.method)
            val upload = requireNotNull(server.takeRequest(2, TimeUnit.SECONDS))
            assertEquals("/v1/tools/ocr", upload.path)
            assertTrue(upload.body.readUtf8().contains("Noema OCR fixture"))
            val artifact = result.cards.single().payload as SkillUiPayload.DeliverableFile
            assertTrue(artifact.byteCount > 2200)
            suspend fun page(call: String, id: String) = session.prepareFixtureCall(owner, "artifact.read", call,
                buildJsonObject { put("artifactId", id); put("offset", 0); put("limit", 8); put("query", "FINAL") })
            assertTrue(page("wrong", "other-turn-file") is ToolPreparation.Invalid)
            val read = page("page", artifact.artifactId) as ToolPreparation.Valid
            val grant = (gates.evaluate(read.request) as PermissionDecision.Allow).grant
            assertTrue(gates.consumeTool(read.request, grant))
            val found = read.execute(grant) as SkillResult.Success
            assertTrue(found.modelResult.facts.endsWith("FINAL 🌟"))
            assertTrue(found.modelResult.facts.contains("nextOffset=null"))
        }
    }
}
