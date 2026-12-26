package dev.localbridge.launcher.bundle

import android.content.Context
import dev.localbridge.launcher.data.BundleMetadata
import dev.localbridge.launcher.data.LauncherPrefs
import dev.localbridge.launcher.update.SimpleJson
import dev.localbridge.launcher.update.VersionComparator
import dev.localbridge.launcher.update.optLong
import dev.localbridge.launcher.update.optString
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.zip.ZipInputStream

data class BundledServerMeta(
    val appVersion: String,
    val fullVersion: String,
    val filename: String,
    val sha256: String,
    val sizeBytes: Long,
    val saveSchemaVersion: Long = 1L,
)

enum class BundledExtractStatus {
    NOT_PRESENT,
    INITIAL_INSTALL,
    UPGRADE,
    ALREADY_CURRENT,
    LOCAL_NEWER,
    DEFERRED_SERVER_RUNNING,
    FAILED,
}

data class BundledExtractResult(
    val status: BundledExtractStatus,
    val bundledVersion: String = "",
    val localVersion: String = "",
    val message: String = "",
    val metadata: BundleMetadata? = null,
)

internal interface BundledServerAssetProvider {
    fun readMetaJson(): String?
    fun openBundleStream(): InputStream?
}

/**
 * Extracts the bundled offline server pack from APK assets/server/ into server_code/active
 * via a staging directory and atomic swap. Never downgrades a newer OTA installation and
 * never touches user_data/ or mgrp_cache/.
 */
class BundledServerExtractor internal constructor(
    private val filesDir: File,
    private val metadataStore: BundleMetadataStore,
    private val assetProvider: BundledServerAssetProvider,
) {
    constructor(context: Context, prefs: LauncherPrefs) : this(
        filesDir = context.filesDir,
        metadataStore = object : BundleMetadataStore {
            override fun getBundleMetadata(): BundleMetadata? = prefs.getBundleMetadata()
            override fun saveBundleMetadata(meta: BundleMetadata) = prefs.saveBundleMetadata(meta)
            override fun getPreviousBundleMetadata(): BundleMetadata? = prefs.getPreviousBundleMetadata()
            override fun savePreviousBundleMetadata(meta: BundleMetadata?) =
                prefs.savePreviousBundleMetadata(meta)
        },
        assetProvider = object : BundledServerAssetProvider {
            private val assets = context.applicationContext.assets
            override fun readMetaJson(): String? = try {
                assets.open(ASSET_META_PATH).bufferedReader(Charsets.UTF_8).use { it.readText() }
            } catch (_: Exception) {
                null
            }

            override fun openBundleStream(): InputStream? = try {
                assets.open(ASSET_BUNDLE_PATH)
            } catch (_: Exception) {
                null
            }
        },
    )

    private val serverCodeRoot = File(filesDir, "server_code")
    val activeDir = File(serverCodeRoot, "active")
    val previousDir = File(serverCodeRoot, "previous")
    private val stagingDir = File(serverCodeRoot, "bundled_staging")

    fun extractIfNeeded(isServerRunning: () -> Boolean = { false }): BundledExtractResult =
        synchronized(EXTRACT_LOCK) {
            val metaJson = assetProvider.readMetaJson()
                ?: return@synchronized BundledExtractResult(
                    status = BundledExtractStatus.NOT_PRESENT,
                    message = "No bundled server metadata found in APK assets.",
                )

            val bundledMeta = try {
                parseBundledMeta(metaJson)
            } catch (t: Throwable) {
                return@synchronized BundledExtractResult(
                    status = BundledExtractStatus.FAILED,
                    message = "Invalid bundled server metadata: ${t.message}",
                )
            }

            val localValid = isValidCompleteBundleDir(activeDir)
            val currentMeta = metadataStore.getBundleMetadata()
            val localVersion = currentMeta?.appVersion?.takeIf { it.isNotBlank() }
                ?: parseAppVersionFromConstants(activeDir)

            val extractReason = when {
                !localValid -> BundledExtractStatus.INITIAL_INSTALL
                localVersion.isBlank() -> BundledExtractStatus.UPGRADE
                else -> {
                    val cmp = VersionComparator.compare(bundledMeta.appVersion, localVersion)
                    when {
                        cmp > 0 -> BundledExtractStatus.UPGRADE
                        cmp == 0 -> return@synchronized BundledExtractResult(
                            status = BundledExtractStatus.ALREADY_CURRENT,
                            bundledVersion = bundledMeta.appVersion,
                            localVersion = localVersion,
                            message = "Local server v$localVersion is already up to date with APK bundle.",
                        )
                        else -> return@synchronized BundledExtractResult(
                            status = BundledExtractStatus.LOCAL_NEWER,
                            bundledVersion = bundledMeta.appVersion,
                            localVersion = localVersion,
                            message = "Keeping newer local OTA server v$localVersion (APK bundle: v${bundledMeta.appVersion}).",
                        )
                    }
                }
            }

            if (extractReason == BundledExtractStatus.UPGRADE && isServerRunning()) {
                return@synchronized BundledExtractResult(
                    status = BundledExtractStatus.DEFERRED_SERVER_RUNNING,
                    bundledVersion = bundledMeta.appVersion,
                    localVersion = localVersion,
                    message = "Server is running; bundled upgrade v${bundledMeta.appVersion} deferred.",
                )
            }

            val rawStream = assetProvider.openBundleStream()
                ?: return@synchronized BundledExtractResult(
                    status = BundledExtractStatus.NOT_PRESENT,
                    bundledVersion = bundledMeta.appVersion,
                    localVersion = localVersion,
                    message = "Bundled server archive missing from APK assets.",
                )

            return@synchronized try {
                val installedMeta = extractAndSwapAtomic(rawStream, bundledMeta, currentMeta)
                BundledExtractResult(
                    status = extractReason,
                    bundledVersion = bundledMeta.appVersion,
                    localVersion = localVersion,
                    message = if (extractReason == BundledExtractStatus.INITIAL_INSTALL) {
                        "Installed built-in server v${bundledMeta.appVersion}."
                    } else {
                        "Upgraded server from v$localVersion to v${bundledMeta.appVersion}."
                    },
                    metadata = installedMeta,
                )
            } catch (t: Throwable) {
                stagingDir.deleteRecursively()
                BundledExtractResult(
                    status = BundledExtractStatus.FAILED,
                    bundledVersion = bundledMeta.appVersion,
                    localVersion = localVersion,
                    message = "Failed to extract bundled server: ${t.message}",
                )
            }
        }

    private fun extractAndSwapAtomic(
        rawStream: InputStream,
        bundledMeta: BundledServerMeta,
        currentMeta: BundleMetadata?,
    ): BundleMetadata {
        serverCodeRoot.mkdirs()
        stagingDir.deleteRecursively()
        stagingDir.mkdirs()

        val md = MessageDigest.getInstance("SHA-256")
        var extractedCount = 0

        rawStream.use { raw ->
            DigestInputStream(BufferedInputStream(raw), md).use { digestIn ->
                ZipInputStream(digestIn).use { zis ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val entry = zis.nextEntry ?: break
                        val normName = validateSafeZipEntryName(entry.name)
                        if (isProtectedPath(normName)) {
                            // Never overwrite user data, saves, PIN, or MGRP cache from a bundle.
                            zis.closeEntry()
                            continue
                        }
                        val target = File(stagingDir, normName)
                        val canonicalStaging = stagingDir.canonicalPath
                        val canonicalTarget = target.canonicalPath
                        if (!canonicalTarget.startsWith(canonicalStaging + File.separator) &&
                            canonicalTarget != canonicalStaging
                        ) {
                            throw SecurityException("Path traversal (Zip Slip) detected: ${entry.name}")
                        }
                        if (entry.isDirectory) {
                            target.mkdirs()
                        } else {
                            target.parentFile?.mkdirs()
                            FileOutputStream(target).use { out ->
                                while (true) {
                                    val read = zis.read(buffer)
                                    if (read <= 0) break
                                    out.write(buffer, 0, read)
                                }
                            }
                            extractedCount++
                        }
                        zis.closeEntry()
                    }
                    // Drain trailing bytes so SHA-256 covers the entire asset stream.
                    while (digestIn.read(buffer) > 0) {
                        // consume
                    }
                }
            }
        }

        if (extractedCount == 0) {
            throw IllegalStateException("Bundled server archive is empty.")
        }

        val actualSha = md.digest().joinToString("") { "%02x".format(it) }
        val expectedSha = bundledMeta.sha256.trim().lowercase()
        if (expectedSha.isNotEmpty() && actualSha != expectedSha) {
            throw SecurityException(
                "Bundled server SHA-256 mismatch (expected $expectedSha, got $actualSha).",
            )
        }

        if (!isValidCompleteBundleDir(stagingDir)) {
            throw IllegalStateException(
                "Bundled server archive is incomplete (requires offline_server.py, static/, decoded_tables/).",
            )
        }

        val resolvedAppVersion = bundledMeta.appVersion.ifBlank {
            parseAppVersionFromConstants(stagingDir)
        }
        val resolvedFullVersion = bundledMeta.fullVersion.ifBlank { resolvedAppVersion }

        swapStagingIntoActiveAtomic(currentMeta)

        val installedMeta = BundleMetadata(
            bundleType = "full",
            fileName = bundledMeta.filename.ifBlank { BUNDLED_FILE_NAME },
            sha256 = actualSha,
            installedAtEpochMs = System.currentTimeMillis(),
            appVersion = resolvedAppVersion,
            fullVersion = resolvedFullVersion,
            minFullVersion = resolvedFullVersion,
        )
        metadataStore.saveBundleMetadata(installedMeta)
        return installedMeta
    }

    private fun swapStagingIntoActiveAtomic(currentMeta: BundleMetadata?) {
        val hadActive = activeDir.exists()
        if (hadActive) {
            metadataStore.savePreviousBundleMetadata(currentMeta)
            if (previousDir.exists()) {
                previousDir.deleteRecursively()
            }
            if (!activeDir.renameTo(previousDir)) {
                activeDir.copyRecursively(previousDir, overwrite = true)
                activeDir.deleteRecursively()
            }
        }

        val moved = stagingDir.renameTo(activeDir) || runCatching {
            stagingDir.copyRecursively(activeDir, overwrite = true)
            stagingDir.deleteRecursively()
            true
        }.getOrDefault(false)

        if (!moved) {
            stagingDir.deleteRecursively()
            if (hadActive && previousDir.exists() && !activeDir.exists()) {
                if (!previousDir.renameTo(activeDir)) {
                    previousDir.copyRecursively(activeDir, overwrite = true)
                    previousDir.deleteRecursively()
                }
            }
            throw IllegalStateException("Failed to move staged server bundle into active directory.")
        }
    }

    private fun isValidCompleteBundleDir(dir: File): Boolean {
        val tablesDir = File(dir, "decoded_tables")
        return File(dir, "offline_server.py").isFile &&
            File(dir, "static").isDirectory &&
            tablesDir.isDirectory &&
            (tablesDir.listFiles()?.isNotEmpty() == true)
    }

    private fun parseAppVersionFromConstants(dir: File): String {
        val constantsFile = File(dir, "constants.py")
        if (!constantsFile.isFile) return ""
        return try {
            val text = constantsFile.readText(Charsets.UTF_8)
            Regex("""APP_VERSION\s*=\s*["']([^"']+)["']""")
                .find(text)
                ?.groupValues
                ?.getOrNull(1)
                ?.trim()
                .orEmpty()
        } catch (_: Exception) {
            ""
        }
    }

    private fun validateSafeZipEntryName(rawName: String): String {
        val norm = rawName.replace('\\', '/').trimStart()
        if (norm.isEmpty() || norm.startsWith("/") || norm.contains(":")) {
            throw SecurityException("Absolute or invalid ZIP entry name: $rawName")
        }
        val segments = norm.split('/').filter { it.isNotEmpty() }
        if (segments.any { it == ".." || it == "." }) {
            throw SecurityException("Forbidden path segment in ZIP: $rawName")
        }
        return segments.joinToString("/")
    }

    companion object {
        const val ASSET_DIR = "server"
        const val BUNDLED_FILE_NAME = "ace_server_full.zip"
        const val ASSET_BUNDLE_PATH = "$ASSET_DIR/$BUNDLED_FILE_NAME"
        const val ASSET_META_PATH = "$ASSET_DIR/server_meta.json"

        private val EXTRACT_LOCK = Any()

        private val PROTECTED_PREFIXES = listOf("user_data/", "mgrp_cache/")
        private val PROTECTED_NAMES = setOf(
            "user_data",
            "mgrp_cache",
            "offline_save.json",
            "profile_state.json",
            "fresh_profile_state.json",
            "admin_pin.json",
        )

        internal fun isProtectedPath(normPath: String): Boolean {
            val lower = normPath.lowercase()
            if (lower in PROTECTED_NAMES) return true
            return PROTECTED_PREFIXES.any { lower.startsWith(it) }
        }

        internal fun parseBundledMeta(rawJson: String): BundledServerMeta {
            val obj = SimpleJson.parseObject(rawJson)
            val appVersion = obj.optString("app_version").trim()
            if (appVersion.isEmpty()) {
                throw IllegalArgumentException("app_version is required in server_meta.json")
            }
            val fullVersion = obj.optString("full_version").trim().ifEmpty { appVersion }
            val filename = obj.optString("filename").trim().ifEmpty { BUNDLED_FILE_NAME }
            val sha256 = obj.optString("sha256").trim().lowercase()
            val sizeBytes = obj.optLong("size_bytes", 0L)
            val schemaVersion = obj.optLong("save_schema_version", 1L)
            return BundledServerMeta(
                appVersion = appVersion,
                fullVersion = fullVersion,
                filename = filename,
                sha256 = sha256,
                sizeBytes = sizeBytes,
                saveSchemaVersion = schemaVersion,
            )
        }
    }
}
