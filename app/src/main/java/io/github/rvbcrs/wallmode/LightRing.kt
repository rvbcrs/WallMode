package io.github.rvbcrs.wallmode

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import kotlin.math.PI
import kotlin.math.cos

/**
 * LED ring of Frameo photo frames with a serial LED controller (verified on Denver PFF-1082).
 *
 * The vendor app `cn.com.framex.serialport2` polls the file named by `ro.frameo.lights` once
 * per second and sends `<brightness,r,g,b>` from it to the MCU on [SERIAL_PORT] as the raw
 * bytes `[r, g, b, brightness]` (115200 baud, which that app configures). WallMode writes
 * frames straight to the world-writable port for smooth effects and mirrors the current
 * frame into the file, so the vendor app's 1 Hz re-send never shows a stale color.
 */
internal enum class LightEffect(val label: String) {
    SOLID("Solid"),
    BLINK("Blink"),
    PULSE("Pulse"),
    RAINBOW("Rainbow");

    val animated: Boolean get() = this != SOLID

    companion object {
        fun fromLabel(label: String?): LightEffect? = entries.firstOrNull { it.label.equals(label, ignoreCase = true) }
    }
}

/** One requested light: color is 0xRRGGBB, brightness 0-255. */
internal data class LightLayer(val color: Int, val brightness: Int, val effect: LightEffect)

internal data class LightFrame(val red: Int, val green: Int, val blue: Int, val brightness: Int) {
    fun serialBytes(): ByteArray = byteArrayOf(red.toByte(), green.toByte(), blue.toByte(), brightness.toByte())
    fun fileLine(): String = "<$brightness,$red,$green,$blue>\n"

    companion object {
        val OFF = LightFrame(0, 0, 0, 0)
    }
}

internal sealed interface LightRingCommand {
    /** Home Assistant JSON-schema light command; null fields keep the current value. */
    data class Set(
        val on: Boolean?,
        val color: Int?,
        val brightness: Int?,
        val effect: LightEffect?
    ) : LightRingCommand

    data class ShowAlert(
        val id: String,
        val layer: LightLayer,
        val priority: Int,
        /** 0 keeps the alert until it is cleared. */
        val seconds: Int
    ) : LightRingCommand

    data class ClearAlert(val id: String) : LightRingCommand

    /** Whether the ring takes each slideshow photo's color while nothing else is shown. */
    data class SetFollowPhoto(val enabled: Boolean) : LightRingCommand
}

internal object LightEffects {
    const val BLINK_PERIOD_MS = 1_000L
    const val PULSE_PERIOD_MS = 2_400L
    const val RAINBOW_PERIOD_MS = 6_000L
    private const val PULSE_MIN_FRACTION = 0.08

    fun frame(layer: LightLayer, elapsedMs: Long): LightFrame {
        val red = layer.color shr 16 and 0xFF
        val green = layer.color shr 8 and 0xFF
        val blue = layer.color and 0xFF
        return when (layer.effect) {
            LightEffect.SOLID -> LightFrame(red, green, blue, layer.brightness)
            LightEffect.BLINK -> if (elapsedMs % BLINK_PERIOD_MS < BLINK_PERIOD_MS / 2) {
                LightFrame(red, green, blue, layer.brightness)
            } else {
                LightFrame(red, green, blue, 0)
            }
            LightEffect.PULSE -> {
                val phase = (elapsedMs % PULSE_PERIOD_MS).toDouble() / PULSE_PERIOD_MS
                val wave = (1 - cos(2 * PI * phase)) / 2
                val fraction = PULSE_MIN_FRACTION + (1 - PULSE_MIN_FRACTION) * wave
                LightFrame(red, green, blue, (layer.brightness * fraction).toInt())
            }
            LightEffect.RAINBOW -> {
                val (r, g, b) = hueToRgb((elapsedMs % RAINBOW_PERIOD_MS).toDouble() / RAINBOW_PERIOD_MS)
                LightFrame(r, g, b, layer.brightness)
            }
        }
    }

    /** Frameo-style LED color: same hue, scaled so the strongest channel is 255. */
    fun vivid(color: Int): Int {
        val red = maxOf(1, color shr 16 and 0xFF)
        val green = maxOf(1, color shr 8 and 0xFF)
        val blue = maxOf(1, color and 0xFF)
        val scale = 255.0 / maxOf(red, green, blue)
        fun channel(value: Int) = minOf(255, (value * scale).toInt())
        return (channel(red) shl 16) or (channel(green) shl 8) or channel(blue)
    }

    /** Fully saturated color for hue 0..1 (plain JVM math so it stays unit-testable). */
    fun hueToRgb(hue: Double): Triple<Int, Int, Int> {
        val h = (hue - kotlin.math.floor(hue)) * 6
        val x = (255 * (1 - kotlin.math.abs(h % 2 - 1))).toInt()
        return when (h.toInt()) {
            0 -> Triple(255, x, 0)
            1 -> Triple(x, 255, 0)
            2 -> Triple(0, 255, x)
            3 -> Triple(0, x, 255)
            4 -> Triple(x, 0, 255)
            else -> Triple(255, 0, x)
        }
    }
}

internal object LightRingContract {
    val EFFECT_LIST: List<String> = LightEffect.entries.map { it.label }
    const val MIN_ALERT_PRIORITY = 0
    const val MAX_ALERT_PRIORITY = 100
    const val DEFAULT_ALERT_PRIORITY = 50
    const val MAX_ALERT_SECONDS = 86_400
    private val ALERT_ID = Regex("^[A-Za-z0-9_.:-]{1,64}$")
    private val HEX_COLOR = Regex("^#?[0-9A-Fa-f]{6}$")

    /** Parses a Home Assistant MQTT JSON-schema light command. */
    fun parseSet(payload: String): LightRingCommand.Set? = runCatching {
        val json = JSONObject(payload)
        val on = when (json.opt("state")) {
            null -> null
            "ON" -> true
            "OFF" -> false
            else -> return null
        }
        val color = json.optJSONObject("color")?.let { rgb ->
            rgbOrNull(rgb.opt("r"), rgb.opt("g"), rgb.opt("b")) ?: return null
        }
        val brightness = if (json.has("brightness")) {
            channelOrNull(json.opt("brightness")) ?: return null
        } else {
            null
        }
        val effect = if (json.has("effect")) {
            LightEffect.fromLabel(json.opt("effect") as? String) ?: return null
        } else {
            null
        }
        LightRingCommand.Set(on, color, brightness, effect)
    }.getOrNull()

    /**
     * Parses an alert: `{"action":"show","id":"doorbell","color":"#ff0000","effect":"Blink",
     * "brightness":255,"priority":80,"ttl":30}` or `{"action":"clear","id":"doorbell"}`.
     * `color` may also be `[r,g,b]`; omitted `ttl` or 0 keeps the alert until cleared.
     */
    fun parseAlert(payload: String): LightRingCommand? = runCatching {
        val json = JSONObject(payload)
        val id = (json.opt("id") as? String)?.takeIf(ALERT_ID::matches) ?: return null
        when (json.opt("action")) {
            "clear" -> LightRingCommand.ClearAlert(id)
            "show" -> {
                val color = parseColor(json.opt("color")) ?: return null
                val effect = if (json.has("effect")) {
                    LightEffect.fromLabel(json.opt("effect") as? String) ?: return null
                } else {
                    LightEffect.BLINK
                }
                val brightness = if (json.has("brightness")) {
                    channelOrNull(json.opt("brightness")) ?: return null
                } else {
                    255
                }
                val priority = if (json.has("priority")) {
                    (json.opt("priority") as? Int)?.takeIf { it in MIN_ALERT_PRIORITY..MAX_ALERT_PRIORITY } ?: return null
                } else {
                    DEFAULT_ALERT_PRIORITY
                }
                val seconds = if (json.has("ttl")) {
                    (json.opt("ttl") as? Int)?.takeIf { it in 0..MAX_ALERT_SECONDS } ?: return null
                } else {
                    0
                }
                LightRingCommand.ShowAlert(id, LightLayer(color, brightness, effect), priority, seconds)
            }
            else -> null
        }
    }.getOrNull()

    fun parseFollowPhoto(payload: String): LightRingCommand.SetFollowPhoto? = when (payload) {
        "ON" -> LightRingCommand.SetFollowPhoto(true)
        "OFF" -> LightRingCommand.SetFollowPhoto(false)
        else -> null
    }

    fun stateJson(on: Boolean, layer: LightLayer, alertId: String?, followPhoto: Boolean): String = JSONObject().apply {
        put("state", if (on) "ON" else "OFF")
        put("brightness", layer.brightness)
        put("color_mode", "rgb")
        put("color", JSONObject().apply {
            put("r", layer.color shr 16 and 0xFF)
            put("g", layer.color shr 8 and 0xFF)
            put("b", layer.color and 0xFF)
        })
        put("effect", layer.effect.label)
        put("alert", alertId ?: JSONObject.NULL)
        put("follow_photo", followPhoto)
    }.toString()

    private fun parseColor(raw: Any?): Int? = when (raw) {
        is String -> raw.takeIf(HEX_COLOR::matches)?.removePrefix("#")?.toInt(16)
        is JSONArray -> if (raw.length() == 3) rgbOrNull(raw.opt(0), raw.opt(1), raw.opt(2)) else null
        else -> null
    }

    private fun rgbOrNull(r: Any?, g: Any?, b: Any?): Int? {
        val red = channelOrNull(r) ?: return null
        val green = channelOrNull(g) ?: return null
        val blue = channelOrNull(b) ?: return null
        return (red shl 16) or (green shl 8) or blue
    }

    private fun channelOrNull(raw: Any?): Int? = (raw as? Int)?.takeIf { it in 0..255 }
}

/** Picks what the ring shows: newest highest-priority alert, then the user's light, then the photo. */
internal class LightRingState {
    private data class Alert(val layer: LightLayer, val priority: Int, val sequence: Long, val expiresAt: Long)

    var on: Boolean = false
    var base: LightLayer = LightLayer(0xFFFFFF, 128, LightEffect.SOLID)
    var followPhoto: Boolean = true
    /** Accent color of the slideshow photo on screen, or null when no photo is shown. */
    var photoColor: Int? = null
    private val alerts = LinkedHashMap<String, Alert>()
    private var sequence = 0L

    fun showAlert(id: String, layer: LightLayer, priority: Int, seconds: Int, now: Long) {
        val expiresAt = if (seconds == 0) Long.MAX_VALUE else now + seconds * 1_000L
        alerts[id] = Alert(layer, priority, ++sequence, expiresAt)
    }

    fun clearAlert(id: String) {
        alerts.remove(id)
    }

    /** Drops expired alerts; returns the time of the next expiry, or null. */
    fun expire(now: Long): Long? {
        alerts.entries.removeAll { it.value.expiresAt <= now }
        return alerts.values.minOfOrNull { it.expiresAt }?.takeIf { it != Long.MAX_VALUE }
    }

    fun activeAlertId(): String? = alerts.entries
        .maxWithOrNull(compareBy({ it.value.priority }, { it.value.sequence }))
        ?.key

    /** An alert, else the photo on screen (when following photos, like Frameo's ambilight), else the light itself. */
    fun activeLayer(): LightLayer? = activeAlertId()?.let { alerts.getValue(it).layer }
        ?: photoColor?.takeIf { followPhoto }?.let { LightLayer(LightEffects.vivid(it), base.brightness, LightEffect.SOLID) }
        ?: base.takeIf { on }
}

/** Process-wide so alerts survive activity recreation; see [obtain]. */
internal class LightRing private constructor(
    context: Context,
    private val mirrorFile: File
) {
    /** Receives Home Assistant light state JSON, on the ring's own thread. */
    @Volatile var onStateChanged: ((String) -> Unit)? = null

    private val prefs = context.applicationContext.getSharedPreferences("light_ring", Context.MODE_PRIVATE)
    private val thread = HandlerThread("WallModeLightRing").apply { start() }
    private val handler = Handler(thread.looper)
    private val state = LightRingState()
    private var serial: FileOutputStream? = null
    private var lastFrame: LightFrame? = null
    private var lastMirrorLine: String? = null
    private var animationStart = 0L
    private var animatedLayer: LightLayer? = null
    private var mirrorWarned = false
    private var publishedAlertId: String? = null
    private val tick = Runnable { render() }

    init {
        handler.post {
            state.on = prefs.getBoolean(KEY_ON, false)
            state.followPhoto = prefs.getBoolean(KEY_FOLLOW_PHOTO, true)
            state.base = LightLayer(
                prefs.getInt(KEY_COLOR, 0xFFFFFF),
                prefs.getInt(KEY_BRIGHTNESS, 128),
                LightEffect.fromLabel(prefs.getString(KEY_EFFECT, null)) ?: LightEffect.SOLID
            )
            render()
        }
    }

    fun handle(command: LightRingCommand) = handler.post {
        val now = SystemClock.elapsedRealtime()
        when (command) {
            is LightRingCommand.Set -> {
                command.on?.let { state.on = it }
                state.base = state.base.copy(
                    color = command.color ?: state.base.color,
                    brightness = command.brightness ?: state.base.brightness,
                    effect = command.effect ?: state.base.effect
                )
                // HA sends brightness/color without "state" only for an on light.
                if (command.on == null) state.on = true
                prefs.edit()
                    .putBoolean(KEY_ON, state.on)
                    .putInt(KEY_COLOR, state.base.color)
                    .putInt(KEY_BRIGHTNESS, state.base.brightness)
                    .putString(KEY_EFFECT, state.base.effect.label)
                    .apply()
            }
            is LightRingCommand.ShowAlert ->
                state.showAlert(command.id, command.layer, command.priority, command.seconds, now)
            is LightRingCommand.ClearAlert -> state.clearAlert(command.id)
            is LightRingCommand.SetFollowPhoto -> {
                state.followPhoto = command.enabled
                prefs.edit().putBoolean(KEY_FOLLOW_PHOTO, command.enabled).apply()
            }
        }
        publishState()
        render()
    }

    /** Accent color of the photo now on screen; null when the slideshow is not showing. */
    fun setPhotoColor(color: Int?) = handler.post {
        if (state.photoColor != color) {
            state.photoColor = color
            render()
        }
    }

    fun requestState() = handler.post { publishState() }

    private fun publishState() {
        publishedAlertId = state.activeAlertId()
        onStateChanged?.invoke(
            LightRingContract.stateJson(state.on, state.base, state.activeAlertId(), state.followPhoto)
        )
    }

    private fun render() {
        handler.removeCallbacks(tick)
        val now = SystemClock.elapsedRealtime()
        val nextExpiry = state.expire(now)
        val layer = state.activeLayer()
        if (layer != animatedLayer) {
            animatedLayer = layer
            animationStart = now
        }
        val frame = layer?.let { LightEffects.frame(it, now - animationStart) } ?: LightFrame.OFF
        write(frame, steady = layer?.effect?.animated != true)
        when {
            layer?.effect?.animated == true -> handler.postDelayed(tick, FRAME_INTERVAL_MS)
            nextExpiry != null -> handler.postDelayed(tick, nextExpiry - now)
        }
        // An alert that expired on its own changes the published "alert" attribute.
        if (state.activeAlertId() != publishedAlertId) publishState()
    }

    private fun write(frame: LightFrame, steady: Boolean) {
        if (frame != lastFrame) {
            val port = serial ?: runCatching { FileOutputStream(SERIAL_PORT) }.getOrNull()?.also { serial = it }
            runCatching { port?.write(frame.serialBytes()) }.onFailure {
                Log.w(TAG, "LED serial write failed", it)
                runCatching { serial?.close() }
                serial = null
            }
            lastFrame = frame
        }
        // The vendor service re-sends this file to the ring about once a second, from a `su cat`
        // that lags the live frame. Mirror steady frames so it agrees with us; during an animation
        // leave a line it cannot parse, so it sends nothing and no stale frame flashes between ours.
        val line = if (steady) frame.fileLine() else ANIMATING_MIRROR_LINE
        if (line != lastMirrorLine) {
            runCatching { mirrorFile.writeText(line) }
                .onSuccess { lastMirrorLine = line }
                .onFailure {
                    if (!mirrorWarned) Log.w(TAG, "LED mirror write failed: ${mirrorFile.path}", it)
                    mirrorWarned = true
                }
        }
    }

    companion object {
        private const val TAG = "WallModeLightRing"
        const val SERIAL_PORT = "/dev/ttyS1"
        private const val LIGHTS_PROPERTY = "ro.frameo.lights"
        private const val FRAME_INTERVAL_MS = 33L
        private const val ANIMATING_MIRROR_LINE = "animated by WallMode\n"
        private const val KEY_ON = "on"
        private const val KEY_COLOR = "color"
        private const val KEY_BRIGHTNESS = "brightness"
        private const val KEY_EFFECT = "effect"
        private const val KEY_FOLLOW_PHOTO = "follow_photo"

        @Volatile private var instance: LightRing? = null
        @Volatile private var probed = false

        /** The shared ring when this device has a Frameo-style serial LED ring, else null. */
        @Synchronized
        fun obtain(context: Context): LightRing? {
            if (!probed) {
                probed = true
                val path = systemProperty(LIGHTS_PROPERTY)?.takeIf { it.startsWith("/") }
                if (path != null && File(SERIAL_PORT).canWrite()) {
                    instance = LightRing(context.applicationContext, File(path))
                }
            }
            return instance
        }

        @Suppress("PrivateApi")
        private fun systemProperty(name: String): String? = runCatching {
            Class.forName("android.os.SystemProperties")
                .getMethod("get", String::class.java)
                .invoke(null, name) as? String
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }
}
