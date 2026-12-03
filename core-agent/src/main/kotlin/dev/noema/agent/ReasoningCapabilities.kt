package dev.noema.agent

enum class DeepSeekReasoning { Toggle, Effort, Fixed }

sealed interface ReasoningSupport {
    /** A null result means the selected output budget cannot accommodate this mapping. */
    fun effective(request: ReasoningEffort, outputTokens: Int): EffectiveReasoning?

    data object Unsupported : ReasoningSupport {
        override fun effective(request: ReasoningEffort, outputTokens: Int) = EffectiveReasoning.EndpointDefault
    }

    class OpenAi(tiers: List<String>) : ReasoningSupport {
        private val tiers = tiers.toList()

        init {
            require(this.tiers.size == 4 && this.tiers.all { it in setOf("none", "minimal", "low", "medium", "high", "xhigh") })
        }

        override fun effective(request: ReasoningEffort, outputTokens: Int) =
            EffectiveReasoning.OpenAiEffort(tiers[request.tier.ordinal])
    }

    data class DeepSeek(val kind: DeepSeekReasoning) : ReasoningSupport {
        override fun effective(request: ReasoningEffort, outputTokens: Int): EffectiveReasoning = when (kind) {
            DeepSeekReasoning.Fixed -> EffectiveReasoning.EndpointDefault
            DeepSeekReasoning.Toggle -> EffectiveReasoning.DeepSeekThinking(true, null)
            DeepSeekReasoning.Effort -> {
                val effort = when (request.tier) {
                    EffortTier.Light -> "low"
                    EffortTier.Standard, EffortTier.High -> "high"
                    EffortTier.Ultra -> "max"
                }
                EffectiveReasoning.DeepSeekThinking(true, effort)
            }
        }
    }

    class AnthropicAdaptive(tiers: List<String>) : ReasoningSupport {
        private val tiers = tiers.toList()

        init {
            require(this.tiers.size == 4 && this.tiers.all { it in setOf("low", "medium", "high", "xhigh", "max") })
        }

        override fun effective(request: ReasoningEffort, outputTokens: Int) =
            EffectiveReasoning.AnthropicAdaptive(tiers[request.tier.ordinal])
    }

    data class Gemini(val minimum: Int, val maximum: Int) : ReasoningSupport {
        init { require(minimum >= 0 && maximum >= minimum) }
        override fun effective(request: ReasoningEffort, outputTokens: Int): EffectiveReasoning? {
            val limit = minOf(maximum, outputTokens - 1)
            if (limit < minimum) return null
            return EffectiveReasoning.GeminiThinking(minimum + ((limit - minimum).toLong() * request.permille / 1000).toInt())
        }
    }

    data class AnthropicManual(val maxThinking: Int) : ReasoningSupport {
        init { require(maxThinking >= 1024) }

        override fun effective(request: ReasoningEffort, outputTokens: Int): EffectiveReasoning? {
            if (outputTokens < 2048) return null
            val highest = minOf(maxThinking, outputTokens - 1024)
            val tokens = 1024 + ((highest - 1024L) * request.permille / 1000).toInt()
            return EffectiveReasoning.AnthropicBudget(tokens)
        }
    }
}

data class ModelCapabilities(
    val profile: ModelProfile,
    val windowTokens: Int?,
    val maxOutputTokens: Int,
    val supportsTools: Boolean,
    val reasoning: ReasoningSupport = ReasoningSupport.Unsupported,
    val supportsImages: Boolean = false,
) {
    init {
        require(maxOutputTokens > 0 && (windowTokens == null || windowTokens > 0))
        require(when (reasoning) {
            is ReasoningSupport.Gemini -> profile.protocol == LlmProtocol.GeminiGenerateContent
            is ReasoningSupport.OpenAi -> profile.protocol in setOf(LlmProtocol.OpenAiResponses, LlmProtocol.OpenAiChat)
            is ReasoningSupport.DeepSeek -> profile.protocol == LlmProtocol.DeepSeekChat
            is ReasoningSupport.AnthropicAdaptive, is ReasoningSupport.AnthropicManual ->
                profile.protocol == LlmProtocol.AnthropicMessages
            ReasoningSupport.Unsupported -> true
        })
    }

    fun effective(request: ReasoningEffort, outputTokens: Int = maxOutputTokens): EffectiveReasoning? {
        require(outputTokens in 1..maxOutputTokens)
        return reasoning.effective(request, outputTokens)
    }
}
