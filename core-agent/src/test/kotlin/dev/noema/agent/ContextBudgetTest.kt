package dev.noema.agent

import org.junit.Assert.*
import org.junit.Test

class ContextBudgetTest {
    // 1,000 usable tokens after reserved output and the 5% margin.
    private val budget = ContextBudget(windowTokens = 1200, reservedOutput = 140)

    @Test fun compressionStartsAtInclusiveThresholdAndInheritsEverySource() {
        val old = ContextGroup(listOf(ModelMessage.User("old conversation", setOf("user", "attachment"))), false)
        val current = ContextGroup(listOf(ModelMessage.User("current task", setOf("current"))), true)
        val atThreshold = budget.fit(listOf(old, current)) { messages ->
            if (messages.any { it is ModelMessage.User && it.text == "old conversation" }) 750 else 400
        } as ContextFit.Ready
        assertTrue(atThreshold.compacted)
        assertEquals(setOf("user", "attachment"), atThreshold.messages.first().sourceRefs)
        assertEquals(current.messages.single(), atThreshold.messages.last())
        assertFalse((budget.fit(listOf(old, current)) { 749 } as ContextFit.Ready).compacted)
    }

    @Test fun essentialMaterialCannotBeSilentlyTrimmed() {
        val current = ContextGroup(listOf(ModelMessage.User("current task", setOf("current"))), true)
        assertTrue(budget.fit(listOf(current)) { 900 } is ContextFit.Paused)
        assertEquals(current.messages, (budget.fit(listOf(current)) { 899 } as ContextFit.Ready).messages)
        assertTrue(ContextBudget(null, 140).fit(listOf(current)) { 100 } is ContextFit.Paused)
    }
}
