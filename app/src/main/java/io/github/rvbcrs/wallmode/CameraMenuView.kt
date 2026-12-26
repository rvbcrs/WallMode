package io.github.rvbcrs.wallmode

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/**
 * The camera menu pulled up from the bottom edge: a tile with a still picture and the name for each
 * camera chosen in the settings. A tap on a tile calls [onPick]; a tap beside the sheet closes it, and
 * so does a minute without touches, because the pictures are stills from when it opened.
 */
internal class CameraMenuView(
    context: Context,
    private val client: () -> HomeAssistantClient,
    private val onPick: (MenuCamera) -> Unit
) : FrameLayout(context) {
    private val grid = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val scroll = ScrollView(context).apply {
        isClickable = true // taps between the tiles do not close the menu
        background = GradientDrawable().apply {
            val round = dp(24).toFloat()
            cornerRadii = floatArrayOf(round, round, round, round, 0f, 0f, 0f, 0f)
            setColor(FILL)
            setStroke(dp(1), EDGE)
        }
        setPadding(dp(12), dp(12), dp(12), dp(12))
        addView(grid)
    }
    /** The last picture of each camera: shown dimmed at the next opening until the new one is in. */
    private val pictures = HashMap<String, Bitmap>()
    private var loaders: ExecutorService? = null
    private val autoClose = Runnable { close() }

    var isOpen = false
        private set

    init {
        visibility = GONE
        setBackgroundColor(SCRIM)
        setOnClickListener { close() }
        addView(scroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM).apply {
            setMargins(dp(12), dp(48), dp(12), 0) // down to the edge: a second swipe up must not close it
        })
    }

    fun open(cameras: List<MenuCamera>) {
        if (isOpen || cameras.isEmpty()) return
        isOpen = true
        pictures.keys.retainAll(cameras.mapTo(HashSet()) { it.entity })
        val screen = resources.displayMetrics.widthPixels
        val columns = (screen / dp(TILE_WIDTH_DP)).coerceAtLeast(2)
        val tileHeight = (screen - dp(48)) / columns * 9 / 16
        grid.removeAllViews()
        val tiles = cameras.map(::Tile)
        tiles.chunked(columns).forEach { row ->
            grid.addView(LinearLayout(context).apply {
                row.forEach { addView(it.view, tileParams(tileHeight)) }
                repeat(columns - row.size) { addView(View(context), tileParams(tileHeight)) }
            })
        }
        scroll.scrollTo(0, 0)
        load(tiles)
        restartAutoClose()
        visibility = VISIBLE
        bringToFront()
        alpha = 0f
        scroll.translationY = dp(160).toFloat()
        animate().alpha(1f).setDuration(ANIMATION_MS).withEndAction(null).start()
        scroll.animate().translationY(0f).setDuration(ANIMATION_MS).start()
    }

    fun close() {
        if (!isOpen) return
        isOpen = false
        removeCallbacks(autoClose)
        stopLoading()
        animate().alpha(0f).setDuration(ANIMATION_MS).withEndAction { visibility = GONE }.start()
        scroll.animate().translationY(dp(160).toFloat()).setDuration(ANIMATION_MS).start()
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (isOpen) restartAutoClose()
        return super.dispatchTouchEvent(ev)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(autoClose)
        stopLoading()
        super.onDetachedFromWindow()
    }

    private fun restartAutoClose() {
        removeCallbacks(autoClose)
        postDelayed(autoClose, AUTO_CLOSE_MS)
    }

    /** Fetches every still over a few connections: a camera can take seconds to answer. */
    private fun load(tiles: List<Tile>) {
        stopLoading()
        val client = client()
        val pool = Executors.newFixedThreadPool(LOADERS).also { loaders = it }
        tiles.forEach { tile ->
            pool.execute {
                val picture = client.fetchCameraImage(tile.camera.entity, PICTURE_WIDTH, PICTURE_HEIGHT)?.let(::decode)
                post { if (loaders === pool) tile.show(picture) }
            }
        }
        pool.shutdown() // ends its threads after the last picture
    }

    private fun stopLoading() {
        loaders?.shutdownNow()
        loaders = null
    }

    /** Home Assistant scales most pictures itself; the rest is scaled here, or a full tile sheet eats the heap. */
    private fun decode(bytes: ByteArray): Bitmap? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        if (options.outWidth <= 0 || options.outHeight <= 0) return null
        options.inJustDecodeBounds = false
        options.inSampleSize = ambientImageSampleSize(options.outWidth, options.outHeight, 2 * PICTURE_WIDTH)
        options.inPreferredConfig = Bitmap.Config.RGB_565
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    }

    private fun tileParams(height: Int) = LinearLayout.LayoutParams(0, height, 1f).apply { setMargins(dp(4), dp(4), dp(4), dp(4)) }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()

    private inner class Tile(val camera: MenuCamera) {
        private val picture = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            alpha = STALE_ALPHA
            setImageBitmap(pictures[camera.entity])
        }
        private val status = TextView(context).apply {
            setTextColor(MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setText(R.string.camera_menu_loading)
        }
        val view = FrameLayout(context).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(TILE)
            }
            clipToOutline = true
            contentDescription = camera.name
            addView(picture, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            addView(status, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER))
            addView(TextView(context).apply {
                text = camera.name
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                setPadding(dp(10), dp(14), dp(10), dp(6))
                background = GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, intArrayOf(SCRIM_LABEL, Color.TRANSPARENT))
            }, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
            setOnClickListener {
                close()
                onPick(camera)
            }
        }

        /** The new still, or null when the camera gave none; it stays tappable, the stream may still work. */
        fun show(bitmap: Bitmap?) {
            if (bitmap == null) pictures.remove(camera.entity) else pictures[camera.entity] = bitmap
            picture.setImageBitmap(bitmap)
            picture.alpha = 1f
            status.setText(R.string.camera_menu_no_picture)
            status.visibility = if (bitmap == null) View.VISIBLE else View.GONE
        }
    }

    private companion object {
        const val TILE_WIDTH_DP = 240
        const val PICTURE_WIDTH = 480
        const val PICTURE_HEIGHT = 270
        const val LOADERS = 4
        const val STALE_ALPHA = 0.45f
        const val ANIMATION_MS = 200L
        const val AUTO_CLOSE_MS = 60_000L
        val SCRIM = Color.argb(110, 0, 0, 0)
        val SCRIM_LABEL = Color.argb(190, 0, 0, 0)
        val FILL = Color.argb(235, 22, 36, 70)
        val TILE = Color.argb(255, 40, 50, 74)
        val EDGE = Color.argb(46, 255, 255, 255)
        val MUTED = Color.rgb(170, 180, 200)
    }
}
