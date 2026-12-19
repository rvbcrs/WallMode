package io.github.rvbcrs.wallmode

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LightRingTest {
    @Test
    fun parsesHomeAssistantJsonLightCommands() {
        assertEquals(
            LightRingCommand.Set(true, 0xFF8000, 200, LightEffect.PULSE),
            LightRingContract.parseSet(
                """{"state":"ON","color":{"r":255,"g":128,"b":0},"brightness":200,"effect":"Pulse"}"""
            )
        )
        assertEquals(LightRingCommand.Set(false, null, null, null), LightRingContract.parseSet("""{"state":"OFF"}"""))
        assertNull(LightRingContract.parseSet("""{"state":"BLINK"}"""))
        assertNull(LightRingContract.parseSet("""{"brightness":256}"""))
        assertNull(LightRingContract.parseSet("""{"color":{"r":1,"g":2}}"""))
        assertNull(LightRingContract.parseSet("""{"effect":"Disco"}"""))
        assertNull(LightRingContract.parseSet("not json"))
    }

    @Test
    fun parsesAndValidatesAlerts() {
        assertEquals(
            LightRingCommand.ShowAlert("doorbell", LightLayer(0xFF0000, 255, LightEffect.BLINK), 50, 0),
            LightRingContract.parseAlert("""{"action":"show","id":"doorbell","color":"#ff0000"}""")
        )
        assertEquals(
            LightRingCommand.ShowAlert("wash", LightLayer(0x00FF00, 90, LightEffect.SOLID), 20, 300),
            LightRingContract.parseAlert(
                """{"action":"show","id":"wash","color":[0,255,0],"brightness":90,"effect":"Solid","priority":20,"ttl":300}"""
            )
        )
        assertEquals(
            LightRingCommand.ClearAlert("doorbell"),
            LightRingContract.parseAlert("""{"action":"clear","id":"doorbell"}""")
        )
        assertNull(LightRingContract.parseAlert("""{"action":"show","id":"x"}"""))
        assertNull(LightRingContract.parseAlert("""{"action":"show","id":"bad id","color":"#ff0000"}"""))
        assertNull(LightRingContract.parseAlert("""{"action":"show","id":"x","color":"#ff0000","priority":101}"""))
        assertNull(LightRingContract.parseAlert("""{"action":"show","id":"x","color":"#ff0000","ttl":-1}"""))
        assertNull(LightRingContract.parseAlert("""{"action":"show","id":"x","color":[0,256,0]}"""))
    }

    @Test
    fun mqttRoutesLedTopicsAndIgnoresRetainedCommands() {
        assertEquals(
            WallModeMqttCommand.LightRing(LightRingCommand.ClearAlert("a")),
            MqttContract.parseCommand("led_alert", """{"action":"clear","id":"a"}""", retained = false)
        )
        assertNull(MqttContract.parseCommand("led", """{"state":"ON"}""", retained = true))
    }

    @Test
    fun highestPriorityThenNewestAlertWinsOverLightAndPhoto() {
        val state = LightRingState()
        state.base = LightLayer(0xFFFFFF, 40, LightEffect.SOLID)
        state.photoColor = 0x203040
        assertEquals(LightLayer(LightEffects.vivid(0x203040), 40, LightEffect.SOLID), state.activeLayer())
        // A photo on screen wins over the light turned on by hand, like Frameo's ambilight.
        state.on = true
        assertEquals(LightLayer(LightEffects.vivid(0x203040), 40, LightEffect.SOLID), state.activeLayer())
        state.photoColor = null
        assertEquals(state.base, state.activeLayer())
        state.photoColor = 0x203040
        state.followPhoto = false
        assertEquals(state.base, state.activeLayer())
        state.on = false
        assertNull(state.activeLayer())

        state.on = true

        val red = LightLayer(0xFF0000, 255, LightEffect.BLINK)
        val blue = LightLayer(0x0000FF, 255, LightEffect.PULSE)
        val green = LightLayer(0x00FF00, 255, LightEffect.SOLID)
        state.showAlert("high", red, 80, 0, now = 0)
        state.showAlert("low", blue, 10, 0, now = 0)
        assertEquals("high", state.activeAlertId())
        state.showAlert("same", green, 80, 0, now = 0)
        assertEquals(green, state.activeLayer())

        state.clearAlert("same")
        state.clearAlert("high")
        assertEquals(blue, state.activeLayer())
    }

    @Test
    fun vividKeepsHueAndMaximizesTheStrongestChannel() {
        assertEquals(0x7FBFFF, LightEffects.vivid(0x406080)) // truncates like Frameo
        assertEquals(0xFFFFFF, LightEffects.vivid(0x000000))
        assertEquals(0xFF0202, LightEffects.vivid(0x7F0000))
    }

    @Test
    fun followPhotoSwitchAndPhotoSceneRouteThroughMqtt() {
        assertEquals(
            WallModeMqttCommand.LightRing(LightRingCommand.SetFollowPhoto(false)),
            MqttContract.parseCommand("led_follow_photo", "OFF", retained = false)
        )
        assertNull(MqttContract.parseCommand("led_follow_photo", "maybe", retained = false))
        assertEquals(
            WallModeMqttCommand.SetAmbientScene(AmbientScene.PHOTO_FRAME),
            MqttContract.parseCommand("ambient_scene", "Photo frame", retained = false)
        )
    }

    @Test
    fun alertsExpireAndReportTheNextExpiry() {
        val state = LightRingState()
        state.showAlert("short", LightLayer(1, 1, LightEffect.SOLID), 50, 5, now = 1_000)
        state.showAlert("sticky", LightLayer(2, 2, LightEffect.SOLID), 10, 0, now = 1_000)
        assertEquals(6_000L, state.expire(now = 2_000))
        assertNull(state.expire(now = 6_000))
        assertEquals("sticky", state.activeAlertId())
    }

    @Test
    fun effectsStayInRangeAndAnimate() {
        val red = LightLayer(0xFF0000, 200, LightEffect.BLINK)
        assertEquals(LightFrame(255, 0, 0, 200), LightEffects.frame(red, 0))
        assertEquals(LightFrame(255, 0, 0, 0), LightEffects.frame(red, LightEffects.BLINK_PERIOD_MS / 2))

        val pulse = red.copy(effect = LightEffect.PULSE)
        val pulseLevels = (0L..LightEffects.PULSE_PERIOD_MS step 100).map { LightEffects.frame(pulse, it).brightness }
        assertTrue(pulseLevels.all { it in 0..200 })
        assertTrue(pulseLevels.max() > 190 && pulseLevels.min() < 20)

        assertEquals(Triple(255, 0, 0), LightEffects.hueToRgb(0.0))
        assertEquals(Triple(0, 255, 0), LightEffects.hueToRgb(1.0 / 3))
        assertEquals(Triple(0, 0, 255), LightEffects.hueToRgb(2.0 / 3))
    }

    @Test
    fun framesEncodeForTheMcuAndTheVendorFile() {
        val frame = LightFrame(93, 174, 255, 24)
        assertArrayEquals(byteArrayOf(93, 174.toByte(), 255.toByte(), 24), frame.serialBytes())
        assertEquals("<24,93,174,255>\n", frame.fileLine())
    }

    @Test
    fun stateJsonMatchesHomeAssistantSchema() {
        val json = JSONObject(
            LightRingContract.stateJson(true, LightLayer(0x0080FF, 77, LightEffect.RAINBOW), "door", followPhoto = true)
        )
        assertEquals("ON", json.getString("state"))
        assertEquals(77, json.getInt("brightness"))
        assertEquals(128, json.getJSONObject("color").getInt("g"))
        assertEquals("Rainbow", json.getString("effect"))
        assertEquals("door", json.getString("alert"))
        assertTrue(json.getBoolean("follow_photo"))
    }

    @Test
    fun quickPanelReadsTheRingStateItPublishes() {
        val json = LightRingContract.stateJson(true, LightLayer(0x0050FF, 128, LightEffect.SOLID), null, followPhoto = false)
        assertEquals(RingPanelState(on = true, brightness = 128, color = 0x0050FF, followPhoto = false), RingPanelState.parse(json))
        assertNull(RingPanelState.parse("not json"))
        assertEquals(0, brightnessPercent(0))
        assertEquals(50, brightnessPercent(128))
        assertEquals(100, brightnessPercent(255))
    }
}
