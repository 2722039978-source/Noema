package dev.noema.app

import dev.noema.agent.AgentEvent
import dev.noema.storage.StoredJournalEntry
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.channels.ChannelResult
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlin.time.TimeSource

/** Group only adjacent text deltas. Every checkpoint and other event keeps its position. */
@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
internal fun Flow<StoredJournalEntry>.batchAssistantText(windowMs: Long = 16L): Flow<StoredJournalEntry> = flow {
    coroutineScope {
        val source = this@batchAssistantText.produceIn(this)
        val text = StringBuilder()
        var last: StoredJournalEntry? = null
        var started = TimeSource.Monotonic.markNow()

        suspend fun flush() {
            val item = last ?: return
            emit(item.copy(entry = item.entry.copy(event = AgentEvent.AssistantText(text.toString()))))
            text.setLength(0)
            last = null
        }

        while (true) {
            val next = if (last == null) source.receiveCatching() else select<ChannelResult<StoredJournalEntry>?> {
                onTimeout((windowMs - started.elapsedNow().inWholeMilliseconds).coerceAtLeast(0)) { null }
                source.onReceiveCatching { it }
            }
            if (next == null) {
                flush()
                continue
            }
            val item = next.getOrNull()
            if (item == null) {
                flush()
                next.exceptionOrNull()?.let { throw it }
                break
            }
            val delta = item.entry.event as? AgentEvent.AssistantText
            if (delta == null) {
                flush()
                emit(item)
            } else {
                if (last == null) started = TimeSource.Monotonic.markNow()
                text.append(delta.delta)
                last = item
            }
        }
    }
}
