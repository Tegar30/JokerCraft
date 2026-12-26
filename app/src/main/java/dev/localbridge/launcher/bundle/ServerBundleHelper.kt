package dev.localbridge.launcher.bundle

import dev.localbridge.launcher.data.BundleMetadata
import dev.localbridge.launcher.util.FileOps
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.ZipInputStream

internal data class ExtractedZipResult(
    val extractedEntries: Set<String>,
    val sha256: String,
)

/**
 * Shared ZIP extraction, Zip Slip defense, bundle completeness validation,
 * constants.py version parsing, and atomic staging-to-active directory swap
 * used by both [BundledServerExtractor] and [ZipBundleManager].
 */
internal object ServerBundleHelper {
    private val PROTECTED_PREFIXES = listOf("user_data/", "mgrp_cache/")
    private val PROTECTED_NAMES = setOf(
        "user_data",
        "mgrp_cache",
        "offline_save.json",
        "profile_state.json",
        "fresh_profile_state.json",
        "admin_pin.json",
    )
    private val APP_VERSION_RE = Regex("""APP_VERSION\s*=\s*["']([^"']+)["']""")
    private const val ZIP_BUFFER_BYTES = 16 * 1024

    fun isProtectedPath(normPath: String): Boolean {
        val lower = normPath.lowercase(Locale.ROOT)
        if (lower in PROTECTED_NAMES) return true
        return PROTECTED_PREFIXES.any { lower.startsWith(it) }
    }

    fun validateSafeZipEntryName(rawName: String): String {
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

    fun extractZipToStaging(rawStream: InputStream, stagingDir: File): ExtractedZipResult {
        val md = MessageDigest.getInstance("SHA-256")
        val extractedEntries = mutableSetOf<String>()

        rawStream.use { raw ->
            DigestInputStream(BufferedInputStream(raw), md).use { digestIn ->
                ZipInputStream(digestIn).use { zis ->
                    val buffer = ByteArray(ZIP_BUFFER_BYTES)
                    val canonicalStaging = stagingDir.canonicalPath
                    while (true) {
                        val entry = zis.nextEntry ?: break
                        val normName = validateSafeZipEntryName(entry.name)
                        if (isProtectedPath(normName)) {
                            // Never overwrite user data, saves, PIN, or MGRP cache from a bundle.
                            zis.closeEntry()
                            continue
                        }
                        val target = File(stagingDir, normName)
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
                    // Drain trailing bytes so SHA-256 covers the entire archive stream.
                    while (digestIn.read(buffer) > 0) {
                        // consume
                    }
                }
            }
        }

        val shaHex = md.digest().joinToString("") { "%02x".format(it) }
        return ExtractedZipResult(extractedEntries = extractedEntries, sha256 = shaHex)
    }

    fun isValidCompleteBundleDir(dir: File): Boolean {
        val tablesDir = File(dir, "decoded_tables")
        return File(dir, "offline_server.py").isFile &&
            File(dir, "static").isDirectory &&
            tablesDir.isDirectory &&
            (tablesDir.listFiles()?.isNotEmpty() == true)
    }

    fun parseAppVersionFromConstants(dir: File): String {
        val constantsFile = File(dir, "constants.py")
        if (!constantsFile.isFile) return ""
        return try {
            val text = constantsFile.readText(Charsets.UTF_8)
            APP_VERSION_RE.find(text)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        } catch (_: Exception) {
            ""
        }
    }

    fun swapStagingIntoActiveAtomic(
        stagingDir: File,
        activeDir: File,
        previousDir: File,
        metadataStore: BundleMetadataStore,
        currentMeta: BundleMetadata?,
        clearPartialActiveAndPrevMetaOnFailure: Boolean = false,
    ): Boolean {
        val hadActive = activeDir.exists()
        if (hadActive) {
            metadataStore.savePreviousBundleMetadata(currentMeta)
            if (previousDir.exists()) {
                previousDir.deleteRecursively()
            }
            FileOps.moveDirectoryAtomically(activeDir, previousDir)
        }

        val moved = FileOps.moveDirectoryAtomically(stagingDir, activeDir)
        if (!moved) {
            stagingDir.deleteRecursively()
            if (clearPartialActiveAndPrevMetaOnFailure && activeDir.exists()) {
                activeDir.deleteRecursively()
            }
            if (hadActive && previousDir.exists() && !activeDir.exists()) {
                FileOps.moveDirectoryAtomically(previousDir, activeDir)
                if (clearPartialActiveAndPrevMetaOnFailure) {
                    metadataStore.savePreviousBundleMetadata(null)
                }
            }
            throw IllegalStateException("Failed to move staged server bundle into active directory.")
        }
        return hadActive
    }
}
