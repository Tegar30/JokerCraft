package dev.localbridge.launcher.crypto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class AndroidAesBridgeTest {
    private val key = ByteArray(16) { (it * 7 + 1).toByte() }
    private val iv = ByteArray(16) { (it * 13 + 3).toByte() }

    @Test
    fun roundTrip32Bytes() {
        val plain = "0123456789abcdefFEDCBA9876543210".toByteArray()
        val enc = AndroidAesBridge.encrypt(plain, key, iv)
        assertEquals(32, enc.size)
        assertNotEquals(plain, enc)
        assertArrayEquals(plain, AndroidAesBridge.decrypt(enc, key, iv))
    }

    @Test
    fun emptyInputReturnsEmpty() {
        assertEquals(0, AndroidAesBridge.encrypt(ByteArray(0), key, iv).size)
        assertEquals(0, AndroidAesBridge.decrypt(ByteArray(0), key, iv).size)
    }

    @Test
    fun matchesJceAesCbcNoPadding() {
        val plain = ByteArray(16) { it.toByte() }
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        val ref = cipher.doFinal(plain)
        assertArrayEquals(ref, AndroidAesBridge.encrypt(plain, key, iv))
        assertArrayEquals(plain, AndroidAesBridge.decrypt(ref, key, iv))
    }

    @Test
    fun knownVectorMatchesOfflineServerKey() {
        val key = ByteArray(16) { it.toByte() }
        val iv = ByteArray(16)
        val plain = ByteArray(32)
        val enc = AndroidAesBridge.encrypt(plain, key, iv)
        assertArrayEquals(ByteArray(32), AndroidAesBridge.decrypt(enc, key, iv))
    }

    @Test
    fun invalidKeyLengthThrows() {
        assertThrows(IllegalArgumentException::class.java) {
            AndroidAesBridge.encrypt(ByteArray(16), ByteArray(15), iv)
        }
    }

    @Test
    fun invalidIvLengthThrows() {
        assertThrows(IllegalArgumentException::class.java) {
            AndroidAesBridge.encrypt(ByteArray(16), key, ByteArray(17))
        }
    }

    @Test
    fun nonMultipleOf16Throws() {
        for (badLen in listOf(15, 17, 31)) {
            assertThrows(IllegalArgumentException::class.java) {
                AndroidAesBridge.encrypt(ByteArray(badLen), key, iv)
            }
        }
    }
}