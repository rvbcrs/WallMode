package io.github.rvbcrs.wallmode

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class FrameoLookTest {
    @Test
    fun portraitPhotoIsFittedAndCentredOnLandscapeScreen() {
        assertArrayEquals(floatArrayOf(390f, 0f, 890f, 800f), FrameoLook.fitInside(1000, 1600, 1280, 800), 0.01f)
        // Small photos are scaled up, as in Frameo.
        assertArrayEquals(floatArrayOf(0f, 40f, 1280f, 760f), FrameoLook.fitInside(640, 360, 1280, 800), 0.01f)
    }

    @Test
    fun boxBlurKeepsFlatAreasAndSpreadsEdges() {
        val w = 9
        val pixels = IntArray(w) { if (it == 4) 0xFFFFFFFF.toInt() else 0xFF000000.toInt() }
        FrameoLook.boxBlur(pixels, w, 1, 1)
        assertEquals(0xFF000000.toInt(), pixels[0])
        assertEquals(0xFF555555.toInt(), pixels[3]) // 255 / 3 spread to the neighbours
        assertEquals(0xFF555555.toInt(), pixels[4])
        assertEquals(0xFF555555.toInt(), pixels[5])
        assertEquals(0xFF000000.toInt(), pixels[6])

        val flat = IntArray(16) { 0xFF336699.toInt() }
        FrameoLook.boxBlur(flat, 4, 4, 3)
        flat.forEach { assertEquals(0xFF336699.toInt(), it) }
    }

    @Test
    fun darkenSubtractsPerChannelAndClampsAtZero() {
        val pixels = intArrayOf(0xFF0A1405.toInt(), 0xFFFFFFFF.toInt())
        FrameoLook.darken(pixels, 10)
        assertEquals(0xFF000A00.toInt(), pixels[0])
        assertEquals(0xFFF5F5F5.toInt(), pixels[1])
    }
}
