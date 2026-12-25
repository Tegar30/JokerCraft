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

internal interface BackupMetadataCodec {
    fun read(file: File): GameBackupMetadata?
    fun write(file: File, meta: GameBackupMetadata)
}

private object AndroidJsonBackupMetadataCodec : BackupMetadataCodec {
    override fun read(file: File): GameBackupMetadata? {
        if (!file.isFile) return null
        return try {
            val j = JSONObject(file.readText(Charsets.UTF_8))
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

    override fun write(file: File, meta: GameBackupMetadata) {
        val dir = file.parentFile
        dir?.mkdirs()
        val j = JSONObject()
            .put("sizeBytes", meta.sizeBytes)
            .put("sha256", meta.sha256)
            .put("gameVersionCode", meta.gameVersionCode)
            .put("gameVersionName", meta.gameVersionName)
            .put("backedUpAtEpochMs", meta.backedUpAtEpochMs)
            .put("lastPatchedSha256", meta.lastPatchedSha256)
        val tmp = File(dir, ".${file.name}.tmp")
        tmp.writeText(j.toString(2), Charsets.UTF_8)
        if (file.exists() && !tmp.renameTo(file)) {
            tmp.copyTo(file, overwrite = true)
            tmp.delete()
        } else if (!file.exists() && !tmp.renameTo(file)) {
            tmp.copyTo(file, overwrite = true)
            tmp.delete()
        }
    }
}

class GameBundleManager internal constructor(
    private val filesDir: File,
    private val cacheDir: File,
    private val backend: BundleAccessBackend,
    private val shizukuMode: Boolean = true,
    private val installedVersionProvider: (GameRegion) -> Pair<Long?, String?> = { Pair(null, null) },
    private val patchCopier: (File, File, Long, String) -> PatchResult = { _, _, _, _ ->
        PatchResult(false, null, "Patch copier not configured")
    },
    private val metadataCodec: BackupMetadataCodec = AndroidJsonBackupMetadataCodec,
) {
    constructor(context: Context) : this(
        filesDir = context.applicationContext.filesDir,
        cacheDir = context.applicationContext.cacheDir,
        backend = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            ShizukuBundleBackend(context.applicationContext)
        } else {
            LegacyStorageBundleBackend(context.applicationContext)
        },
        shizukuMode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R,
        installedVersionProvider = { region -> readInstalledGameVersion(context.applicationContext, region) },
        patchCopier = { orig, out, expectedSize, expectedSha ->
            LocalBundlePatcher.patchCopy(
                context = context.applicationContext,
                sourceOrigFile = orig,
                outputPatchedFile = out,
                expectedOrigSizeBytes = expectedSize,
                expectedOrigSha256 = expectedSha,
            )
        },
        metadataCodec = AndroidJsonBackupMetadataCodec,
    )

    @Volatile
    var activeRegion: GameRegion = GameRegion.DEFAULT
        private set

    private val backupDir: File get() = File(filesDir, activeRegion.backupDirName)
    private val backupFile: File get() = File(backupDir, "logic_orig.unity3d")
    private val metaFile: File get() = File(backupDir, "backup_meta.json")

    fun setRegion(region: GameRegion) {
        activeRegion = region
    }

    fun targetBundlePath(): String = activeRegion.bundlePath

    fun backupFilePath(region: GameRegion = activeRegion): File =
        File(filesDir, region.backupRelativePath())

    fun isShizukuMode(): Boolean = shizukuMode

    fun syncMgrpMeta(
        region: GameRegion = activeRegion,
        dataDir: File = File(filesDir, "user_data"),
    ): MgrpMetaSyncResult {
        val status = backend.checkStatus()
        if (!isBackendReady(status)) {
            return MgrpMetaSyncResult(
                status = MgrpMetaSyncStatus.FAILED,
                message = "Game file access is not ready ($status).",
            )
        }
        return backend.syncMgrpMeta(region, dataDir)
    }

    fun syncAllRegionsMgrpMetaBestEffort(
        dataDir: File = File(filesDir, "user_data"),
    ): Map<GameRegion, MgrpMetaSyncResult> {
        val status = backend.checkStatus()
        if (!isBackendReady(status)) return emptyMap()
        val results = LinkedHashMap<GameRegion, MgrpMetaSyncResult>()
        for (region in GameRegion.entries) {
            val res = try {
                backend.syncMgrpMeta(region, dataDir)
            } catch (t: Throwable) {
                MgrpMetaSyncResult(
                    status = MgrpMetaSyncStatus.FAILED,
                    message = "MGRP sync error for ${region.label}: ${t.message}",
                )
            }
            results[region] = res
        }
        return results
    }

    fun checkBackendStatus(): ShizukuStatus = backend.checkStatus()

    fun requestPermission(requestCode: Int) = backend.requestPermission(requestCode)

    fun release() = backend.release()

    fun createResourceChecker(region: GameRegion = activeRegion): GameResourceChecker {
        val snapshotManager = GameBundleManager(
            filesDir = filesDir,
            cacheDir = cacheDir,
            backend = backend,
            shizukuMode = shizukuMode,
            installedVersionProvider = installedVersionProvider,
            patchCopier = patchCopier,
            metadataCodec = metadataCodec,
        ).apply { setRegion(region) }
        return GameResourceChecker(
            backend = backend,
            bundleSnapshotProvider = { r ->
                snapshotManager.setRegion(r)
                snapshotManager.getSnapshot()
            },
        )
    }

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
                targetFileInfo = TargetFileInfo(false, -1L, "", "Access not ready."),
                backupMetadata = meta,
                backupFileExists = hasBackup,
                installedGameVersionCode = installedVerCode,
                installedGameVersionName = installedVerName,
            )
        }

        val info = backend.inspectTargetFile(activeRegion)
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
                message = "Game file access is not ready. Please grant Shizuku/storage permission first.",
                snapshot = getSnapshot(),
            )
        }

        val stopRes = backend.forceStopGame(activeRegion)
        if (!stopRes.ok) {
            return GameBundleActionResult(
                ok = false,
                message = "Failed to force-stop game before backup: ${stopRes.message}",
                snapshot = getSnapshot(),
            )
        }

        val targetInfo = backend.inspectTargetFile(activeRegion)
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
                message = "logic.unity3d was not found in the game folder.",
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
                message = "Backup rejected: logic.unity3d is currently in Offline Mode. Existing original backup preserved.",
                snapshot = getSnapshot(),
            )
        }
        if (looksLikePatched) {
            return GameBundleActionResult(
                ok = false,
                message = "Backup rejected: logic.unity3d matches the patched file (${targetInfo.sizeBytes} bytes), not the original.",
                snapshot = getSnapshot(),
            )
        }
        if (backupFile.isFile && existingMeta != null &&
            existingMeta.sha256.equals(GameBundleConstants.KNOWN_ORIG_SHA256, ignoreCase = true) &&
            !targetInfo.sha256.equals(GameBundleConstants.KNOWN_ORIG_SHA256, ignoreCase = true)
        ) {
            return GameBundleActionResult(
                ok = false,
                message = "Backup rejected: a verified original backup already exists and the game folder file differs.",
                snapshot = getSnapshot(),
            )
        }

        backupDir.mkdirs()
        val tmpCopy = File(backupDir, "logic_orig.unity3d.download")
        if (tmpCopy.exists()) tmpCopy.delete()

        val copyRes = backend.backupOriginalTo(activeRegion, tmpCopy)
        if (!copyRes.ok) {
            tmpCopy.delete()
            return GameBundleActionResult(
                ok = false,
                message = "Backup failed: ${copyRes.message}",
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
                message = "Backup integrity verification failed (size or SHA-256 mismatch).",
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
            message = "Backup successful (${actualSize} bytes, sha256=${actualSha.take(12)}...).",
            snapshot = getSnapshot(),
        )
    }

    fun applyOfflinePatch(): GameBundleActionResult {
        val status = backend.checkStatus()
        if (!isBackendReady(status)) {
            return GameBundleActionResult(
                ok = false,
                message = "Game file access is not ready. Please grant Shizuku/storage permission first.",
                snapshot = getSnapshot(),
            )
        }
        val meta = readBackupMetadata()
        if (!backupFile.isFile || meta == null) {
            return GameBundleActionResult(
                ok = false,
                message = "Original backup logic_orig.unity3d not found. Run Backup Original first.",
                snapshot = getSnapshot(),
            )
        }

        val tempPatchFile = File(cacheDir, "logic_offline_patch.unity3d")
        return try {
            val patchRes = patchCopier(
                backupFile,
                tempPatchFile,
                meta.sizeBytes,
                meta.sha256,
            )
            if (!patchRes.ok || patchRes.outputFile == null) {
                return GameBundleActionResult(
                    ok = false,
                    message = patchRes.message,
                    snapshot = getSnapshot(),
                )
            }

            val stopRes = backend.forceStopGame(activeRegion)
            if (!stopRes.ok) {
                return GameBundleActionResult(
                    ok = false,
                    message = "Failed to force-stop game before applying patch: ${stopRes.message}",
                    snapshot = getSnapshot(),
                )
            }

            val patchedFile = patchRes.outputFile
            val patchedSize = patchedFile.length()
            val patchedSha = LocalBundlePatcher.computeSha256(patchedFile)

            val writeRes = backend.writePatchedFrom(activeRegion, patchedFile)
            if (!writeRes.ok) {
                return GameBundleActionResult(
                    ok = false,
                    message = "Failed to write Offline Mode patch: ${writeRes.message}",
                    snapshot = getSnapshot(),
                )
            }

            val verifyInfo = backend.inspectTargetFile(activeRegion)
            if (!verifyInfo.exists ||
                verifyInfo.sizeBytes != GameBundleConstants.KNOWN_PATCHED_SIZE_BYTES ||
                !verifyInfo.sha256.equals(GameBundleConstants.KNOWN_PATCHED_SHA256, ignoreCase = true)
            ) {
                return GameBundleActionResult(
                    ok = false,
                    message = "Verification of Offline Mode file in the game folder failed.",
                    snapshot = getSnapshot(),
                )
            }

            writeBackupMetadata(meta.copy(lastPatchedSha256 = patchedSha))
            val syncRes = runCatching { syncMgrpMeta(activeRegion) }.getOrElse { t ->
                MgrpMetaSyncResult(
                    status = MgrpMetaSyncStatus.FAILED,
                    message = t.message ?: "unknown error",
                )
            }
            val syncNote = when (syncRes.status) {
                MgrpMetaSyncStatus.COPIED, MgrpMetaSyncStatus.UP_TO_DATE ->
                    " MGRP cache ready (${activeRegion.label})."
                MgrpMetaSyncStatus.SOURCE_MISSING ->
                    " Note: MGRP cache (addres.meta) for ${activeRegion.label} was not found yet—open the official game online once to create it before playing in Airplane Mode."
                MgrpMetaSyncStatus.FAILED ->
                    " Warning: MGRP cache sync failed (${syncRes.message})."
            }
            GameBundleActionResult(
                ok = true,
                message = "Offline patch applied (${patchedSize} bytes).$syncNote",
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
                message = "Game file access is not ready. Please grant Shizuku/storage permission first.",
                snapshot = getSnapshot(),
            )
        }
        val meta = readBackupMetadata()
        if (!backupFile.isFile || meta == null) {
            return GameBundleActionResult(
                ok = false,
                message = "Original backup not found.",
                snapshot = getSnapshot(),
            )
        }

        val localSize = backupFile.length()
        val localSha = LocalBundlePatcher.computeSha256(backupFile)
        if (localSize != meta.sizeBytes || !localSha.equals(meta.sha256, ignoreCase = true)) {
            return GameBundleActionResult(
                ok = false,
                message = "Local backup file is corrupted or does not match metadata.",
                snapshot = getSnapshot(),
            )
        }

        val stopRes = backend.forceStopGame(activeRegion)
        if (!stopRes.ok) {
            return GameBundleActionResult(
                ok = false,
                message = "Failed to force-stop game before restore: ${stopRes.message}",
                snapshot = getSnapshot(),
            )
        }

        val (currentVerCode, _) = readInstalledGameVersion()
        if (currentVerCode != null && meta.gameVersionCode > 0L && currentVerCode > meta.gameVersionCode) {
            return GameBundleActionResult(
                ok = false,
                message = "Version mismatch warning: installed game version ($currentVerCode) is newer than backup (${meta.gameVersionCode}). Restore cancelled to avoid overwriting a newer bundle.",
                snapshot = getSnapshot(),
            )
        }

        val writeRes = backend.restoreOriginalFrom(activeRegion, backupFile)
        if (!writeRes.ok) {
            return GameBundleActionResult(
                ok = false,
                message = "Restore failed: ${writeRes.message}",
                snapshot = getSnapshot(),
            )
        }

        val verifyInfo = backend.inspectTargetFile(activeRegion)
        if (!verifyInfo.exists || verifyInfo.sizeBytes != meta.sizeBytes ||
            !verifyInfo.sha256.equals(meta.sha256, ignoreCase = true)
        ) {
            return GameBundleActionResult(
                ok = false,
                message = "Restore verification failed: target size or SHA-256 mismatch.",
                snapshot = getSnapshot(),
            )
        }

        return GameBundleActionResult(
            ok = true,
            message = "Restored to official game successfully (${verifyInfo.sizeBytes} bytes, SHA-256 verified).",
            snapshot = getSnapshot(),
        )
    }

    private fun isBackendReady(status: ShizukuStatus): Boolean =
        status == ShizukuStatus.READY || status == ShizukuStatus.LEGACY_READY

    internal fun classifyLogicFile(info: TargetFileInfo, meta: GameBackupMetadata?): LogicFileStatus {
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

    private fun readInstalledGameVersion(): Pair<Long?, String?> =
        installedVersionProvider(activeRegion)

    private fun readBackupMetadata(): GameBackupMetadata? = metadataCodec.read(metaFile)

    private fun writeBackupMetadata(meta: GameBackupMetadata) = metadataCodec.write(metaFile, meta)

    companion object {
        @Suppress("DEPRECATION")
        private fun readInstalledGameVersion(context: Context, region: GameRegion): Pair<Long?, String?> {
            return try {
                val pm = context.packageManager
                val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getPackageInfo(
                        region.packageName,
                        PackageManager.PackageInfoFlags.of(0),
                    )
                } else {
                    pm.getPackageInfo(region.packageName, 0)
                }
                val code = PackageInfoCompat.getLongVersionCode(pkgInfo)
                Pair(code, pkgInfo.versionName)
            } catch (_: Throwable) {
                Pair(null, null)
            }
        }
    }
}
