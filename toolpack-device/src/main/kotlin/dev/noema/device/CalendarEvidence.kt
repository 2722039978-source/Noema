package dev.noema.device

import kotlinx.serialization.Serializable
import java.time.Duration
import java.time.ZoneId
import java.util.Locale

@Serializable
enum class CalendarFrequency { Daily, Weekly, Monthly, Yearly }

@Serializable
data class CalendarRepeat(val frequency: CalendarFrequency, val count: Int)

@Serializable
data class CalendarEventInput(
    val title: String,
    val startUtc: Long,
    val endUtc: Long,
    val zoneId: String,
    val allDay: Boolean = false,
    val reminderMinutes: Int? = null,
    val repeat: CalendarRepeat? = null,
    val description: String? = null,
    val location: String? = null,
)

@kotlinx.serialization.Serializable
internal data class CalendarEventEvidence(
    val title: String,
    val startUtc: Long,
    val endUtc: Long,
    val zoneId: String,
    val allDay: Boolean,
    val reminderMinutes: Int?,
    val recurrence: String?,
    val recurrenceDates: String? = null,
    val recurrenceExceptions: String? = null,
    val recurrenceExceptionRule: String? = null,
    val endZoneId: String = zoneId,
    val description: String? = null,
    val location: String? = null,
)

@kotlinx.serialization.Serializable
internal data class CalendarAlert(val minutes: Int, val method: Int)

@kotlinx.serialization.Serializable
internal data class CalendarObserved(
    val id: Long,
    val calendarId: Long,
    val event: CalendarEventEvidence,
    val shared: Int,
    val alerts: List<CalendarAlert>,
) {
    fun verifies(expectedId: Long, expectedCalendar: Long, expected: CalendarEventEvidence): Boolean {
        val expectedAlerts = expected.reminderMinutes?.let { listOf(CalendarAlert(it, ALERT_METHOD)) }.orEmpty()
        return id == expectedId && calendarId == expectedCalendar && shared == 0 && alerts == expectedAlerts &&
            event == expected
    }
}

internal const val DAY_MS = 86_400_000L
internal const val ALERT_METHOD = 1

internal fun CalendarEventInput.normalized(): CalendarEventEvidence? {
    if (title.isBlank() || title.codePointCount(0, title.length) > 256 || title.any(Char::isISOControl)) return null
    if (description != null && (description.length > 4000 || description.any { it.isISOControl() && it !in "\r\n\t" })) return null
    if (location != null && (location.length > 256 || location.any(Char::isISOControl))) return null
    val duration = runCatching { Math.subtractExact(endUtc, startUtc) }.getOrNull() ?: return null
    if (duration !in 1L..31 * DAY_MS) return null
    if (!knownZone(zoneId)) return null
    if (allDay && (zoneId != "UTC" || startUtc % DAY_MS != 0L || endUtc % DAY_MS != 0L)) return null
    if (reminderMinutes != null && reminderMinutes !in 0..10_080) return null
    if (repeat != null && (repeat.count !in 2..366 || duration % 1000L != 0L)) return null
    val recurrence = repeat?.let { "FREQ=${it.frequency.name.uppercase(Locale.ROOT)};COUNT=${it.count}" }
    return CalendarEventEvidence(title, startUtc, endUtc, zoneId, allDay, reminderMinutes, recurrence,
        description = description?.ifEmpty { null }, location = location?.ifEmpty { null })
}

private val knownZones = ZoneId.getAvailableZoneIds() + "UTC"

internal fun knownZone(id: String): Boolean = id in knownZones

private val legacyDuration = Regex("\\+?P([0-9]{1,10})([SW])")

internal fun durationMillis(encoded: String): Long? {
    val iso = runCatching { Duration.parse(encoded).toMillis() }.getOrNull()
    if (iso != null) return iso.takeIf { it > 0L }
    val legacy = legacyDuration.matchEntire(encoded) ?: return null
    val multiplier = if (legacy.groupValues[2] == "W") 7 * DAY_MS else 1000L
    return runCatching { Math.multiplyExact(legacy.groupValues[1].toLong(), multiplier) }
        .getOrNull()?.takeIf { it > 0L }
}
