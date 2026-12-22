package dev.localbridge.launcher.game

import java.io.File

object GameBundleConstants {
    const val GAME_PACKAGE_NAME = "com.vizta.wefly"
    const val SHIZUKU_MANAGER_PACKAGE = "moe.shizuku.privileged.api"
    const val TARGET_BUNDLE_PATH =
        "/sdcard/Android/data/com.vizta.wefly/files/dragon2019/assets/lua/logic.unity3d"
    const val KNOWN_ORIG_SIZE_BYTES = 12_671_296L
    const val KNOWN_ORIG_SHA256 =
        "eaf4db81ba59937d815bb2aec21940965eb6218fdb247a176ea2114b4bea5ec7"
    const val KNOWN_PATCHED_SIZE_BYTES = 12_672_328L
    const val KNOWN_PATCHED_SHA256 =
        "87a54f51611f94fa6fd1c9bf8e7a782e138fdce76352b83c163bd3641e700005"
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

interface BundleAccessBackend {
    fun checkStatus(): ShizukuStatus
    fun requestPermission(requestCode: Int)
    fun inspectTargetFile(): TargetFileInfo
    fun forceStopGame(): BackendOpResult
    fun backupOriginalTo(destFile: File): BackendOpResult
    fun writePatchedFrom(sourceFile: File): BackendOpResult
    fun restoreOriginalFrom(backupFile: File): BackendOpResult
    fun release()
}
