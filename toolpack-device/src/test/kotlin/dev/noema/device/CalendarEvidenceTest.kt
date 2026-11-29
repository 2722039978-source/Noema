package dev.noema.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class CalendarEvidenceTest {
    private val midnight = Instant.parse("2026-12-01T00:00:00Z").toEpochMilli()
    private val day = 86_400_000L

    @Test
    fun allDayEventsRequireUtcMidnightsAndAnExclusiveEnd() {
        val valid = CalendarEventInput("Event", midnight, midnight + day, "UTC", allDay = true)
        assertEquals(midnight + day, valid.normalized()?.endUtc)
        assertNull(valid.copy(startUtc = midnight + 1).normalized())
        assertNull(valid.copy(endUtc = midnight).normalized())
        assertNull(valid.copy(zoneId = "America/Toronto").normalized())
        assertNull(valid.copy(endUtc = midnight + day + 1).normalized())
    }

    @Test
    fun treatsUnknownZonesAndMismatchedReadbackAsFailure() {
        val input = CalendarEventInput("Reminder", midnight, midnight + 3_600_000, "America/Los_Angeles", reminderMinutes = 15,
            repeat = CalendarRepeat(CalendarFrequency.Weekly, 6))
        val event = requireNotNull(input.normalized())
        assertEquals("FREQ=WEEKLY;COUNT=6", event.recurrence)
        val observation = CalendarObserved(31, 8, event, 0, listOf(CalendarAlert(15, 1)))
        assertTrue(observation.verifies(31, 8, event))
        assertFalse(observation.verifies(32, 8, event))
        assertFalse(observation.verifies(31, 9, event))
        assertFalse(observation.copy(shared = 1).verifies(31, 8, event))
        assertFalse(observation.copy(alerts = listOf(CalendarAlert(16, 1))).verifies(31, 8, event))
        assertFalse(observation.copy(event = event.copy(recurrence = "FREQ=DAILY;COUNT=6")).verifies(31, 8, event))
        assertFalse(observation.copy(event = event.copy(zoneId = "America/New_York")).verifies(31, 8, event))
        assertNull(input.copy(zoneId = "Unknown/Zone").normalized())
        assertNull(input.copy(reminderMinutes = -1).normalized())
    }

    @Test
    fun readsIsoAndLegacyAndroidDurationsWithoutSilentFallback() {
        assertEquals(3_600_000L, durationMillis("PT1H"))
        assertEquals(day, durationMillis("P1D"))
        assertEquals(day * 14, durationMillis("P2W"))
        assertEquals(3_600_000L, durationMillis("+P3600S"))
        assertNull(durationMillis("tomorrow"))
    }
}
