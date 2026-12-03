package dev.noema.app

import dev.noema.agent.*
import dev.noema.skills.SessionScope
import dev.noema.skills.TurnRef
import dev.noema.storage.QuickConversationExcerpt
import dev.noema.storage.QuickSourceRow
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.URI
import java.util.concurrent.TimeUnit

class QuickTextTest {
    @Test fun reviewedTextTravelsOnlyToTheChosenModelAndChangedSourcesCancelDispatch() = runBlocking {
        MockWebServer().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val endpoint = URI("http://127.0.0.1:${server.port}/v1/chat/completions")
            val profile = ModelProfile("fast", "v1", "fast-test", endpoint, LlmProtocol.OpenAiChat, allowLocalLoopback = true)
            val model = ConversationModelConnection(ModelCapabilities(profile, 8192, 2048, false),
                ModelCredentialProvider { "local-test" }, ModelDestinationPolicy(setOf(profile)))
            val excerpt = QuickConversationExcerpt(SessionScope.Persistent(TurnRef("chat", "turn", "run")), "old",
                listOf(QuickSourceRow("turn", "User", "reviewable input")), 5)
            var valid = true
            val request = prepareQuickText(model, excerpt, QuickTextKind.Title, { "fixture" }) { valid }
            assertEquals(0, server.requestCount)
            assertTrue(request.preview.contains("reviewable input"))
            valid = false
            assertTrue(runCatching { request.generate() }.isFailure)
            assertEquals(0, server.requestCount)
            valid = true
            val next = prepareQuickText(model, excerpt, QuickTextKind.Summary, { "fixture" }) { valid }
            server.enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
                "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"summary text\"},\"finish_reason\":null}]}\n\n" +
                "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n" +
                "data: [DONE]\n\n"))
            assertEquals("summary text", next.generate())
            val wire = requireNotNull(server.takeRequest(2, TimeUnit.SECONDS)).body.readUtf8()
            assertTrue(wire.contains("fast-test") && wire.contains("reviewable input"))
            assertFalse(wire.contains("tool_choice"))
            assertTrue(runCatching { next.generate() }.isFailure)
            assertEquals(1, server.requestCount)
        }
    }
}
