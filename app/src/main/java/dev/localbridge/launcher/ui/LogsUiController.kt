package dev.localbridge.launcher.ui

import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.widget.HorizontalScrollView
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.localbridge.launcher.R
import dev.localbridge.launcher.bundle.ZipBundleManager
import dev.localbridge.launcher.data.CrashLogRecorder
import dev.localbridge.launcher.data.ExportDiagnostics
import dev.localbridge.launcher.data.LauncherPrefs
import dev.localbridge.launcher.data.LogExporter
import dev.localbridge.launcher.game.GameBundleManager
import dev.localbridge.launcher.net.PortProbe
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.ExecutorService

/**
 * Owns the Recent Server Logs viewer dialog (with PIN redaction on copy)
 * and the sanitized ZIP log export/share flow.
 */
internal class LogsUiController(
    private val activity: AppCompatActivity,
    private val prefs: LauncherPrefs,
    private val bundleManager: ZipBundleManager,
    private val gameBundleManager: GameBundleManager,
    private val ioExecutor: ExecutorService,
    private val mainHandler: Handler,
    private val isBusy: () -> Boolean,
    private val setBusy: (Boolean) -> Unit,
    private val showBanner: (String?, MainActivity.BannerStatus) -> Unit,
    private val copyToClipboard: (label: String, value: String) -> Unit,
) {
    fun showRecentLogsDialog() {
        ioExecutor.execute {
            val dbgLog = File(bundleManager.userDataDir, "dbg.log")
            val svcLog = File(bundleManager.userDataDir, "launcher_service.log")
            val content = buildString {
                if (svcLog.isFile) {
                    append("=== launcher_service.log ===\n")
                    append(tailLines(svcLog, 30))
                    append("\n\n")
                }
                append("=== dbg.log (last 120 lines) ===\n")
                if (dbgLog.isFile) {
                    append(tailLines(dbgLog, 120))
                } else {
                    append("(dbg.log not created yet)")
                }
            }
            mainHandler.post {
                if (activity.isFinishing || activity.isDestroyed) return@post
                val tv = TextView(activity).apply {
                    text = content
                    textSize = 11.5f
                    typeface = Typeface.MONOSPACE
                    setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
                    setPadding(28, 24, 28, 24)
                    setTextIsSelectable(true)
                }
                val hScroll = HorizontalScrollView(activity).apply {
                    isHorizontalScrollBarEnabled = true
                    addView(tv)
                }
                val vScroll = ScrollView(activity).apply {
                    setBackgroundColor(ContextCompat.getColor(activity, R.color.bg_surface_alt))
                    addView(hScroll)
                }
                MaterialAlertDialogBuilder(activity)
                    .setTitle(R.string.dialog_logs_title)
                    .setView(vScroll)
                    .setNeutralButton(R.string.dialog_copy_log) { _, _ ->
                        val pin = prefs.getOrCreateAdminPin()
                        val sanitized = LogExporter.sanitizeLogText(
                            content,
                            listOfNotNull(pin.takeIf { it.isNotBlank() }),
                        )
                        copyToClipboard("Server Logs", sanitized)
                    }
                    .setPositiveButton(R.string.dialog_close, null)
                    .show()
            }
        }
    }

    fun exportAndShareLogs() {
        if (isBusy()) return
        setBusy(true)
        showBanner("Preparing sanitized log archive…", MainActivity.BannerStatus.INFO)
        ioExecutor.execute {
            try {
                val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    activity.packageManager.getPackageInfo(
                        activity.packageName,
                        PackageManager.PackageInfoFlags.of(0),
                    )
                } else {
                    @Suppress("DEPRECATION")
                    activity.packageManager.getPackageInfo(activity.packageName, 0)
                }
                val diagnostics = ExportDiagnostics(
                    versionName = pkgInfo.versionName ?: "unknown",
                    versionCode = PackageInfoCompat.getLongVersionCode(pkgInfo),
                    androidSdkInt = Build.VERSION.SDK_INT,
                    selectedRegionLabel = gameBundleManager.activeRegion.label,
                    portsStatus = PortProbe.checkAll(),
                    adminPort = PortProbe.ADMIN_PORT,
                    cdnPort = PortProbe.CDN_PORT,
                    serverCodeExists = File(bundleManager.activeDir, "offline_server.py").isFile,
                )
                val extraSecrets = listOfNotNull(prefs.readAdminPinFromFileOnly())
                val exitReasons = runCatching { CrashLogRecorder.getRecentExitReasons(activity) }.getOrDefault("")
                val shizukuCrashLogcat = runCatching { gameBundleManager.readRecentCrashLogcatBestEffort() }.getOrDefault("")
                val zipFile = LogExporter.exportLogsZip(
                    userDataDir = bundleManager.userDataDir,
                    cacheDir = activity.cacheDir,
                    diagnostics = diagnostics,
                    extraSecrets = extraSecrets,
                    recentExitReasons = exitReasons,
                    shizukuCrashLogcat = shizukuCrashLogcat,
                )
                val uri = FileProvider.getUriForFile(
                    activity,
                    "${activity.packageName}.fileprovider",
                    zipFile,
                )
                mainHandler.post {
                    setBusy(false)
                    if (activity.isFinishing || activity.isDestroyed) return@post
                    showBanner(
                        "Sanitized logs ready: ${zipFile.name}",
                        MainActivity.BannerStatus.SUCCESS,
                    )
                    val shareIntent = Intent(Intent.ACTION_SEND).apply {
                        type = "application/zip"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        putExtra(Intent.EXTRA_SUBJECT, zipFile.name)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    activity.startActivity(
                        Intent.createChooser(
                            shareIntent,
                            activity.getString(R.string.export_logs_chooser_title),
                        ),
                    )
                }
            } catch (t: Throwable) {
                mainHandler.post {
                    setBusy(false)
                    if (activity.isFinishing || activity.isDestroyed) return@post
                    showBanner(
                        "Export logs failed: ${t.message}",
                        MainActivity.BannerStatus.ERROR,
                    )
                }
            }
        }
    }

    private fun tailLines(file: File, maxLines: Int): String {
        if (maxLines <= 0) return ""
        return try {
            RandomAccessFile(file, "r").use { raf ->
                val length = raf.length()
                if (length <= 0L) return ""
                val startPos = maxOf(0L, length - 64L * 1024L)
                val toRead = (length - startPos).toInt()
                val bytes = ByteArray(toRead)
                raf.seek(startPos)
                raf.readFully(bytes)
                val raw = bytes.toString(Charsets.UTF_8)
                val aligned = if (startPos > 0L) {
                    raw.substringAfter('\n', missingDelimiterValue = raw)
                } else {
                    raw
                }
                aligned.lines().takeLast(maxLines).joinToString("\n")
            }
        } catch (e: Exception) {
            "Failed to read ${file.name}: ${e.message}"
        }
    }
}
