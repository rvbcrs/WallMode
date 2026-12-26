package io.github.rvbcrs.wallmode

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

class CameraMenuTest {
    private val garden = MenuCamera("camera.garden", "Garden", "rtsp://u:p@10.0.0.2:554/garden", shown = true)
    private val hall = MenuCamera("camera.hall", "Hall")

    @Test
    fun savedCamerasSurviveARoundTripAndBrokenJsonIsEmpty() {
        assertEquals(listOf(garden, hall), CameraMenu.parse(CameraMenu.toJson(listOf(garden, hall))))
        assertEquals(emptyList<MenuCamera>(), CameraMenu.parse(""))
        assertEquals(emptyList<MenuCamera>(), CameraMenu.parse("{oops"))
    }

    @Test
    fun addressStaysOutOfLogs() = assertFalse(garden.toString().contains("rtsp"))

    @Test
    fun readsReachableCamerasFromHomeAssistantByName() {
        val states = """[
            {"entity_id":"light.hall","state":"on","attributes":{"friendly_name":"A lamp"}},
            {"entity_id":"camera.hall","state":"idle","attributes":{"friendly_name":"Hall"}},
            {"entity_id":"camera.old","state":"unavailable","attributes":{"friendly_name":"Old"}},
            {"entity_id":"camera.garden","state":"recording","attributes":{"friendly_name":"Garden"}},
            {"entity_id":"camera.nameless","state":"idle","attributes":{}}
        ]"""
        assertEquals(
            listOf("camera.nameless", "camera.garden", "camera.hall"),
            CameraMenu.fromStates(states).map { it.entity }
        )
        assertEquals("camera.nameless", CameraMenu.fromStates(states).first().name)
    }

    @Test
    fun savedCamerasComeFirstAndKeepTheirNameAndTick() {
        val found = listOf(MenuCamera("camera.garden", "Garden High resolution channel"), hall)
        assertEquals(listOf(garden, hall), CameraMenu.merge(listOf(garden), found))
        // One that Home Assistant does not report now stays in the list.
        assertEquals(listOf(garden), CameraMenu.merge(listOf(garden), emptyList()))
    }

    @Test
    fun formKeepsReplacesAndRemovesAddresses() {
        fun save(vararg extra: Pair<String, String>) =
            CameraMenu.fromForm(mapOf("entity_0" to "camera.garden", "name_0" to " Tuin ", "show_0" to "on") + extra, listOf(garden))
        assertEquals(listOf(garden.copy(name = "Tuin")), save())
        assertEquals(listOf(garden.copy(name = "Tuin", stream = "rtsp://10.0.0.3/new")), save("stream_0" to "rtsp://10.0.0.3/new"))
        assertEquals(listOf(garden.copy(name = "Tuin", stream = "")), save("clear_0" to "on"))
        // Unticked, but the address stays for next time; an unticked camera without one is not worth keeping.
        assertEquals(
            listOf(garden.copy(shown = false)),
            CameraMenu.fromForm(mapOf("entity_0" to "camera.garden", "name_0" to "Garden", "entity_1" to "camera.hall", "name_1" to "Hall"), listOf(garden))
        )
    }

    @Test
    fun formRejectsOtherEntitiesAndAddresses() {
        listOf(
            mapOf("entity_0" to "light.hall", "show_0" to "on"),
            mapOf("entity_0" to "camera.x/../../states", "show_0" to "on"),
            mapOf("entity_0" to "camera.hall", "stream_0" to "http://10.0.0.3/new"),
            mapOf("entity_0" to "camera.hall", "stream_0" to "rtsps://10.0.0.3/new")
        ).forEach { params ->
            assertThrows(params.toString(), IllegalArgumentException::class.java) { CameraMenu.fromForm(params, emptyList()) }
        }
    }
}
