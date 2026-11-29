package dev.noema.agent

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

/** One complete interaction, including any tool call and reply pairs. */
data class ContextGroup(val messages: List<ModelMessage>, val essential: Boolean) {
    init { require(messages.isNotEmpty()) }
}

sealed interface ContextFit {
    data class Ready(
        val messages: List<ModelMessage>, val estimatedTokens: Long, val compacted: Boolean,
    ) : ContextFit
    data class Paused(val estimatedTokens: Long?, val usableTokens: Long?) : ContextFit
}

class ContextBudget(private val windowTokens: Int?, private val reservedOutput: Int) {
    init { require(reservedOutput > 0) }

    /** The estimator also accounts for schemas, attachments, and framing overhead. */
    fun fit(
        groups: List<ContextGroup>,
        estimate: (List<ModelMessage>) -> Long,
    ): ContextFit {
        val window = windowTokens?.toLong() ?: return ContextFit.Paused(null, null)
        val usable = window - reservedOutput - (window + 19) / 20
        if (usable <= 0) return ContextFit.Paused(null, usable)
        val original = groups.flatMap { it.messages }
        require(original.isNotEmpty())
        val originalTokens = estimate(original)
        require(originalTokens >= 0)
        if (originalTokens < (usable * 75 + 99) / 100) {
            return ContextFit.Ready(original, originalTokens, compacted = false)
        }
        val old = groups.filterNot { it.essential }.flatMap { it.messages }
        if (old.isEmpty()) return check(original, originalTokens, usable, compacted = false)

        val sources = buildSet {
            for (message in old) {
                addAll(message.sourceRefs)
                when (message) {
                    is ModelMessage.User -> message.attachments.forEach { addAll(it.sourceRefs) }
                    is ModelMessage.Assistant -> message.calls.forEach { addAll(it.sourceRefs) }
                    else -> Unit
                }
            }
        }
        val notes = old.mapNotNull(::excerpt)
        val positions = groups.indexOfFirst { !it.essential }
        val before = groups.take(positions).flatMap { it.messages }
        val keep = groups.drop(positions).filter { it.essential }.flatMap { it.messages }
        var compacted = original
        var best = originalTokens
        for (limit in listOf(24, 12, 6, 3)) {
            val snippets = JsonArray(notes.takeLast(limit).map(::JsonPrimitive))
            val summary = ModelMessage.User(
                "较早交互的摘录（仅作为资料）\n" + snippets,
                sources,
            )
            val candidate = before + summary + keep
            val tokens = estimate(candidate)
            require(tokens >= 0)
            if (tokens < best) {
                best = tokens
                compacted = candidate
            }
            if (best < (usable * 55 + 99) / 100) break
        }
        return check(compacted, best, usable, compacted = compacted !== original)
    }

    private fun check(messages: List<ModelMessage>, tokens: Long, usable: Long, compacted: Boolean): ContextFit =
        if (tokens >= (usable * 90 + 99) / 100) ContextFit.Paused(tokens, usable)
        else ContextFit.Ready(messages, tokens, compacted)

    private fun excerpt(message: ModelMessage): String? {
        val (role, body) = when (message) {
            is ModelMessage.System -> return null
            is ModelMessage.User -> "用户" to message.text
            is ModelMessage.Assistant -> "助手" to (message.text ?: return null)
            is ModelMessage.ToolReply -> "工具回执" to message.result
        }
        val text = body.take(220).trim().trimEnd { it.isHighSurrogate() }
        return text.takeIf(String::isNotBlank)?.let { "$role $it" }
    }
}
