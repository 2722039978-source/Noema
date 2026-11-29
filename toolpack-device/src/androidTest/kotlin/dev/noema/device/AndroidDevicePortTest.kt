package dev.noema.device

import android.database.MatrixCursor
import android.provider.CalendarContract.Events
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.noema.skills.SkillFailureCode
import dev.noema.skills.ToolEffectState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Instant

@RunWith(AndroidJUnit4::class)
class AndroidDevicePortTest {
    @Test
    fun platformEventColumnsRoundTripUtcAllDayAndWeeklyDuration() {
        val start = Instant.parse("2026-12-01T00:00:00Z").toEpochMilli()
        val event = requireNotNull(CalendarEventInput("Day", start, start + DAY_MS, "UTC", true,
            repeat = CalendarRepeat(CalendarFrequency.Weekly, 5)).normalized())
        val values = calendarValues(4, event)
        assertEquals("UTC", values.getAsString(Events.EVENT_TIMEZONE))
        assertEquals("UTC", values.getAsString(Events.EVENT_END_TIMEZONE))
        assertEquals("P1D", values.getAsString(Events.DURATION))
        assertNull(values.getAsLong(Events.DTEND))
        MatrixCursor(EVENT_COLUMNS).use { cursor ->
            cursor.addRow(EVENT_COLUMNS.map { column -> if (column == Events._ID) 9L else values.get(column) })
            assertTrue(cursor.moveToFirst())
            val observed = readCalendarEvent(cursor)
            assertTrue(observed.verifies(9, 4, event))
        }
    }

    @Test
    fun clipboardAndSharesheetRefuseWithoutTheForegroundActivity() = runBlocking {
        val foreground = AndroidForegroundDevicePort { null }
        val outcomes = listOf(
            foreground.readClipboard(),
            foreground.writeClipboard("should not be copied"),
            foreground.shareText("should not be opened"),
        )
        assertTrue(outcomes.all { result ->
            result is ForegroundDeviceResult.Failed &&
                result.code == SkillFailureCode.Unavailable &&
                result.effect == ToolEffectState.NotDispatched
        })
    }
}
