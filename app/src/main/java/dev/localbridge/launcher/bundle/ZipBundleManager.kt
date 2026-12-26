package dev.localbridge.launcher.bundle

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import dev.localbridge.launcher.data.BundleMetadata
import dev.localbridge.launcher.data.LauncherPrefs
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.security.DigestInputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipInputStream

data class ImportResult(
    val metadata: BundleMetadata,
    val backupCreated: Boolean,
    val hadPrevious: Boolean,
)

internal interface BundleMetadataStore {
    fun getBundleMetadata(): BundleMetadata?
    fun saveBundleMetadata(meta: BundleMetadata)
    fun getPreviousBundleMetadata(): BundleMetadata?
    fun savePreviousBundleMetadata(meta: BundleMetadata?)
}

class ZipBundleManager internal constructor(
    private val filesDir: File,
    private val metadataStore: BundleMetadataStore,
    private val appContext: Context? = null,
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
        appContext = context.applicationContext,
    )

    private val serverCodeRoot = File(filesDir, "server_code")
    val activeDir = File(serverCodeRoot, "active")
    val previousDir = File(serverCodeRoot, "previous")
    private val stagingDir = File(serverCodeRoot, "staging")
    val userDataDir = File(filesDir, "user_data")
    private val backupsDir = File(filesDir, "backups")

    fun ensureDirectories() {
        serverCodeRoot.mkdirs()
        userDataDir.mkdirs()
        backupsDir.mkdirs()
    }

    fun isActiveBundleValid(): Boolean {
        return isValidCompleteBundleDir(activeDir)
    }

    fun hasPreviousBundle(): Boolean {
        return isValidCompleteBundleDir(previousDir)
    }

    private fun isValidCompleteBundleDir(dir: File): Boolean {
        val tablesDir = File(dir, "decoded_tables")
        return File(dir, "offline_server.py").isFile &&
            File(dir, "static").isDirectory &&
            tablesDir.isDirectory &&
            (tablesDir.listFiles()?.isNotEmpty() == true)
    }

    fun importZipFromUri(uri: Uri): ImportResult {
        val ctx = appContext ?: throw IllegalStateException("Context is required for URI import.")
        val displayName = resolveDisplayName(uri) ?: "imported_bundle.zip"
        val rawStream = ctx.contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("Cannot open the selected ZIP file.")
        return importZipStream(rawStream, displayName)
    }

    fun importZipFile(file: File, displayName: String = file.name): ImportResult {
        if (!file.isFile) {
            throw IllegalArgumentException("ZIP file not found: ${file.name}")
        }
        return file.inputStream().use { stream ->
            importZipStream(stream, displayName)
        }
    }

    internal fun importZipStream(rawStream: InputStream, displayName: String): ImportResult {
        ensureDirectories()
        stagingDir.deleteRecursively()
        stagingDir.mkdirs()

        val md = MessageDigest.getInstance("SHA-256")
        val extractedEntries = mutableSetOf<String>()

        rawStream.use { raw ->
            DigestInputStream(BufferedInputStream(raw), md).use { digestIn ->
                ZipInputStream(digestIn).use { zis ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val entry = zis.nextEntry ?: break
                        val normName = validateSafeZipEntryName(entry.name)
                        if (BundledServerExtractor.isProtectedPath(normName)) {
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
                            extractedEntries.add(normName)
                        }
                        zis.closeEntry()
                    }
                    // Drain trailing bytes so SHA-256 matches full file digest
                    while (digestIn.read(buffer) > 0) {
                        // consume
                    }
                }
            }
        }

        if (extractedEntries.isEmpty()) {
            stagingDir.deleteRecursively()
            throw IllegalArgumentException("ZIP archive is empty.")
        }

        val hasOfflineServer = File(stagingDir, "offline_server.py").isFile
        val hasStatic = File(stagingDir, "static").isDirectory
        val hasDecodedTables = File(stagingDir, "decoded_tables").isDirectory

        if (!hasOfflineServer || !hasStatic) {
            stagingDir.deleteRecursively()
            throw IllegalArgumentException(
                "Invalid ZIP structure: offline_server.py and static/ folder are required."
            )
        }

        val stagingAppVersion = parseAppVersionFromConstants(stagingDir)
        val minFullVersion = readLocalManifestMinFullVersion(stagingDir)
        val currentMeta = metadataStore.getBundleMetadata()

        val bundleType: String
        val resolvedFullVersion: String
        if (hasDecodedTables) {
            bundleType = "full"
            resolvedFullVersion = stagingAppVersion
        } else {
            if (!isActiveBundleValid()) {
                stagingDir.deleteRecursively()
                throw IllegalStateException(
                    "A code_only bundle requires a base full bundle (decoded_tables/) installed first."
                )
            }
            val installedFullVersion = currentMeta?.fullVersion?.takeIf { it.isNotBlank() }
                ?: parseAppVersionFromConstants(activeDir)
            if (minFullVersion.isNotBlank() &&
                installedFullVersion.isNotBlank() &&
                installedFullVersion != minFullVersion
            ) {
                stagingDir.deleteRecursively()
                throw IllegalStateException(
                    "This code_only bundle requires full bundle version $minFullVersion (installed: $installedFullVersion). Import ace_server_full_$minFullVersion.zip first."
                )
            }
            bundleType = "code_only"
            resolvedFullVersion = installedFullVersion
            copyNonCodeAssetsFromActiveToStaging()
        }

        val backupCreated = backupSaveIfPresent()

        val hadPrevious = swapStagingIntoActiveAtomic(currentMeta)

        val shaHex = md.digest().joinToString("") { "%02x".format(it) }
        val meta = BundleMetadata(
            bundleType = bundleType,
            fileName = displayName,
            sha256 = shaHex,
            installedAtEpochMs = System.currentTimeMillis(),
            appVersion = stagingAppVersion,
            fullVersion = resolvedFullVersion,
            minFullVersion = minFullVersion,
        )
        metadataStore.saveBundleMetadata(meta)
        return ImportResult(meta, backupCreated, hadPrevious)
    }

    private fun swapStagingIntoActiveAtomic(currentMeta: BundleMetadata?): Boolean {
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
            if (activeDir.exists()) {
                activeDir.deleteRecursively()
            }
            if (hadActive && previousDir.exists()) {
                if (!previousDir.renameTo(activeDir)) {
                    previousDir.copyRecursively(activeDir, overwrite = true)
                    previousDir.deleteRecursively()
                }
                metadataStore.savePreviousBundleMetadata(null)
            }
            throw IllegalStateException("Failed to move staged server bundle into active directory.")
        }
        return hadActive
    }

    fun rollbackToPrevious(): Boolean {
        if (!hasPreviousBundle()) return false
        val failedDir = File(serverCodeRoot, "failed_tmp")
        failedDir.deleteRecursively()
        if (activeDir.exists() && !activeDir.renameTo(failedDir)) {
            activeDir.deleteRecursively()
        }
        val restored = previousDir.renameTo(activeDir) || run {
            previousDir.copyRecursively(activeDir, overwrite = true)
            previousDir.deleteRecursively()
            true
        }
        failedDir.deleteRecursively()
        if (restored) {
            val prevMeta = metadataStore.getPreviousBundleMetadata()
            if (prevMeta != null) {
                metadataStore.saveBundleMetadata(prevMeta)
            }
            metadataStore.savePreviousBundleMetadata(null)
        }
        return restored
    }

    private fun copyNonCodeAssetsFromActiveToStaging() {
        val activeTables = File(activeDir, "decoded_tables")
        val targetTables = File(stagingDir, "decoded_tables")
        if (activeTables.isDirectory) {
            activeTables.copyRecursively(targetTables, overwrite = false)
        }
        val preserveExtensions = setOf(".json", ".bin", ".db", ".dat")
        activeDir.listFiles()?.forEach { child ->
            if (child.isFile && preserveExtensions.any { child.name.endsWith(it, ignoreCase = true) }) {
                val dst = File(stagingDir, child.name)
                if (!dst.exists()) {
                    child.copyTo(dst, overwrite = false)
                }
            }
        }
    }

    private fun parseAppVersionFromConstants(dir: File): String {
        val constantsFile = File(dir, "constants.py")
        if (!constantsFile.isFile) return ""
        return try {
            val text = constantsFile.readText(Charsets.UTF_8)
            val match = Regex("""APP_VERSION\s*=\s*["']([^"']+)["']""").find(text)
            match?.groupValues?.getOrNull(1)?.trim().orEmpty()
        } catch (_: Exception) {
            ""
        }
    }

    private fun readLocalManifestMinFullVersion(stagingDir: File): String {
        val candidates = listOf(
            File(stagingDir, "manifest.json"),
            File(activeDir, "manifest.json"),
            File(filesDir, "ota_manifest.json"),
        )
        for (candidate in candidates) {
            if (!candidate.isFile) continue
            val text = try {
                candidate.readText(Charsets.UTF_8)
            } catch (_: Exception) {
                continue
            }
            try {
                val obj = JSONObject(text)
                val direct = obj.optString("min_full_version", "").trim()
                if (direct.isNotEmpty()) return direct
                val codeOnly = obj.optJSONObject("channels")?.optJSONObject("code_only")
                    ?: obj.optJSONObject("code_only")
                val nested = codeOnly?.optString("min_full_version", "")?.trim().orEmpty()
                if (nested.isNotEmpty()) return nested
            } catch (_: Throwable) {
                val match = Regex(""""min_full_version"\s*:\s*"([^"]+)"""").find(text)
                val fallback = match?.groupValues?.getOrNull(1)?.trim().orEmpty()
                if (fallback.isNotEmpty()) return fallback
            }
        }
        return ""
    }

    private fun backupSaveIfPresent(): Boolean {
        val saveFile = File(userDataDir, "offline_save.json")
        if (!saveFile.isFile) return false
        backupsDir.mkdirs()
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        var backupFile = File(backupsDir, "$SAVE_BACKUP_PREFIX$stamp")
        var suffix = 1
        while (backupFile.exists()) {
            backupFile = File(backupsDir, "${SAVE_BACKUP_PREFIX}${stamp}_$suffix")
            suffix++
        }
        saveFile.copyTo(backupFile, overwrite = true)
        pruneOldSaveBackups()
        return true
    }

    private fun pruneOldSaveBackups() {
        val backups = backupsDir.listFiles { file ->
            file.isFile && file.name.startsWith(SAVE_BACKUP_PREFIX)
        }?.sortedWith(
            compareByDescending<File> { it.lastModified() }.thenByDescending { it.name },
        ) ?: return

        if (backups.size > MAX_RETAINED_SAVE_BACKUPS) {
            backups.drop(MAX_RETAINED_SAVE_BACKUPS).forEach { old ->
                runCatching { old.delete() }
            }
        }
    }

    companion object {
        private const val SAVE_BACKUP_PREFIX = "offline_save.json.bak_"
        private const val MAX_RETAINED_SAVE_BACKUPS = 5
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

    private fun resolveDisplayName(uri: Uri): String? {
        val ctx = appContext ?: return uri.lastPathSegment
        return try {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (_: Exception) {
            uri.lastPathSegment
        }
    }
}
