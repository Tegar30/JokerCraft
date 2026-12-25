package dev.localbridge.launcher.game

import android.Manifest
import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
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

    override fun inspectTargetFile(region: GameRegion): TargetFileInfo {
        if (checkStatus() != ShizukuStatus.LEGACY_READY) {
            return TargetFileInfo(
                exists = false,
                sizeBytes = -1L,
                sha256 = "",
                error = "Storage permission (API 24-29) not granted.",
            )
        }
        val file = File(region.bundlePath)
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

    override fun forceStopGame(region: GameRegion): BackendOpResult {
        return try {
            val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            am?.killBackgroundProcesses(region.packageName)
            BackendOpResult(true, "Game background processes stopped (API <= 29).")
        } catch (t: Throwable) {
            BackendOpResult(false, "Failed to stop game background processes: ${t.message}")
        }
    }

    override fun backupOriginalTo(region: GameRegion, destFile: File): BackendOpResult {
        val src = File(region.bundlePath)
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

    override fun writePatchedFrom(region: GameRegion, sourceFile: File): BackendOpResult {
        return copyToTarget(region, sourceFile, "writing patch file")
    }

    override fun restoreOriginalFrom(region: GameRegion, backupFile: File): BackendOpResult {
        return copyToTarget(region, backupFile, "restoring original backup")
    }

    override fun syncMgrpMeta(region: GameRegion, dataDir: File): MgrpMetaSyncResult {
        if (checkStatus() != ShizukuStatus.LEGACY_READY) {
            return MgrpMetaSyncResult(
                status = MgrpMetaSyncStatus.FAILED,
                message = "Storage permission (API 24-29) not granted.",
            )
        }
        val srcFile = File(region.mgrpMetaPath)
        val destFile = File(dataDir, region.mgrpCacheRelativePath())
        val reader = object : MgrpSourceReader {
            override fun exists(): Boolean = srcFile.isFile
            override fun size(): Long = if (srcFile.isFile) srcFile.length() else -1L
            override fun sha256(): String =
                if (srcFile.isFile) runCatching { MgrpMetaSyncer.computeSha256(srcFile) }.getOrDefault("") else ""
            override fun readChunk(offset: Long, length: Int): ByteArray? {
                if (!srcFile.isFile || offset < 0L) return null
                val totalLen = srcFile.length()
                if (offset >= totalLen) return ByteArray(0)
                val toRead = minOf(length.toLong(), totalLen - offset).toInt()
                return try {
                    RandomAccessFile(srcFile, "r").use { raf ->
                        raf.seek(offset)
                        val out = ByteArray(toRead)
                        raf.readFully(out)
                        out
                    }
                } catch (_: Throwable) {
                    null
                }
            }
        }
        return MgrpMetaSyncer.sync(region.label, reader, destFile)
    }

    override fun readRealVersionXml(region: GameRegion): RealVersionReadResult {
        if (checkStatus() != ShizukuStatus.LEGACY_READY) {
            return RealVersionReadResult(
                exists = false,
                error = "Storage permission (API 24-29) not granted.",
            )
        }
        val file = sequenceOf(File(region.realVersionXmlPath), File(region.realVersionXmlFallbackPath))
            .firstOrNull { it.isFile }
            ?: return RealVersionReadResult(exists = false)
        return try {
            val totalSize = file.length()
            if (totalSize == 0L) {
                return RealVersionReadResult(exists = true, content = "", sizeBytes = 0L)
            }
            val maxBytes = FileTreeLister.MAX_REAL_VERSION_BYTES
            val truncated = totalSize > maxBytes
            val toRead = minOf(totalSize, maxBytes.toLong()).toInt()
            val out = ByteArray(toRead)
            RandomAccessFile(file, "r").use { raf ->
                raf.readFully(out)
            }
            RealVersionReadResult(
                exists = true,
                content = out.toString(Charsets.UTF_8),
                sizeBytes = totalSize,
                truncated = truncated,
            )
        } catch (t: Throwable) {
            RealVersionReadResult(
                exists = false,
                error = "Failed to read realversion.xml: ${t.message}",
            )
        }
    }

    override fun inspectMgrpMeta(region: GameRegion): TargetFileInfo {
        if (checkStatus() != ShizukuStatus.LEGACY_READY) {
            return TargetFileInfo(
                exists = false,
                sizeBytes = -1L,
                sha256 = "",
                error = "Storage permission (API 24-29) not granted.",
            )
        }
        val file = File(region.mgrpMetaPath)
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
                error = "Failed to inspect addres.meta: ${t.message}",
            )
        }
    }

    override fun listGameAssetFiles(region: GameRegion): AssetFileListing {
        if (checkStatus() != ShizukuStatus.LEGACY_READY) {
            return AssetFileListing(
                ok = false,
                truncated = false,
                error = "Storage permission (API 24-29) not granted.",
            )
        }
        return FileTreeLister.parseGzipListing(
            FileTreeLister.listRelativeFilesGzip(region.assetsRootPath),
        )
    }

    override fun release() {
        // No remote service to unbind.
    }

    private fun copyToTarget(region: GameRegion, sourceFile: File, label: String): BackendOpResult {
        if (!sourceFile.isFile || sourceFile.length() <= 0L) {
            return BackendOpResult(false, "Invalid source file.")
        }
        return try {
            val target = File(region.bundlePath)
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
