package dev.noema.agent

import org.junit.Assert.*
import org.junit.Test

class ReasoningCapabilitiesTest {
    @Test fun explicitVendorMappingsHandleDistinctAndCollapsedTiers() {
        val openAi = ReasoningSupport.OpenAi(listOf("low", "medium", "high", "high"))
        assertEquals(EffectiveReasoning.OpenAiEffort("low"), openAi.effective(ReasoningEffort(.249f), 4096))
        assertEquals(EffectiveReasoning.OpenAiEffort("medium"), openAi.effective(ReasoningEffort(.250f), 4096))
        assertEquals(EffectiveReasoning.OpenAiEffort("high"), openAi.effective(ReasoningEffort(.840f), 4096))
        assertEquals(EffectiveReasoning.DeepSeekThinking(true, "high"),
            ReasoningSupport.DeepSeek(DeepSeekReasoning.Effort).effective(ReasoningEffort(.56f), 4096))
        assertEquals(EffectiveReasoning.DeepSeekThinking(true, "max"),
            ReasoningSupport.DeepSeek(DeepSeekReasoning.Effort).effective(ReasoningEffort(.84f), 4096))
        assertEquals(EffectiveReasoning.AnthropicAdaptive("max"),
            ReasoningSupport.AnthropicAdaptive(listOf("low", "medium", "high", "max"))
                .effective(ReasoningEffort(1f), 4096))
    }

    @Test fun anthropicManualBudgetKeepsAnswerReserve() {
        val support = ReasoningSupport.AnthropicManual(8192)
        assertEquals(EffectiveReasoning.AnthropicBudget(4096), support.effective(ReasoningEffort(.5f), 8192))
        assertEquals(EffectiveReasoning.AnthropicBudget(1024), support.effective(ReasoningEffort(0f), 2048))
        assertNull(support.effective(ReasoningEffort(.5f), 2047))
        assertEquals(EffectiveReasoning.EndpointDefault, ReasoningSupport.Unsupported.effective(ReasoningEffort(), 1024))
    }
}
