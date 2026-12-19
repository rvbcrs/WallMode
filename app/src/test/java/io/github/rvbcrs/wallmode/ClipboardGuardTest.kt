package io.github.rvbcrs.wallmode

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipboardGuardTest {
    interface FakeClipboard {
        fun hasPrimaryClip(pkg: String): Boolean
        fun getPrimaryClip(pkg: String): String?
        fun setPrimaryClip(text: String)
    }

    private class Broken : FakeClipboard {
        var stored: String? = null
        override fun hasPrimaryClip(pkg: String): Boolean =
            throw NullPointerException("ITrustManager.isDeviceLocked on a null object reference")
        override fun getPrimaryClip(pkg: String): String? = throw NullPointerException("broken")
        override fun setPrimaryClip(text: String) {
            stored = text
        }
    }

    @Test
    fun runtimeFailuresBecomeAnEmptyClipboardWhileWorkingCallsPassThrough() {
        val delegate = Broken()
        val guarded = ClipboardGuard.guardedProxy(FakeClipboard::class.java, delegate) as FakeClipboard

        assertFalse(guarded.hasPrimaryClip("pkg"))
        assertNull(guarded.getPrimaryClip("pkg"))
        guarded.setPrimaryClip("copied")
        assertEquals("copied", delegate.stored)
    }

    @Test
    fun healthyResultsAreReturnedUnchanged() {
        val healthy = object : FakeClipboard {
            override fun hasPrimaryClip(pkg: String) = true
            override fun getPrimaryClip(pkg: String) = "clip:$pkg"
            override fun setPrimaryClip(text: String) = Unit
        }
        val guarded = ClipboardGuard.guardedProxy(FakeClipboard::class.java, healthy) as FakeClipboard
        assertTrue(guarded.hasPrimaryClip("x"))
        assertEquals("clip:x", guarded.getPrimaryClip("x"))
    }
}
