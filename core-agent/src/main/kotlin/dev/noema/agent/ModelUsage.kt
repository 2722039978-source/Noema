package dev.noema.agent

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

/** Counts as reported. Null distinguishes an omitted metric from a reported zero. */
@Serializable
data class ModelUsage(
    val inputTokens: Int? = null,
    val outputTokens: Int? = null,
    val cachedTokens: Int? = null,
    val reasoningTokens: Int? = null,
    val cacheCreationTokens: Int? = null,
    val estimatedUsd: Double? = null,
) {
    init { require(listOfNotNull(inputTokens, outputTokens, cachedTokens, reasoningTokens, cacheCreationTokens).all { it >= 0 }) }

    internal fun priced(profile: ModelProfile): ModelUsage {
        if (inputTokens == null || outputTokens == null || !ModelDestinationPolicy().allowsOfficial(profile)) return this
        val rates = when (profile.endpoint.host.lowercase() to profile.modelId) {
            "api.openai.com" to "gpt-5.4-mini" -> Rates(0.75, 0.075, 4.50)
            "api.anthropic.com" to "claude-sonnet-4-6" -> Rates(3.0, 0.30, 15.0, 3.75)
            "api.anthropic.com" to "claude-opus-4-6" -> Rates(5.0, 0.50, 25.0, 6.25)
            "api.anthropic.com" to "claude-haiku-4-5" -> Rates(1.0, 0.10, 5.0, 1.25)
            // Conservative estimate using published peak pricing.
            "api.deepseek.com" to "deepseek-flash" -> Rates(0.30, 0.006, 1.20)
            "api.deepseek.com" to "deepseek-v4-pro" -> Rates(1.32, 0.044, 3.96)
            else -> return this
        }
        val hits = cachedTokens ?: 0
        val misses = if (profile.protocol == LlmProtocol.AnthropicMessages) inputTokens else inputTokens - hits
        if (misses < 0) return this
        return copy(estimatedUsd = (misses * rates.input + hits * rates.cache + outputTokens * rates.output +
            (cacheCreationTokens ?: 0) * rates.write) / 1_000_000)
    }

    private data class Rates(val input: Double, val cache: Double, val output: Double, val write: Double = 0.0)

    internal fun update(value: JsonObject): ModelUsage {
        fun count(obj: JsonObject?, name: String): Int? =
            (obj?.get(name) as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull?.takeIf { it >= 0 }
        val inputDetails = value.objectValue("prompt_tokens_details") ?: value.objectValue("input_tokens_details")
        val outputDetails = value.objectValue("completion_tokens_details") ?: value.objectValue("output_tokens_details")
        return ModelUsage(
            count(value, "input_tokens") ?: count(value, "prompt_tokens") ?: count(value, "promptTokenCount") ?: inputTokens,
            count(value, "output_tokens") ?: count(value, "completion_tokens") ?: count(value, "candidatesTokenCount") ?: outputTokens,
            count(inputDetails, "cached_tokens") ?: count(value, "cache_read_input_tokens") ?:
                count(value, "prompt_cache_hit_tokens") ?: count(value, "cachedContentTokenCount") ?: cachedTokens,
            count(outputDetails, "reasoning_tokens") ?: count(value, "thoughtsTokenCount") ?: reasoningTokens,
            count(value, "cache_creation_input_tokens") ?: cacheCreationTokens,
        )
    }
}
