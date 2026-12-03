package dev.noema.device

import org.junit.Assert.*
import org.junit.Test

class DeviceTextAndRecurrenceTest {
    @Test fun clipboardLimitCountsBytesAndRejectsEmbeddedControls() {
        assertTrue(validUserText("a".repeat(65536)))
        assertFalse(validUserText("a".repeat(65537)))
        assertFalse(validUserText("中".repeat(22000)))
        assertFalse(validUserText("a\u0000b"))
    }

    @Test fun monthlyAndYearlyRecurrenceRetainDescriptionAndLocation() {
        for (frequency in listOf(CalendarFrequency.Monthly, CalendarFrequency.Yearly)) {
            val input = CalendarEventInput("Visit", 0, 3600000, "UTC", repeat = CalendarRepeat(frequency, 12),
                description = "Line 1\nLine 2", location = "Room 1")
            val checked = requireNotNull(input.normalized())
            assertEquals("FREQ=${frequency.name.uppercase()};COUNT=12", checked.recurrence)
            assertEquals(input.description, checked.description)
            assertEquals(input.location, checked.location)
            assertNull(input.copy(location = "\u0000").normalized())
        }
    }
}
