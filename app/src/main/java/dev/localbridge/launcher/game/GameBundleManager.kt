package dev.localbridge.launcher.game

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import org.json.JSONObject
import java.io.File

data class GameBackupMetadata(
    val sizeBytes: Long,
    val sha256: String,
    val gameVersionCode: Long,
    val gameVersionName: String,
    val backedUpAtEpochMs: Long,
    val lastPatchedSha256: String = "",
)

enum class LogicFileStatus {
    ORIGINAL,
    OFFLINE_PATCHED,
    UNKNOWN_MODIFIED,
    MISSING,
    UNREADABLE,
}

data class GameBundleSnapshot(
    val shizukuStatus: ShizukuStatus,
    val logicStatus: LogicFileStatus,
    val targetFileInfo: TargetFileInfo,
    val backupMetadata: GameBackupMetadata?,
    val backupFileExists: Boolean,
    val installedGameVersionCode: Long?,
    val installedGameVersionName: String?,
)

data class GameBundleActionResult(
    val ok: Boolean,
    val message: String,
    val snapshot: GameBundleSnapshot,
)

class GameBundleManager(context: Context) {

    private val appContext = context.applicationContext
    private val backupDir = File(appContext.filesDir, "game_backup")
    private val backupFile = File(backupDir, "logic_orig.unity3d")
    private val metaFile = File(backupDir, "backup_meta.json")

    private val backend: BundleAccessBackend =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            ShizukuBundleBackend(appContext)
        } else {
            LegacyStorageBundleBackend(appContext)
        }

    fun isShizukuMode(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    fun checkBackendStatus(): ShizukuStatus = backend.checkStatus()

    fun requestPermission(requestCode: Int) = backend.requestPermission(requestCode)

    fun release() = backend.release()

    fun getSnapshot(): GameBundleSnapshot {
        val status = backend.checkStatus()
        val meta = readBackupMetadata()
        val hasBackup = backupFile.isFile && meta != null
        val (installedVerCode, installedVerName) = readInstalledGameVersion()

        val ready = status == ShizukuStatus.READY || status == ShizukuStatus.LEGACY_READY
        if (!ready) {
            return GameBundleSnapshot(
                shizukuStatus = status,
                logicStatus = LogicFileStatus.UNREADABLE,
                targetFileInfo = TargetFileInfo(false, -1L, "", "Akses belum siap."),
                backupMetadata = meta,
                backupFileExists = hasBackup,
                installedGameVersionCode = installedVerCode,
                installedGameVersionName = installedVerName,
            )
        }

        val info = backend.inspectTargetFile()
        val logicStatus = classifyLogicFile(info, meta)
        return GameBundleSnapshot(
            shizukuStatus = status,
            logicStatus = logicStatus,
            targetFileInfo = info,
            backupMetadata = meta,
            backupFileExists = hasBackup,
            installedGameVersionCode = installedVerCode,
            installedGameVersionName = installedVerName,
        )
    }

    fun backupOriginal(): GameBundleActionResult {
        val status = backend.checkStatus()
        if (!isBackendReady(status)) {
            return GameBundleActionResult(
                ok = false,
                message = "Akses file game belum siap. Berikan izin Shizuku/penyimpanan terlebih dahulu.",
                snapshot = getSnapshot(),
            )
        }

        val stopRes = backend.forceStopGame()
        if (!stopRes.ok) {
            return GameBundleActionResult(
                ok = false,
                message = "Gagal menghentikan game sebelum backup: ${stopRes.message}",
                snapshot = getSnapshot(),
            )
        }

        val targetInfo = backend.inspectTargetFile()
        if (targetInfo.error.isNotBlank()) {
            return GameBundleActionResult(
                ok = false,
                message = targetInfo.error,
                snapshot = getSnapshot(),
            )
        }
        if (!targetInfo.exists) {
            return GameBundleActionResult(
                ok = false,
                message = "File logic.unity3d tidak ditemukan di folder game.",
                snapshot = getSnapshot(),
            )
        }

        val existingMeta = readBackupMetadata()
        val looksLikePatched =
            targetInfo.sha256.equals(GameBundleConstants.KNOWN_PATCHED_SHA256, ignoreCase = true) ||
                targetInfo.sizeBytes == GameBundleConstants.KNOWN_PATCHED_SIZE_BYTES ||
                (existingMeta != null &&
                    existingMeta.lastPatchedSha256.isNotBlank() &&
                    targetInfo.sha256.equals(existingMeta.lastPatchedSha256, ignoreCase = true))

        if (looksLikePatched && backupFile.isFile && existingMeta != null) {
            return GameBundleActionResult(
                ok = false,
                message = "Backup ditolak: logic.unity3d saat ini adalah file Mode Offline. Cadangan asli tetap dipertahankan.",
                snapshot = getSnapshot(),
            )
        }
        if (looksLikePatched) {
            return GameBundleActionResult(
                ok = false,
                message = "Backup ditolak: logic.unity3d saat ini berukuran file hasil patch (${targetInfo.sizeBytes} byte), bukan file asli.",
                snapshot = getSnapshot(),
            )
        }
        if (backupFile.isFile && existingMeta != null &&
            existingMeta.sha256.equals(GameBundleConstants.KNOWN_ORIG_SHA256, ignoreCase = true) &&
            !targetInfo.sha256.equals(GameBundleConstants.KNOWN_ORIG_SHA256, ignoreCase = true)
        ) {
            return GameBundleActionResult(
                ok = false,
                message = "Backup ditolak: cadangan asli terverifikasi sudah ada dan file di folder game berbeda.",
                snapshot = getSnapshot(),
            )
        }

        backupDir.mkdirs()
        val tmpCopy = File(backupDir, "logic_orig.unity3d.download")
        if (tmpCopy.exists()) tmpCopy.delete()

        val copyRes = backend.backupOriginalTo(tmpCopy)
        if (!copyRes.ok) {
            tmpCopy.delete()
            return GameBundleActionResult(
                ok = false,
                message = "Backup gagal: ${copyRes.message}",
                snapshot = getSnapshot(),
            )
        }

        val actualSize = tmpCopy.length()
        val actualSha = LocalBundlePatcher.computeSha256(tmpCopy)
        if (actualSize != targetInfo.sizeBytes ||
            (targetInfo.sha256.isNotBlank() && !actualSha.equals(targetInfo.sha256, ignoreCase = true))
        ) {
            tmpCopy.delete()
            return GameBundleActionResult(
                ok = false,
                message = "Verifikasi integritas salinan gagal (ukuran/SHA-256 tidak cocok).",
                snapshot = getSnapshot(),
            )
        }

        if (backupFile.exists() && !tmpCopy.renameTo(backupFile)) {
            tmpCopy.copyTo(backupFile, overwrite = true)
            tmpCopy.delete()
        } else if (!backupFile.exists() && !tmpCopy.renameTo(backupFile)) {
            tmpCopy.copyTo(backupFile, overwrite = true)
            tmpCopy.delete()
        }

        val (verCode, verName) = readInstalledGameVersion()
        val newMeta = GameBackupMetadata(
            sizeBytes = actualSize,
            sha256 = actualSha,
            gameVersionCode = verCode ?: -1L,
            gameVersionName = verName.orEmpty(),
            backedUpAtEpochMs = System.currentTimeMillis(),
            lastPatchedSha256 = existingMeta?.lastPatchedSha256.orEmpty(),
        )
        writeBackupMetadata(newMeta)

        return GameBundleActionResult(
            ok = true,
            message = "Backup asli berhasil (${actualSize} byte, sha256=${actualSha.take(12)}...).",
            snapshot = getSnapshot(),
        )
    }

    fun applyOfflinePatch(): GameBundleActionResult {
        val status = backend.checkStatus()
        if (!isBackendReady(status)) {
            return GameBundleActionResult(
                ok = false,
                message = "Akses file game belum siap. Berikan izin Shizuku/penyimpanan terlebih dahulu.",
                snapshot = getSnapshot(),
            )
        }
        val meta = readBackupMetadata()
        if (!backupFile.isFile || meta == null) {
            return GameBundleActionResult(
                ok = false,
                message = "Cadangan logic_orig.unity3d belum ada. Jalankan Backup Asli terlebih dahulu.",
                snapshot = getSnapshot(),
            )
        }

        val tempPatchFile = File(appContext.cacheDir, "logic_offline_patch.unity3d")
        return try {
            val patchRes = LocalBundlePatcher.patchCopy(
                context = appContext,
                sourceOrigFile = backupFile,
                outputPatchedFile = tempPatchFile,
                expectedOrigSizeBytes = meta.sizeBytes,
                expectedOrigSha256 = meta.sha256,
            )
            if (!patchRes.ok || patchRes.outputFile == null) {
                return GameBundleActionResult(
                    ok = false,
                    message = patchRes.message,
                    snapshot = getSnapshot(),
                )
            }

            val stopRes = backend.forceStopGame()
            if (!stopRes.ok) {
                return GameBundleActionResult(
                    ok = false,
                    message = "Gagal menghentikan game sebelum pasang patch: ${stopRes.message}",
                    snapshot = getSnapshot(),
                )
            }

            val patchedFile = patchRes.outputFile
            val patchedSize = patchedFile.length()
            val patchedSha = LocalBundlePatcher.computeSha256(patchedFile)

            val writeRes = backend.writePatchedFrom(patchedFile)
            if (!writeRes.ok) {
                return GameBundleActionResult(
                    ok = false,
                    message = "Gagal menulis file Mode Offline: ${writeRes.message}",
                    snapshot = getSnapshot(),
                )
            }

            val verifyInfo = backend.inspectTargetFile()
            if (!verifyInfo.exists ||
                verifyInfo.sizeBytes != GameBundleConstants.KNOWN_PATCHED_SIZE_BYTES ||
                !verifyInfo.sha256.equals(GameBundleConstants.KNOWN_PATCHED_SHA256, ignoreCase = true)
            ) {
                return GameBundleActionResult(
                    ok = false,
                    message = "Verifikasi file Mode Offline di folder game gagal.",
                    snapshot = getSnapshot(),
                )
            }

            writeBackupMetadata(meta.copy(lastPatchedSha256 = patchedSha))
            GameBundleActionResult(
                ok = true,
                message = "Mode Offline terpasang (${patchedSize} byte).",
                snapshot = getSnapshot(),
            )
        } finally {
            if (tempPatchFile.exists()) {
                tempPatchFile.delete()
            }
        }
    }

    fun restoreOriginal(): GameBundleActionResult {
        val status = backend.checkStatus()
        if (!isBackendReady(status)) {
            return GameBundleActionResult(
                ok = false,
                message = "Akses file game belum siap. Berikan izin Shizuku/penyimpanan terlebih dahulu.",
                snapshot = getSnapshot(),
            )
        }
        val meta = readBackupMetadata()
        if (!backupFile.isFile || meta == null) {
            return GameBundleActionResult(
                ok = false,
                message = "Cadangan asli belum tersedia.",
                snapshot = getSnapshot(),
            )
        }

        val localSize = backupFile.length()
        val localSha = LocalBundlePatcher.computeSha256(backupFile)
        if (localSize != meta.sizeBytes || !localSha.equals(meta.sha256, ignoreCase = true)) {
            return GameBundleActionResult(
                ok = false,
                message = "File cadangan lokal rusak atau berubah dari metadata.",
                snapshot = getSnapshot(),
            )
        }

        val stopRes = backend.forceStopGame()
        if (!stopRes.ok) {
            return GameBundleActionResult(
                ok = false,
                message = "Gagal menghentikan game sebelum restore: ${stopRes.message}",
                snapshot = getSnapshot(),
            )
        }

        val (currentVerCode, _) = readInstalledGameVersion()
        if (currentVerCode != null && meta.gameVersionCode > 0L && currentVerCode > meta.gameVersionCode) {
            return GameBundleActionResult(
                ok = false,
                message = "Peringatan: versi game saat ini ($currentVerCode) lebih baru dari cadangan (${meta.gameVersionCode}). Restore dibatalkan agar bundel versi baru tidak tertimpa.",
                snapshot = getSnapshot(),
            )
        }

        val writeRes = backend.restoreOriginalFrom(backupFile)
        if (!writeRes.ok) {
            return GameBundleActionResult(
                ok = false,
                message = "Restore gagal: ${writeRes.message}",
                snapshot = getSnapshot(),
            )
        }

        val verifyInfo = backend.inspectTargetFile()
        if (!verifyInfo.exists || verifyInfo.sizeBytes != meta.sizeBytes ||
            !verifyInfo.sha256.equals(meta.sha256, ignoreCase = true)
        ) {
            return GameBundleActionResult(
                ok = false,
                message = "Verifikasi restore gagal: ukuran atau SHA-256 tujuan tidak cocok.",
                snapshot = getSnapshot(),
            )
        }

        return GameBundleActionResult(
            ok = true,
            message = "Restore asli berhasil (${verifyInfo.sizeBytes} byte, SHA-256 terverifikasi).",
            snapshot = getSnapshot(),
        )
    }

    private fun isBackendReady(status: ShizukuStatus): Boolean =
        status == ShizukuStatus.READY || status == ShizukuStatus.LEGACY_READY

    private fun classifyLogicFile(info: TargetFileInfo, meta: GameBackupMetadata?): LogicFileStatus {
        if (info.error.isNotBlank()) return LogicFileStatus.UNREADABLE
        if (!info.exists) return LogicFileStatus.MISSING
        if (info.sha256.equals(GameBundleConstants.KNOWN_ORIG_SHA256, ignoreCase = true)) {
            return LogicFileStatus.ORIGINAL
        }
        if (meta != null && info.sha256.equals(meta.sha256, ignoreCase = true)) {
            return LogicFileStatus.ORIGINAL
        }
        if (info.sha256.equals(GameBundleConstants.KNOWN_PATCHED_SHA256, ignoreCase = true) ||
            info.sizeBytes == GameBundleConstants.KNOWN_PATCHED_SIZE_BYTES
        ) {
            return LogicFileStatus.OFFLINE_PATCHED
        }
        if (meta != null && meta.lastPatchedSha256.isNotBlank() &&
            info.sha256.equals(meta.lastPatchedSha256, ignoreCase = true)
        ) {
            return LogicFileStatus.OFFLINE_PATCHED
        }
        return LogicFileStatus.UNKNOWN_MODIFIED
    }

    @Suppress("DEPRECATION")
    private fun readInstalledGameVersion(): Pair<Long?, String?> {
        return try {
            val pm = appContext.packageManager
            val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(
                    GameBundleConstants.GAME_PACKAGE_NAME,
                    PackageManager.PackageInfoFlags.of(0),
                )
            } else {
                pm.getPackageInfo(GameBundleConstants.GAME_PACKAGE_NAME, 0)
            }
            val code = PackageInfoCompat.getLongVersionCode(pkgInfo)
            Pair(code, pkgInfo.versionName)
        } catch (_: Throwable) {
            Pair(null, null)
        }
    }

    private fun readBackupMetadata(): GameBackupMetadata? {
        if (!metaFile.isFile) return null
        return try {
            val j = JSONObject(metaFile.readText(Charsets.UTF_8))
            val size = j.optLong("sizeBytes", -1L)
            val sha = j.optString("sha256", "")
            if (size <= 0L || sha.isBlank()) return null
            GameBackupMetadata(
                sizeBytes = size,
                sha256 = sha,
                gameVersionCode = j.optLong("gameVersionCode", -1L),
                gameVersionName = j.optString("gameVersionName", ""),
                backedUpAtEpochMs = j.optLong("backedUpAtEpochMs", 0L),
                lastPatchedSha256 = j.optString("lastPatchedSha256", ""),
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun writeBackupMetadata(meta: GameBackupMetadata) {
        backupDir.mkdirs()
        val j = JSONObject()
            .put("sizeBytes", meta.sizeBytes)
            .put("sha256", meta.sha256)
            .put("gameVersionCode", meta.gameVersionCode)
            .put("gameVersionName", meta.gameVersionName)
            .put("backedUpAtEpochMs", meta.backedUpAtEpochMs)
            .put("lastPatchedSha256", meta.lastPatchedSha256)
        val tmp = File(backupDir, ".${metaFile.name}.tmp")
        tmp.writeText(j.toString(2), Charsets.UTF_8)
        if (metaFile.exists() && !tmp.renameTo(metaFile)) {
            tmp.copyTo(metaFile, overwrite = true)
            tmp.delete()
        } else if (!metaFile.exists() && !tmp.renameTo(metaFile)) {
            tmp.copyTo(metaFile, overwrite = true)
            tmp.delete()
        }
    }
}
