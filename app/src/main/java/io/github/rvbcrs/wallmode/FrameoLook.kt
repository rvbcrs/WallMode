package io.github.rvbcrs.wallmode

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import kotlin.math.min

/**
 * The Frameo app's slideshow look, now used for camera snapshots: the whole image fitted inside the
 * screen over a blurred, slightly darkened center-crop of itself (Frameo: 10% scale, blur radius 8,
 * RGB minus 10). The Photo frame keeps its 800 ms crossfade and the blurred dashboard backdrop.
 */
internal object FrameoLook {
    const val CROSSFADE_MS = 800L
    private const val BACKGROUND_SCALE = 10
    private const val BLUR_RADIUS = 3 // 3 box passes of radius 3 ≈ Frameo's RenderScript radius 8
    private const val DARKEN = 10

    fun compose(photo: Bitmap, width: Int, height: Int): Bitmap {
        val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
        val small = backdrop(photo, width, height)
        val out = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawBitmap(small, null, Rect(0, 0, width, height), paint)
        small.recycle()
        val fit = fitInside(photo.width, photo.height, width, height)
        canvas.drawBitmap(photo, null, RectF(fit[0], fit[1], fit[2], fit[3]), paint)
        return out
    }

    /**
     * The blurred, slightly darkened center-crop of [photo] for a [width] x [height] screen, at a tenth
     * of that size: draw it scaled up with bitmap filtering.
     */
    fun backdrop(photo: Bitmap, width: Int, height: Int): Bitmap {
        val smallW = (width / BACKGROUND_SCALE).coerceAtLeast(1)
        val smallH = (height / BACKGROUND_SCALE).coerceAtLeast(1)
        val small = Bitmap.createBitmap(smallW, smallH, Bitmap.Config.ARGB_8888)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
        Canvas(small).drawBitmap(photo, centerCropSource(photo.width, photo.height, smallW, smallH), Rect(0, 0, smallW, smallH), paint)
        val pixels = IntArray(smallW * smallH)
        small.getPixels(pixels, 0, smallW, 0, 0, smallW, smallH)
        repeat(3) { boxBlur(pixels, smallW, smallH, BLUR_RADIUS) }
        darken(pixels, DARKEN)
        small.setPixels(pixels, 0, smallW, 0, 0, smallW, smallH)
        return small
    }

    /** Centered rect (left, top, right, bottom) scaling the source to fit inside, up or down. */
    fun fitInside(srcW: Int, srcH: Int, dstW: Int, dstH: Int): FloatArray {
        val scale = min(dstW / srcW.toFloat(), dstH / srcH.toFloat())
        val w = srcW * scale
        val h = srcH * scale
        val left = (dstW - w) / 2f
        val top = (dstH - h) / 2f
        return floatArrayOf(left, top, left + w, top + h)
    }

    private fun centerCropSource(srcW: Int, srcH: Int, dstW: Int, dstH: Int): Rect {
        val scale = maxOf(dstW / srcW.toFloat(), dstH / srcH.toFloat())
        val cropW = (dstW / scale).toInt().coerceIn(1, srcW)
        val cropH = (dstH / scale).toInt().coerceIn(1, srcH)
        val left = (srcW - cropW) / 2
        val top = (srcH - cropH) / 2
        return Rect(left, top, left + cropW, top + cropH)
    }

    /** One horizontal + vertical box-blur pass on opaque ARGB pixels, edges clamped. */
    fun boxBlur(pixels: IntArray, width: Int, height: Int, radius: Int) {
        val tmp = IntArray(pixels.size)
        blurLine(pixels, tmp, width, height, radius, horizontal = true)
        blurLine(tmp, pixels, width, height, radius, horizontal = false)
    }

    private fun blurLine(src: IntArray, dst: IntArray, width: Int, height: Int, radius: Int, horizontal: Boolean) {
        val lines = if (horizontal) height else width
        val length = if (horizontal) width else height
        val window = radius * 2 + 1
        for (line in 0 until lines) {
            fun at(i: Int): Int {
                val c = i.coerceIn(0, length - 1)
                return src[if (horizontal) line * width + c else c * width + line]
            }
            var r = 0; var g = 0; var b = 0
            for (i in -radius..radius) { val p = at(i); r += p shr 16 and 0xFF; g += p shr 8 and 0xFF; b += p and 0xFF }
            for (i in 0 until length) {
                dst[if (horizontal) line * width + i else i * width + line] =
                    (0xFF shl 24) or ((r / window) shl 16) or ((g / window) shl 8) or (b / window)
                val out = at(i - radius); val inc = at(i + radius + 1)
                r += (inc shr 16 and 0xFF) - (out shr 16 and 0xFF)
                g += (inc shr 8 and 0xFF) - (out shr 8 and 0xFF)
                b += (inc and 0xFF) - (out and 0xFF)
            }
        }
    }

    fun darken(pixels: IntArray, amount: Int) {
        for (i in pixels.indices) {
            val p = pixels[i]
            val r = ((p shr 16 and 0xFF) - amount).coerceAtLeast(0)
            val g = ((p shr 8 and 0xFF) - amount).coerceAtLeast(0)
            val b = ((p and 0xFF) - amount).coerceAtLeast(0)
            pixels[i] = (p and 0xFF000000.toInt()) or (r shl 16) or (g shl 8) or b
        }
    }
}
