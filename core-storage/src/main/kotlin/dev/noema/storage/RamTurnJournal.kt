package dev.noema.storage

import dev.noema.agent.AppendResult
import dev.noema.agent.AgentEvent
import dev.noema.agent.AgentTurnState
import dev.noema.agent.JournalEntry
import dev.noema.agent.JournalUpdate
import dev.noema.agent.RunCheckpoint
import dev.noema.agent.RunJournal
import dev.noema.agent.RunResumePoint
import dev.noema.agent.canRestartBeforeExecution
import dev.noema.skills.SessionScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** One already minted turn in the current process. Checkpoint and replay watermark share a lock. */
class RamTurnJournal<S : SessionScope>(
    private val owner: S,
    private val wallClock: () -> Long = System::currentTimeMillis,
    private val monotonicClock: () -> Long = { System.nanoTime() / 1_000_000L },
) : RunJournal<S> {
    private val mutex = Mutex()
    private val watermark = MutableStateFlow(0L)
    private val entries = mutableListOf<StoredJournalEntry>()
    private var snapshot: RunCheckpoint<S>? = null

    override suspend fun append(update: JournalUpdate<S>): AppendResult = mutex.withLock {
        require(update.scope == owner && update.checkpoint.scope == owner)
        val events = update.events.toList()
        require(events.isNotEmpty() && events.all { it.scope == owner })
        val current = watermark.value
        if (current < 0) return@withLock AppendResult.Stale(0)
        if (update.expectedLastSeq != current) return@withLock AppendResult.Stale(current)

        val instant = wallClock()
        val monotonic = monotonicClock()
        entries.addAll(events.mapIndexed { index, scoped ->
            StoredJournalEntry(JournalEntry(owner.turn, current + index + 1L, instant, scoped.event), monotonic)
        })
        snapshot = update.checkpoint
        val latest = current + events.size
        watermark.value = latest
        AppendResult.Stored(latest)
    }

    override suspend fun checkpoint(scope: S): RunCheckpoint<S>? = mutex.withLock {
        if (scope == owner) snapshot else null
    }

    internal suspend fun resumeBeforeExecution(): RunResumePoint<S>? = mutex.withLock {
        val paused = snapshot?.state as? AgentTurnState.Paused ?: return@withLock null
        if (!paused.canRestartBeforeExecution()) return@withLock null
        val states = entries.mapNotNull { (it.entry.event as? AgentEvent.StateChanged)?.state }
        if (states.any { it is AgentTurnState.Executing || it is AgentTurnState.Tooling }) return@withLock null
        RunResumePoint(owner, paused, watermark.value, states.count { it is AgentTurnState.Paused }.toLong(),
            states.filterIsInstance<AgentTurnState.Reasoning>().maxOfOrNull { it.attempt } ?: 0)
    }

    override fun observe(scope: S, afterSeq: Long): Flow<JournalEntry> =
        observeTimed(scope, afterSeq).map { it.entry }

    fun observeTimed(scope: S, afterSeq: Long = 0): Flow<StoredJournalEntry> = flow {
        require(afterSeq >= 0)
        if (scope != owner) return@flow
        var cursor = afterSeq
        watermark.takeWhile { it >= 0 }.collect {
            while (cursor < watermark.value) {
                val batch = mutex.withLock {
                    val start = cursor.toInt()
                    if (start >= entries.size) emptyList() else entries.subList(start, minOf(start + 64, entries.size)).toList()
                }
                if (batch.isEmpty()) break
                for (item in batch) {
                    emit(item)
                    cursor = item.entry.seq
                }
            }
        }
    }

    internal suspend fun discard() = mutex.withLock {
        entries.clear()
        snapshot = null
        watermark.value = -1L
    }
}
