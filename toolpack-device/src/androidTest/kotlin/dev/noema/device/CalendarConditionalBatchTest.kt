package dev.noema.device

import android.content.ContentProvider
import android.content.ContentProviderResult
import android.content.ContentUris
import android.content.ContentValues
import android.content.OperationApplicationException
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.CalendarContract.Attendees
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.Reminders
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CalendarConditionalBatchTest {
    private val before = CalendarWriteEvidence(
        eventId = 9, calendarId = 4,
        event = mapOf(
            Events.TITLE to "Before", Events.CALENDAR_ID to "4", Events.HAS_ATTENDEE_DATA to "0",
            Events.ORGANIZER to null, Events.ORIGINAL_ID to null, Events.ORIGINAL_SYNC_ID to null,
        ),
        calendar = mapOf(Calendars.CALENDAR_ACCESS_LEVEL to Calendars.CAL_ACCESS_OWNER.toString()),
        participantCount = 0, reminders = listOf(CalendarReminderRow(8, 15, ALERT_METHOD)),
    )
    private val target = requireNotNull(CalendarEventInput("After", 1000, 2000, "UTC", reminderMinutes = 10).normalized())

    @Test fun verifiedUpdateAndDeleteRequireCompleteOperationReceipts() {
        val update = calendarUpdateBatch(before, target)
        assertTrue(update.operations.none { it.isYieldAllowed })
        val fixture = CalendarFixture(before)
        val results = fixture.applyBatch(update.operations)
        assertTrue(update.verifies(results))
        assertEquals("After", fixture.event[Events.TITLE])
        assertEquals(listOf("10"), fixture.reminders.values.map { it[Reminders.MINUTES] })
        assertFalse(update.verifies(results.copyOfRange(0, results.size - 1)))
        assertFalse(update.verifies(results.copyOf().apply { this[lastIndex] = ContentProviderResult(Events.CONTENT_URI) }))

        val removal = calendarDeleteBatch(before)
        val separateFixture = CalendarFixture(before)
        assertTrue(removal.verifies(separateFixture.applyBatch(removal.operations)))
        assertEquals(1, separateFixture.mutationCalls)
    }

    @Test fun changedEventCalendarParticipantsOrReminderFailBeforeAnyMutation() {
        val staleFixtures = listOf(
            CalendarFixture(before).apply { event[Events.TITLE] = "Changed elsewhere" },
            CalendarFixture(before).apply { event[Events.HAS_ATTENDEE_DATA] = "1" },
            CalendarFixture(before).apply { calendar[Calendars.CALENDAR_ACCESS_LEVEL] = Calendars.CAL_ACCESS_READ.toString() },
            CalendarFixture(before).apply { participantCount = 1 },
            CalendarFixture(before).apply { reminders.getValue(8L)[Reminders.MINUTES] = "20" },
            CalendarFixture(before).apply { reminders.remove(8L)?.let { reminders[18L] = it } },
        )
        for (batch in listOf(calendarUpdateBatch(before, target), calendarDeleteBatch(before))) {
            for (fixture in staleFixtures) {
                assertThrows(OperationApplicationException::class.java) { fixture.applyBatch(batch.operations) }
                assertEquals(0, fixture.mutationCalls)
            }
        }
    }
}

/** Exercises Android's actual ContentProviderOperation assertions and count checks. */
private class CalendarFixture(before: CalendarWriteEvidence) : ContentProvider() {
    val event = before.event.toMutableMap()
    val calendar = before.calendar.toMutableMap()
    var participantCount = before.participantCount
    val reminders = before.reminders.associate { reminder ->
        reminder.id to mutableMapOf<String, String?>(
            Reminders.EVENT_ID to before.eventId.toString(),
            Reminders.MINUTES to reminder.minutes.toString(),
            Reminders.METHOD to reminder.method.toString(),
        )
    }.toMutableMap()
    var mutationCalls = 0
        private set

    override fun onCreate(): Boolean = true
    override fun getType(uri: Uri): String? = null

    override fun query(
        uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?,
    ): Cursor {
        val rows = when (uri.pathSegments.first()) {
            Events.CONTENT_URI.lastPathSegment -> listOf(event)
            Calendars.CONTENT_URI.lastPathSegment -> listOf(calendar)
            Attendees.CONTENT_URI.lastPathSegment -> List(participantCount) { emptyMap<String, String?>() }
            Reminders.CONTENT_URI.lastPathSegment -> {
                val reminderId = uri.pathSegments.getOrNull(1)?.toLong()
                if (reminderId == null) reminders.values.toList() else listOfNotNull(reminders[reminderId])
            }
            else -> error("Unexpected URI ${uri.path}")
        }
        val columns = projection ?: arrayOf(Events._ID)
        return MatrixCursor(columns).apply { rows.forEach { row -> addRow(columns.map(row::get)) } }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri {
        check(uri == Reminders.CONTENT_URI)
        mutationCalls++
        val id = 10L
        reminders[id] = mutableMapOf(Reminders.MINUTES to values?.getAsString(Reminders.MINUTES))
        return ContentUris.withAppendedId(uri, id)
    }

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int {
        check(uri.pathSegments.first() == Events.CONTENT_URI.lastPathSegment)
        mutationCalls++
        event[Events.TITLE] = values?.getAsString(Events.TITLE)
        return 1
    }

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
        mutationCalls++
        return if (uri == Reminders.CONTENT_URI) reminders.size.also { reminders.clear() } else 1
    }
}
