package dev.noema.app

import android.content.Intent
import dev.noema.skills.CalendarOperation
import dev.noema.skills.CalendarOutcome
import dev.noema.skills.CardReadResult
import dev.noema.skills.SkillUiPayload
import dev.noema.skills.TurnRef
import dev.noema.storage.StoredTurn

internal val CalendarCardExpired = R.string.calendar_reference_expired

internal suspend fun NoemaApplication.calendarCardIntent(
    turn: StoredTurn?, conversationId: String, eventRef: String,
): Intent? {
    val saved = turn ?: return null
    val owner = calendarCardConversation(saved.scope.turn, conversationId, saved.cards, eventRef) ?: return null
    return calendar.calendarViewIntent(eventRef, owner)
}

internal fun calendarCardConversation(
    owner: TurnRef?,
    conversationId: String?,
    cards: List<CardReadResult>,
    eventRef: String,
): String? {
    if (owner == null || conversationId.isNullOrBlank() || conversationId != owner.conversationId) return null
    val ownsEvent = cards.filterIsInstance<CardReadResult.Available>().any { result ->
        val card = result.card
        val payload = card.payload as? SkillUiPayload.CalendarReceipt
        card.turnId == owner.turnId && card.runId == owner.runId &&
            payload?.canOpenInCalendar() == true && payload.entries.any { it.eventRef == eventRef }
    }
    return owner.conversationId.takeIf { ownsEvent }
}

internal fun SkillUiPayload.CalendarReceipt.canOpenInCalendar(): Boolean =
    operation != CalendarOperation.Delete && outcome in setOf(CalendarOutcome.Observed, CalendarOutcome.Verified)
