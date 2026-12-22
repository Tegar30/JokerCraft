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
                message = "Original backup logic_orig.unity3d not found. Run Backup Original first.",
            )
        }

        val actualSize = sourceOrigFile.length()
        if (expectedOrigSizeBytes > 0L && actualSize != expectedOrigSizeBytes) {
            return PatchResult(
                ok = false,
                isStub = false,
                outputFile = null,
                message = "Original backup size does not match metadata ($actualSize != $expectedOrigSizeBytes bytes).",
            )
        }
        if (actualSize != GameBundleConstants.KNOWN_ORIG_SIZE_BYTES) {
            return PatchResult(
                ok = false,
                isStub = false,
                outputFile = null,
                message = "Original backup size does not match the supported game version ($actualSize != ${GameBundleConstants.KNOWN_ORIG_SIZE_BYTES} bytes).",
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
                message = "Original backup SHA-256 does not match metadata.",
            )
        }
        if (!actualSha.equals(GameBundleConstants.KNOWN_ORIG_SHA256, ignoreCase = true)) {
            return PatchResult(
                ok = false,
                isStub = false,
                outputFile = null,
                message = "Original backup SHA-256 does not match the supported bundle (${actualSha.take(12)}...).",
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
                message = "Bundled patch asset ${GameBundleConstants.PATCH_ASSET_PATH} is missing from this APK.",
            )
        } catch (e: IOException) {
            outputPatchedFile.delete()
            return PatchResult(
                ok = false,
                isStub = false,
                outputFile = null,
                message = "Failed to read bundled patch asset from APK: ${e.message ?: "I/O error"}.",
            )
        }

        val patchedSize = outputPatchedFile.length()
        if (patchedSize != GameBundleConstants.KNOWN_PATCHED_SIZE_BYTES) {
            outputPatchedFile.delete()
            return PatchResult(
                ok = false,
                isStub = false,
                outputFile = null,
                message = "Invalid patch asset size ($patchedSize != ${GameBundleConstants.KNOWN_PATCHED_SIZE_BYTES} bytes).",
            )
        }

        val patchedSha = computeSha256(outputPatchedFile)
        if (!patchedSha.equals(GameBundleConstants.KNOWN_PATCHED_SHA256, ignoreCase = true)) {
            outputPatchedFile.delete()
            return PatchResult(
                ok = false,
                isStub = false,
                outputFile = null,
                message = "Invalid patch asset SHA-256 (${patchedSha.take(12)}...).",
            )
        }

        return PatchResult(
            ok = true,
            isStub = false,
            outputFile = outputPatchedFile,
            message = "Offline Mode patch verified and ready to apply.",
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
