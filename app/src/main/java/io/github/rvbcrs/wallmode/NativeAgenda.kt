package io.github.rvbcrs.wallmode

import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneId

internal data class AgendaEvent(
    val calendarId: String,
    val summary: String,
    val location: String,
    val startDate: LocalDate,
    /** Exclusive end day for all-day events; the end day for timed events. */
    val endDate: LocalDate,
    val startTime: LocalTime?,
    val endTime: LocalTime?,
) {
    val allDay: Boolean get() = startTime == null
}

internal data class AgendaDay(val date: LocalDate, val events: List<AgendaEvent>)

/** Parses Home Assistant's `/api/calendars/<entity_id>` responses and groups them per day. */
internal object NativeAgenda {
    /** Greeting for the clock card at [hour] (0–23). */
    fun greetingFor(hour: Int): Int = when (hour) {
        in 6..11 -> R.string.greeting_morning
        in 12..17 -> R.string.greeting_afternoon
        in 18..23 -> R.string.greeting_evening
        else -> R.string.greeting_night
    }


    /**
     * Days from [today] that HA's calendar card [view] covers: a week for `listWeek`, today for
     * `dayGridDay`, the rest of the month for `dayGridMonth`.
     */
    // ponytail: the month is listed from today, not drawn as HA's month grid with past days.
    fun daysFor(view: String, today: LocalDate): Int = when (view) {
        "dayGridDay" -> 1
        "dayGridMonth" -> today.lengthOfMonth() - today.dayOfMonth + 1
        else -> 7
    }

    fun parse(calendarId: String, body: String, zone: ZoneId): List<AgendaEvent> {
        val array = runCatching { JSONArray(body) }.getOrNull() ?: return emptyList()
        return (0 until array.length()).mapNotNull { index ->
            val event = array.optJSONObject(index) ?: return@mapNotNull null
            val start = event.optJSONObject("start") ?: return@mapNotNull null
            val end = event.optJSONObject("end") ?: start
            // isNull: Android's optString turns a JSON null into the text "null".
            val summary = event.text("summary").ifEmpty { return@mapNotNull null }
            val location = event.text("location")
            if (start.has("date")) {
                val startDate = runCatching { LocalDate.parse(start.getString("date")) }.getOrNull() ?: return@mapNotNull null
                val endDate = end.optString("date").let { runCatching { LocalDate.parse(it) }.getOrNull() }
                    ?: startDate.plusDays(1)
                AgendaEvent(calendarId, summary, location, startDate, maxOf(endDate, startDate.plusDays(1)), null, null)
            } else {
                val startAt = dateTime(start, zone) ?: return@mapNotNull null
                val endAt = dateTime(end, zone) ?: startAt
                AgendaEvent(calendarId, summary, location, startAt.toLocalDate(), endAt.toLocalDate(),
                    startAt.toLocalTime(), endAt.toLocalTime())
            }
        }
    }

    private fun dateTime(json: JSONObject, zone: ZoneId) =
        runCatching { OffsetDateTime.parse(json.getString("dateTime")).atZoneSameInstant(zone) }.getOrNull()

    /**
     * Every day from [today] for [days] days, each with its events (none on a free day). All-day
     * events appear on every day they cover; timed events on their start day only. All-day first,
     * then by start time.
     */
    fun group(events: List<AgendaEvent>, today: LocalDate, days: Int): List<AgendaDay> =
        (0 until days).map { today.plusDays(it.toLong()) }.map { day ->
            val onDay = events.filter { e ->
                if (e.allDay) !day.isBefore(e.startDate) && day.isBefore(e.endDate) else e.startDate == day
            }.distinctBy { listOf(it.summary, it.startDate, it.startTime, it.calendarId) }
                .sortedWith(compareBy<AgendaEvent>({ !it.allDay }, { it.startTime }, { it.summary }))
            AgendaDay(day, onDay)
        }
}

private fun JSONObject.text(key: String): String = if (isNull(key)) "" else optString(key).trim()
