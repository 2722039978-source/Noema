package dev.noema.app

import dev.noema.agent.LlmProtocol
import dev.noema.agent.AgentTurnState
import dev.noema.agent.DeliveryOutcome
import dev.noema.agent.ModelDisclosureScope
import dev.noema.agent.ModelProfile
import dev.noema.agent.ReasoningEffort
import dev.noema.skills.SessionScope
import dev.noema.skills.TurnRef
import dev.noema.storage.MemoryBlockEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI

class MemoryTurnContextTest {
    @Test
    fun onlyEnabledNonemptyBlocksEnterAnOrdinaryModelRequestWithinBudget() = runBlocking {
        val blocks = listOf(
            MemoryBlockEntity("1", "prefs", "偏好", "先给结论" + "中".repeat(3_900), true, 20),
            MemoryBlockEntity("2", "project", "项目", "Kotlin", true, 10),
            MemoryBlockEntity("3", "disabled", "关闭", "DISABLED_SECRET", false, 30),
            MemoryBlockEntity("4", "empty", "空", "  ", true, 40),
        )
        val owner = SessionScope.Persistent(TurnRef("chat", "turn", "run"))
        val profile = ModelProfile("profile", "1", "test", URI("https://api.openai.com/v1/responses"), LlmProtocol.OpenAiResponses)
        val policy = ModelDisclosureScope(owner, profile, activeEpoch = { 0 })
        val context = requireNotNull(loadMemoryTurnContext(owner, 128_000, 16_384) { blocks })
        val message = context.register(policy)
        assertTrue(message.text.contains("本地记忆"))
        assertTrue(message.text.contains("先给结论"))
        assertTrue(message.text.contains("Kotlin"))
        assertFalse(message.text.contains("DISABLED_SECRET"))
        assertTrue(message.text.toByteArray().size <= 12_000)
        assertEquals(setOf("local-memory:${context.snapshotId}"), message.sourceRefs)
        assertTrue(policy.revalidateSources(message.sourceRefs))
        assertNotEquals(context.snapshotId, loadMemoryTurnContext(owner, 128_000, 16_384) {
            blocks.map { if (it.key == "project") it.copy(content = "Java") else it }
        }?.snapshotId)
    }

    @Test
    fun temporaryAndExhaustedBudgetDoNotReadMemoryAtAll() = runBlocking {
        val ref = TurnRef("chat", "turn", "run")
        assertNull(loadMemoryTurnContext(SessionScope.Ephemeral(ref), 200_000, 32_768) { error("Read private memory") })
        assertNull(loadMemoryTurnContext(SessionScope.Persistent(ref), 1_000, 999) { error("No budget") })
    }

    @Test
    fun historyDerivedFromMemoryIsReusedOnlyWithTheSameSnapshot() = runBlocking {
        val runtime = ConversationRuntime(false, parent = this)
        val owner = SessionScope.Persistent(TurnRef("chat", "turn", "run"))
        val profile = ModelProfile("profile", "1", "test", URI("https://api.openai.com/v1/responses"), LlmProtocol.OpenAiResponses)
        val memory = requireNotNull(loadMemoryTurnContext(owner, 128_000, 16_384) {
            listOf(MemoryBlockEntity("1", "prefs", "偏好", "Kotlin", true, 21))
        })
        val disclosure = ModelDisclosureScope(owner, profile, activeEpoch = { 0 })
        memory.register(disclosure)
        val turn = ConversationTurn("past", "我的语言偏好", ReasoningEffort(), modelProfile = profile,
            assistantText = "偏好 Kotlin", state = AgentTurnState.Delivered(DeliveryOutcome.Completed, emptyList()),
            memorySnapshotId = memory.snapshotId)
        val history = ConversationTranscript("chat", "历史", listOf(turn), ReasoningEffort(), 1)
        try {
            assertTrue(runtime.textHistory(history, profile, disclosure).isEmpty())
            val allowed = runtime.textHistory(history, profile, disclosure, memory)
            assertEquals(1, allowed.size)
            assertTrue(disclosure.revalidateSources(allowed.single().messages.flatMap { it.sourceRefs }.toSet()))
        } finally {
            runtime.close()
        }
    }
}
