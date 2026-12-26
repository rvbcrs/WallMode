package io.github.rvbcrs.wallmode

import android.app.Instrumentation
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.view.View

/** Opt-in emulator check: a camera opened on the screen stays until a tap; an event's camera ends after its ttl. */
internal object CameraTakeoverInstrumentationChecks {
    fun run(instrumentation: Instrumentation) {
        check(Build.FINGERPRINT.startsWith("generic") || Build.HARDWARE == "ranchu") {
            "Camera fixture requires an emulator"
        }
        fun onMain(block: () -> Unit) {
            var failure: Throwable? = null
            instrumentation.runOnMainSync { try { block() } catch (error: Throwable) { failure = error } }
            failure?.let { throw it }
        }
        val prefs = KioskPreferences(instrumentation.targetContext)
        val before = prefs.load()
        prefs.markStartupCameraPromptShown()
        prefs.save(before.copy(homeAssistantUrl = "http://127.0.0.1:9", dashboardPath = "",
            mqttEnabled = false, localControlEnabled = false, autoDiscoverHomeAssistant = false,
            updatesEnabled = false, watchdogEnabled = false, maintenanceEnabled = false,
            scheduleProfilesEnabled = false, autoReloadOnFailure = false, reloadIntervalSeconds = 0,
            lockTaskMode = false, ambientModeEnabled = true, ambientScreensaverEnabled = true,
            ambientBackgroundMode = AmbientBackgroundMode.BUILT_IN, ambientScene = AmbientScene.GLOW_CLOCK,
            ambientDimAfterSeconds = 15, presenceWakeEnabled = false))
        var main = instrumentation.startActivitySync(Intent(instrumentation.targetContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        try {
            fun camera() = main.findViewById<CameraTakeoverView>(R.id.camera_takeover)
            fun player() = CameraTakeoverView::class.java.getDeclaredField("player").run {
                isAccessible = true; get(camera())
            }
            fun ambient() = MainActivity::class.java.getDeclaredField("isAmbientDimmed").run {
                isAccessible = true; getBoolean(main)
            }
            fun send(command: WallModeMqttCommand) = onMain { main.handleMqttCommand(command) }
            fun checkShowing(after: String) = onMain {
                check(camera().visibility == View.VISIBLE) { "Camera gone after $after" }
                check(!ambient()) { "Slideshow started after $after" }
            }
            fun shownId() = MainActivity::class.java.getDeclaredField("activeEventTakeover").run {
                isAccessible = true
                get(main)?.let { takeover -> takeover.javaClass.getDeclaredField("id").run { isAccessible = true; get(takeover) } }
            }
            /** Waits for an event's camera to end: a slow emulator must not decide the outcome. */
            fun await(what: String, done: () -> Boolean) {
                val deadline = SystemClock.elapsedRealtime() + 40_000
                var ready = false
                while (!ready) {
                    check(SystemClock.elapsedRealtime() < deadline) { what }
                    SystemClock.sleep(250)
                    onMain { ready = done() }
                }
            }
            fun checkOpened(after: String) {
                checkShowing(after)
                onMain { check(shownId() == OPENED) { "Not back on the opened camera after $after" } }
            }
            // Never answer: the view keeps its player and retries.
            val opened = WallModeMqttCommand.ShowCamera(OPENED, null, "rtsp://127.0.0.1:9/garden", seconds = 5, priority = 50)
            val ring = WallModeMqttCommand.ShowCamera("doorbell", null, "rtsp://127.0.0.1:9/door", seconds = 8, priority = 80)
            // The first player loads for seconds on a busy computer, longer than the ring lasts.
            send(opened)
            onMain { camera().performClick() }

            // A ring over the slideshow ends by itself; a second ring keeps the picture running.
            send(WallModeMqttCommand.SetDisplayMode(MqttContract.DISPLAY_SCREENSAVER))
            var playing: Any? = null
            onMain {
                check(ambient()) { "Slideshow did not start" }
                main.handleMqttCommand(ring)
                check(camera().visibility == View.VISIBLE && !ambient()) { "A ring did not show the camera" }
                playing = checkNotNull(player()) { "A ring did not start the stream" }
                main.handleMqttCommand(ring)
                check(player() === playing) { "A second ring restarted the picture" }
            }
            await("The doorbell did not close after its ttl") { camera().visibility == View.GONE }
            onMain { check(ambient()) { "The slideshow did not return after the doorbell" } }

            // A ring only interrupts a camera someone opened, and that one has no end.
            onMain {
                main.handleMqttCommand(opened)
                main.handleMqttCommand(ring)
                check(shownId() == "doorbell") { "A ring did not interrupt the opened camera" }
            }
            await("The opened camera did not return after a ring") { shownId() == OPENED }
            checkOpened("a ring")
            onMain { playing = checkNotNull(player()) { "The opened camera did not start again" } }
            send(ring.copy(stream = opened.stream))
            SystemClock.sleep(16_000) // past the 15 s slideshow delay and the ttl of both cameras
            checkOpened("a ring of the same camera")
            send(WallModeMqttCommand.Reload)
            onMain { check(player() === playing) { "The running picture was restarted" } }

            send(WallModeMqttCommand.SetDisplayMode(MqttContract.DISPLAY_SCREENSAVER))
            checkOpened("a display mode command")
            send(WallModeMqttCommand.OpenUrl("http://127.0.0.1:9/other"))
            checkOpened("an open URL command")
            send(WallModeMqttCommand.ShowTakeover("page", "http://127.0.0.1:9/page", 5, 100))
            checkOpened("a page takeover")
            val card = WallModeMqttCommand.ShowActionCard("card", "Card", "", listOf(ActionCardAction("ok", "OK")), 5, 100)
            send(card)
            checkOpened("an action card")

            send(ring)
            val recreated = instrumentation.addMonitor(MainActivity::class.java.name, null, false)
            try {
                onMain { main.recreate() }
                main = checkNotNull(instrumentation.waitForMonitorWithTimeout(recreated, 40_000) as? MainActivity) {
                    "The activity did not come back"
                }
            } finally { instrumentation.removeMonitor(recreated) }
            await("The opened camera did not return after a ring and an activity recreation") { shownId() == OPENED }
            checkOpened("a ring and an activity recreation")

            onMain { camera().performClick() }
            onMain {
                check(camera().visibility == View.GONE) { "A tap did not close the camera" }
                check(ambient()) { "A tap did not return to the slideshow" }
                val url = MainActivity::class.java.getDeclaredField("loadedDashboardUrl").run { isAccessible = true; get(main) }
                check(url != "") { "No dashboard behind the camera after an activity recreation" }
            }
            // Other takeovers still end by themselves.
            val overlay = main.findViewById<View>(R.id.action_card_overlay)
            onMain {
                main.handleMqttCommand(card)
                check(overlay.visibility == View.VISIBLE) { "Action card did not show" }
            }
            await("Action card did not expire") { overlay.visibility == View.GONE }
        } finally {
            onMain { main.finish() }
            instrumentation.waitForIdleSync()
            prefs.save(before)
        }
    }

    private const val OPENED = "dashboard-camera"
}
