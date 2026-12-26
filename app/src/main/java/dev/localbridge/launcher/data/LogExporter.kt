package dev.localbridge.launcher.data

import dev.localbridge.launcher.game.GameRegion
import dev.localbridge.launcher.game.MgrpMetaSyncer
import dev.localbridge.launcher.net.PortsStatus
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

data class ExportDiagnostics(
    val versionName: String,
    val versionCode: Long,
    val androidSdkInt: Int,
    val selectedRegionLabel: String,
    val portsStatus: PortsStatus,
    val adminPort: Int,
    val cdnPort: Int,
    val serverCodeExists: Boolean,
)

object LogExporter {
    const val LAST_RESOURCE_CHECK_REL_PATH = "logs/last_resource_check.txt"
    private const val EXPORTS_DIR_NAME = "exports"
    private const val EXPORT_PREFIX = "acecraft_offline_logs_"
    private const val EXPORT_SUFFIX = ".zip"
    private const val MAX_RETAINED_ZIPS = 3
    private const val MAX_RESOURCE_CHECK_BYTES = 128 * 1024
    private const val REDACTED = "[REDACTED]"

    private val AUTHORIZATION_HEADER_REGEX = Regex(
        """(?im)^(\s*Authorization\s*:\s*)(.+)$""",
    )
    private val BEARER_TOKEN_REGEX = Regex(
        """(?i)\bBearer\s+[A-Za-z0-9._~+/=-]+""",
    )
    private val COOKIE_HEADER_REGEX = Regex(
        """(?im)^(\s*(?:Set-)?Cookie\s*:\s*)(.+)$""",
    )
    private val INLINE_COOKIE_REGEX = Regex(
        """(?i)\b((?:Set-)?Cookie)(\s*[:=]\s*)[^\r\n]+""",
    )
    private val KV_SECRET_REGEX = Regex(
        """(?i)\b(did|token|open_id|sSessionKey|session_key|admin_sid|ACE_ADMIN_PIN|Cookie|Set-Cookie|Authorization|initAccountID|initAccountToken)\b(\s*[:=]\s*)(?:"([^"\r\n]*)"|'([^'\r\n]*)'|([^\s,;\]\}"'\r\n]+))""",
    )
    private val JSON_SECRET_REGEX = Regex(
        """(?i)"(did|token|open_id|sSessionKey|session_key|admin_sid|ACE_ADMIN_PIN|cookie|set-cookie|authorization|initAccountID|initAccountToken|pin)"(\s*:\s*)"([^"\r\n]*)"""",
    )
    private val PIN_VALUE_REGEX = Regex(
        """(?i)(\b(?:admin[_\s-]*)?pin\b(?:\s*(?:is|:|=)\s*))(?:"(\d{4,8})"|'(\d{4,8})'|(\d{4,8}))""",
    )
    private val ADMIN_SID_COOKIE_REGEX = Regex(
        """(?i)\b(admin_sid)=([^\s;,"'\r\n]+)""",
    )

    fun sanitizeLogText(raw: String, extraSecrets: Collection<String> = emptyList()): String {
        if (raw.isEmpty()) return ""
        var text = raw

        for (secret in extraSecrets) {
            val trimmed = secret.trim()
            if (trimmed.isNotEmpty()) {
                text = text.replace(trimmed, REDACTED)
            }
        }

        text = AUTHORIZATION_HEADER_REGEX.replace(text) { m -> "${m.groupValues[1]}$REDACTED" }
        text = BEARER_TOKEN_REGEX.replace(text) { "Bearer $REDACTED" }
        text = COOKIE_HEADER_REGEX.replace(text) { m -> "${m.groupValues[1]}$REDACTED" }
        text = JSON_SECRET_REGEX.replace(text) { m ->
            "\"${m.groupValues[1]}\"${m.groupValues[2]}\"$REDACTED\""
        }
        text = INLINE_COOKIE_REGEX.replace(text) { m ->
            "${m.groupValues[1]}${m.groupValues[2]}$REDACTED"
        }
        text = ADMIN_SID_COOKIE_REGEX.replace(text) { m -> "${m.groupValues[1]}=$REDACTED" }
        text = KV_SECRET_REGEX.replace(text) { m ->
            val key = m.groupValues[1]
            val sep = m.groupValues[2]
            when {
                m.groupValues[3].isNotEmpty() || m.value.contains("\"") -> "$key$sep\"$REDACTED\""
                m.groupValues[4].isNotEmpty() || m.value.contains("'") -> "$key$sep'$REDACTED'"
                else -> "$key$sep$REDACTED"
            }
        }
        text = PIN_VALUE_REGEX.replace(text) { m ->
            val prefix = m.groupValues[1]
            when {
                m.groupValues[2].isNotEmpty() -> "$prefix\"$REDACTED\""
                m.groupValues[3].isNotEmpty() -> "$prefix'$REDACTED'"
                else -> "$prefix$REDACTED"
            }
        }
        return text
    }

    fun exportLogsZip(
        userDataDir: File,
        cacheDir: File,
        diagnostics: ExportDiagnostics,
        extraSecrets: Collection<String> = emptyList(),
        nowEpochMs: Long = System.currentTimeMillis(),
        filesDir: File? = userDataDir.parentFile,
    ): File {
        val exportsDir = File(cacheDir, EXPORTS_DIR_NAME).apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date(nowEpochMs))
        val outZip = File(exportsDir, "$EXPORT_PREFIX$stamp$EXPORT_SUFFIX")
        val tmpZip = File(exportsDir, "$EXPORT_PREFIX$stamp.tmp")
        if (tmpZip.exists()) tmpZip.delete()

        try {
            ZipOutputStream(BufferedOutputStream(FileOutputStream(tmpZip))).use { zos ->
                val dbgLog = File(userDataDir, "dbg.log")
                if (dbgLog.isFile) {
                    writeZipEntry(
                        zos,
                        "dbg.log.sanitized.txt",
                        sanitizeLogText(dbgLog.readText(Charsets.UTF_8), extraSecrets),
                    )
                }

                val dbgLogRotated = File(userDataDir, "dbg.log.1")
                if (dbgLogRotated.isFile) {
                    writeZipEntry(
                        zos,
                        "dbg.log.1.sanitized.txt",
                        sanitizeLogText(dbgLogRotated.readText(Charsets.UTF_8), extraSecrets),
                    )
                }

                val lastErr = File(userDataDir, "last_start_error.txt")
                if (lastErr.isFile) {
                    writeZipEntry(
                        zos,
                        "last_start_error.txt",
                        sanitizeLogText(lastErr.readText(Charsets.UTF_8), extraSecrets),
                    )
                }

                val lastResourceCheck = filesDir?.let { File(it, LAST_RESOURCE_CHECK_REL_PATH) }
                if (lastResourceCheck != null && lastResourceCheck.isFile) {
                    val rawReport = lastResourceCheck.readText(Charsets.UTF_8)
                    val boundedReport = if (rawReport.length > MAX_RESOURCE_CHECK_BYTES) {
                        rawReport.take(MAX_RESOURCE_CHECK_BYTES) + "\n...[truncated]"
                    } else {
                        rawReport
                    }
                    writeZipEntry(
                        zos,
                        "last_resource_check.txt",
                        sanitizeLogText(boundedReport, extraSecrets),
                    )
                }

                writeZipEntry(
                    zos,
                    "launcher_diagnostics.txt",
                    buildDiagnosticsText(userDataDir, diagnostics),
                )
            }

            if (!tmpZip.renameTo(outZip)) {
                tmpZip.copyTo(outZip, overwrite = true)
                tmpZip.delete()
            }
        } catch (t: Throwable) {
            tmpZip.delete()
            throw t
        }

        pruneOldExports(exportsDir)
        return outZip
    }

    internal fun buildDiagnosticsText(userDataDir: File, diagnostics: ExportDiagnostics): String {
        val sb = StringBuilder()
        sb.appendLine("ACECRAFT Offline Launcher Diagnostics")
        sb.appendLine("versionName=${diagnostics.versionName}")
        sb.appendLine("versionCode=${diagnostics.versionCode}")
        sb.appendLine("androidApi=${diagnostics.androidSdkInt}")
        sb.appendLine("selectedRegion=${diagnostics.selectedRegionLabel}")
        sb.appendLine(
            "ports=3000:${diagnostics.portsStatus.login3000},4000:${diagnostics.portsStatus.game4000}," +
                "${diagnostics.adminPort}:${diagnostics.portsStatus.admin},${diagnostics.cdnPort}:${diagnostics.portsStatus.cdn}",
        )
        sb.appendLine("server_code_active_offline_server_py=${diagnostics.serverCodeExists}")

        for (region in GameRegion.entries) {
            val relPath = region.mgrpCacheRelativePath()
            val metaFile = File(userDataDir, relPath)
            if (metaFile.isFile) {
                val sha = runCatching { MgrpMetaSyncer.computeSha256(metaFile) }.getOrDefault("error")
                sb.appendLine("$relPath=exists size=${metaFile.length()} sha256=$sha")
            } else {
                sb.appendLine("$relPath=missing")
            }
        }
        return sb.toString()
    }

    private fun writeZipEntry(zos: ZipOutputStream, name: String, text: String) {
        zos.putNextEntry(ZipEntry(name))
        zos.write(text.toByteArray(Charsets.UTF_8))
        zos.closeEntry()
    }

    private fun pruneOldExports(exportsDir: File) {
        val zips = exportsDir.listFiles { file ->
            file.isFile && file.name.startsWith(EXPORT_PREFIX) && file.name.endsWith(EXPORT_SUFFIX)
        }?.sortedByDescending { it.name } ?: return

        if (zips.size > MAX_RETAINED_ZIPS) {
            zips.drop(MAX_RETAINED_ZIPS).forEach { old ->
                runCatching { old.delete() }
            }
        }
    }
}
