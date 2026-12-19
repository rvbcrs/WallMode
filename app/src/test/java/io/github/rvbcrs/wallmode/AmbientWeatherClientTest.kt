package io.github.rvbcrs.wallmode

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AmbientWeatherClientTest {
    @Test
    fun mapsRepresentativeWmoCodes() {
        assertEquals("Clear", AmbientWeatherClient.conditionFor(0))
        assertEquals("Rain", AmbientWeatherClient.conditionFor(63))
        assertEquals("Thunderstorms", AmbientWeatherClient.conditionFor(95))
    }

    @Test
    fun homeAssistantWeatherEntityBecomesAmbientWeather() {
        val station = JSONObject("""{"entity_id":"weather.iwarns60","state":"partlycloudy",
            "attributes":{"temperature":6.4,"temperature_unit":"°C","friendly_name":"IWARNS60"}}""")
        val day = AmbientWeatherClient.fromHomeAssistant(station, JSONObject("""{"state":"above_horizon"}"""))
        assertEquals(6, day.temperatureC)
        assertEquals(2, day.weatherCode)
        assertTrue(day.isDay)
        assertEquals("IWARNS60", day.location)
        assertEquals("Partly cloudy", day.condition)

        assertFalse(AmbientWeatherClient.fromHomeAssistant(station, JSONObject("""{"state":"below_horizon"}""")).isDay)
        // Without sun.sun only a clear night counts as night.
        assertTrue(AmbientWeatherClient.fromHomeAssistant(station, null).isDay)
        val clearNight = JSONObject("""{"state":"clear-night","attributes":{"temperature":-1,"temperature_unit":"°C"}}""")
        assertFalse(AmbientWeatherClient.fromHomeAssistant(clearNight, null).isDay)
        assertEquals(0, AmbientWeatherClient.fromHomeAssistant(clearNight, null).weatherCode)
    }

    @Test
    fun homeAssistantConditionsAndUnits() {
        fun code(condition: String) = AmbientWeatherClient.fromHomeAssistant(
            JSONObject("""{"state":"$condition","attributes":{"temperature":10}}"""), null).weatherCode
        assertEquals(0, code("sunny"))
        assertEquals(3, code("cloudy"))
        assertEquals(45, code("fog"))
        assertEquals(61, code("rainy"))
        assertEquals(65, code("pouring"))
        assertEquals(71, code("snowy"))
        assertEquals(95, code("lightning-rainy"))
        assertEquals(-1, code("exceptional"))

        val fahrenheit = JSONObject("""{"state":"sunny","attributes":{"temperature":50,"temperature_unit":"°F"}}""")
        assertEquals(10, AmbientWeatherClient.fromHomeAssistant(fahrenheit, null).temperatureC)
    }

    @Test(expected = IllegalStateException::class)
    fun unavailableWeatherEntityIsAnError() {
        AmbientWeatherClient.fromHomeAssistant(JSONObject("""{"state":"unavailable","attributes":{}}"""), null)
    }

    @Test
    fun weatherIconFollowsCodeAndDaylight() {
        assertEquals(R.drawable.ic_weather_sunny, weatherIcon(0, isDay = true))
        assertEquals(R.drawable.ic_weather_clear_night, weatherIcon(0, isDay = false))
        assertEquals(R.drawable.ic_weather_partly_cloudy_night, weatherIcon(2, isDay = false))
        assertEquals(R.drawable.ic_weather_cloud, weatherIcon(3, isDay = true))
        assertEquals(R.drawable.ic_weather_rainy, weatherIcon(81, isDay = true))
        assertEquals(R.drawable.ic_weather_thunderstorm, weatherIcon(95, isDay = false))
        assertNull(weatherIcon(-1, isDay = true))
    }
}
