package dev.noema.app

import dev.noema.skills.CalendarEntry
import dev.noema.skills.CalendarOperation
import dev.noema.skills.CalendarOutcome
import dev.noema.skills.CardEnvelope
import dev.noema.skills.CardReadResult
import dev.noema.skills.SkillUiPayload
import dev.noema.skills.TurnRef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CalendarCardOwnershipTest {
    private val owner = TurnRef("owner-conversation", "owner-turn", "owner-run")
    private val event = CalendarEntry("known-event", "日历事件", 1L, 2L, "UTC", false)
    private val receipt = SkillUiPayload.CalendarReceipt(
        CalendarOperation.Query, listOf(event), 1, null, CalendarOutcome.Observed, "receipt",
    )
    private val card = CardEnvelope(1, 0, receipt.kind, "calendar", 0, owner.turnId, owner.runId, "call", "device.calendar_query", receipt)

    @Test fun ownerTurnAndCalendarReceiptResolveTheConversation() {
        val cards = listOf(CardReadResult.Available(card))
        assertEquals(owner.conversationId, calendarCardConversation(owner, owner.conversationId, cards, event.eventRef))
    }

    @Test fun homeForeignRunMissingEventAndDeleteCannotOpenCalendar() {
        val cards = listOf(CardReadResult.Available(card))
        assertNull(calendarCardConversation(null, null, cards, event.eventRef))
        assertNull(calendarCardConversation(owner, null, cards, event.eventRef))
        assertNull(calendarCardConversation(owner, "", cards, event.eventRef))
        assertNull(calendarCardConversation(owner, "other-chat", cards, event.eventRef))
        assertNull(calendarCardConversation(owner.copy(runId = "other-run"), owner.conversationId, cards, event.eventRef))
        assertNull(calendarCardConversation(owner, owner.conversationId, cards, "missing-event"))

        val deletion = receipt.copy(operation = CalendarOperation.Delete, outcome = CalendarOutcome.Verified, verifiedAt = 100L)
        val deletedCards = listOf(CardReadResult.Available(card.copy(payload = deletion)))
        assertNull(calendarCardConversation(owner, owner.conversationId, deletedCards, event.eventRef))
    }
}
