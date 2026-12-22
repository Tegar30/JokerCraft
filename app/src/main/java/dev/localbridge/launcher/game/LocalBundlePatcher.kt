package dev.localbridge.launcher.game

import android.content.Context
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest

data class PatchResult(
    val ok: Boolean,
    val isStub: Boolean,
    val outputFile: File?,
    val message: String,
)

/**
 * Extracts and verifies the APK-bundled offline logic.unity3d patch after validating
 * that the user's original backup matches the known original bundle size and SHA-256.
 */
object LocalBundlePatcher {

    fun patchCopy(
        context: Context,
        sourceOrigFile: File,
        outputPatchedFile: File,
        expectedOrigSizeBytes: Long,
        expectedOrigSha256: String,
    ): PatchResult {
        if (!sourceOrigFile.isFile || sourceOrigFile.length() <= 0L) {
            return PatchResult(
                ok = false,
                isStub = false,
                outputFile = null,
                message = "Cadangan logic_orig.unity3d belum ada. Jalankan Backup Asli terlebih dahulu.",
            )
        }

        val actualSize = sourceOrigFile.length()
        if (expectedOrigSizeBytes > 0L && actualSize != expectedOrigSizeBytes) {
            return PatchResult(
                ok = false,
                isStub = false,
                outputFile = null,
                message = "Ukuran cadangan asli tidak cocok dengan metadata ($actualSize != $expectedOrigSizeBytes byte).",
            )
        }
        if (actualSize != GameBundleConstants.KNOWN_ORIG_SIZE_BYTES) {
            return PatchResult(
                ok = false,
                isStub = false,
                outputFile = null,
                message = "Ukuran cadangan asli tidak sesuai versi yang didukung ($actualSize != ${GameBundleConstants.KNOWN_ORIG_SIZE_BYTES} byte).",
            )
        }

        val actualSha = computeSha256(sourceOrigFile)
        if (expectedOrigSha256.isNotBlank() &&
            !actualSha.equals(expectedOrigSha256, ignoreCase = true)
        ) {
            return PatchResult(
                ok = false,
                isStub = false,
                outputFile = null,
                message = "Hash SHA-256 cadangan asli tidak cocok dengan metadata.",
            )
        }
        if (!actualSha.equals(GameBundleConstants.KNOWN_ORIG_SHA256, ignoreCase = true)) {
            return PatchResult(
                ok = false,
                isStub = false,
                outputFile = null,
                message = "Hash SHA-256 cadangan asli tidak cocok dengan bundel yang didukung (${actualSha.take(12)}...).",
            )
        }

        outputPatchedFile.parentFile?.mkdirs()
        if (outputPatchedFile.exists()) {
            outputPatchedFile.delete()
        }

        try {
            context.assets.open(GameBundleConstants.PATCH_ASSET_PATH).use { input ->
                FileOutputStream(outputPatchedFile).use { output ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        output.write(buf, 0, read)
                    }
                    output.fd.sync()
                }
            }
        } catch (_: FileNotFoundException) {
            outputPatchedFile.delete()
            return PatchResult(
                ok = false,
                isStub = false,
                outputFile = null,
                message = "Aset patch ${GameBundleConstants.PATCH_ASSET_PATH} belum tersedia di dalam APK.",
            )
        } catch (e: IOException) {
            outputPatchedFile.delete()
            return PatchResult(
                ok = false,
                isStub = false,
                outputFile = null,
                message = "Gagal membaca aset patch dari APK: ${e.message ?: "error I/O"}.",
            )
        }

        val patchedSize = outputPatchedFile.length()
        if (patchedSize != GameBundleConstants.KNOWN_PATCHED_SIZE_BYTES) {
            outputPatchedFile.delete()
            return PatchResult(
                ok = false,
                isStub = false,
                outputFile = null,
                message = "Ukuran aset patch tidak valid ($patchedSize != ${GameBundleConstants.KNOWN_PATCHED_SIZE_BYTES} byte).",
            )
        }

        val patchedSha = computeSha256(outputPatchedFile)
        if (!patchedSha.equals(GameBundleConstants.KNOWN_PATCHED_SHA256, ignoreCase = true)) {
            outputPatchedFile.delete()
            return PatchResult(
                ok = false,
                isStub = false,
                outputFile = null,
                message = "Hash SHA-256 aset patch tidak valid (${patchedSha.take(12)}...).",
            )
        }

        return PatchResult(
            ok = true,
            isStub = false,
            outputFile = outputPatchedFile,
            message = "File patch Mode Offline terverifikasi dan siap dipasang.",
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
