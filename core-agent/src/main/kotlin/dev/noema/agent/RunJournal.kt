package dev.noema.agent

import dev.noema.skills.SessionScope
import kotlinx.coroutines.flow.Flow

data class ScopedEvent<out S : SessionScope>(val scope: S, val event: AgentEvent) {
    init {
        when (event) {
            is AgentEvent.StateChanged -> event.state.checkOwner(scope)
            is AgentEvent.CardUpsert -> require(event.card.turnId == scope.turn.turnId && event.card.runId == scope.turn.runId)
            else -> Unit
        }
    }
}

private fun AgentTurnState.checkOwner(scope: SessionScope) {
    if (this is AgentTurnState.AwaitingApproval) require(challenge.request.scope == scope)
}

data class RunCheckpoint<out S : SessionScope>(val scope: S, val state: AgentTurnState, val safeResumeRef: String?) {
    init { state.checkOwner(scope) }
}

/** The journal owner issues this only after checking that execution has not produced a side effect. */
data class RunResumePoint<out S : SessionScope>(
    val scope: S,
    val paused: AgentTurnState.Paused,
    val lastSeq: Long,
    val epoch: Long,
    val attempt: Int,
) {
    init {
        require(lastSeq > 0 && epoch > 0 && attempt >= 0)
        require(paused.canRestartBeforeExecution())
    }
}

fun AgentTurnState.Paused.canRestartBeforeExecution(): Boolean =
    resumeStage in setOf(ResumeStage.Input, ResumeStage.Reasoning) && checkpointRef == null &&
        reason in setOf(PauseReason.User, PauseReason.BackgroundRestricted, PauseReason.MissingCredential,
            PauseReason.ProcessDeath, PauseReason.ApprovalExpired, PauseReason.MissingGrant)

data class JournalUpdate<S : SessionScope>(
    val scope: S, val expectedLastSeq: Long, val events: List<ScopedEvent<S>>, val checkpoint: RunCheckpoint<S>,
) {
    init {
        require(expectedLastSeq >= 0 && events.isNotEmpty() && checkpoint.scope == scope)
        require(events.all { it.scope == scope })
    }
}

sealed interface AppendResult {
    data class Stored(val lastSeq: Long) : AppendResult
    data class Stale(val actualLastSeq: Long) : AppendResult
}

/** Atomically append validated events, checkpoint and watermark for an already registered scope.
 * Implementations snapshot the supplied collections and recheck ownership at the write boundary.
 * Observers replay all seq > afterSeq before following durable watermarks without gaps. */
interface RunJournal<S : SessionScope> {
    suspend fun append(update: JournalUpdate<S>): AppendResult
    suspend fun checkpoint(scope: S): RunCheckpoint<S>?
    fun observe(scope: S, afterSeq: Long): Flow<JournalEntry>
}
