package dev.localbridge.launcher.bundle

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import dev.localbridge.launcher.data.BundleMetadata
import dev.localbridge.launcher.data.LauncherPrefs
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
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

class ZipBundleManager(
    private val context: Context,
    private val prefs: LauncherPrefs,
) {
    private val serverCodeRoot = File(context.filesDir, "server_code")
    val activeDir = File(serverCodeRoot, "active")
    val previousDir = File(serverCodeRoot, "previous")
    private val stagingDir = File(serverCodeRoot, "staging")
    val userDataDir = File(context.filesDir, "user_data")
    private val backupsDir = File(context.filesDir, "backups")

    fun ensureDirectories() {
        serverCodeRoot.mkdirs()
        userDataDir.mkdirs()
        backupsDir.mkdirs()
    }

    fun isActiveBundleValid(): Boolean {
        return File(activeDir, "offline_server.py").isFile &&
            File(activeDir, "static").isDirectory &&
            File(activeDir, "decoded_tables").isDirectory
    }

    fun hasPreviousBundle(): Boolean {
        return File(previousDir, "offline_server.py").isFile
    }

    fun importZipFromUri(uri: Uri): ImportResult {
        ensureDirectories()
        val displayName = resolveDisplayName(uri) ?: "imported_bundle.zip"
        stagingDir.deleteRecursively()
        stagingDir.mkdirs()

        val md = MessageDigest.getInstance("SHA-256")
        val extractedEntries = mutableSetOf<String>()

        val rawStream = context.contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("Tidak dapat membuka file ZIP yang dipilih.")

        rawStream.use { raw ->
            DigestInputStream(BufferedInputStream(raw), md).use { digestIn ->
                ZipInputStream(digestIn).use { zis ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val entry = zis.nextEntry ?: break
                        val normName = validateSafeZipEntryName(entry.name)
                        val target = File(stagingDir, normName)
                        val canonicalStaging = stagingDir.canonicalPath
                        val canonicalTarget = target.canonicalPath
                        if (!canonicalTarget.startsWith(canonicalStaging + File.separator) &&
                            canonicalTarget != canonicalStaging
                        ) {
                            throw SecurityException("Path traversal (Zip Slip) terdeteksi: ${entry.name}")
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
            throw IllegalArgumentException("Arsip ZIP kosong.")
        }

        val hasOfflineServer = File(stagingDir, "offline_server.py").isFile
        val hasStatic = File(stagingDir, "static").isDirectory
        val hasDecodedTables = File(stagingDir, "decoded_tables").isDirectory

        if (!hasOfflineServer || !hasStatic) {
            stagingDir.deleteRecursively()
            throw IllegalArgumentException(
                "Struktur ZIP tidak valid: offline_server.py dan folder static/ wajib ada."
            )
        }

        val bundleType: String
        if (hasDecodedTables) {
            bundleType = "full"
        } else {
            if (!isActiveBundleValid()) {
                stagingDir.deleteRecursively()
                throw IllegalStateException(
                    "Paket code_only membutuhkan paket full dasar (decoded_tables/) terpasang terlebih dahulu."
                )
            }
            bundleType = "code_only"
            copyNonCodeAssetsFromActiveToStaging()
        }

        val backupCreated = backupSaveIfPresent()

        val hadPrevious = activeDir.exists()
        if (previousDir.exists()) {
            previousDir.deleteRecursively()
        }
        if (activeDir.exists() && !activeDir.renameTo(previousDir)) {
            activeDir.copyRecursively(previousDir, overwrite = true)
            activeDir.deleteRecursively()
        }
        if (!stagingDir.renameTo(activeDir)) {
            stagingDir.copyRecursively(activeDir, overwrite = true)
            stagingDir.deleteRecursively()
        }

        val shaHex = md.digest().joinToString("") { "%02x".format(it) }
        val meta = BundleMetadata(
            bundleType = bundleType,
            fileName = displayName,
            sha256 = shaHex,
            installedAtEpochMs = System.currentTimeMillis(),
        )
        prefs.saveBundleMetadata(meta)
        return ImportResult(meta, backupCreated, hadPrevious)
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
        return restored
    }

    private fun copyNonCodeAssetsFromActiveToStaging() {
        val activeTables = File(activeDir, "decoded_tables")
        val targetTables = File(stagingDir, "decoded_tables")
        if (activeTables.isDirectory) {
            activeTables.copyRecursively(targetTables, overwrite = false)
        }
        activeDir.listFiles()?.forEach { child ->
            if (child.isFile && (child.name.endsWith(".json") || child.name.endsWith(".bin"))) {
                val dst = File(stagingDir, child.name)
                if (!dst.exists()) {
                    child.copyTo(dst, overwrite = false)
                }
            }
        }
    }

    private fun backupSaveIfPresent(): Boolean {
        val saveFile = File(userDataDir, "offline_save.json")
        if (!saveFile.isFile) return false
        backupsDir.mkdirs()
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val backupFile = File(backupsDir, "offline_save.json.bak_$stamp")
        saveFile.copyTo(backupFile, overwrite = true)
        return true
    }

    private fun validateSafeZipEntryName(rawName: String): String {
        val norm = rawName.replace('\\', '/').trimStart()
        if (norm.isEmpty() || norm.startsWith("/") || norm.contains(":")) {
            throw SecurityException("Nama entry ZIP absolut/tidak valid: $rawName")
        }
        val segments = norm.split('/').filter { it.isNotEmpty() }
        if (segments.any { it == ".." || it == "." }) {
            throw SecurityException("Segmen path terlarang di ZIP: $rawName")
        }
        return segments.joinToString("/")
    }

    private fun resolveDisplayName(uri: Uri): String? {
        return try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (_: Exception) {
            uri.lastPathSegment
        }
    }
}
