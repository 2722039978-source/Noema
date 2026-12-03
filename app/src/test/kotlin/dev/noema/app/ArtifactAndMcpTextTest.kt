package dev.noema.app

import dev.noema.mcp.*
import dev.noema.skills.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ArtifactAndMcpTextTest {
    @Test fun pagesRespectUnicodeEndOfFileAndSearchOffsets() {
        assertEquals(ArtifactPage(1, 3, "🌟b"), artifactPage("a🌟b文", 1, 2, null))
        assertEquals(ArtifactPage(3, null, "文"), artifactPage("a🌟b文", 1, 40, "文"))
        assertEquals(ArtifactPage(4, null, ""), artifactPage("a🌟b文", 4, 1, null))
        assertNull(artifactPage("a", 2, 1, null))
        assertNull(artifactPage("a", 0, 4001, null))
    }

    @Test fun remoteArtifactLabelsFollowTheChosenLocaleAndPreserveTheRemoteText() = runBlocking {
        val scope = SessionScope.Persistent(TurnRef("owner", "turn", "run"))
        val context = ToolExecutionContext(scope, "call", SkillKey("mcp.test", "1", "0".repeat(64)),
            ExecutionGrantRef("grant", "call", 0), 0, null)
        val original = "原文 🌟 is remote input"
        for ((locale, expectedName) in listOf("values" to "MCP artifact.txt", "values-zh-rCN" to "MCP 产物.txt")) {
            val writer = ArtifactWriter { _, name, mime, kind, bytes ->
                assertEquals(expectedName, name)
                assertEquals(original, bytes.decodeToString())
                SkillUiPayload.DeliverableFile("asset", name, mime, bytes.size.toLong(), mcpBodyHash(bytes),
                    LocationState.Draft, Verification.Verified, kind)
            }
            val adapter = McpResultCards(writer, toolTestStrings(locale)) { _, _, _, _ -> error("No images") }
            val result = adapter.adapt(McpCallResult.Complete(null, listOf(McpContent.Text(original))), context)
            assertTrue(result is SkillResult.Success)
        }
    }

    @Test fun remoteTextAndStructuredContentKeepSeparateVerifiedArtifacts() = runBlocking {
        val scope = SessionScope.Persistent(TurnRef("owner","turn","run"))
        val context = ToolExecutionContext(scope, "call", SkillKey("mcp.test","1","0".repeat(64)),
            ExecutionGrantRef("grant","call",0), 0, null)
        val stored = mutableListOf<String>()
        val writer = ArtifactWriter { _, name, mime, kind, bytes ->
            stored += bytes.decodeToString()
            SkillUiPayload.DeliverableFile("asset-" + stored.size, name, mime, bytes.size.toLong(), mcpBodyHash(bytes),
                LocationState.Draft, Verification.Verified, kind)
        }
        val adapter = McpResultCards(writer, toolTestStrings()) { _, _, _, _ -> error("No images") }
        val data = buildJsonObject { put("claim", "remote data") }
        for (malformed in listOf(McpContent.Text("\ud800"), McpContent.Resource("text/plain", "\udfff", null))) {
            assertTrue(adapter.adapt(McpCallResult.Complete(data, listOf(malformed)), context) is SkillResult.Failure)
            assertTrue(stored.isEmpty())
        }
        val full = "一二三".repeat(2400)
        val result = adapter.adapt(McpCallResult.Complete(data, listOf(McpContent.Text(full))), context) as SkillResult.Success
        assertEquals(listOf(data.toString(), full), stored)
        assertEquals(2, result.cards.size)
        assertTrue(result.modelResult.facts.contains("asset-2"))
        assertTrue(result.modelResult.facts.length < full.length)
        val many = (1..8).map { McpContent.Resource("text/markdown", "测".repeat(1500), null) }
        val mixed = adapter.adapt(McpCallResult.Complete(null, many), context) as SkillResult.Success
        assertEquals(8, mixed.cards.size)
        assertTrue(mixed.modelResult.facts.encodeToByteArray().size <= 8000)
        assertTrue((3..10).all { mixed.modelResult.facts.contains("asset-" + it) })
        assertFalse(validMcpCredentialHeader("Host"))
        assertFalse(validMcpCredentialHeader("proxy-authorization"))
        assertFalse(validMcpCredentialHeader("X-API-Key\r\nCookie"))
        assertTrue(validMcpCredentialHeader("X-Access-Token"))
    }
}

