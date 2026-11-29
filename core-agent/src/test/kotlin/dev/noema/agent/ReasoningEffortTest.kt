package dev.noema.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ReasoningEffortTest {
    @Test fun bucketsUseTheSameRoundedPermilleAsTheSlider() {
        val bounds = listOf(
            0f to EffortTier.Light, .249f to EffortTier.Light,
            .25f to EffortTier.Standard, .559f to EffortTier.Standard,
            .56f to EffortTier.High, .839f to EffortTier.High,
            .84f to EffortTier.Ultra, 1f to EffortTier.Ultra,
        )
        for ((value, tier) in bounds) assertEquals(tier, ReasoningEffort(value).tier)
        assertEquals(420, ReasoningEffort().permille)
        assertEquals(EffortTier.Standard, ReasoningEffort(.2499f).tier)
    }

    @Test fun rejectsInvalidContinuousValues() {
        for (value in listOf(-.1f, 1.1f, Float.NaN, Float.POSITIVE_INFINITY)) {
            assertThrows(IllegalArgumentException::class.java) { ReasoningEffort(value) }
        }
    }
}
