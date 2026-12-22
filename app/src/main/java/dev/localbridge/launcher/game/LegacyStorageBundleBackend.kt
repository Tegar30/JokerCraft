package dev.localbridge.launcher.game

import android.Manifest
import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest

class LegacyStorageBundleBackend(context: Context) : BundleAccessBackend {

    private val appContext = context.applicationContext

    override fun checkStatus(): ShizukuStatus {
        val readOk = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.READ_EXTERNAL_STORAGE,
        ) == PackageManager.PERMISSION_GRANTED
        val writeOk = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.WRITE_EXTERNAL_STORAGE,
        ) == PackageManager.PERMISSION_GRANTED
        return if (readOk && writeOk) {
            ShizukuStatus.LEGACY_READY
        } else {
            ShizukuStatus.LEGACY_PERMISSION_REQUIRED
        }
    }

    override fun requestPermission(requestCode: Int) {
        // Handled by MainActivity ActivityResultContracts.RequestMultiplePermissions on API 24-29.
    }

    override fun inspectTargetFile(): TargetFileInfo {
        if (checkStatus() != ShizukuStatus.LEGACY_READY) {
            return TargetFileInfo(
                exists = false,
                sizeBytes = -1L,
                sha256 = "",
                error = "Storage permission (API 24-29) not granted.",
            )
        }
        val file = File(GameBundleConstants.TARGET_BUNDLE_PATH)
        if (!file.isFile) {
            return TargetFileInfo(exists = false, sizeBytes = 0L, sha256 = "")
        }
        return try {
            TargetFileInfo(
                exists = true,
                sizeBytes = file.length(),
                sha256 = computeSha256(file),
            )
        } catch (t: Throwable) {
            TargetFileInfo(
                exists = false,
                sizeBytes = -1L,
                sha256 = "",
                error = "Failed to read logic.unity3d: ${t.message}",
            )
        }
    }

    override fun forceStopGame(): BackendOpResult {
        return try {
            val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            am?.killBackgroundProcesses(GameBundleConstants.GAME_PACKAGE_NAME)
            BackendOpResult(true, "Game background processes stopped (API <= 29).")
        } catch (t: Throwable) {
            BackendOpResult(false, "Failed to stop game background processes: ${t.message}")
        }
    }

    override fun backupOriginalTo(destFile: File): BackendOpResult {
        val src = File(GameBundleConstants.TARGET_BUNDLE_PATH)
        if (!src.isFile) {
            return BackendOpResult(false, "logic.unity3d not found.")
        }
        return try {
            destFile.parentFile?.mkdirs()
            val tmp = File(destFile.parentFile, "${destFile.name}.tmp")
            src.copyTo(tmp, overwrite = true)
            if (destFile.exists() && !tmp.renameTo(destFile)) {
                tmp.copyTo(destFile, overwrite = true)
                tmp.delete()
            } else if (!destFile.exists() && !tmp.renameTo(destFile)) {
                tmp.copyTo(destFile, overwrite = true)
                tmp.delete()
            }
            BackendOpResult(true, "Backup copied (${src.length()} bytes).")
        } catch (t: Throwable) {
            BackendOpResult(false, "Failed to back up file: ${t.message}")
        }
    }

    override fun writePatchedFrom(sourceFile: File): BackendOpResult {
        return copyToTarget(sourceFile, "writing patch file")
    }

    override fun restoreOriginalFrom(backupFile: File): BackendOpResult {
        return copyToTarget(backupFile, "restoring original backup")
    }

    override fun release() {
        // No remote service to unbind.
    }

    private fun copyToTarget(sourceFile: File, label: String): BackendOpResult {
        if (!sourceFile.isFile || sourceFile.length() <= 0L) {
            return BackendOpResult(false, "Invalid source file.")
        }
        return try {
            val target = File(GameBundleConstants.TARGET_BUNDLE_PATH)
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, "${target.name}.tmp")
            sourceFile.copyTo(tmp, overwrite = true)
            if (target.exists() && !tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            } else if (!target.exists() && !tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            BackendOpResult(true, "Completed $label.")
        } catch (t: Throwable) {
            BackendOpResult(false, "Failed while $label: ${t.message}")
        }
    }

    private fun computeSha256(file: File): String {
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
