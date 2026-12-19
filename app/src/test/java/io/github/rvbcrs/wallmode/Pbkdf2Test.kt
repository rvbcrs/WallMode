package io.github.rvbcrs.wallmode

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

class Pbkdf2Test {
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

    @Test
    fun matchesRfcTestVectors() {
        val salt = "salt".toByteArray()
        assertEquals(
            "120fb6cffcf8b32c43e7225256c4f837a86548c92ccc35480805987cb70be17b",
            hex(KioskPreferences.pbkdf2("password", salt, 1))
        )
        assertEquals(
            "c5e478d59288c841aa530db6845c4c8d962893a001ce4e11a4963873aa98134a",
            hex(KioskPreferences.pbkdf2("password", salt, 4096))
        )
    }

    @Test
    fun calibrationTargetsHalfASecondWithinBounds() {
        assertEquals(10_000, KioskPreferences.calibratedIterations(2_000, 120)) // Denver frame: ~8k, raised to floor
        assertEquals(50_000, KioskPreferences.calibratedIterations(2_000, 20))
        assertEquals(120_000, KioskPreferences.calibratedIterations(2_000, 0)) // fast device: capped
    }

    @Test
    fun matchesPlatformPbkdf2SoExistingHashesStillVerify() {
        val salt = ByteArray(16) { it.toByte() }
        listOf("", "1234", "wällmode-ä€", "x".repeat(100)).forEach { password ->
            val spec = PBEKeySpec(password.toCharArray(), salt, 1000, 256)
            val expected = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            assertArrayEquals(password, expected, KioskPreferences.pbkdf2(password, salt, 1000))
        }
    }
}
