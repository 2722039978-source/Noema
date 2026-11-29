package dev.noema.agent

import dev.noema.skills.*
import org.junit.Assert.*
import org.junit.Test

class JournalScopeTest {
    private val disk = SessionScope.Persistent(TurnRef("chat","turn","run"))
    private val ram = SessionScope.Ephemeral(TurnRef("temp","secretTurn","secretRun"))
    @Test fun diskCheckpointCannotEmbedRamApprovalOrForeignCard() {
        val subject = PermissionSubject.Egress("req","https://example.org",listOf("private"),"digest")
        val request = PermissionRequest(ram, subject, "digest","fingerprint",1,PermissionGate.ModelEgress)
        val state = AgentTurnState.AwaitingApproval(ApprovalChallenge("id",request,"private name",99))
        assertThrows(IllegalArgumentException::class.java) { RunCheckpoint(disk, state, null) }
        assertThrows(IllegalArgumentException::class.java) { ScopedEvent(disk, AgentEvent.StateChanged(state)) }
        val receipt = SkillUiPayload.CalendarReceipt(CalendarOperation.Query, emptyList(), 0, null, CalendarOutcome.Observed, "rec")
        val foreignCard = CardEnvelope(1,0,receipt.kind,"card",1,"secretTurn","secretRun","call","calendar",receipt)
        assertThrows(IllegalArgumentException::class.java) { ScopedEvent(disk, AgentEvent.CardUpsert(foreignCard)) }
    }

    @Test fun oneJournalUpdateCannotCombineDifferentScopes() {
        val checkpoint = RunCheckpoint(disk, AgentTurnState.Input, null)
        val event = ScopedEvent(ram, AgentEvent.AssistantText("private"))
        assertThrows(IllegalArgumentException::class.java) {
            JournalUpdate<SessionScope>(disk, 0, listOf(event), checkpoint)
        }
    }
}
