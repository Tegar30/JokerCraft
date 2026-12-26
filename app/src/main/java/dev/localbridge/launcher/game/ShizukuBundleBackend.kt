package dev.localbridge.launcher.game

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import android.os.RemoteException
import android.os.SystemClock
import dev.localbridge.launcher.data.LogExporter
import rikka.shizuku.Shizuku
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ShizukuBundleBackend(context: Context) : BundleAccessBackend {

    private val appContext = context.applicationContext
    private val bindLock = Any()

    @Volatile
    private var remoteService: IShizukuFileService? = null

    @Volatile
    private var bindLatch: CountDownLatch? = null

    @Volatile
    private var lastBindFailureElapsedMs: Long = 0L

    private var bindGeneration: Long = 0L

    private val userServiceArgs: Shizuku.UserServiceArgs by lazy {
        Shizuku.UserServiceArgs(
            ComponentName(appContext.packageName, ShizukuFileUserService::class.java.name)
        )
            .daemon(false)
            .processNameSuffix("shizuku_fs")
            .debuggable(false)
            .version(4)
            .tag("localbridge_shizuku_fs")
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            try {
                remoteService = if (service != null && service.pingBinder()) {
                    lastBindFailureElapsedMs = 0L
                    IShizukuFileService.Stub.asInterface(service)
                } else {
                    null
                }
            } catch (_: Throwable) {
                remoteService = null
            } finally {
                bindLatch?.countDown()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            remoteService = null
        }
    }

    override fun checkStatus(): ShizukuStatus {
        return try {
            if (!Shizuku.pingBinder()) {
                return if (isPackageInstalled(GameBundleConstants.SHIZUKU_MANAGER_PACKAGE)) {
                    ShizukuStatus.NOT_RUNNING
                } else {
                    ShizukuStatus.NOT_INSTALLED
                }
            }
            if (Shizuku.isPreV11()) {
                return ShizukuStatus.NOT_RUNNING
            }
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                ShizukuStatus.READY
            } else {
                ShizukuStatus.PERMISSION_REQUIRED
            }
        } catch (_: SecurityException) {
            ShizukuStatus.PERMISSION_REQUIRED
        } catch (_: Throwable) {
            ShizukuStatus.NOT_RUNNING
        }
    }

    override fun requestPermission(requestCode: Int) {
        try {
            if (Shizuku.pingBinder() && !Shizuku.isPreV11()) {
                Shizuku.requestPermission(requestCode)
            }
        } catch (_: Throwable) {
        }
    }

    override fun inspectTargetFile(region: GameRegion): TargetFileInfo {
        val status = checkStatus()
        if (status != ShizukuStatus.READY) {
            return TargetFileInfo(
                exists = false,
                sizeBytes = -1L,
                sha256 = "",
                error = "Shizuku is not ready ($status).",
            )
        }
        val svc = getOrBindService()
            ?: return TargetFileInfo(
                exists = false,
                sizeBytes = -1L,
                sha256 = "",
                error = "Failed to connect to Shizuku UserService.",
            )
        return try {
            val exists = svc.targetExists(region.bundlePath)
            if (!exists) {
                TargetFileInfo(exists = false, sizeBytes = 0L, sha256 = "")
            } else {
                val size = svc.getTargetSize(region.bundlePath)
                val sha = svc.getTargetSha256(region.bundlePath).orEmpty()
                TargetFileInfo(exists = true, sizeBytes = size, sha256 = sha)
            }
        } catch (e: RemoteException) {
            invalidateRemoteService(svc)
            TargetFileInfo(
                exists = false,
                sizeBytes = -1L,
                sha256 = "",
                error = formatStaleShizukuError(e),
            )
        } catch (t: Throwable) {
            TargetFileInfo(
                exists = false,
                sizeBytes = -1L,
                sha256 = "",
                error = "Failed to read file info via Shizuku: ${sanitizeThrowableDetail(t)}",
            )
        }
    }

    override fun forceStopGame(region: GameRegion): BackendOpResult {
        val svc = getOrBindService()
            ?: return BackendOpResult(false, "Shizuku UserService is not connected.")
        return try {
            val exitCode = svc.forceStopGame(region.packageName)
            if (exitCode == 0) {
                BackendOpResult(true, "Game process force-stopped.")
            } else {
                BackendOpResult(false, "am force-stop exited with code $exitCode.")
            }
        } catch (t: Throwable) {
            BackendOpResult(false, "Failed to force-stop game: ${t.message}")
        }
    }

    override fun backupOriginalTo(region: GameRegion, destFile: File): BackendOpResult {
        val svc = getOrBindService()
            ?: return BackendOpResult(false, "Shizuku UserService is not connected.")
        val targetPath = region.bundlePath
        return try {
            if (!svc.targetExists(targetPath)) {
                return BackendOpResult(false, "logic.unity3d not found on device.")
            }
            val totalSize = svc.getTargetSize(targetPath)
            if (totalSize <= 0L) {
                return BackendOpResult(false, "Invalid logic.unity3d size ($totalSize bytes).")
            }

            destFile.parentFile?.mkdirs()
            val tmpFile = File(destFile.parentFile, "${destFile.name}.tmp")
            if (tmpFile.exists()) tmpFile.delete()

            BufferedOutputStream(FileOutputStream(tmpFile, false), 64 * 1024).use { out ->
                var offset = 0L
                while (offset < totalSize) {
                    val toRead = minOf(CHUNK_SIZE.toLong(), totalSize - offset).toInt()
                    val chunk = svc.readTargetChunk(targetPath, offset, toRead)
                        ?: return BackendOpResult(false, "Failed to read file chunk at offset $offset.")
                    if (chunk.isEmpty()) break
                    out.write(chunk)
                    offset += chunk.size
                }
                out.flush()
            }

            if (tmpFile.length() != totalSize) {
                tmpFile.delete()
                return BackendOpResult(
                    false,
                    "Copied file size mismatch (${tmpFile.length()} != $totalSize).",
                )
            }
            if (destFile.exists() && !tmpFile.renameTo(destFile)) {
                tmpFile.copyTo(destFile, overwrite = true)
                tmpFile.delete()
            } else if (!destFile.exists() && !tmpFile.renameTo(destFile)) {
                tmpFile.copyTo(destFile, overwrite = true)
                tmpFile.delete()
            }
            BackendOpResult(true, "File copied successfully ($totalSize bytes).")
        } catch (t: Throwable) {
            BackendOpResult(false, "Failed to copy logic.unity3d: ${t.message}")
        }
    }

    override fun writePatchedFrom(region: GameRegion, sourceFile: File): BackendOpResult {
        return streamFileToTarget(region, sourceFile, "writing patch file")
    }

    override fun restoreOriginalFrom(region: GameRegion, backupFile: File): BackendOpResult {
        return streamFileToTarget(region, backupFile, "restoring original backup")
    }

    override fun syncMgrpMeta(region: GameRegion, dataDir: File): MgrpMetaSyncResult {
        if (checkStatus() != ShizukuStatus.READY) {
            return MgrpMetaSyncResult(
                status = MgrpMetaSyncStatus.FAILED,
                message = "Shizuku access is not ready.",
            )
        }
        val svc = getOrBindService()
            ?: return MgrpMetaSyncResult(
                status = MgrpMetaSyncStatus.FAILED,
                message = "Shizuku UserService is not connected.",
            )
        val sourcePath = region.mgrpMetaPath
        val destFile = File(dataDir, region.mgrpCacheRelativePath())
        val reader = object : MgrpSourceReader {
            override fun exists(): Boolean = svc.targetExists(sourcePath)
            override fun size(): Long = svc.getTargetSize(sourcePath)
            override fun sha256(): String = svc.getTargetSha256(sourcePath).orEmpty()
            override fun readChunk(offset: Long, length: Int): ByteArray? =
                svc.readTargetChunk(sourcePath, offset, length)
        }
        return try {
            MgrpMetaSyncer.sync(region.label, reader, destFile)
        } catch (t: Throwable) {
            MgrpMetaSyncResult(
                status = MgrpMetaSyncStatus.FAILED,
                message = "Failed to sync MGRP cache via Shizuku: ${t.message}",
            )
        }
    }

    override fun readRealVersionXml(region: GameRegion): RealVersionReadResult {
        val status = checkStatus()
        if (status != ShizukuStatus.READY) {
            return RealVersionReadResult(
                exists = false,
                error = "Shizuku is not ready ($status).",
            )
        }
        val svc = getOrBindService()
            ?: return RealVersionReadResult(
                exists = false,
                error = "Failed to connect to Shizuku UserService.",
            )
        return try {
            val targetPath = when {
                svc.targetExists(region.realVersionXmlPath) -> region.realVersionXmlPath
                svc.targetExists(region.realVersionXmlFallbackPath) -> region.realVersionXmlFallbackPath
                else -> return RealVersionReadResult(exists = false)
            }
            val totalSize = svc.getTargetSize(targetPath)
            if (totalSize < 0L) {
                return RealVersionReadResult(exists = false, error = "Unable to stat realversion.xml.")
            }
            if (totalSize == 0L) {
                return RealVersionReadResult(exists = true, content = "", sizeBytes = 0L)
            }
            val maxBytes = FileTreeLister.MAX_REAL_VERSION_BYTES
            val truncated = totalSize > maxBytes
            val toRead = minOf(totalSize, maxBytes.toLong()).toInt()
            val bytes = svc.readTargetChunk(targetPath, 0L, toRead)
                ?: return RealVersionReadResult(exists = true, error = "Failed to read realversion.xml bytes.")
            RealVersionReadResult(
                exists = true,
                content = bytes.toString(Charsets.UTF_8),
                sizeBytes = totalSize,
                truncated = truncated,
            )
        } catch (e: RemoteException) {
            invalidateRemoteService(svc)
            RealVersionReadResult(exists = false, error = formatStaleShizukuError(e))
        } catch (t: Throwable) {
            RealVersionReadResult(exists = false, error = "Failed to read realversion.xml via Shizuku: ${sanitizeThrowableDetail(t)}")
        }
    }

    override fun inspectMgrpMeta(region: GameRegion): TargetFileInfo {
        val status = checkStatus()
        if (status != ShizukuStatus.READY) {
            return TargetFileInfo(
                exists = false,
                sizeBytes = -1L,
                sha256 = "",
                error = "Shizuku is not ready ($status).",
            )
        }
        val svc = getOrBindService()
            ?: return TargetFileInfo(
                exists = false,
                sizeBytes = -1L,
                sha256 = "",
                error = "Failed to connect to Shizuku UserService.",
            )
        return try {
            val metaPath = region.mgrpMetaPath
            if (!svc.targetExists(metaPath)) {
                TargetFileInfo(exists = false, sizeBytes = 0L, sha256 = "")
            } else {
                val size = svc.getTargetSize(metaPath)
                val sha = svc.getTargetSha256(metaPath).orEmpty()
                TargetFileInfo(exists = true, sizeBytes = size, sha256 = sha)
            }
        } catch (e: RemoteException) {
            invalidateRemoteService(svc)
            TargetFileInfo(exists = false, sizeBytes = -1L, sha256 = "", error = formatStaleShizukuError(e))
        } catch (t: Throwable) {
            TargetFileInfo(
                exists = false,
                sizeBytes = -1L,
                sha256 = "",
                error = "Failed to inspect addres.meta via Shizuku: ${sanitizeThrowableDetail(t)}",
            )
        }
    }

    override fun listGameAssetFiles(region: GameRegion): AssetFileListing {
        val status = checkStatus()
        if (status != ShizukuStatus.READY) {
            return AssetFileListing(
                ok = false,
                truncated = false,
                error = "Shizuku is not ready ($status).",
            )
        }
        val svc = getOrBindService()
            ?: return AssetFileListing(
                ok = false,
                truncated = false,
                error = "Failed to connect to Shizuku UserService.",
            )
        return try {
            val payload = svc.listRelativeFilesGzip(region.assetsRootPath)
            FileTreeLister.parseGzipListing(payload)
        } catch (e: RemoteException) {
            invalidateRemoteService(svc)
            AssetFileListing(ok = false, truncated = false, error = formatStaleShizukuError(e))
        } catch (e: AbstractMethodError) {
            invalidateRemoteService(svc)
            AssetFileListing(ok = false, truncated = false, error = formatStaleShizukuError(e))
        } catch (e: SecurityException) {
            invalidateRemoteService(svc)
            AssetFileListing(ok = false, truncated = false, error = formatStaleShizukuError(e))
        } catch (t: Throwable) {
            AssetFileListing(
                ok = false,
                truncated = false,
                error = "Failed to list game assets via Shizuku: ${sanitizeThrowableDetail(t)}",
            )
        }
    }

    override fun readRecentCrashLogcat(maxBytes: Int): String {
        if (checkStatus() != ShizukuStatus.READY) return ""
        val svc = getOrBindService() ?: return ""
        val cap = maxBytes.coerceIn(1024, 48 * 1024)
        return try {
            svc.readRecentCrashLogcat(cap).orEmpty()
        } catch (e: RemoteException) {
            invalidateRemoteService(svc)
            ""
        } catch (_: AbstractMethodError) {
            invalidateRemoteService(svc)
            ""
        } catch (_: SecurityException) {
            invalidateRemoteService(svc)
            ""
        } catch (_: Throwable) {
            ""
        }
    }

    private fun invalidateRemoteService(failed: IShizukuFileService?) {
        if (failed == null) return
        synchronized(bindLock) {
            if (remoteService === failed) {
                remoteService = null
            }
        }
    }

    private fun sanitizeThrowableDetail(t: Throwable): String {
        val raw = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
        return LogExporter.sanitizeLogText(raw).take(180)
    }

    private fun formatStaleShizukuError(t: Throwable): String {
        val detail = sanitizeThrowableDetail(t)
        return "Shizuku service stub appears outdated or disconnected ($detail). Please restart Shizuku and retry."
    }

    override fun release() {
        val pendingLatch: CountDownLatch?
        synchronized(bindLock) {
            bindGeneration++
            remoteService = null
            lastBindFailureElapsedMs = 0L
            pendingLatch = bindLatch
            bindLatch = null
        }
        pendingLatch?.countDown()
        try {
            Shizuku.unbindUserService(userServiceArgs, serviceConnection, true)
        } catch (_: Throwable) {
        }
    }

    private fun streamFileToTarget(region: GameRegion, sourceFile: File, actionLabel: String): BackendOpResult {
        if (!sourceFile.isFile || sourceFile.length() <= 0L) {
            return BackendOpResult(false, "Invalid source file ${sourceFile.name}.")
        }
        val svc = getOrBindService()
            ?: return BackendOpResult(false, "Shizuku UserService is not connected.")
        return try {
            if (!svc.beginWriteTarget(region.bundlePath)) {
                return BackendOpResult(false, "Failed to open temporary target file via Shizuku.")
            }
            val buf = ByteArray(CHUNK_SIZE)
            BufferedInputStream(FileInputStream(sourceFile)).use { input ->
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    val chunk = if (read == buf.size) buf else buf.copyOf(read)
                    if (!svc.writeTargetChunk(chunk)) {
                        svc.abortWriteTarget()
                        return BackendOpResult(false, "Failed to write chunk while $actionLabel.")
                    }
                }
            }
            if (!svc.commitWriteTarget()) {
                svc.abortWriteTarget()
                return BackendOpResult(false, "Failed to commit target file while $actionLabel.")
            }
            BackendOpResult(true, "Completed $actionLabel.")
        } catch (t: Throwable) {
            try {
                svc.abortWriteTarget()
            } catch (_: Throwable) {
            }
            BackendOpResult(false, "Error while $actionLabel: ${t.message}")
        }
    }

    private fun isBinderAlive(svc: IShizukuFileService?): Boolean {
        return try {
            svc?.asBinder()?.pingBinder() == true
        } catch (_: Throwable) {
            false
        }
    }

    private fun getOrBindService(): IShizukuFileService? {
        val current = remoteService
        if (isBinderAlive(current)) {
            return current
        }
        if (checkStatus() != ShizukuStatus.READY) {
            lastBindFailureElapsedMs = 0L
            return null
        }
        val latch: CountDownLatch
        val shouldBind: Boolean
        val myGeneration: Long
        synchronized(bindLock) {
            val recheck = remoteService
            if (isBinderAlive(recheck)) {
                return recheck
            }
            val existingLatch = bindLatch
            if (existingLatch != null) {
                latch = existingLatch
                shouldBind = false
                myGeneration = bindGeneration
            } else {
                val now = SystemClock.elapsedRealtime()
                val lastFail = lastBindFailureElapsedMs
                if (lastFail > 0L && (now - lastFail) < BIND_FAILURE_COOLDOWN_MS) {
                    return null
                }
                remoteService = null
                latch = CountDownLatch(1)
                bindLatch = latch
                shouldBind = true
                myGeneration = bindGeneration
            }
        }
        try {
            if (shouldBind) {
                Shizuku.bindUserService(userServiceArgs, serviceConnection)
            }
            latch.await(BIND_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            synchronized(bindLock) {
                if (shouldBind && bindGeneration == myGeneration) {
                    lastBindFailureElapsedMs = SystemClock.elapsedRealtime()
                }
            }
            return null
        } catch (_: Throwable) {
            synchronized(bindLock) {
                if (shouldBind && bindGeneration == myGeneration) {
                    lastBindFailureElapsedMs = SystemClock.elapsedRealtime()
                }
            }
            return null
        } finally {
            if (shouldBind) {
                synchronized(bindLock) {
                    if (bindLatch === latch) {
                        bindLatch = null
                    }
                }
            }
        }
        synchronized(bindLock) {
            if (bindGeneration != myGeneration) {
                return null
            }
            val bound = remoteService?.takeIf { isBinderAlive(it) }
            if (bound == null) {
                if (shouldBind) {
                    lastBindFailureElapsedMs = SystemClock.elapsedRealtime()
                }
            } else {
                lastBindFailureElapsedMs = 0L
            }
            return bound
        }
    }

    @Suppress("DEPRECATION")
    private fun isPackageInstalled(packageName: String): Boolean {
        return try {
            val pm = appContext.packageManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                pm.getPackageInfo(packageName, 0)
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    companion object {
        private const val CHUNK_SIZE = 256 * 1024
        private const val BIND_TIMEOUT_SECONDS = 8L
        private const val BIND_FAILURE_COOLDOWN_MS = 5_000L
    }
}
