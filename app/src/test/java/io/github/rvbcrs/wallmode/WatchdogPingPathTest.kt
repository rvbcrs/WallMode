package io.github.rvbcrs.wallmode

import org.junit.Assert.assertEquals
import org.junit.Test

class WatchdogPingPathTest {
    @Test
    fun watchdogNeverTargetsTheAuthenticatedApi() {
        assertEquals(
            "http://192.168.1.24:8123/manifest.json",
            KioskPreferences.buildWatchdogUrl("http://192.168.1.24:8123/", KioskPreferences.DEFAULT_WATCHDOG_PING_PATH)
        )
        listOf("api/", "/API/", " api/ ").forEach {
            assertEquals(
                "A saved or typed legacy default must move to the current one: '$it'",
                KioskPreferences.DEFAULT_WATCHDOG_PING_PATH,
                KioskPreferences.migrateWatchdogPingPath(it)
            )
            assertEquals(
                "http://192.168.1.24:8123/manifest.json",
                KioskPreferences.buildWatchdogUrl("http://192.168.1.24:8123", it)
            )
        }
    }

    @Test
    fun ownWatchdogPathsAndTheBaseUrlAreKept() {
        assertEquals(
            "http://192.168.1.24:8123/lovelace/wall",
            KioskPreferences.buildWatchdogUrl("http://192.168.1.24:8123", "/lovelace/wall")
        )
        assertEquals("dashboard.php", KioskPreferences.migrateWatchdogPingPath(" dashboard.php "))
        assertEquals(
            "http://192.168.1.24:8123",
            KioskPreferences.buildWatchdogUrl("http://192.168.1.24:8123/", "")
        )
    }
}
