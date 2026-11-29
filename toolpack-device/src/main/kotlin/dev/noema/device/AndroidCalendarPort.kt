package dev.noema.device

import android.Manifest
import android.content.ContentProviderOperation
import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.OperationApplicationException
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.database.Cursor
import android.provider.CalendarContract
import android.provider.CalendarContract.Attendees
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.Reminders
import dev.noema.skills.CalendarEntry
import dev.noema.skills.CalendarOperation
import dev.noema.skills.CalendarOutcome
import dev.noema.skills.SessionScope
import dev.noema.skills.SkillFailureCode
import dev.noema.skills.SkillUiPayload
import dev.noema.skills.ToolEffectState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.UUID

data class DeviceCalendar(val ref: String, val title: String, val accountLabel: String, val writable: Boolean)

internal sealed interface CalendarActionResult {
    data class Receipt(val receipt: SkillUiPayload.CalendarReceipt) : CalendarActionResult
    data class Failed(val code: SkillFailureCode, val message: String, val effect: ToolEffectState) : CalendarActionResult
}

/** Only the calendar explicitly selected by the user can be resolved from a tool call. */
class AndroidCalendarPort(context: Context) {
    private data class Account(
        val id: Long, val account: String, val type: String, val owner: String,
        val title: String, val level: Int, val maxAlerts: Int, val methods: String?, val fields: Map<String, String?>,
    ) {
        val ref: String = MessageDigest.getInstance("SHA-256").digest(
            listOf(id.toString(), account, type, owner).joinToString("") { "${it.length}:$it" }.encodeToByteArray(),
        ).joinToString("") { "%02x".format(it) }
        val writable get() = level >= Calendars.CAL_ACCESS_CONTRIBUTOR
        val visible get() = DeviceCalendar(ref, title, account, writable)
        fun canAlert() = maxAlerts > 0 && methods?.split(',')?.any { it.trim() == ALERT_METHOD.toString() } == true
    }

    private data class EventSnapshot(val observed: CalendarObserved, val preimage: CalendarWriteEvidence?)
    private data class KnownEvent(val conversation: String, val calendarRef: String, val snapshot: EventSnapshot)
    private val app = context.applicationContext
    private val resolver get() = app.contentResolver
    private val mutex = Mutex()
    private val events = linkedMapOf<String, KnownEvent>()
    @Volatile private var selection: DeviceCalendar? = null
    val selectedCalendar: DeviceCalendar? get() = selection

    fun hasReadPermission(): Boolean = app.checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED
    fun hasWritePermission(): Boolean = app.checkSelfPermission(Manifest.permission.WRITE_CALENDAR) == PackageManager.PERMISSION_GRANTED

    suspend fun calendars(): List<DeviceCalendar> = locked {
        if (!hasReadPermission()) return@locked emptyList()
        provider { accounts().map { it.visible } }.orEmpty()
    }

    /** Called only from the local calendar picker. Passing null clears the selection. */
    suspend fun select(ref: String?): Boolean = locked {
        val next = if (ref == null) null else {
            if (!hasReadPermission()) return@locked false
            provider { accounts().singleOrNull { it.ref == ref } }?.visible ?: return@locked false
        }
        synchronized(events) {
            if (selection?.ref != next?.ref) events.clear()
            selection = next
        }
        true
    }

    /** Read only the local, previously observed event metadata for a confirmation page. */
    fun confirmationLabel(eventRef: String, conversationId: String): String? {
        val snapshot = knownSelection(eventRef, conversationId)?.snapshot ?: return null
        val event = snapshot.observed.event
        val style = if (event.allDay) DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)
        else DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM)
        val from = style.withZone(ZoneId.of(event.zoneId)).format(Instant.ofEpochMilli(event.startUtc))
        val to = style.withZone(ZoneId.of(event.endZoneId)).format(Instant.ofEpochMilli(event.endUtc))
        val timing = if (event.allDay) "$from 至 $to（不含结束日）"
        else "$from (${event.zoneId}) 至 $to (${event.endZoneId})"
        val reminders = snapshot.observed.alerts
        val reminderLabel = if (reminders.isEmpty()) "无提醒" else "提前 ${reminders.joinToString("、") { it.minutes.toString() }} 分钟提醒"
        return "${observableTitle(event.title)} · $timing · $reminderLabel"
    }

    /** A UI user action can launch this intent only when the exact event and a system handler still resolve. */
    suspend fun calendarViewIntent(eventRef: String, conversationId: String): Intent? = locked {
        val known = knownSelection(eventRef, conversationId) ?: return@locked null
        val account = active(known.calendarRef, write = false) ?: return@locked null
        val actual = provider { readEvent(account, known.snapshot.observed.id, known.snapshot.preimage != null) }
            ?: return@locked null
        if (actual != known.snapshot) return@locked null
        val intent = Intent(Intent.ACTION_VIEW, ContentUris.withAppendedId(Events.CONTENT_URI, actual.observed.id))
        intent.takeIf { it.resolveActivity(app.packageManager) != null }
    }

    internal suspend fun query(scope: SessionScope.Persistent, args: CalendarQueryArgs): CalendarActionResult = locked {
        val duration = runCatching { Math.subtractExact(args.toUtc, args.fromUtc) }.getOrNull()
        if (duration == null || duration !in 1..366 * DAY_MS) return@locked invalid("日历查询时间范围无效")
        val account = active(args.calendarRef, write = false) ?: return@locked unavailable()
        val strict = if (supportsConditionalWrites()) provider { queryEvents(account, args, capturePreimage = true) } else null
        val (events, count) = strict ?: provider { queryEvents(account, args, capturePreimage = false) } ?: return@locked unavailable()
        receipt(CalendarOperation.Query, events.map { record(scope, account, it) }, count, CalendarOutcome.Observed)
    }

    internal suspend fun create(scope: SessionScope.Persistent, args: CalendarCreateArgs): CalendarActionResult = locked {
        val target = args.event.normalized() ?: return@locked invalid("日历事件内容、时区或提醒设置无效")
        val account = active(args.calendarRef, write = true) ?: return@locked unavailable()
        if (target.reminderMinutes != null && !account.canAlert()) return@locked invalid("所选日历不支持此提醒类型")
        val operations = arrayListOf(ContentProviderOperation.newInsert(Events.CONTENT_URI)
            .withValues(calendarValues(account.id, target)).build())
        target.reminderMinutes?.let {
            operations += ContentProviderOperation.newInsert(Reminders.CONTENT_URI)
                .withValueBackReference(Reminders.EVENT_ID, 0)
                .withValues(reminderValues(it)).build()
        }
        currentCoroutineContext().ensureActive()
        withContext(NonCancellable) {
            val returned = provider { resolver.applyBatch(CalendarContract.AUTHORITY, operations).firstOrNull()?.uri }
            val id = returned?.takeIf { uri ->
                uri.scheme == ContentResolver.SCHEME_CONTENT && uri.authority == CalendarContract.AUTHORITY &&
                    uri.pathSegments.dropLast(1) == Events.CONTENT_URI.pathSegments
            }?.lastPathSegment?.toLongOrNull()?.takeIf { it > 0L } ?: return@withContext effectUnknown()
            verify(scope, account, id, target, CalendarOperation.Create)
        }
    }

    internal suspend fun update(scope: SessionScope.Persistent, args: CalendarUpdateArgs): CalendarActionResult = locked {
        val target = args.event.normalized() ?: return@locked invalid("日历事件内容、时区或提醒设置无效")
        val account = active(args.calendarRef, write = true) ?: return@locked unavailable()
        if (target.reminderMinutes != null && !account.canAlert()) return@locked invalid("所选日历不支持此提醒类型")
        val previous = known(scope, account, args.eventRef) ?: return@locked invalid("事件引用已过期，请重新查询")
        val before = previous.preimage?.takeIf { supportsConditionalWrites() && it.allowsAutomaticMutation }
            ?: return@locked manual()
        if (before.calendar != account.fields) return@locked dropChangedEvent(args.eventRef)
        currentCoroutineContext().ensureActive()
        withContext(NonCancellable) {
            synchronized(events) { events.remove(args.eventRef) }
            applyMutation(calendarUpdateBatch(before, target))?.let { return@withContext it }
            verify(scope, account, before.eventId, target, CalendarOperation.Update)
        }
    }

    internal suspend fun delete(scope: SessionScope.Persistent, args: CalendarDeleteArgs): CalendarActionResult = locked {
        val account = active(args.calendarRef, write = true) ?: return@locked unavailable()
        val previous = known(scope, account, args.eventRef) ?: return@locked invalid("事件引用已过期，请重新查询")
        val before = previous.preimage?.takeIf { supportsConditionalWrites() && it.allowsAutomaticMutation }
            ?: return@locked manual()
        if (before.calendar != account.fields) return@locked dropChangedEvent(args.eventRef)
        currentCoroutineContext().ensureActive()
        withContext(NonCancellable) {
            synchronized(events) { events.remove(args.eventRef) }
            applyMutation(calendarDeleteBatch(before))?.let { return@withContext it }
            val absent = provider {
                if (active(account.ref, write = false) == null || !supportsConditionalWrites()) return@provider false
                val eventUri = ContentUris.withAppendedId(Events.CONTENT_URI, before.eventId)
                resolver.query(eventUri, arrayOf(Events._ID), "${Events.DELETED}=0", null, null)
                    ?.use { !it.moveToFirst() } == true
            }
            if (absent != true) return@withContext effectUnknown()
            receipt(CalendarOperation.Delete, listOf(entry(args.eventRef, previous.observed)), 1, CalendarOutcome.Verified)
        }
    }

    private fun applyMutation(batch: CalendarMutationBatch): CalendarActionResult.Failed? = try {
        val result = resolver.applyBatch(CalendarContract.AUTHORITY, batch.operations)
        if (batch.verifies(result)) null else effectUnknown()
    } catch (failure: OperationApplicationException) {
        // CalendarProvider2 rolls back a failed batch when all steps prohibit yielding.
        if (failure.numSuccessfulYieldPoints == 0) changed() else effectUnknown()
    } catch (_: Exception) {
        effectUnknown()
    }

    private fun supportsConditionalWrites(): Boolean {
        val peer = app.packageManager.resolveContentProvider(CalendarContract.AUTHORITY, 0) ?: return false
        return CalendarProviderIdentity(CalendarContract.AUTHORITY, peer.packageName, peer.name,
            peer.applicationInfo.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0,
        ).supportsConditionalWrites
    }

    private fun verify(
        scope: SessionScope.Persistent, account: Account, id: Long, target: CalendarEventEvidence, operation: CalendarOperation,
    ): CalendarActionResult {
        val readBack = provider {
            val current = active(account.ref, write = false) ?: return@provider null
            if (operation == CalendarOperation.Update) {
                if (!supportsConditionalWrites()) return@provider null
                return@provider readEvent(current, id, capturePreimage = true)
                    ?.takeIf { it.preimage?.allowsAutomaticMutation == true }
            }
            val strict = if (supportsConditionalWrites()) provider { readEvent(current, id, capturePreimage = true) } else null
            strict ?: readEvent(current, id)
        } ?: return effectUnknown()
        if (!readBack.observed.verifies(id, account.id, target) || readBack.preimage?.participantCount?.let { it != 0 } == true) {
            return effectUnknown()
        }
        return receipt(operation, listOf(record(scope, account, readBack)), 1, CalendarOutcome.Verified)
    }

    private fun active(ref: String, write: Boolean): Account? {
        if (selection?.ref != ref || !hasReadPermission() || (write && !hasWritePermission())) return null
        return provider { accounts().singleOrNull { it.ref == ref && (!write || it.writable) } }
    }

    private fun accounts(): List<Account> {
        return resolver.query(Calendars.CONTENT_URI, ACCOUNT_COLUMNS, "${Calendars.CALENDAR_ACCESS_LEVEL}>=?",
            arrayOf(Calendars.CAL_ACCESS_READ.toString()), "${Calendars.CALENDAR_DISPLAY_NAME} ASC")?.use { rows ->
            buildList {
                while (size < 256 && rows.moveToNext()) {
                    val id = rows.getLong(0)
                    val account = rows.getString(1)?.takeIf(String::isNotBlank) ?: continue
                    val type = rows.getString(2)?.takeIf(String::isNotBlank) ?: continue
                    val owner = rows.getString(3)?.takeIf(String::isNotBlank) ?: account
                    val title = rows.getString(4)?.takeIf(String::isNotBlank) ?: continue
                    if (id > 0L) add(Account(id, account, type, owner, title.take(128), rows.getInt(5), rows.getInt(6),
                        rows.getString(7), rows.beforeImage(ACCOUNT_COLUMNS)))
                }
            }
        } ?: throw IllegalStateException("Calendar query not available")
    }

    private fun known(scope: SessionScope.Persistent, account: Account, ref: String): EventSnapshot? =
        knownSelection(ref, scope.turn.conversationId)?.takeIf { it.calendarRef == account.ref }?.snapshot

    private fun knownSelection(ref: String, conversationId: String): KnownEvent? = synchronized(events) {
        events[ref]?.takeIf {
            conversationId.isNotBlank() && it.conversation == conversationId && it.calendarRef == selection?.ref
        }
    }

    private fun queryEvents(account: Account, args: CalendarQueryArgs, capturePreimage: Boolean): Pair<List<EventSnapshot>, Int>? =
        resolver.query(
            Events.CONTENT_URI, if (capturePreimage) EVENT_PREIMAGE_COLUMNS else EVENT_COLUMNS,
            "${Events.CALENDAR_ID}=? AND ${Events.DELETED}=0 AND ${Events.DTSTART}>=? AND ${Events.DTSTART}<?",
            arrayOf(account.id.toString(), args.fromUtc.toString(), args.toUtc.toString()),
            "${Events.DTSTART} ASC, ${Events._ID} ASC",
        )?.use { rows ->
            val entries = buildList {
                while (size < 3 && rows.moveToNext()) add(snapshot(account, rows, capturePreimage))
            }
            entries to rows.count
        }

    private fun readEvent(account: Account, eventId: Long, capturePreimage: Boolean = false): EventSnapshot? {
        val cursor = resolver.query(
            ContentUris.withAppendedId(Events.CONTENT_URI, eventId),
            if (capturePreimage) EVENT_PREIMAGE_COLUMNS else EVENT_COLUMNS,
            "${Events.CALENDAR_ID}=? AND ${Events.DELETED}=0", arrayOf(account.id.toString()), null,
        ) ?: throw IllegalStateException("Calendar did not supply a readback cursor")
        val row = cursor.use { rows ->
            if (!rows.moveToFirst()) return null
            snapshot(account, rows, capturePreimage).also {
                if (rows.moveToNext()) throw IllegalStateException("Calendar returned ambiguous event identities")
            }
        }
        check(row.observed.id == eventId) { "Calendar identity changed" }
        return row
    }

    private fun snapshot(account: Account, rows: Cursor, capturePreimage: Boolean): EventSnapshot {
        val event = readCalendarEvent(rows)
        check(event.calendarId == account.id) { "Calendar identity changed" }
        if (!capturePreimage) return EventSnapshot(event.withAlerts(alerts(event.id)), null)
        val reminders = reminderRows(event.id)
        val participantCount = resolver.query(Attendees.CONTENT_URI, arrayOf(Attendees._ID),
            "${Attendees.EVENT_ID}=?", arrayOf(event.id.toString()), null)?.use { it.count }
            ?: throw IllegalStateException("Attendee query not available")
        val before = CalendarWriteEvidence(event.id, account.id, rows.beforeImage(EVENT_PREIMAGE_COLUMNS), account.fields,
            participantCount, reminders)
        val alerts = reminders.map { CalendarAlert(it.minutes, it.method) }
            .sortedWith(compareBy(CalendarAlert::minutes, CalendarAlert::method))
        return EventSnapshot(event.withAlerts(alerts), before)
    }

    private fun reminderRows(eventId: Long): List<CalendarReminderRow> =
        resolver.query(Reminders.CONTENT_URI, arrayOf(Reminders._ID, Reminders.MINUTES, Reminders.METHOD),
            "${Reminders.EVENT_ID}=?", arrayOf(eventId.toString()), "${Reminders._ID} ASC")?.use { rows ->
            check(rows.count <= 32) { "Calendar has too many reminders" }
            buildList {
                while (rows.moveToNext()) {
                    check(!rows.isNull(0) && !rows.isNull(1) && !rows.isNull(2)) { "Calendar returned an incomplete reminder" }
                    add(CalendarReminderRow(rows.getLong(0), rows.getInt(1), rows.getInt(2)))
                }
            }
        } ?: throw IllegalStateException("Reminder query not available")

    private fun alerts(eventId: Long): List<CalendarAlert> =
        resolver.query(Reminders.CONTENT_URI, arrayOf(Reminders.MINUTES, Reminders.METHOD), "${Reminders.EVENT_ID}=?",
            arrayOf(eventId.toString()), "${Reminders.MINUTES}, ${Reminders.METHOD}")?.use { rows ->
            buildList {
                while (rows.moveToNext()) {
                    if (size == 32) throw IllegalStateException("Calendar has too many reminders")
                    add(CalendarAlert(rows.getInt(0), rows.getInt(1)))
                }
            }
        } ?: throw IllegalStateException("Reminder query not available")

    private fun record(scope: SessionScope.Persistent, account: Account, snapshot: EventSnapshot): CalendarEntry {
        val ref = UUID.randomUUID().toString()
        synchronized(events) {
            if (events.size >= 256) events.remove(events.keys.first())
            events[ref] = KnownEvent(scope.turn.conversationId, account.ref, snapshot)
        }
        return entry(ref, snapshot.observed)
    }

    private fun entry(ref: String, observed: CalendarObserved) = observed.event.let {
        CalendarEntry(ref, observableTitle(it.title), it.startUtc, it.endUtc, it.zoneId, it.allDay)
    }

    private fun receipt(operation: CalendarOperation, items: List<CalendarEntry>, count: Int, outcome: CalendarOutcome) =
        CalendarActionResult.Receipt(SkillUiPayload.CalendarReceipt(
            operation, items, count, System.currentTimeMillis().takeIf { outcome == CalendarOutcome.Verified },
            outcome, UUID.randomUUID().toString(),
        ))

    private suspend fun <T> locked(block: suspend () -> T): T = withContext(Dispatchers.IO) { mutex.withLock { block() } }

    private inline fun <T> provider(block: () -> T): T? = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    private fun unavailable() = CalendarActionResult.Failed(SkillFailureCode.Unavailable, "所选日历或系统权限不可用", ToolEffectState.NotDispatched)
    private fun invalid(message: String) = CalendarActionResult.Failed(SkillFailureCode.InvalidArguments, message, ToolEffectState.NotDispatched)
    private fun changed() = CalendarActionResult.Failed(SkillFailureCode.VerificationFailed, "日历条件已变更，请重新查询并确认", ToolEffectState.NotDispatched)
    private fun dropChangedEvent(eventRef: String): CalendarActionResult.Failed {
        synchronized(events) { events.remove(eventRef) }
        return changed()
    }
    private fun manual() = CalendarActionResult.Failed(SkillFailureCode.Unavailable,
        "此事件需要手动操作，请从日历卡片打开系统日历", ToolEffectState.NotDispatched)
    private fun effectUnknown() = CalendarActionResult.Failed(SkillFailureCode.EffectUnknown, "日历操作结果无法核验，请查看原日历", ToolEffectState.EffectUnknown)
}

internal val EVENT_COLUMNS = arrayOf(
    Events._ID, Events.CALENDAR_ID, Events.TITLE, Events.DTSTART, Events.DTEND, Events.EVENT_TIMEZONE, Events.EVENT_END_TIMEZONE,
    Events.DURATION, Events.ALL_DAY, Events.RRULE, Events.RDATE, Events.EXDATE, Events.EXRULE, Events.HAS_ATTENDEE_DATA,
)

private val ACCOUNT_COLUMNS = arrayOf(
    Calendars._ID, Calendars.ACCOUNT_NAME, Calendars.ACCOUNT_TYPE, Calendars.OWNER_ACCOUNT,
    Calendars.CALENDAR_DISPLAY_NAME, Calendars.CALENDAR_ACCESS_LEVEL, Calendars.MAX_REMINDERS, Calendars.ALLOWED_REMINDERS,
)

private val EVENT_PREIMAGE_COLUMNS = EVENT_COLUMNS + arrayOf(
    Events.DELETED, Events.EVENT_LOCATION, Events.DESCRIPTION, Events.STATUS, Events.ACCESS_LEVEL, Events.AVAILABILITY,
    Events.HAS_ALARM, Events.HAS_EXTENDED_PROPERTIES, Events.EVENT_COLOR, Events.EVENT_COLOR_KEY, Events.ORGANIZER,
    Events.SELF_ATTENDEE_STATUS, Events.GUESTS_CAN_MODIFY, Events.GUESTS_CAN_INVITE_OTHERS, Events.GUESTS_CAN_SEE_GUESTS,
    Events.ORIGINAL_ID, Events.ORIGINAL_SYNC_ID, Events.ORIGINAL_INSTANCE_TIME, Events.ORIGINAL_ALL_DAY, Events._SYNC_ID,
)

private fun Cursor.beforeImage(columns: Array<String>): Map<String, String?> =
    columns.associateWith { getString(getColumnIndexOrThrow(it)) }

internal fun calendarValues(calendarId: Long, event: CalendarEventEvidence) = ContentValues().apply {
    put(Events.CALENDAR_ID, calendarId)
    put(Events.TITLE, event.title)
    put(Events.DTSTART, event.startUtc)
    put(Events.EVENT_TIMEZONE, event.zoneId)
    put(Events.EVENT_END_TIMEZONE, event.zoneId)
    put(Events.ALL_DAY, if (event.allDay) 1 else 0)
    put(Events.HAS_ALARM, if (event.reminderMinutes == null) 0 else 1)
    put(Events.HAS_ATTENDEE_DATA, 0)
    if (event.recurrence == null) {
        put(Events.DTEND, event.endUtc)
        putNull(Events.DURATION)
        putNull(Events.RRULE)
    } else {
        putNull(Events.DTEND)
        val duration = event.endUtc - event.startUtc
        put(Events.DURATION, if (event.allDay) "P${duration / DAY_MS}D" else Duration.ofMillis(duration).toString())
        put(Events.RRULE, event.recurrence)
    }
    putNull(Events.RDATE)
    putNull(Events.EXDATE)
    putNull(Events.EXRULE)
}

internal fun reminderValues(minutes: Int) = ContentValues().apply {
    put(Reminders.MINUTES, minutes)
    put(Reminders.METHOD, Reminders.METHOD_ALERT)
}

internal fun readCalendarEvent(row: Cursor): CalendarObserved {
    val id = row.getLong(0)
    val calendarId = row.getLong(1)
    val title = row.getString(2).orEmpty()
    require(!row.isNull(3) && id > 0 && calendarId > 0)
    val start = row.getLong(3)
    val end = if (row.isNull(4)) {
        Math.addExact(start, durationMillis(row.getString(7).orEmpty()) ?: throw IllegalStateException("Missing event duration"))
    } else {
        row.getLong(4)
    }
    val zone = row.getString(5)?.takeIf(::knownZone) ?: throw IllegalStateException("Unknown event zone")
    val endZone = row.getString(6)?.also { require(knownZone(it)) } ?: zone
    val allDay = row.getInt(8) == 1
    require(end >= start)
    if (allDay) require(zone == "UTC" && endZone == "UTC" && start % DAY_MS == 0L && end % DAY_MS == 0L && end > start)
    return CalendarObserved(
        id, calendarId, CalendarEventEvidence(title, start, end, zone, allDay, null, row.getString(9),
            row.getString(10), row.getString(11), row.getString(12), endZone),
        if (row.isNull(13)) -1 else row.getInt(13), emptyList(),
    )
}

private fun CalendarObserved.withAlerts(alerts: List<CalendarAlert>) = copy(
    alerts = alerts, event = event.copy(reminderMinutes = alerts.singleOrNull()?.takeIf { it.method == ALERT_METHOD }?.minutes),
)

private fun observableTitle(title: String): String {
    val label = title.filterNot { it.isISOControl() || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' }
        .trim().ifEmpty { "未命名事件" }
    val codePoints = minOf(label.codePointCount(0, label.length), 256)
    return label.substring(0, label.offsetByCodePoints(0, codePoints))
}
