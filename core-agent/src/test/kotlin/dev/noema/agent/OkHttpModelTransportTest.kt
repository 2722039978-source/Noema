package dev.noema.agent

import dev.noema.skills.SessionScope
import dev.noema.skills.TurnRef
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.SocketException
import java.net.URI
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLSocketFactory

private const val LOOPBACK_HOST = "127.0.0.1"

class OkHttpModelTransportTest {
    private val certificate = HeldCertificate.Builder()
        .commonName("Noema loopback fixture")
        .addSubjectAlternativeName(LOOPBACK_HOST)
        .addSubjectAlternativeName("api.openai.com")
        .addSubjectAlternativeName("api.deepseek.com")
        .addSubjectAlternativeName("generativelanguage.googleapis.com")
        .build()
    private val serverTls = HandshakeCertificates.Builder().heldCertificate(certificate).build()
    private val clientTls = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
    private val network = OkHttpClient.Builder()
        .sslSocketFactory(clientTls.sslSocketFactory(), clientTls.trustManager)
        .build()
    private val encoder = ModelRequestEncoder()

    @Test fun persistedHttpMessagesAreLocalizedOnlyWhenTheyMatchLocallyGeneratedDiagnostics() {
        val labels = ModelSetupLabels { key, args -> key.name + args.joinToString(prefix = "[", postfix = "]") }
        val insufficient = ModelHttpFailure(402, null, null, null, false, null, false).userMessage()
        assertEquals("Payment[] · HTTP 402", localizedModelHttpFailure(insufficient, labels))
        val missing = ModelHttpFailure(400, null, null, null, true, "saved-model", true).userMessage()
        assertEquals("NamedUnavailable[saved-model] · DeepSeekExample[] · HTTP 400", localizedModelHttpFailure(missing, labels))
        val unavailable = ModelHttpFailure(503, null, null, DefaultSetupLabels.text(SetupMessage.Overload), false, null, false)
        assertEquals("Overload[] · HTTP 503", localizedModelHttpFailure(unavailable.userMessage(), labels))
        assertEquals(null, localizedModelHttpFailure("server text: $insufficient", labels))
    }

    @Test fun approvedSnapshotSendsExactBodyAndStreamsPublicText() = runBlocking {
        server().use { server ->
            server.enqueue(sse(
                """{"type":"response.output_text.delta","delta":"你好"}""",
                """{"type":"response.completed","response":{"status":"completed","output":[]}}""",
            ))
            val input = draft(server.loopbackUrl("/v1/responses").toUri())
            val digest = encoder.bodyDigest(input)
            val gate = ModelEgressGate { snapshot, bodyHash ->
                snapshot.requiredSourceRefs == setOf("user-input") && bodyHash == digest
            }
            val events = client(input.profile, gate).stream(input.granted()).toList()
            assertEquals(
                listOf(LlmStreamEvent.TextDelta("你好"), LlmStreamEvent.Completed(emptyList())),
                events,
            )
            val request = server.takeRequest(2, TimeUnit.SECONDS)!!
            val body = request.body.readUtf8()
            assertEquals(digest, hashModelBody(body.toByteArray(Charsets.UTF_8)))
            val decoded = Json.parseToJsonElement(body).jsonObject
            assertEquals("false", decoded.getValue("store").jsonPrimitive.content)
            assertEquals("true", decoded.getValue("stream").jsonPrimitive.content)
            assertEquals("Bearer test-token", request.getHeader("Authorization"))
            assertNull(request.getHeader("Cookie"))
        }
    }

    @Test fun confirmedMultimodalRequestSendsOnlyTheApprovedBytesFromItsOwnScope() = runBlocking {
        server().use { server ->
            server.enqueue(sse("""{"type":"response.completed","response":{"status":"completed","output":[]}}"""))
            val draft = draft(server.loopbackUrl("/v1/responses").toUri())
            val profile = draft.profile
            val owner = draft.scope
            val image = ModelAttachment("artifact-owned-by-this-run", "image/png", setOf("photo-source"))
            val png = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aK9sAAAAASUVORK5CYII="
            val approvedBytes = Base64.getDecoder().decode(png)
            var bytes = approvedBytes
            val encoder = ModelRequestEncoder(ModelAttachmentReader { scope, attachment ->
                bytes.takeIf { scope == owner && attachment == image }
            })
            val disclosure = ModelDisclosureScope(owner, profile) { 0L }
            disclosure.register("user-input", ModelDisclosure.AlreadyAuthorized)
            disclosure.register("photo-source", ModelDisclosure.ConfirmForRequest)
            val permission = LocalPermissionEngine(disclosure)
            val destination = ModelDestinationPolicy(setOf(profile))
            val preparer = ModelTurnPreparer(ModelCapabilities(profile, 8192, 2048, supportsTools = false),
                encoder, destination, permission, "image-session", attachmentTokens = { _, _ -> 64L },
                revalidateSources = disclosure::revalidateSources)
            val input = ModelMessage.User("查看这张图", setOf("user-input"), listOf(image))
            val prompt = TurnPrompt(owner, 0, 1, ReasoningEffort(), listOf(input), null)
            val client = OkHttpLlmProviderClient(profile.protocol, encoder, permission,
                ModelCredentialProvider { "test-token" }, destination, network)

            val challenge = (preparer.prepare(prompt, null) as ModelPreparation.Ask).challenge
            val egress = challenge.request.subject as PermissionSubject.Egress
            assertEquals(listOf("photo-source", "user-input"), egress.orderedSourceRefs)
            assertEquals(ModelPreparation.Pause(PauseReason.MissingGrant), preparer.prepare(prompt, challenge.id))
            assertEquals(0, server.requestCount)
            assertTrue(permission.approveFromTrustedUi(challenge.id, owner, 0))
            val request = (preparer.prepare(prompt, challenge.id) as ModelPreparation.Ready).request
            val other = SessionScope.Persistent(TurnRef("other-conversation", "other-turn", "other-run"))
            assertEquals(LlmStreamEvent.Failed(StreamFailure.RequestEncoding), client.stream(request.copy(scope = other)).toList().single())
            bytes = byteArrayOf(1, 2, 3)
            assertEquals(LlmStreamEvent.Failed(StreamFailure.SourceValidation), client.stream(request).toList().single())
            assertEquals(0, server.requestCount)

            bytes = approvedBytes
            assertEquals(LlmStreamEvent.Completed(emptyList()), client.stream(request).toList().single())
            val received = requireNotNull(server.takeRequest(2, TimeUnit.SECONDS))
            val body = received.body.readByteArray()
            assertEquals(egress.bodyDigest, hashModelBody(body))
            val items = Json.parseToJsonElement(body.decodeToString()).jsonObject.getValue("input").jsonArray
            val content = items.last().jsonObject.getValue("content").jsonArray.map { it.jsonObject }
            assertEquals("查看这张图", content[0].getValue("text").jsonPrimitive.content)
            assertEquals("input_image", content[1].getValue("type").jsonPrimitive.content)
            assertEquals("data:image/png;base64,$png", content[1].getValue("image_url").jsonPrimitive.content)
            assertEquals(LlmStreamEvent.Failed(StreamFailure.SourceValidation), client.stream(request).toList().single())
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun deniedPolicyAndChangedBodyNeverOpenAConnection() = runBlocking {
        server().use { server ->
            val input = draft(server.loopbackUrl("/v1/responses").toUri())
            val request = input.granted()
            val client = client(input.profile, ModelEgressGate { _, _ -> false })
            assertTrue(client.stream(request).toList().single() is LlmStreamEvent.Failed)
            var policyCalls = 0
            val policy = ModelEgressGate { _, _ -> policyCalls++; true }
            val tampered = request.copy(messages = listOf(ModelMessage.User("changed", setOf("user-input"))))
            assertTrue(client(input.profile, policy).stream(tampered).toList().single() is LlmStreamEvent.Failed)
            assertEquals(0, policyCalls)
            assertEquals(0, server.requestCount)
        }
    }

    @Test fun ephemeralScopeCannotSendToApprovedCompatibleEndpoint() = runBlocking {
        server().use { server ->
            val input = draft(server.loopbackUrl("/v1/responses").toUri(), SessionScope.Ephemeral(turn))
            var checked = false
            val client = client(input.profile, ModelEgressGate { _, _ -> checked = true; true })
            assertTrue(client.stream(input.granted()).toList().single() is LlmStreamEvent.Failed)
            assertFalse(checked)
            assertEquals(0, server.requestCount)
        }
    }

    @Test fun redirectAndRetryAfterZeroNeverReplayAuthorizedRequest() = runBlocking {
        server().use { server ->
            server().use { redirect ->
                server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", redirect.loopbackUrl("/leak")))
                server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0"))
                server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "2"))
                val input = draft(server.loopbackUrl("/v1/responses").toUri())
                val client = client(input.profile, ModelEgressGate { _, _ -> true })
                assertTrue(client.stream(input.granted()).toList().single() is LlmStreamEvent.Failed)
                assertTrue(client.stream(input.granted()).toList().single() is LlmStreamEvent.Failed)
                val limited = client.stream(input.granted()).toList().single() as LlmStreamEvent.Failed
                assertEquals(StreamFailure.RateLimited, limited.reason)
                assertEquals(2000L, limited.retryAfterMs)
                assertEquals(429, limited.http?.statusCode)
                assertEquals(3, server.requestCount)
                assertEquals(0, redirect.requestCount)
            }
        }
    }

    @Test fun nonSuccessJsonExposesOnlyReviewedDiagnosticsAndNeverEchoesCredentialsOrBody() = runBlocking {
        server().use { server ->
            val input = draft(server.loopbackUrl("/v1/responses").toUri())
            val client = client(input.profile, ModelEgressGate { _, _ -> true })
            suspend fun fail(code: Int, body: String): LlmStreamEvent.Failed {
                server.enqueue(MockResponse().setResponseCode(code).setBody(body))
                return client.stream(input.granted()).toList().single() as LlmStreamEvent.Failed
            }
            val invalid = fail(400, """{"error":{"code":"model_not_found","type":"invalid_request_error","message":"The model does not exist. Bearer test-token. Body contains hello."}}""")
            val http = requireNotNull(invalid.http)
            assertEquals(400, http.statusCode)
            assertEquals("model_not_found", http.errorCode)
            assertEquals("invalid_request_error", http.errorType)
            assertTrue(invalid.userMessage().contains("模型 ID「model」不存在或不可用"))
            assertFalse(invalid.toString().contains("test-token"))
            assertFalse(invalid.toString().contains("hello"))
            val parameters = fail(400, """{"error":{"type":"invalid_request_error","message":"This response format is not supported by the model."}}""")
            assertTrue(parameters.userMessage().contains("请求参数不符合服务商要求（HTTP 400）"))
            for ((status, diagnosis) in listOf(401 to "API Key 无效", 403 to "API Key 无效",
                402 to "余额不足", 404 to "接口地址不正确", 429 to "请求过于频繁")) {
                val unknown = fail(status, """{"error":{"code":"test-token","type":"hello","message":"hello test-token"}}""")
                assertEquals(status, unknown.http?.statusCode)
                assertNull(unknown.http?.errorCode)
                assertNull(unknown.http?.errorType)
                assertTrue(unknown.userMessage().contains(diagnosis) && unknown.userMessage().contains("HTTP $status"))
            }
            val overloaded = fail(503, """{"error":{"type":"overloaded_error","message":"Service overloaded ${"x".repeat(600)}"}}""")
            assertTrue(overloaded.userMessage().contains("HTTP 503"))
            assertTrue(overloaded.userMessage().contains("负载过高"))
            assertTrue(overloaded.http?.summary.orEmpty().length <= 240)
            val nonJson = fail(500, "<h1>hello test-token</h1>" + "x".repeat(20_000))
            assertNull(nonJson.http?.errorCode)
            assertFalse(nonJson.userMessage().contains("hello"))
            assertTrue(nonJson.userMessage().contains("HTTP 500"))
        }
    }

    @Test fun setupProbeVerifiesTheModelUsingOnlyTheAuthenticatedCatalogRequest() = runBlocking {
        server().use { server ->
            val input = draft(server.loopbackUrl("/relay/v1/responses").toUri())
            val profile = input.profile
            val capability = ModelCapabilities(profile, 128_000, 16_384, supportsTools = true)
            val destination = ModelDestinationPolicy(setOf(profile))
            val credential = ModelCredential("test-token") { true }
            val setup = ModelSetupClient(network)
            assertTrue(setup.probe(capability, ModelDestinationPolicy(), credential) { true } is ModelProbeResult.Failed)
            assertTrue(setup.probe(capability, destination, credential) { false } is ModelProbeResult.Failed)
            var checks = 0
            assertTrue(setup.probe(capability, destination, credential) { ++checks == 1 } is ModelProbeResult.Failed)
            assertEquals(0, server.requestCount)

            server.enqueue(MockResponse().setBody("""{"object":"list","data":[{"id":"model","object":"model"}]}"""))
            val result = setup.probe(capability, destination, credential) { true } as ModelProbeResult.Connected
            assertTrue(result.elapsedMs >= 0)
            val request = requireNotNull(server.takeRequest(2, TimeUnit.SECONDS))
            assertEquals("GET", request.method)
            assertEquals("/relay/v1/models", request.path)
            assertEquals("Bearer test-token", request.getHeader("Authorization"))
            assertEquals(0L, request.bodySize)
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun unsupportedCompatibleCatalogFallsBackOnceWithAShortReasoningProbe() = runBlocking {
        server().use { server ->
            val profile = draft(server.loopbackUrl("/relay/v1/responses").toUri()).profile.copy(modelId = "gpt-5.4-mini")
            val capability = ModelCapabilities(profile, 128_000, 16_384, supportsTools = true,
                reasoning = ReasoningSupport.OpenAi(listOf("low", "medium", "high", "xhigh")))
            val destination = ModelDestinationPolicy(setOf(profile))
            val credential = ModelCredential("test-token") { true }

            server.enqueue(MockResponse().setResponseCode(405))
            server.enqueue(sse("""{"type":"response.completed","response":{"status":"completed","output":[]}}"""))
            assertTrue(ModelSetupClient(network).probe(capability, destination, credential) { true } is ModelProbeResult.Connected)
            val catalog = requireNotNull(server.takeRequest(2, TimeUnit.SECONDS))
            assertEquals("GET", catalog.method)
            assertEquals("/relay/v1/models", catalog.path)
            val request = requireNotNull(server.takeRequest(2, TimeUnit.SECONDS))
            assertEquals("POST", request.method)
            assertEquals("/relay/v1/responses", request.path)
            assertEquals("Bearer test-token", request.getHeader("Authorization"))
            val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
            assertEquals("true", body.getValue("stream").jsonPrimitive.content)
            assertEquals("512", body.getValue("max_output_tokens").jsonPrimitive.content)
            assertEquals("low", body.getValue("reasoning").jsonObject.getValue("effort").jsonPrimitive.content)
            assertEquals("Reply only with OK.", body.getValue("input").jsonArray.single().jsonObject.getValue("content").jsonPrimitive.content)
            assertFalse("tools" in body)
            assertEquals(2, server.requestCount)
        }
    }

    @Test fun customCatalogWithoutJsonSupportCanFallBackWithoutRetryingGeneration() = runBlocking {
        server().use { server ->
            val profile = draft(server.loopbackUrl("/relay/v1/chat/completions").toUri()).profile.copy(protocol = LlmProtocol.OpenAiChat)
            val capability = ModelCapabilities(profile, 128_000, 16_384, supportsTools = true)
            val destination = ModelDestinationPolicy(setOf(profile))
            val credential = ModelCredential("test-token") { true }
            val setup = ModelSetupClient(network)

            server.enqueue(MockResponse().setHeader("Content-Type", "text/html").setBody("<h1>Unknown route</h1>"))
            server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "0").setBody("test-token"))
            val result = setup.probe(capability, destination, credential) { true } as ModelProbeResult.Failed
            assertTrue(result.message.contains("HTTP 429"))
            assertFalse(result.message.contains("test-token"))
            val catalog = requireNotNull(server.takeRequest(2, TimeUnit.SECONDS))
            assertEquals("/relay/v1/models", catalog.path)
            val request = requireNotNull(server.takeRequest(2, TimeUnit.SECONDS))
            assertEquals("/relay/v1/chat/completions", request.path)
            val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
            assertEquals("128", body.getValue("max_tokens").jsonPrimitive.content)
            assertFalse("thinking" in body || "reasoning_effort" in body || "tools" in body)
            assertEquals(2, server.requestCount)
        }
    }

    @Test fun setupProbeDoesNotGenerateAfterAuthenticationOrModelCatalogFailures() = runBlocking {
        server().use { server ->
            val profile = draft(server.loopbackUrl("/v1/responses").toUri()).profile
            val capability = ModelCapabilities(profile, 128_000, 16_384, supportsTools = true)
            val destination = ModelDestinationPolicy(setOf(profile))
            val credential = ModelCredential("test-token") { true }
            val setup = ModelSetupClient(network)
            val cases = listOf(
                Triple(401, """{"error":{"code":"invalid_api_key","message":"test-token, echoed request"}}""", "HTTP 401"),
                Triple(404, """{"error":{"code":"model_not_found"}}""", "HTTP 404"),
                Triple(429, """{"error":{"code":"rate_limit_exceeded"}}""", "HTTP 429"),
                Triple(200, """{"object":"list","data":[{"id":"another-model","object":"model"}]}""", "模型 ID「model」"),
                Triple(200, """{"object":"list","data":[]}""", "模型 ID「model」"),
            )
            for ((status, payload, expected) in cases) {
                server.enqueue(MockResponse().setResponseCode(status).setBody(payload))
                val result = setup.probe(capability, destination, credential) { true } as ModelProbeResult.Failed
                assertTrue(result.message, result.message.contains(expected))
                assertFalse(result.message.contains("test-token") || result.message.contains("echoed request"))
                assertEquals("GET", requireNotNull(server.takeRequest(2, TimeUnit.SECONDS)).method)
            }
            assertEquals(cases.size, server.requestCount)
        }
    }

    @Test fun geminiCatalogFollowsEncodedTokensAndRejectsRepeatedPages() = runBlocking {
        val endpoint = URI("https://generativelanguage.googleapis.com/v1beta/models/model:streamGenerateContent?alt=sse")
        val profile = draft(endpoint).profile.copy(protocol = LlmProtocol.GeminiGenerateContent)
        for (cycle in listOf(false, true)) proxy(serverTls.sslSocketFactory()).use { proxy ->
            proxy.enqueue(tunnelAccepted())
            val first = """{"models":[{"name":"models/first"}],"nextPageToken":"p?&/"}"""
            proxy.enqueue(MockResponse().setBody(first))
            proxy.enqueue(MockResponse().setBody(if (cycle) first else """{"models":[{"name":"models/second"}]}"""))
            val setup = ModelSetupClient(network.newBuilder().proxySelector(selectorFor(proxy)).build())
            val result = setup.listModels(profile, ModelDestinationPolicy(), ModelCredential("test-token") { true }) { true }
            if (cycle) assertTrue(result is ModelListResult.Failed)
            else assertEquals(ModelListResult.Loaded(listOf("first", "second")), result)
            assertEquals("CONNECT", proxy.takeRequest().method)
            assertEquals("/v1beta/models", proxy.takeRequest().path)
            val second = proxy.takeRequest()
            assertEquals("p?&/", second.requestUrl!!.queryParameter("pageToken"))
            assertEquals("test-token", second.getHeader("x-goog-api-key"))
            assertEquals(3, proxy.requestCount)
        }
    }

    @Test fun anUnsupportedOfficialCatalogReportsTheStatusWithoutGenerating() = runBlocking {
        val endpoints = listOf(
            Triple("https://api.openai.com/v1/responses", LlmProtocol.OpenAiResponses, "/v1/models"),
            Triple("https://api.deepseek.com/chat/completions", LlmProtocol.DeepSeekChat, "/models"),
        )
        for ((endpoint, protocol, catalog) in endpoints) {
            proxy(serverTls.sslSocketFactory()).use { proxy ->
                proxy.enqueue(tunnelAccepted())
                proxy.enqueue(MockResponse().setResponseCode(404))
                val network = network.newBuilder().proxySelector(selectorFor(proxy)).build()
                val profile = draft(URI(endpoint)).profile.copy(protocol = protocol)
                val capability = ModelCapabilities(profile, 128_000, 16_384, supportsTools = true)
                val result = ModelSetupClient(network).probe(capability, ModelDestinationPolicy(),
                    ModelCredential("test-token") { true }) { true } as ModelProbeResult.Failed
                assertTrue(result.message.contains("HTTP 404"))
                val connect = requireNotNull(proxy.takeRequest(2, TimeUnit.SECONDS))
                assertEquals("CONNECT", connect.method)
                assertNull(connect.getHeader("Authorization"))
                val catalogRequest = requireNotNull(proxy.takeRequest(2, TimeUnit.SECONDS))
                assertEquals("GET", catalogRequest.method)
                assertEquals(catalog, catalogRequest.path)
                assertEquals("Bearer test-token", catalogRequest.getHeader("Authorization"))
                assertEquals(2, proxy.requestCount)
            }
        }
    }

    @Test fun revokedCredentialAfterTheCatalogRequestNeverReachesGeneration() = runBlocking {
        server().use { server ->
            val profile = draft(server.loopbackUrl("/v1/responses").toUri()).profile
            val capability = ModelCapabilities(profile, 128_000, 16_384, supportsTools = true)
            server.enqueue(MockResponse().setResponseCode(404))
            val credential = ModelCredential("test-token") { server.requestCount == 0 }
            val result = ModelSetupClient(network).probe(capability, ModelDestinationPolicy(setOf(profile)), credential) { true }
            assertTrue(result is ModelProbeResult.Failed)
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun catalogResponseCannotAuthorizeUseOfAConfigRevisionRevokedMidRequest() = runBlocking {
        for (reply in listOf(MockResponse().setResponseCode(404), MockResponse().setBody("""{"data":[{"id":"model"}]}"""))) {
            server().use { server ->
                val profile = draft(server.loopbackUrl("/v1/responses").toUri()).profile
                val capability = ModelCapabilities(profile, 128_000, 16_384, supportsTools = true)
                server.enqueue(reply)
                val result = ModelSetupClient(network).probe(capability, ModelDestinationPolicy(setOf(profile)),
                    ModelCredential("test-token") { true }) { server.requestCount == 0 }
                assertTrue(result is ModelProbeResult.Failed)
                assertEquals(1, server.requestCount)
            }
        }
    }

    @Test fun aRedactedAuthenticationCodeOnNotFoundCannotTriggerGeneration() = runBlocking {
        server().use { server ->
            val profile = draft(server.loopbackUrl("/v1/responses").toUri()).profile
            val capability = ModelCapabilities(profile, 128_000, 16_384, supportsTools = true)
            server.enqueue(MockResponse().setResponseCode(404).setBody("""{"error":{"code":"invalid_api_key"}}"""))
            val result = ModelSetupClient(network).probe(capability, ModelDestinationPolicy(setOf(profile)),
                ModelCredential("key") { true }) { true } as ModelProbeResult.Failed
            assertTrue(result.message.contains("HTTP 404"))
            assertFalse(result.message.contains("invalid_api_key"))
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun aCatalog503WithRetryAfterZeroIsReportedWithoutReplayingTheGet() = runBlocking {
        server().use { server ->
            val profile = draft(server.loopbackUrl("/v1/responses").toUri()).profile
            val capability = ModelCapabilities(profile, 128_000, 16_384, supportsTools = true)
            val setup = ModelSetupClient(network)
            server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0"))
            server.enqueue(MockResponse().setBody("""{"data":[{"id":"model"}]}"""))

            val result = setup.probe(capability, ModelDestinationPolicy(setOf(profile)), ModelCredential("test-token") { true }) { true }
            assertTrue(result is ModelProbeResult.Failed)
            assertTrue((result as ModelProbeResult.Failed).message.contains("HTTP 503"))
            assertEquals("GET", requireNotNull(server.takeRequest(2, TimeUnit.SECONDS)).method)
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun catalogChecksTheVersionAgainAtTheNetworkBoundaryBeforeSendingHeaders() = runBlocking {
        server().use { server ->
            val profile = draft(server.loopbackUrl("/v1/responses").toUri()).profile
            val capability = ModelCapabilities(profile, 128_000, 16_384, supportsTools = true)
            val checks = AtomicInteger()
            server.enqueue(MockResponse().setBody("""{"data":[{"id":"model"}]}"""))
            val result = ModelSetupClient(network).probe(capability, ModelDestinationPolicy(setOf(profile)),
                ModelCredential("test-token") { true }) { checks.incrementAndGet() < 3 }
            assertTrue(result is ModelProbeResult.Failed)
            assertEquals(0, server.requestCount)
        }
    }

    @Test fun setupSurfacesTheNetworkExceptionTypeWithoutEchoingExceptionText() = runBlocking {
        val profile = draft(URI("https://relay.example/v1/responses")).profile
        val network = network.newBuilder().proxySelector(object : ProxySelector() {
            override fun select(uri: URI): List<Proxy> = throw java.net.UnknownHostException("relay.example test-token")
            override fun connectFailed(uri: URI, sa: SocketAddress, ioe: IOException) = Unit
        }).build()
        val result = ModelSetupClient(network).listModels(profile, ModelDestinationPolicy(setOf(profile)),
            ModelCredential("test-token") { true }) { true } as ModelListResult.Failed
        assertTrue(result.message.contains("UnknownHostException"))
        assertTrue(result.message.contains("域名"))
        assertFalse(result.message.contains("test-token"))
    }

    @Test fun cancellingTheSetupProbeClosesItsCatalogCallWithoutReturningAFailure() = runBlocking {
        server().use { server ->
            val profile = draft(server.loopbackUrl("/v1/responses").toUri()).profile
            val capability = ModelCapabilities(profile, 128_000, 16_384, supportsTools = true)
            val setup = ModelSetupClient(network)
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            var result: ModelProbeResult? = null
            val probe = launch {
                result = setup.probe(capability, ModelDestinationPolicy(setOf(profile)), ModelCredential("test-token") { true }) { true }
            }
            val request = withContext(Dispatchers.IO) { server.takeRequest(2, TimeUnit.SECONDS) }
            probe.cancelAndJoin()
            assertEquals("GET", requireNotNull(request).method)
            assertEquals(1, server.requestCount)
            assertNull(result)
        }
    }

    @Test fun setupListsModelIdsOnTheSameApprovedOriginWithoutRedirectingTheKey() = runBlocking {
        server().use { server ->
            server().use { redirect ->
                val profile = draft(server.loopbackUrl("/relay/v1/responses").toUri()).profile
                val destination = ModelDestinationPolicy(setOf(profile))
                val credential = ModelCredential("test-token") { true }
                val setup = ModelSetupClient(network)
                assertTrue(setup.listModels(profile, destination, ModelCredential("test-token") { false }) { true } is ModelListResult.Failed)
                assertTrue(setup.listModels(profile.copy(revision = "changed"), destination, credential) { true } is ModelListResult.Failed)
                assertEquals(0, server.requestCount)

                server.enqueue(MockResponse().setBody("""{"data":[{"id":"vendor/model"},{"id":"model-a"},{"id":"test-token"},{"id":"model-a"},{"id":"\u202eunsafe"}]}"""))
                val models = setup.listModels(profile, destination, credential) { true } as ModelListResult.Loaded
                assertEquals(listOf("vendor/model", "model-a"), models.modelIds)
                val request = requireNotNull(server.takeRequest(2, TimeUnit.SECONDS))
                assertEquals("GET", request.method)
                assertEquals("/relay/v1/models", request.path)
                assertEquals("Bearer test-token", request.getHeader("Authorization"))

                server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", redirect.loopbackUrl("/leak")))
                val denied = setup.listModels(profile, destination, credential) { true } as ModelListResult.Failed
                assertTrue(denied.message.contains("HTTP 302"))
                assertEquals(0, redirect.requestCount)
            }
        }
    }

    @Test fun systemProxyReceivesOnlyTheConnectRequestBeforeEndToEndTls() = runBlocking {
        server().use { direct ->
            proxy(serverTls.sslSocketFactory()).use { proxy ->
                proxy.enqueue(tunnelAccepted())
                proxy.enqueue(sse("""{"type":"response.completed","response":{"status":"completed","output":[]}}"""))
                val input = draft(direct.loopbackUrl("/v1/responses").toUri())
                val selector = selectorFor(proxy)
                val client = client(input.profile, ModelEgressGate { _, _ -> true }, network.newBuilder().proxySelector(selector).build())
                assertEquals(LlmStreamEvent.Completed(emptyList()), client.stream(input.granted()).toList().single())
                val tunnel = requireNotNull(proxy.takeRequest(2, TimeUnit.SECONDS))
                assertEquals("CONNECT", tunnel.method)
                assertNull(tunnel.getHeader("Authorization"))
                assertNull(tunnel.getHeader("Proxy-Authorization"))
                assertNull(tunnel.getHeader("Cookie"))
                assertEquals(0L, tunnel.bodySize)
                val request = requireNotNull(proxy.takeRequest(2, TimeUnit.SECONDS))
                assertEquals("POST", request.method)
                assertEquals("Bearer test-token", request.getHeader("Authorization"))
                assertNull(request.getHeader("Proxy-Authorization"))
                assertEquals(0, direct.requestCount)
            }
        }
    }

    @Test fun proxyAuthenticationErrorsDoNotReplayViaSystemOfferedDirectRoute() = runBlocking {
        server().use { direct ->
            authenticationProxy().use { proxy ->
                repeat(2) { proxy.enqueue(MockResponse().setResponseCode(407).setHeader("Proxy-Authenticate", "Basic realm=proxy")) }
                val input = draft(direct.loopbackUrl("/v1/responses").toUri())
                val oldSelector = ProxySelector.getDefault()
                try {
                    ProxySelector.setDefault(selectorFor(proxy))
                    val client = OkHttpLlmProviderClient(input.profile.protocol, encoder, ModelEgressGate { _, _ -> true },
                        ModelCredentialProvider { "test-token" }, ModelDestinationPolicy(setOf(input.profile)))
                    repeat(2) {
                        assertEquals(LlmStreamEvent.Failed(StreamFailure.ProxyAuthentication), client.stream(input.granted()).toList().single())
                        val tunnel = requireNotNull(proxy.takeRequest(2, TimeUnit.SECONDS))
                        assertEquals("CONNECT", tunnel.method)
                        assertNull(tunnel.getHeader("Authorization"))
                        assertNull(tunnel.getHeader("Proxy-Authorization"))
                    }
                } finally {
                    ProxySelector.setDefault(oldSelector)
                }
                assertEquals(2, proxy.requestCount)
                assertEquals(0, direct.requestCount)
            }
        }
    }

    @Test fun proxiedTlsChecksTheDestinationHostnameAndNeverAttemptsDirectOnFailure() = runBlocking {
        val wrongHost = HeldCertificate.Builder().commonName("incorrect.example").addSubjectAlternativeName("incorrect.example").build()
        val proxyTls = HandshakeCertificates.Builder().heldCertificate(wrongHost).build()
        val trust = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate)
            .addTrustedCertificate(wrongHost.certificate).build()
        server().use { direct ->
            proxy(proxyTls.sslSocketFactory()).use { proxy ->
                proxy.enqueue(tunnelAccepted())
                val input = draft(direct.loopbackUrl("/v1/responses").toUri())
                val proxied = network.newBuilder().proxySelector(selectorFor(proxy))
                    .sslSocketFactory(trust.sslSocketFactory(), trust.trustManager).build()
                val client = client(input.profile, ModelEgressGate { _, _ -> true }, proxied)
                assertEquals(LlmStreamEvent.Failed(StreamFailure.Tls), client.stream(input.granted()).toList().single())
                val tunnel = requireNotNull(proxy.takeRequest(2, TimeUnit.SECONDS))
                assertEquals("CONNECT", tunnel.method)
                assertNull(tunnel.getHeader("Authorization"))
                assertEquals(1, proxy.requestCount)
                assertEquals(0, direct.requestCount)
            }
        }
    }

    @Test fun systemRouteChangesDoNotReuseAnOldDirectConnection() = runBlocking {
        server().use { direct ->
            authenticationProxy().use { proxy ->
                direct.enqueue(sse("""{"type":"response.completed","response":{"status":"completed","output":[]}}"""))
                proxy.enqueue(MockResponse().setResponseCode(407).setHeader("Proxy-Authenticate", "Basic realm=proxy"))
                val input = draft(direct.loopbackUrl("/v1/responses").toUri())
                var useProxy = false
                val selector = object : ProxySelector() {
                    override fun select(uri: URI): List<Proxy> = if (useProxy) selectorFor(proxy).select(uri) else listOf(Proxy.NO_PROXY)
                    override fun connectFailed(uri: URI, sa: SocketAddress, ioe: IOException) = Unit
                }
                val client = client(input.profile, ModelEgressGate { _, _ -> true }, network.newBuilder().proxySelector(selector).build())
                assertEquals(LlmStreamEvent.Completed(emptyList()), client.stream(input.granted()).toList().single())
                useProxy = true
                assertEquals(LlmStreamEvent.Failed(StreamFailure.ProxyAuthentication), client.stream(input.granted()).toList().single())
                assertEquals(1, direct.requestCount)
                assertEquals(1, proxy.requestCount)
            }
        }
    }

    @Test fun identifiesPlatformSocksAuthenticationWithoutMislabelingGenericIoErrors() {
        assertEquals(HttpsConnectionFailure.ProxyAuthentication, SocketException("SOCKS : No acceptable methods").httpsConnectionFailure())
        assertEquals(HttpsConnectionFailure.ProxyAuthentication, SocketException("SOCKS : authentication failed").httpsConnectionFailure())
        assertNull(IOException("Connection reset").httpsConnectionFailure())
    }

    @Test fun cancelsPendingResponseWithoutPublishingNetworkFailure() = runBlocking {
        server().use { server ->
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val input = draft(server.loopbackUrl("/v1/responses").toUri())
            val observed = mutableListOf<LlmStreamEvent>()
            val job = launch {
                client(input.profile, ModelEgressGate { _, _ -> true }).stream(input.granted()).toList(observed)
            }
            assertNotNull(withContext(Dispatchers.IO) { server.takeRequest(3, TimeUnit.SECONDS) })
            withTimeout(3000) { job.cancelAndJoin() }
            assertTrue(observed.isEmpty())
        }
    }

    @Test fun destinationPolicyRejectsImitationsAndRequiresExactCompatibleProfile() {
        val deepSeek = ModelProfile("deep", "1", "model", URI("https://api.deepseek.com/chat/completions"), LlmProtocol.DeepSeekChat)
        val anthropic = ModelProfile("claude", "1", "model", URI("https://api.anthropic.com/v1/messages"), LlmProtocol.AnthropicMessages)
        val lookalike = deepSeek.copy(endpoint = URI("https://api.deepseek.com.bad.example/chat/completions"))
        val compat = draft(URI("https://compat.example/api/v1/responses")).profile
        val policy = ModelDestinationPolicy(setOf(compat, lookalike))
        assertTrue(policy.allows(deepSeek))
        assertTrue(policy.allows(anthropic))
        assertTrue(policy.allows(compat))
        assertTrue(policy.allowsOfficial(deepSeek))
        assertFalse(policy.allowsOfficial(compat))
        assertFalse(policy.allows(lookalike))
        assertFalse(policy.allows(compat.copy(revision = "2")))
        assertFalse(policy.allows(deepSeek.copy(endpoint = URI("https://api.deepseek.com:8443/chat/completions"))))
        assertFalse(policy.allows(anthropic.copy(endpoint = URI("https://api.anthropic.com/v1/messages?path=/other"))))
    }

    private fun client(profile: ModelProfile, gate: ModelEgressGate, baseClient: OkHttpClient = network) = OkHttpLlmProviderClient(
        profile.protocol, encoder, gate, ModelCredentialProvider { "test-token" },
        ModelDestinationPolicy(setOf(profile)),
        baseClient,
    )

    private fun ModelRequestDraft.granted(): LlmRequest = withGrant(
        EgressGrantRef("test-grant", requestId, profile.endpoint, requiredSourceRefs, encoder.bodyDigest(this)),
    )

    // MockWebServer.url() resolves the canonical hostname, which can differ from the certificate SAN.
    private fun MockWebServer.loopbackUrl(path: String): HttpUrl = HttpUrl.Builder()
        .scheme("https")
        .host(LOOPBACK_HOST)
        .port(port)
        .encodedPath(path)
        .build()

    private fun server(): MockWebServer = MockWebServer().apply {
        useHttps(serverTls.sslSocketFactory(), false)
        start(InetAddress.getByName(LOOPBACK_HOST), 0)
    }

    private fun proxy(tls: SSLSocketFactory): MockWebServer = MockWebServer().apply {
        useHttps(tls, tunnelProxy = true)
        start(InetAddress.getByName(LOOPBACK_HOST), 0)
    }

    private fun authenticationProxy(): MockWebServer = MockWebServer().apply {
        start(InetAddress.getByName(LOOPBACK_HOST), 0)
    }

    private fun tunnelAccepted() = MockResponse().setResponseCode(200).setSocketPolicy(SocketPolicy.UPGRADE_TO_SSL_AT_END)

    private fun selectorFor(proxy: MockWebServer): ProxySelector = object : ProxySelector() {
        override fun select(uri: URI): List<Proxy> = listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress(LOOPBACK_HOST, proxy.port)), Proxy.NO_PROXY)
        override fun connectFailed(uri: URI, sa: SocketAddress, ioe: IOException) = Unit
    }

    private fun sse(vararg frames: String) = MockResponse().setHeader("Content-Type", "text/event-stream")
        .setBody(frames.joinToString("\n\n", postfix = "\n\n") { "data: ${it}" })
        .throttleBody(7, 1, TimeUnit.MILLISECONDS)

    private val turn = TurnRef("conversation", "turn", "run")

    private fun draft(uri: URI, scope: SessionScope = SessionScope.Persistent(turn)) = ModelRequestDraft(
        "request", scope,
        ModelProfile("profile", "1", "model", uri, LlmProtocol.OpenAiResponses),
        ReasoningEffort(), EffectiveReasoning.EndpointDefault, 4096,
        listOf(ModelMessage.User("hello", setOf("user-input"))), emptyList(), "protocol-session",
    )
}
