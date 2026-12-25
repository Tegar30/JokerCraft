package dev.localbridge.launcher.game

import java.io.File

object GameBundleConstants {
    const val SHIZUKU_MANAGER_PACKAGE = "moe.shizuku.privileged.api"
    const val KNOWN_ORIG_SIZE_BYTES = 13_089_888L
    const val KNOWN_ORIG_SHA256 =
        "67485e3281dc4727cb28b573488e471c3db18a88324bb89f958195deacec87fb"
    const val KNOWN_PATCHED_SIZE_BYTES = 13_095_904L
    const val KNOWN_PATCHED_SHA256 =
        "ba9f4c1530bd109ae1394717b77cf9a1142a5c2085fec4af8bea48a4fb997eb4"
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
    fun release()
}
