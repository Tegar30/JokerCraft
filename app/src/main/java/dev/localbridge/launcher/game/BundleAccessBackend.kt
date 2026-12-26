package dev.localbridge.launcher.game

import java.io.File

object GameBundleConstants {
    const val SHIZUKU_MANAGER_PACKAGE = "moe.shizuku.privileged.api"
    const val KNOWN_ORIG_SIZE_BYTES = GeneratedGameTargets.LOGIC_ORIGINAL_SIZE_BYTES
    const val KNOWN_ORIG_SHA256 = GeneratedGameTargets.LOGIC_ORIGINAL_SHA256
    const val KNOWN_PATCHED_SIZE_BYTES = GeneratedGameTargets.LOGIC_PATCHED_SIZE_BYTES
    const val KNOWN_PATCHED_SHA256 = GeneratedGameTargets.LOGIC_PATCHED_SHA256
    const val PATCH_ASSET_PATH = "patches/logic_offline.unity3d"
}

enum class ShizukuStatus {
    NOT_INSTALLED,
    NOT_RUNNING,
    PERMISSION_REQUIRED,
    READY,
    LEGACY_PERMISSION_REQUIRED,
    LEGACY_READY,
}

data class TargetFileInfo(
    val exists: Boolean,
    val sizeBytes: Long,
    val sha256: String,
    val error: String = "",
)

data class BackendOpResult(
    val ok: Boolean,
    val message: String,
)

data class RealVersionReadResult(
    val exists: Boolean,
    val content: String = "",
    val sizeBytes: Long = 0L,
    val truncated: Boolean = false,
    val error: String = "",
)

interface BundleAccessBackend {
    fun checkStatus(): ShizukuStatus
    fun requestPermission(requestCode: Int)
    fun inspectTargetFile(region: GameRegion): TargetFileInfo
    fun forceStopGame(region: GameRegion): BackendOpResult
    fun backupOriginalTo(region: GameRegion, destFile: File): BackendOpResult
    fun writePatchedFrom(region: GameRegion, sourceFile: File): BackendOpResult
    fun restoreOriginalFrom(region: GameRegion, backupFile: File): BackendOpResult
    fun syncMgrpMeta(region: GameRegion, dataDir: File): MgrpMetaSyncResult
    fun readRealVersionXml(region: GameRegion): RealVersionReadResult =
        RealVersionReadResult(exists = false, error = "Not supported by this backend.")
    fun inspectMgrpMeta(region: GameRegion): TargetFileInfo =
        TargetFileInfo(exists = false, sizeBytes = -1L, sha256 = "", error = "Not supported by this backend.")
    fun listGameAssetFiles(region: GameRegion): AssetFileListing =
        AssetFileListing(ok = false, truncated = false, error = "Not supported by this backend.")
    fun readRecentCrashLogcat(maxBytes: Int = 48 * 1024): String = ""
    fun release()
}
