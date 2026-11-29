package dev.noema.agent

import kotlin.math.roundToInt

enum class EffortTier(val anchor: Float) { Light(.12f), Standard(.42f), High(.72f), Ultra(1f) }

/** Keep the continuous request. The wire budget and UI tier share the same nearest permille. */
data class ReasoningEffort(val value: Float = EffortTier.Standard.anchor) {
    init { require(value.isFinite() && value in 0f..1f) }
    val permille: Int get() = (value * 1000).roundToInt()
    val tier: EffortTier get() = when (permille) {
        in 0..249 -> EffortTier.Light
        in 250..559 -> EffortTier.Standard
        in 560..839 -> EffortTier.High
        else -> EffortTier.Ultra
    }
}
