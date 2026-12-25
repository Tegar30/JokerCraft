package dev.localbridge.launcher.game

/**
 * Supported game regions. Both packages currently ship an identical logic.unity3d
 * (375.1), so the same bundled patch asset applies to either region.
 */
enum class GameRegion(
    val id: String,
    val regionKey: String,
    val label: String,
    val packageName: String,
    val bundlePath: String,
    val backupDirName: String,
) {
    ASIA(
        id = GeneratedGameTargets.ASIA_ID,
        regionKey = GeneratedGameTargets.ASIA_REGION_KEY,
        label = GeneratedGameTargets.ASIA_LABEL,
        packageName = GeneratedGameTargets.ASIA_PACKAGE_NAME,
        bundlePath = "/sdcard/Android/data/${GeneratedGameTargets.ASIA_PACKAGE_NAME}/files/dragon2019/assets/lua/logic.unity3d",
        // Legacy path used by v0.5.1-beta: keep so existing backups remain readable.
        backupDirName = GeneratedGameTargets.ASIA_BACKUP_DIR_NAME,
    ),
    US(
        id = GeneratedGameTargets.US_ID,
        regionKey = GeneratedGameTargets.US_REGION_KEY,
        label = GeneratedGameTargets.US_LABEL,
        packageName = GeneratedGameTargets.US_PACKAGE_NAME,
        bundlePath = "/sdcard/Android/data/${GeneratedGameTargets.US_PACKAGE_NAME}/files/dragon2019/assets/lua/logic.unity3d",
        // Separate folder so Asia and US backups never overwrite each other.
        backupDirName = GeneratedGameTargets.US_BACKUP_DIR_NAME,
    );

    val assetsRootPath: String
        get() = "/sdcard/Android/data/$packageName/files/dragon2019/assets"

    val realVersionXmlPath: String
        get() = "/sdcard/Android/data/$packageName/files/dragon2019/assets/version/android/realversion.xml"

    val realVersionXmlFallbackPath: String
        get() = "/sdcard/Android/data/$packageName/files/dragon2019/assets/realversion.xml"

    val mgrpMetaPath: String
        get() = "/sdcard/Android/data/$packageName/files/dragon2019/assets/.mgrp_cache/addres.meta"

    /** Relative to app filesDir. Asia keeps the legacy v0.5.1-beta location. */
    fun backupRelativePath(): String = "$backupDirName/logic_orig.unity3d"

    /** Relative to user_data dir. */
    fun mgrpCacheRelativePath(): String = "mgrp_cache/$regionKey/addres.meta"

    companion object {
        val DEFAULT: GameRegion = ASIA

        fun fromId(id: String?): GameRegion =
            entries.firstOrNull { it.id.equals(id?.trim(), ignoreCase = true) } ?: DEFAULT
    }
}
