package dev.noema.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.noema.agent.AgentTurnState
import dev.noema.agent.LlmProtocol
import dev.noema.agent.ModelCapabilities
import dev.noema.agent.ModelCredentialProvider
import dev.noema.agent.ModelProfile
import dev.noema.agent.PauseReason
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.URI
import java.security.MessageDigest
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class PrivateAttachmentIsolationTest {
    @Test fun submittedAttachmentAndCheckpointNeverReachTheDatabaseOrPrivateFileStores() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val before = privateFiles(context.dataDir)
        val profile = ModelProfile("test", "1", "gpt-5.4", URI("https://api.openai.com/v1/responses"), LlmProtocol.OpenAiResponses)
        val connection = ConversationModelConnection(ModelCapabilities(profile, 65_536, 4096, true), ModelCredentialProvider { null })
        var memoryReads = 0
        val runtime = ConversationRuntime(temporary = true, parent = this, readMemory = { memoryReads++; emptyList() })
        val text = "private-" + UUID.randomUUID()
        val bytes = ("attachment-" + UUID.randomUUID()).encodeToByteArray()
        try {
            runtime.followModels(flowOf(listOf(ConfiguredConversationModel("Fixture", true, connection))))
            withTimeout(5_000) { runtime.state.first { it.model != null } }
            val result = runtime.submitWithImages(null, text, listOf(ConversationImage("text/plain", bytes.copyOf(), "private.txt")), null)
            assertEquals(ConversationSubmission.Accepted(null), result)
            val state = withTimeout(10_000) { runtime.state.first {
                it.conversation(null)?.turns?.singleOrNull()?.state is AgentTurnState.Paused
            } }
            val turn = requireNotNull(state.conversation(null)).turns.single()
            assertEquals(PauseReason.MissingCredential, (turn.state as AgentTurnState.Paused).reason)
            assertTrue(state.history.isEmpty())
            assertEquals(text, turn.input)
            val owner = requireNotNull(turn.registeredTurn)
            val attachment = turn.attachments.single()
            assertArrayEquals(bytes, runtime.readImage(owner, attachment))
            assertNull(runtime.readImage(owner.copy(turnId = UUID.randomUUID().toString()), attachment))
            assertEquals(0, memoryReads)
            assertEquals(before, privateFiles(context.dataDir))
            runtime.reset()
            assertNull(runtime.readImage(owner, attachment))
            assertNull(runtime.state.value.conversation(null))
        } finally {
            runtime.close()
        }
        assertEquals(before, privateFiles(context.dataDir))
    }

    private fun privateFiles(root: File): Map<String, List<Byte>> {
        val directories = listOf("databases", "files/blobs", "files/drafts", "files/exports", "files/artifacts", "files/workspaces",
            "no_backup", "shared_prefs")
        return directories.flatMap { File(root, it).walkTopDown().filter(File::isFile).toList() }.associate { file ->
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().buffered().use { stream ->
                val buffer = ByteArray(65_536)
                while (true) {
                    val n = stream.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
            }
            file.relativeTo(root).path to digest.digest().asList()
        }
    }
}
