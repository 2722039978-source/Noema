package dev.noema.device

import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CalendarConditionalContractTest {
    @Test fun atomicBatchRequiresTheExactSystemCalendarProvider() {
        val supported = CalendarProviderIdentity(
            "com.android.calendar", "com.android.providers.calendar",
            "com.android.providers.calendar.CalendarProvider2", system = true,
        )
        assertTrue(supported.supportsConditionalWrites)
        assertFalse(supported.copy(system = false).supportsConditionalWrites)
        assertFalse(supported.copy(authority = "com.example.calendar").supportsConditionalWrites)
        assertFalse(supported.copy(packageName = "com.example.calendar").supportsConditionalWrites)
        assertFalse(supported.copy(component = "com.android.providers.calendar.OtherProvider").supportsConditionalWrites)
    }

    @Test fun onlyAnUnsharedMainEventCanBeChangedByNoema() {
        val owner = "calendar@example.invalid"
        val before = CalendarWriteEvidence(
            eventId = 9, calendarId = 4,
            event = mapOf(
                Events.HAS_ATTENDEE_DATA to "0", Events.ORGANIZER to owner,
                Events.ORIGINAL_ID to null, Events.ORIGINAL_SYNC_ID to null,
            ),
            calendar = mapOf(Calendars.OWNER_ACCOUNT to owner, Calendars.ACCOUNT_NAME to owner),
            participantCount = 0, reminders = emptyList(),
        )
        assertTrue(before.allowsAutomaticMutation)
        assertFalse(before.copy(participantCount = 1).allowsAutomaticMutation)
        assertFalse(before.copy(calendar = before.calendar + (Calendars.OWNER_ACCOUNT to "shared@example.invalid")).allowsAutomaticMutation)
        assertFalse(before.copy(event = before.event + (Events.HAS_ATTENDEE_DATA to "1")).allowsAutomaticMutation)
        assertFalse(before.copy(event = before.event + (Events.ORGANIZER to "organizer@example.invalid")).allowsAutomaticMutation)
        assertFalse(before.copy(event = before.event + (Events.ORIGINAL_ID to "3")).allowsAutomaticMutation)
        assertFalse(before.copy(event = before.event + (Events.ORIGINAL_SYNC_ID to "series")).allowsAutomaticMutation)
    }
}
