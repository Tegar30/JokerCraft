package dev.localbridge.launcher.crypto

import android.os.Build
import android.util.Base64
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec

/**
 * Optional Ed25519 signature verifier stub for future signed OTA manifests.
 * Disabled by default when [publicKeyEncoded] is blank.
 */
object Ed25519Verifier {
    fun isEnabled(publicKeyEncoded: String?): Boolean = !publicKeyEncoded.isNullOrBlank()

    fun verifyOrSkip(
        payload: ByteArray,
        signatureBase64: String?,
        publicKeyEncoded: String?,
    ): Boolean {
        val trimmedKey = publicKeyEncoded?.trim().orEmpty()
        if (trimmedKey.isEmpty()) {
            return true
        }
        val sigText = signatureBase64?.trim().orEmpty()
        if (sigText.isEmpty()) {
            return false
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return false
        }
        return try {
            val pubBytes = Base64.decode(trimmedKey, Base64.DEFAULT)
            val sigBytes = Base64.decode(sigText, Base64.DEFAULT)
            val keySpec = X509EncodedKeySpec(pubBytes)
            val publicKey = KeyFactory.getInstance("Ed25519").generatePublic(keySpec)
            val verifier = Signature.getInstance("Ed25519")
            verifier.initVerify(publicKey)
            verifier.update(payload)
            verifier.verify(sigBytes)
        } catch (_: Exception) {
            false
        }
    }
}
