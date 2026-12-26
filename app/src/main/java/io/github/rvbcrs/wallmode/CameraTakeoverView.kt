package io.github.rvbcrs.wallmode

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.SystemClock
import android.util.AttributeSet
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.TextureView
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.rtsp.RtspMediaSource
import androidx.media3.datasource.DefaultHttpDataSource
import kotlin.concurrent.thread
import kotlin.math.min
import kotlin.math.roundToInt

/** Plays the built-in ding-dong once at the media volume. Sound is optional: failures stay silent. */
internal fun playDoorbellChime(context: Context) {
    try {
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        val session = context.getSystemService(AudioManager::class.java).generateAudioSessionId()
        MediaPlayer.create(context, R.raw.doorbell_chime, attributes, session)?.apply {
            setOnCompletionListener { it.release() }
            start()
        }
    } catch (_: RuntimeException) {
        // A device without an available output still shows the camera.
    }
}

/**
 * Fullscreen live camera for a camera takeover (doorbell): an RTSP stream played with hardware
 * decoding ([play]), or a Home Assistant camera polled by snapshot ([start]). Either way the picture
 * is fitted over a blurred copy of its first frame, like the Photo frame scene, so a portrait doorbell
 * image fills a landscape screen.
 */
internal class CameraTakeoverView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {
    private val backdrop = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_XY }
    private val frame = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
    private val video = TextureView(context).apply { visibility = GONE }
    private val status = TextView(context).apply {
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
        gravity = Gravity.CENTER
    }
    private var player: ExoPlayer? = null

    /** True once stream frames show, false on a stream error or [stop]. */
    var onLive: ((Boolean) -> Unit)? = null

    /** When set, a stream error calls this instead of retrying the same URL (HLS URLs expire). */
    var onStreamError: (() -> Unit)? = null
    private val retryStream = Runnable { reconnect() }

    /** When the last video frame came in, or the connection was started. */
    @Volatile
    private var lastFrameAt = 0L

    /** A stream that goes quiet, or that its server closes, reports no error: the picture just freezes. */
    private val watchdog = object : Runnable {
        override fun run() {
            postDelayed(this, WATCHDOG_MS)
            if (SystemClock.elapsedRealtime() - lastFrameAt < STALL_MS) return
            Log.w(TAG, "Camera stream stalled")
            lastFrameAt = SystemClock.elapsedRealtime()
            showStatus(R.string.camera_connecting)
            onLive?.invoke(false)
            onStreamError?.invoke() ?: reconnect()
        }
    }

    @Volatile
    private var session: Any? = null

    init {
        setBackgroundColor(Color.BLACK)
        addView(backdrop, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(frame, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(video, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, Gravity.CENTER))
        addView(status, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER))
    }

    /**
     * Plays [stream] with a small buffer: `rtsp://user:pass@host/path` over TCP, or an HLS playlist
     * (`http(s)://…m3u8`, e.g. from Home Assistant's `camera/stream`). Retries after errors unless
     * [onStreamError] takes over. Without [audio] the sound track is not decoded (dashboard cards are silent).
     */
    @OptIn(UnstableApi::class)
    fun play(stream: String, audio: Boolean = true) {
        stop()
        val current = Any().also { session = it }
        showStatus(R.string.camera_connecting)
        video.visibility = VISIBLE
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(LIVE_MIN_BUFFER_MS, LIVE_MAX_BUFFER_MS, LIVE_START_BUFFER_MS, LIVE_START_BUFFER_MS)
            .build()
        val exo = ExoPlayer.Builder(context).setLoadControl(loadControl).build().also { player = it }
        exo.setVideoTextureView(video)
        exo.setVideoFrameMetadataListener { _, _, _, _ -> lastFrameAt = SystemClock.elapsedRealtime() }
        if (!audio) {
            exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true).build()
        }
        exo.addListener(object : Player.Listener {
            override fun onVideoSizeChanged(videoSize: VideoSize) = fitVideo(videoSize)

            override fun onRenderedFirstFrame() {
                status.visibility = GONE
                onLive?.invoke(true)
                // The texture can still be blank at the first-frame callback: copy a later frame.
                postDelayed({
                    if (session === current && backdrop.drawable == null) blurIntoBackdrop(video.bitmap, current)
                }, BACKDROP_DELAY_MS)
            }

            override fun onPlayerError(error: PlaybackException) {
                // Only the code: the stream URL carries the camera's credentials.
                Log.w(TAG, "Camera stream failed: ${error.errorCodeName}")
                showStatus(R.string.camera_unavailable)
                onLive?.invoke(false)
                removeCallbacks(retryStream)
                val handler = onStreamError
                if (handler != null) handler() else postDelayed(retryStream, RETRY_MS)
            }
        })
        val item = MediaItem.fromUri(stream)
        exo.setMediaSource(
            if (stream.startsWith("rtsp", ignoreCase = true)) {
                RtspMediaSource.Factory()
                    .setForceUseRtpTcp(true)
                    .setTimeoutMs(RTSP_TIMEOUT_MS)
                    .setSocketFactory(RtspSdpFixSocketFactory)
                    .createMediaSource(item)
            } else {
                // Home Assistant answers the first playlist request only once a segment exists.
                HlsMediaSource.Factory(DefaultHttpDataSource.Factory().setReadTimeoutMs(HLS_READ_TIMEOUT_MS))
                    .createMediaSource(item)
            }
        )
        exo.playWhenReady = true
        lastFrameAt = SystemClock.elapsedRealtime()
        exo.prepare()
        postDelayed(watchdog, WATCHDOG_MS)
    }

    /** Opens the stream again from its live start; without the seek it would wait to reach the old position. */
    private fun reconnect() {
        removeCallbacks(retryStream)
        lastFrameAt = SystemClock.elapsedRealtime()
        player?.apply {
            stop()
            seekToDefaultPosition()
            prepare()
        }
    }

    /** Shows Home Assistant camera [entityId] by polling its snapshot, at most every [frameMs], over the stored access token. */
    fun start(client: HomeAssistantClient, entityId: String, frameMs: Long = MIN_FRAME_MS) {
        stop()
        showStatus(R.string.camera_connecting)
        if (!client.isConfigured) {
            status.setText(R.string.native_auth_failed)
            return
        }
        val current = Any().also { session = it }
        // ponytail: snapshot polling (~4 fps max); use an RTSP stream when the camera has one.
        thread(name = "WallModeCamera", isDaemon = true) {
            var backdropDone = false
            while (session === current) {
                val started = SystemClock.uptimeMillis()
                val bytes = client.fetchCameraImage(entityId)
                val image = bytes?.let { BitmapFactory.decodeByteArray(it, 0, it.size, rgb565()) }
                val blurred = if (image != null && !backdropDone && width > 0 && height > 0) {
                    backdropDone = true
                    FrameoLook.compose(image, width, height)
                } else {
                    null
                }
                post { if (session === current) showSnapshot(image, blurred) }
                val wait = (if (image == null) RETRY_MS else frameMs) - (SystemClock.uptimeMillis() - started)
                if (wait > 0) SystemClock.sleep(wait)
            }
        }
    }

    fun stop() {
        session = null
        removeCallbacks(retryStream)
        removeCallbacks(watchdog)
        player?.release()
        player = null
        video.visibility = GONE
        frame.setImageDrawable(null)
        backdrop.setImageDrawable(null)
        onLive?.invoke(false)
    }

    private fun showStatus(text: Int) {
        status.setText(text)
        status.visibility = VISIBLE
    }

    private fun showSnapshot(image: Bitmap?, blurred: Bitmap?) {
        if (image == null) {
            if (frame.drawable == null) showStatus(R.string.camera_unavailable)
            return
        }
        status.visibility = GONE
        blurred?.let(backdrop::setImageBitmap)
        frame.setImageBitmap(image)
    }

    /** Sizes the video view to the stream's aspect ratio, fitted and centered. */
    private fun fitVideo(size: VideoSize) {
        if (size.width == 0 || size.height == 0 || width == 0 || height == 0) return
        val aspect = size.width * size.pixelWidthHeightRatio / size.height
        val scale = min(width / aspect, height.toFloat())
        video.layoutParams = LayoutParams((scale * aspect).roundToInt(), scale.roundToInt(), Gravity.CENTER)
    }

    private fun blurIntoBackdrop(image: Bitmap?, current: Any) {
        image ?: return
        val w = width
        val h = height
        if (w == 0 || h == 0) return
        thread(name = "WallModeCameraBlur", isDaemon = true) {
            val blurred = FrameoLook.compose(image, w, h)
            post { if (session === current) backdrop.setImageBitmap(blurred) }
        }
    }

    override fun onDetachedFromWindow() {
        stop()
        super.onDetachedFromWindow()
    }

    private companion object {
        const val TAG = "WallModeCamera"
        const val MIN_FRAME_MS = 250L
        const val RETRY_MS = 2_000L
        const val RTSP_TIMEOUT_MS = 8_000L
        // Longer than the RTSP timeout, so a camera that does not answer still reports its own error.
        const val STALL_MS = 10_000L
        const val WATCHDOG_MS = 2_000L
        const val HLS_READ_TIMEOUT_MS = 20_000
        const val BACKDROP_DELAY_MS = 1_000L
        // Live view: start after a quarter second of video and never hold more than two seconds.
        const val LIVE_MIN_BUFFER_MS = 500
        const val LIVE_MAX_BUFFER_MS = 2_000
        const val LIVE_START_BUFFER_MS = 250

        // Half the memory of ARGB per frame; Options is mutable, so one per decode.
        fun rgb565() = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 }
    }
}
