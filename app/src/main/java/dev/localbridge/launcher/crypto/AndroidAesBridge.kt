package dev.localbridge.launcher.crypto

import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * AES-128-CBC bridge without padding (AES/CBC/NoPadding) matching offline_server.py.
 */
object AndroidAesBridge {
    private const val TRANSFORMATION = "AES/CBC/NoPadding"

    @JvmStatic
    fun decrypt(data: ByteArray, key: ByteArray, iv: ByteArray): ByteArray {
        return runCipher(Cipher.DECRYPT_MODE, data, key, iv)
    }

    @JvmStatic
    fun encrypt(data: ByteArray, key: ByteArray, iv: ByteArray): ByteArray {
        return runCipher(Cipher.ENCRYPT_MODE, data, key, iv)
    }

    private fun runCipher(opMode: Int, data: ByteArray, key: ByteArray, iv: ByteArray): ByteArray {
        require(key.size == 16) { "AES-128 key must be 16 bytes, got ${key.size}" }
        require(iv.size == 16) { "AES-CBC IV must be 16 bytes, got ${iv.size}" }
        require(data.size % 16 == 0) { "AES/CBC/NoPadding requires multiple of 16 bytes" }
        if (data.isEmpty()) return ByteArray(0)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(opMode, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(data)
    }
}
