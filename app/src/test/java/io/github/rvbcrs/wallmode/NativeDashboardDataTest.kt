package io.github.rvbcrs.wallmode

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

class NativeDashboardDataTest {
    @Test
    fun storeAppliesInitialStatesDiffsAndRemovals() {
        val store = EntityStateStore()
        val added = store.apply(JSONObject("""{"a":{"light.spot":{"s":"on","a":{"friendly_name":"Spot","brightness":128,"rgb_color":[255,128,0],"supported_color_modes":["xy"]},"c":"x","lc":1.0}}}"""))
        assertEquals(setOf("light.spot"), added)
        val spot = store["light.spot"]!!
        assertEquals("Spot", spot.name)
        assertEquals(50, spot.brightnessPercent)
        assertEquals(0xFF8000, spot.rgbColor)
        assertTrue(spot.isDimmable)

        store.apply(JSONObject("""{"c":{"light.spot":{"+":{"s":"off","a":{"friendly_name":"Spot"}},"-":{"a":["brightness","rgb_color"]}}}}"""))
        val off = store["light.spot"]!!
        assertFalse(off.isOn)
        assertNull(off.brightnessPercent)
        assertNull(off.rgbColor)
        assertEquals("Spot", off.name)

        // Diffs for unknown entities are ignored; removals report what they removed.
        assertEquals(emptySet<String>(), store.apply(JSONObject("""{"c":{"light.other":{"+":{"s":"on"}}}}""")))
        assertEquals(setOf("light.spot"), store.apply(JSONObject("""{"r":["light.spot"]}""")))
        assertNull(store["light.spot"])
    }

    @Test
    fun onOffLightsAreNotDimmableAndBrightnessIsClamped() {
        val store = EntityStateStore()
        store.apply(JSONObject("""{"a":{"light.plug":{"s":"on","a":{"supported_color_modes":["onoff"]}},"light.dim":{"s":"on","a":{"brightness":1,"supported_color_modes":["brightness"]}},"light.gone":{"s":"unavailable","a":{}}}}"""))
        assertFalse(store["light.plug"]!!.isDimmable)
        assertEquals(1, store["light.dim"]!!.brightnessPercent)
        assertFalse(store["light.gone"]!!.isAvailable)
    }

    @Test
    fun entityIdListParsing() {
        assertEquals(listOf("light.a", "light.b_2", "calendar.family"),
            EntityIds.parse(" light.a, Light.B_2\ncalendar.family;light.a, bogus, sensor., .x"))
    }

    @Test
    fun agendaParsesTimedAndAllDayEventsAndGroupsPerDay() {
        val zone = ZoneId.of("Europe/Amsterdam")
        val family = NativeAgenda.parse("calendar.family", """[
            {"start":{"dateTime":"2026-12-17T09:30:00+01:00"},"end":{"dateTime":"2026-12-17T10:00:00+01:00"},"summary":"Tandarts","location":"Berkel"},
            {"start":{"date":"2026-12-16"},"end":{"date":"2026-12-18"},"summary":"Vakantie"},
            {"start":{"dateTime":"2026-12-17T07:00:00Z"},"end":{"dateTime":"2026-12-17T08:00:00Z"},"summary":"Vroeg","location":null},
            {"start":{"date":"2026-12-25"},"end":{"date":"2026-12-26"},"summary":"Buiten bereik"},
            {"start":{"date":"2026-12-16"},"summary":"   "}
        ]""", zone)
        assertEquals(4, family.size)
        val vroeg = family.first { it.summary == "Vroeg" }
        assertEquals(LocalTime.of(8, 0), vroeg.startTime) // UTC converted to local time
        assertEquals("", vroeg.location) // Home Assistant sends JSON null, not "null"

        // Every day in range is kept, an empty one too, so "tomorrow" always shows.
        val days = NativeAgenda.group(family, LocalDate.of(2026, 12, 16), days = 3)
        assertEquals(listOf(LocalDate.of(2026, 12, 16), LocalDate.of(2026, 12, 17), LocalDate.of(2026, 12, 18)), days.map { it.date })
        assertTrue(days[2].events.isEmpty())
        assertEquals(listOf("Vakantie"), days[0].events.map { it.summary })
        assertEquals(listOf("Vakantie", "Vroeg", "Tandarts"), days[1].events.map { it.summary })
        assertEquals("Berkel", days[1].events.last().location)
    }

    @Test
    fun agendaDaysFollowHaCalendarView() {
        val friday = LocalDate.of(2026, 12, 18)
        assertEquals(7, NativeAgenda.daysFor("listWeek", friday))
        assertEquals(1, NativeAgenda.daysFor("dayGridDay", friday))
        assertEquals(14, NativeAgenda.daysFor("dayGridMonth", friday)) // the rest of December, today included
        assertEquals(1, NativeAgenda.daysFor("dayGridMonth", LocalDate.of(2026, 12, 31)))
        assertEquals(7, NativeAgenda.daysFor("somethingNew", friday))
    }

    @Test
    fun malformedCalendarBodiesYieldNoEvents() {
        assertTrue(NativeAgenda.parse("calendar.x", "{\"message\":\"Unauthorized\"}", ZoneId.of("UTC")).isEmpty())
        assertTrue(NativeAgenda.parse("calendar.x", "[{\"summary\":\"no start\"}]", ZoneId.of("UTC")).isEmpty())
    }

    @Test
    fun greetingFollowsTheHour() {
        mapOf(
            0 to R.string.greeting_night, 5 to R.string.greeting_night,
            6 to R.string.greeting_morning, 11 to R.string.greeting_morning,
            12 to R.string.greeting_afternoon, 17 to R.string.greeting_afternoon,
            18 to R.string.greeting_evening, 23 to R.string.greeting_evening,
        ).forEach { (hour, greeting) -> assertEquals("hour $hour", greeting, NativeAgenda.greetingFor(hour)) }
    }

    @Test
    fun emptyEntitySetIsNotSubscribed() {
        // Home Assistant reads an empty entity_ids filter as "every entity in the house".
        assertNull(entitySubscription(7, emptySet()))
        val message = entitySubscription(7, setOf("light.a"))!!
        assertEquals(7, message.getInt("id"))
        assertEquals("subscribe_entities", message.getString("type"))
        assertEquals("light.a", message.getJSONArray("entity_ids").getString(0))
    }

    @Test
    fun missingEntityIsUnavailable() {
        val missing = EntityState.missing("light.gone")
        assertFalse(missing.isAvailable)
        assertEquals("light.gone", missing.entityId)
    }
}
