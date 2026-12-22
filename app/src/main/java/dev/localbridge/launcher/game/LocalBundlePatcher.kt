package dev.localbridge.launcher.game

import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest

data class PatchResult(
    val ok: Boolean,
    val isStub: Boolean,
    val outputFile: File?,
    val message: String,
)

/**
 * Validated stub for on-device patching of logic_orig.unity3d.
 *
 * patch_bundle.py in C:\ace_work relies on UnityPy (which brings heavy native C/C++
 * dependencies not safe for Chaquopy arm64-v8a / armeabi-v7a). Until a lightweight
 * stdlib-only UnityFS TextAsset patcher is approved, this stub validates the original
 * backup integrity and returns an explicit status without altering the game file.
 */
object LocalBundlePatcher {

    fun patchCopy(
        sourceOrigFile: File,
        outputPatchedFile: File,
        expectedOrigSizeBytes: Long,
        expectedOrigSha256: String,
    ): PatchResult {
        if (!sourceOrigFile.isFile || sourceOrigFile.length() <= 0L) {
            return PatchResult(
                ok = false,
                isStub = true,
                outputFile = null,
                message = "Cadangan logic_orig.unity3d belum ada. Jalankan Backup Asli terlebih dahulu.",
            )
        }

        val actualSize = sourceOrigFile.length()
        if (expectedOrigSizeBytes > 0L && actualSize != expectedOrigSizeBytes) {
            return PatchResult(
                ok = false,
                isStub = true,
                outputFile = null,
                message = "Ukuran cadangan asli tidak cocok ($actualSize != $expectedOrigSizeBytes).",
            )
        }

        val actualSha = computeSha256(sourceOrigFile)
        if (expectedOrigSha256.isNotBlank() &&
            !actualSha.equals(expectedOrigSha256, ignoreCase = true)
        ) {
            return PatchResult(
                ok = false,
                isStub = true,
                outputFile = null,
                message = "Hash SHA-256 cadangan asli tidak cocok dengan metadata.",
            )
        }

        if (outputPatchedFile.exists()) {
            outputPatchedFile.delete()
        }

        val knownMatch = actualSha.equals(GameBundleConstants.KNOWN_ORIG_SHA256, ignoreCase = true)
        val integrityNote = if (knownMatch) {
            "SHA-256 cadangan cocok dengan versi asli yang dikenal."
        } else {
            "SHA-256 cadangan valid (${actualSha.take(12)}...)."
        }

        return PatchResult(
            ok = false,
            isStub = true,
            outputFile = null,
            message = "Stub Patch Lokal aktif ($integrityNote). " +
                "Patcher UnityPy tidak disertakan di Chaquopy; pilih modul patch ringan berbasis Python standar terlebih dahulu.",
        )
    }

    fun computeSha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        BufferedInputStream(FileInputStream(file)).use { input ->
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                md.update(buf, 0, read)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
