package dev.noema.device

import android.content.ContentProviderOperation
import android.content.ContentProviderResult
import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.net.Uri
import android.provider.CalendarContract
import android.provider.CalendarContract.Attendees
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.Reminders

internal data class CalendarProviderIdentity(
    val authority: String,
    val packageName: String,
    val component: String,
    val system: Boolean,
) {
    // CalendarProvider2 wraps the entire non-yielding batch in a SQLite transaction.
    val supportsConditionalWrites: Boolean get() =
        system && authority == CalendarContract.AUTHORITY && packageName == "com.android.providers.calendar" &&
            component == "com.android.providers.calendar.CalendarProvider2"
}

@kotlinx.serialization.Serializable
internal data class CalendarReminderRow(val id: Long, val minutes: Int, val method: Int)

@kotlinx.serialization.Serializable
internal data class CalendarWriteEvidence(
    val eventId: Long,
    val calendarId: Long,
    val event: Map<String, String?>,
    val calendar: Map<String, String?>,
    val participantCount: Int,
    val reminders: List<CalendarReminderRow>,
) {
    val allowsAutomaticMutation: Boolean get() {
        val organizer = event[Events.ORGANIZER]
        val owner = calendar[Calendars.OWNER_ACCOUNT]
        val account = calendar[Calendars.ACCOUNT_NAME]
        val ownsCalendar = !account.isNullOrBlank() &&
            (owner == account || (owner.isNullOrBlank() && calendar[Calendars.ACCOUNT_TYPE] == CalendarContract.ACCOUNT_TYPE_LOCAL))
        return participantCount == 0 && event[Events.HAS_ATTENDEE_DATA] == "0" &&
            event[Events.ORIGINAL_ID] == null && event[Events.ORIGINAL_SYNC_ID] == null &&
            ownsCalendar && (organizer.isNullOrBlank() || organizer == owner)
    }
}

internal class CalendarMutationBatch(
    steps: List<Pair<ContentProviderOperation, Int?>>,
) {
    val operations = ArrayList(steps.map { it.first })
    // Every assertion/mutation returns its exact count. Only a reminder insert returns a URI.
    private val counts = steps.map { it.second }

    fun verifies(results: Array<ContentProviderResult>): Boolean {
        if (results.size != counts.size) return false
        return results.indices.all { index ->
            val result = results[index]
            val count = counts[index]
            if (count != null) result.count == count else isReminderUri(result.uri)
        }
    }
}

internal fun calendarUpdateBatch(before: CalendarWriteEvidence, target: CalendarEventEvidence) =
    CalendarMutationBatch(buildList {
        addAll(calendarConditions(before))
        add(ContentProviderOperation.newUpdate(ContentUris.withAppendedId(Events.CONTENT_URI, before.eventId))
            .withValues(calendarValues(before.calendarId, target)).expected(1))
        add(ContentProviderOperation.newDelete(Reminders.CONTENT_URI)
            .withSelection("${Reminders.EVENT_ID}=?", arrayOf(before.eventId.toString()))
            .expected(before.reminders.size))
        target.reminderMinutes?.let {
            add(ContentProviderOperation.newInsert(Reminders.CONTENT_URI)
                .withValue(Reminders.EVENT_ID, before.eventId).withValues(reminderValues(it)).build() to null)
        }
    })

internal fun calendarDeleteBatch(before: CalendarWriteEvidence) =
    CalendarMutationBatch(calendarConditions(before) + ContentProviderOperation
        .newDelete(ContentUris.withAppendedId(Events.CONTENT_URI, before.eventId)).expected(1))

private fun calendarConditions(before: CalendarWriteEvidence): List<Pair<ContentProviderOperation, Int?>> = buildList {
    add(assertRow(ContentUris.withAppendedId(Calendars.CONTENT_URI, before.calendarId), before.calendar).expected(1))
    add(assertRow(ContentUris.withAppendedId(Events.CONTENT_URI, before.eventId), before.event).expected(1))
    add(ContentProviderOperation.newAssertQuery(Attendees.CONTENT_URI)
        .withSelection("${Attendees.EVENT_ID}=?", arrayOf(before.eventId.toString()))
        .withValue(Attendees.EVENT_ID, before.eventId).expected(before.participantCount))
    add(ContentProviderOperation.newAssertQuery(Reminders.CONTENT_URI)
        .withSelection("${Reminders.EVENT_ID}=?", arrayOf(before.eventId.toString()))
        .withValue(Reminders.EVENT_ID, before.eventId).expected(before.reminders.size))
    before.reminders.forEach { row ->
        add(assertRow(ContentUris.withAppendedId(Reminders.CONTENT_URI, row.id), mapOf(
            Reminders.EVENT_ID to before.eventId.toString(),
            Reminders.MINUTES to row.minutes.toString(),
            Reminders.METHOD to row.method.toString(),
        )).expected(1))
    }
}

private fun assertRow(uri: Uri, values: Map<String, String?>): ContentProviderOperation.Builder =
    ContentProviderOperation.newAssertQuery(uri).withValues(ContentValues(values.size).apply {
        values.forEach { (name, value) -> put(name, value) }
    })

private fun ContentProviderOperation.Builder.expected(count: Int): Pair<ContentProviderOperation, Int> =
    withExpectedCount(count).build() to count

private fun isReminderUri(uri: Uri?): Boolean =
    uri != null && uri.scheme == ContentResolver.SCHEME_CONTENT && uri.authority == CalendarContract.AUTHORITY &&
        uri.pathSegments.dropLast(1) == Reminders.CONTENT_URI.pathSegments &&
        uri.lastPathSegment?.toLongOrNull()?.let { it > 0 } == true
