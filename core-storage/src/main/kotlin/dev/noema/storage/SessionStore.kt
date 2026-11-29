package dev.noema.storage

import dev.noema.agent.RunJournal
import dev.noema.skills.SessionScope
import dev.noema.skills.ToolWorkspaceAccess
import dev.noema.skills.TurnRef

/** The invariant scope parameter prevents supplying an ephemeral turn to the persistent API.
 * Append events, checkpoint and watermark atomically. Observe replays matching entries before following new ones. */
sealed interface SessionStore<S : SessionScope> : RunJournal<S> {
    interface Persistent : SessionStore<SessionScope.Persistent> {
        /** Mint a fresh registered turn. Appending a caller-created or re-labelled scope must never create history. */
        suspend fun open(conversationId: String? = null): SessionScope.Persistent
        suspend fun resume(turn: TurnRef): SessionScope.Persistent?
        val drafts: DraftWorkspacePort
    }

    /** Construct with RAM-only dependencies; closing invalidates all scoped cursors, drafts and assets. */
    interface Ephemeral : SessionStore<SessionScope.Ephemeral> {
        suspend fun open(): SessionScope.Ephemeral
        suspend fun workspace(scope: SessionScope.Ephemeral): ToolWorkspaceAccess<SessionScope.Ephemeral>
        suspend fun discard(scope: SessionScope.Ephemeral)
    }
}

enum class HardwareSecurity { Tee, StrongBox }
sealed interface KeyStorageChoice {
    data class HardwareProtected(val level: HardwareSecurity) : KeyStorageChoice
    data object MemoryOnly : KeyStorageChoice
    /** User-selected software-backed Android Keystore. Only ciphertext may be kept in noBackupFilesDir. */
    data class DebugDegraded(val riskAcknowledgementId: String) : KeyStorageChoice {
        init { require(riskAcknowledgementId.isNotBlank()) }
    }
}
