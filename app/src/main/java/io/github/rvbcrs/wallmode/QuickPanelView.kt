package io.github.rvbcrs.wallmode

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import kotlin.math.min
import kotlin.math.roundToInt

/** The LED ring's state as the quick panel shows it, read from [LightRingContract.stateJson]. */
internal data class RingPanelState(val on: Boolean, val brightness: Int, val color: Int, val followPhoto: Boolean) {
    companion object {
        fun parse(json: String): RingPanelState? = runCatching {
            val state = JSONObject(json)
            val color = state.getJSONObject("color")
            RingPanelState(
                on = state.getString("state") == "ON",
                brightness = state.getInt("brightness"),
                color = (color.getInt("r") shl 16) or (color.getInt("g") shl 8) or color.getInt("b"),
                followPhoto = state.optBoolean("follow_photo", true)
            )
        }.getOrNull()
    }
}

/** A 0–255 level as a percentage. */
internal fun brightnessPercent(level: Int): Int = (level * 100 / 255f).roundToInt()

/**
 * Quick settings pulled down from the top edge: Android's screen brightness, the media volume (which
 * the doorbell chime and announcements follow; letting go plays the chime), a mute switch for slideshow
 * videos only and, on a Frameo frame,
 * the LED ring (on/off, brightness, a few colors, following photos). Ring changes go through the same
 * [LightRingCommand]s as Home Assistant, so its light entity stays in step. Tap beside the card to close.
 */
internal class QuickPanelView(
    context: Context,
    private val ring: LightRing?,
    private val prefs: KioskPreferences,
    /** Gets the slideshow video-sound switch's new value, after it is stored. */
    private val onVideoSound: (Boolean) -> Unit
) : FrameLayout(context) {
    private val card = LinearLayout(context)
    private val screenBar = seekBar()
    private val screenValue = valueText()
    private val audio = context.getSystemService(AudioManager::class.java)
    private val soundBar = SeekBar(context).apply {
        max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        progressTintList = ColorStateList.valueOf(ACCENT)
        thumbTintList = ColorStateList.valueOf(Color.WHITE)
    }
    private val soundValue = valueText()
    private val videoSound = CheckBox(context)
    private val ledSwitch = Switch(context)
    private val ledBar = seekBar()
    private val ledValue = valueText()
    private val followPhoto = CheckBox(context)
    private val colorDots = ArrayList<Pair<Int, View>>()
    private var ringColor = -1
    private var lastLedSend = 0L
    /** True while showing a published state, so the listeners do not send it back. */
    private var showing = false

    val isOpen: Boolean get() = visibility == VISIBLE

    init {
        visibility = GONE
        setBackgroundColor(SCRIM)
        setOnClickListener { close() }
        card.orientation = LinearLayout.VERTICAL
        card.isClickable = true // taps on the card itself do not close the panel
        card.background = GradientDrawable().apply {
            cornerRadius = dp(24).toFloat()
            setColor(FILL)
            setStroke(dp(1), EDGE)
        }
        card.setPadding(dp(24), dp(16), dp(24), dp(16))
        card.addView(row(label(R.string.quick_screen), screenBar, screenValue))
        screenBar.setOnSeekBarChangeListener(listener(
            start = {
                if (!Settings.System.canWrite(context)) {
                    Toast.makeText(context, R.string.quick_brightness_permission, Toast.LENGTH_LONG).show()
                    context.startActivity(
                        Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:${context.packageName}"))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                    close()
                }
            },
            change = { level ->
                screenValue.text = percentText(level)
                if (Settings.System.canWrite(context)) {
                    val resolver = context.contentResolver
                    Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS_MODE,
                        Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
                    Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS, level)
                }
            }
        ))
        card.addView(row(label(R.string.quick_sound), soundBar, soundValue), rowParams())
        soundBar.setOnSeekBarChangeListener(listener(first = 0, change = { volume ->
            soundValue.text = soundText(volume)
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, volume, 0)
        }, stop = { playDoorbellChime(context) }))
        // Mutes only slideshow videos, like Frameo's video audio switch; the doorbell keeps the volume above.
        videoSound.setText(R.string.quick_video_sound)
        styleText(videoSound)
        videoSound.buttonTintList = ColorStateList.valueOf(ACCENT)
        videoSound.setOnCheckedChangeListener { _, checked ->
            if (showing) return@setOnCheckedChangeListener
            prefs.slideshowVideoSound = checked
            onVideoSound(checked)
        }
        card.addView(videoSound, rowParams())

        if (ring != null) {
            ledSwitch.setText(R.string.quick_led)
            styleText(ledSwitch)
            ledSwitch.thumbTintList = ColorStateList.valueOf(ACCENT)
            ledSwitch.setOnCheckedChangeListener { _, checked ->
                if (!showing) ring.handle(LightRingCommand.Set(checked, null, null, null))
            }
            card.addView(row(ledSwitch, ledBar, ledValue), rowParams())
            ledBar.setOnSeekBarChangeListener(listener(change = { level ->
                ledValue.text = percentText(level)
                // Live preview without flooding MQTT: at most ten updates a second, and always the last one.
                val now = SystemClock.elapsedRealtime()
                if (now - lastLedSend >= LED_SEND_INTERVAL_MS) sendLedBrightness(level, now)
            }, stop = { level -> sendLedBrightness(level, SystemClock.elapsedRealtime()) }))

            val colors = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
            RING_COLORS.forEach { color ->
                val dot = View(context).apply {
                    setOnClickListener { ring.handle(LightRingCommand.Set(true, color, null, null)) }
                }
                colorDots += color to dot
                colors.addView(dot, LinearLayout.LayoutParams(dp(36), dp(36)).apply { rightMargin = dp(14) })
            }
            colors.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
            followPhoto.setText(R.string.quick_follow_photo)
            styleText(followPhoto)
            followPhoto.buttonTintList = ColorStateList.valueOf(ACCENT)
            followPhoto.setOnCheckedChangeListener { _, checked ->
                if (!showing) ring.handle(LightRingCommand.SetFollowPhoto(checked))
            }
            colors.addView(followPhoto)
            card.addView(colors, rowParams())
            paintDots()
        }

        val width = min(dp(720), resources.displayMetrics.widthPixels - dp(32))
        addView(card, LayoutParams(width, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
            .apply { topMargin = dp(12) })
    }

    fun open() {
        if (isOpen) return
        val level = runCatching {
            Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
        }.getOrDefault(DEFAULT_LEVEL)
        screenBar.progress = level - 1
        screenValue.text = percentText(level)
        val volume = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        soundBar.progress = volume
        soundValue.text = soundText(volume)
        showing = true
        videoSound.isChecked = prefs.slideshowVideoSound
        showing = false
        ring?.requestState()
        visibility = VISIBLE
        bringToFront()
        alpha = 0f
        card.translationY = -dp(160).toFloat()
        animate().alpha(1f).setDuration(ANIMATION_MS).start()
        card.animate().translationY(0f).setDuration(ANIMATION_MS).start()
    }

    fun close() {
        if (!isOpen) return
        animate().alpha(0f).setDuration(ANIMATION_MS).withEndAction { visibility = GONE }.start()
        card.animate().translationY(-dp(160).toFloat()).setDuration(ANIMATION_MS).start()
    }

    /** Shows the ring state the ring just published (as JSON); call on the main thread. */
    fun showRing(json: String) {
        val state = RingPanelState.parse(json) ?: return
        showing = true
        ledSwitch.isChecked = state.on
        if (!ledBar.isPressed) {
            ledBar.progress = state.brightness.coerceIn(1, MAX_LEVEL) - 1
            ledValue.text = percentText(state.brightness)
        }
        followPhoto.isChecked = state.followPhoto
        showing = false
        ringColor = if (state.on) state.color else -1
        paintDots()
    }

    private fun sendLedBrightness(level: Int, now: Long) {
        lastLedSend = now
        ring?.handle(LightRingCommand.Set(null, null, level, null))
    }

    /** Fills each color dot; the ring's current color gets a white edge. */
    private fun paintDots() = colorDots.forEach { (color, dot) ->
        dot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.rgb(color shr 16 and 0xFF, color shr 8 and 0xFF, color and 0xFF))
            setStroke(dp(if (color == ringColor) 3 else 1), if (color == ringColor) Color.WHITE else EDGE)
        }
    }

    /** Reports levels from [first] up: 1 for the 1–255 sliders, 0 for the volume. */
    private fun listener(
        first: Int = 1,
        start: () -> Unit = {},
        change: (Int) -> Unit,
        stop: (Int) -> Unit = {}
    ) = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
            if (fromUser) change(progress + first)
        }
        override fun onStartTrackingTouch(bar: SeekBar) = start()
        override fun onStopTrackingTouch(bar: SeekBar) = stop(bar.progress + first)
    }

    private fun row(lead: View, bar: SeekBar, value: TextView) = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        addView(lead, LinearLayout.LayoutParams(dp(150), LinearLayout.LayoutParams.WRAP_CONTENT))
        addView(bar, LinearLayout.LayoutParams(0, dp(48), 1f))
        addView(value, LinearLayout.LayoutParams(dp(64), LinearLayout.LayoutParams.WRAP_CONTENT))
    }

    private fun rowParams() = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }

    /** Slider over 1–255: 0 would turn the backlight off on some panels. */
    private fun seekBar() = SeekBar(context).apply {
        max = MAX_LEVEL - 1
        progressTintList = ColorStateList.valueOf(ACCENT)
        thumbTintList = ColorStateList.valueOf(Color.WHITE)
    }

    private fun label(text: Int) = TextView(context).apply { setText(text); styleText(this) }

    private fun valueText() = TextView(context).apply {
        styleText(this)
        gravity = Gravity.END
        setTextColor(MUTED)
    }

    private fun styleText(view: TextView) {
        view.setTextColor(Color.WHITE)
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
    }

    private fun percentText(level: Int) = "${brightnessPercent(level)}%"

    private fun soundText(volume: Int) = "${(volume * 100f / soundBar.max.coerceAtLeast(1)).roundToInt()}%"

    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()

    private companion object {
        const val MAX_LEVEL = 255
        const val DEFAULT_LEVEL = 128
        const val ANIMATION_MS = 200L
        const val LED_SEND_INTERVAL_MS = 100L
        val SCRIM = Color.argb(110, 0, 0, 0)
        val FILL = Color.argb(225, 22, 36, 70)
        val EDGE = Color.argb(46, 255, 255, 255)
        val ACCENT = Color.rgb(138, 180, 248)
        val MUTED = Color.rgb(170, 180, 200)
        /** Warm white, white, red, orange, green, blue, purple. */
        val RING_COLORS = intArrayOf(0xFFD6A0, 0xFFFFFF, 0xFF3B30, 0xFF9500, 0x30D158, 0x0A84FF, 0xBF5AF2)
    }
}
