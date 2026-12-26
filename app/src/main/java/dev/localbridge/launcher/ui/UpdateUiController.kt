package dev.localbridge.launcher.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.provider.Settings
import android.view.View
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.localbridge.launcher.R
import dev.localbridge.launcher.bundle.ZipBundleManager
import dev.localbridge.launcher.data.LauncherPrefs
import dev.localbridge.launcher.net.PortsStatus
import dev.localbridge.launcher.service.ServerLifecycle
import dev.localbridge.launcher.update.DownloadOutcome
import dev.localbridge.launcher.update.UpdateCheckResult
import dev.localbridge.launcher.update.UpdateManager
import dev.localbridge.launcher.update.UpdatePlan
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Owns the launcher's OTA update check, update dialog, progress download dialog,
 * SHA-256 failure reporting, server pack apply/restart handoff, and APK installer launch.
 */
internal class UpdateUiController(
    private val activity: AppCompatActivity,
    private val prefs: LauncherPrefs,
    private val bundleManager: ZipBundleManager,
    private val updateManager: UpdateManager,
    private val serverLifecycle: ServerLifecycle,
    private val mainHandler: Handler,
    private val isBusy: () -> Boolean,
    private val setBusy: (Boolean) -> Unit,
    private val showBanner: (String?, MainActivity.BannerStatus) -> Unit,
    private val resolveVersionCode: () -> Long,
    private val resolveVersionName: () -> String,
    private val onUpdateBadgeChanged: (visible: Boolean, subtitle: String?) -> Unit,
    private val onServerUpdateInstalled: () -> Unit,
    private val onServerUpdateFinished: (ok: Boolean, portsStatus: PortsStatus, message: String) -> Unit,
) {
    private val updateExecutor = Executors.newSingleThreadExecutor()
    private var activeDownloadCancel: AtomicBoolean? = null
    private var pendingApkInstallFile: File? = null
    private var isUpdateCheckInFlight = false

    fun onResume() {
        pendingApkInstallFile?.let { apkFile ->
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
                activity.packageManager.canRequestPackageInstalls()
            ) {
                pendingApkInstallFile = null
                if (apkFile.isFile) {
                    launchApkInstaller(apkFile)
                }
            }
        }
    }

    fun onDestroy() {
        activeDownloadCancel?.set(true)
        updateExecutor.shutdownNow()
    }

    fun checkForUpdatesAsync(manual: Boolean) {
        if (isUpdateCheckInFlight) return
        if (manual && isBusy()) return
        isUpdateCheckInFlight = true
        if (manual) {
            setBusy(true)
            showBanner("Checking for updates…", MainActivity.BannerStatus.INFO)
        }
        val apkVerCode = resolveVersionCode()
        val apkVerName = resolveVersionName()
        val meta = prefs.getBundleMetadata()
        val serverVer = meta?.appVersion.orEmpty()
        val fullVer = meta?.fullVersion.orEmpty()
        val hasValidBundle = bundleManager.isActiveBundleValid()

        try {
            updateExecutor.execute {
                val result = try {
                    updateManager.checkForUpdates(
                        manual = manual,
                        currentApkVersionCode = apkVerCode,
                        currentApkVersionName = apkVerName,
                        currentServerVersion = serverVer,
                        currentFullVersion = fullVer,
                        hasValidActiveBundle = hasValidBundle,
                    )
                } catch (t: Throwable) {
                    if (manual) {
                        UpdateCheckResult.Error("Update check failed: ${t.message}")
                    } else {
                        UpdateCheckResult.SkippedOffline
                    }
                }
                mainHandler.post {
                    isUpdateCheckInFlight = false
                    if (manual) setBusy(false)
                    if (activity.isFinishing || activity.isDestroyed) return@post
                    handleUpdateCheckResult(result, manual)
                }
            }
        } catch (t: Throwable) {
            isUpdateCheckInFlight = false
            if (manual) {
                setBusy(false)
                showBanner(
                    "Unable to start update check: ${t.message}",
                    MainActivity.BannerStatus.ERROR,
                )
            }
        }
    }

    private fun handleUpdateCheckResult(result: UpdateCheckResult, manual: Boolean) {
        when (result) {
            UpdateCheckResult.SkippedCooldown,
            UpdateCheckResult.SkippedOffline -> Unit
            UpdateCheckResult.Offline -> {
                showBanner(
                    "No internet connection or Airplane Mode is active. Check skipped.",
                    MainActivity.BannerStatus.INFO,
                )
            }
            is UpdateCheckResult.UpToDate -> {
                val srvLabel = if (result.currentServerVersion.isNotBlank()) {
                    "server v${result.currentServerVersion}"
                } else {
                    "server ready"
                }
                onUpdateBadgeChanged(false, "Up to date (v${result.currentApkVersionName})")
                if (manual) {
                    showBanner(
                        "You are up to date (APK v${result.currentApkVersionName}, $srvLabel).",
                        MainActivity.BannerStatus.SUCCESS,
                    )
                }
            }
            is UpdateCheckResult.Error -> {
                if (manual) {
                    showBanner(result.message, MainActivity.BannerStatus.ERROR)
                }
            }
            is UpdateCheckResult.UpdateAvailable -> {
                val plan = result.plan
                onUpdateBadgeChanged(true, buildUpdateSummaryLine(plan))
                if (manual) {
                    showBanner(null, MainActivity.BannerStatus.INFO)
                }
                if (!isBusy()) {
                    showUpdateAvailableDialog(plan)
                }
            }
        }
    }

    private fun buildUpdateSummaryLine(plan: UpdatePlan): String {
        return when {
            plan.hasApkUpdate && plan.manifest.apk != null ->
                "Available: v${plan.manifest.apk.versionName}"
            plan.hasServerUpdate && plan.manifest.appVersion.isNotBlank() ->
                "Available: Server v${plan.manifest.appVersion}"
            else -> activity.getString(R.string.tools_sub_updates)
        }
    }

    private fun showUpdateAvailableDialog(plan: UpdatePlan) {
        if (activity.isFinishing || activity.isDestroyed) return
        val details = buildString {
            if (plan.hasApkUpdate && plan.manifest.apk != null) {
                val apk = plan.manifest.apk
                append("Launcher APK: v${plan.currentApkVersionName} → v${apk.versionName}")
                if (apk.sizeBytes > 0L) {
                    append(" (${formatMb(apk.sizeBytes)})")
                }
                append("\n")
                val serverNote = if (plan.hasServerUpdate && plan.manifest.appVersion.isNotBlank()) {
                    activity.getString(R.string.update_apk_includes_server_ver_note, plan.manifest.appVersion)
                } else {
                    activity.getString(R.string.update_apk_includes_server_note)
                }
                append(serverNote)
                append("\n")
            } else if (plan.hasServerUpdate && plan.serverChannel != null) {
                val ch = plan.serverChannel
                val currentSrv = plan.currentServerVersion.ifBlank { "none" }
                val channelLabel = if (plan.serverChannelName == "code_only") "patch" else "full"
                append("Server Pack: v$currentSrv → v${plan.manifest.appVersion} ($channelLabel")
                if (ch.sizeBytes > 0L) {
                    append(", ${formatMb(ch.sizeBytes)}")
                }
                append(")\n")
            }
            val changelog = plan.manifest.apk?.changelog?.trim().orEmpty()
            if (changelog.isNotEmpty()) {
                append("\nChangelog:\n")
                append(changelog)
            }
        }.trim()

        val msgView = TextView(activity).apply {
            text = details
            textSize = 13.5f
            setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
            setPadding(48, 24, 48, 12)
        }
        val scroll = ScrollView(activity).apply { addView(msgView) }

        val builder = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.update_dialog_title)
            .setView(scroll)
            .setNegativeButton(R.string.update_btn_later, null)

        when {
            plan.hasApkUpdate -> {
                builder.setPositiveButton(R.string.update_btn_update) { _, _ ->
                    startApkUpdateDownload(plan)
                }
            }
            plan.hasServerUpdate -> {
                builder.setPositiveButton(R.string.update_btn_update) { _, _ ->
                    startServerUpdateDownload(plan)
                }
            }
        }
        builder.show()
    }

    private fun startServerUpdateDownload(plan: UpdatePlan) {
        val channel = plan.serverChannel ?: return
        val url = plan.serverDownloadUrl ?: return
        downloadUpdateWithProgress(
            url = url,
            fileName = channel.filename,
            expectedSha256 = channel.sha256,
            fileType = "server",
            titleLabel = "Downloading server v${plan.manifest.appVersion}",
        ) { verifiedFile ->
            if (activity.isFinishing || activity.isDestroyed) return@downloadUpdateWithProgress
            setBusy(true)
            showBanner(
                "Applying server update v${plan.manifest.appVersion}…",
                MainActivity.BannerStatus.INFO,
            )
            serverLifecycle.importZipFileAndRestart(
                zipFile = verifiedFile,
                displayName = channel.filename,
                onPackageInstalled = {
                    onServerUpdateInstalled()
                    showBanner(
                        "Server update installed. Restarting server…",
                        MainActivity.BannerStatus.INFO,
                    )
                },
                onResult = { res ->
                    updateManager.cleanupTempFiles()
                    if (res.ok) {
                        onUpdateBadgeChanged(false, "Up to date (server v${plan.manifest.appVersion})")
                    }
                    onServerUpdateFinished(res.ok, res.portsStatus, res.message)
                },
            )
        }
    }

    private fun startApkUpdateDownload(plan: UpdatePlan) {
        val apk = plan.manifest.apk ?: return
        val fileName = apk.downloadUrl.substringBefore('?').substringAfterLast('/').ifBlank {
            "Jokercraft-Launcher-v${apk.versionName}.apk"
        }
        downloadUpdateWithProgress(
            url = apk.downloadUrl,
            fileName = fileName,
            expectedSha256 = apk.sha256,
            fileType = "apk",
            titleLabel = "Downloading APK v${apk.versionName}",
        ) { verifiedApk ->
            if (activity.isFinishing || activity.isDestroyed) return@downloadUpdateWithProgress
            showBanner("APK verified. Opening installer…", MainActivity.BannerStatus.SUCCESS)
            handleApkInstall(verifiedApk)
        }
    }

    private fun downloadUpdateWithProgress(
        url: String,
        fileName: String,
        expectedSha256: String,
        fileType: String,
        titleLabel: String,
        onVerified: (File) -> Unit,
    ) {
        if (isBusy() || activity.isFinishing || activity.isDestroyed) return
        val cancelToken = AtomicBoolean(false)
        activeDownloadCancel = cancelToken
        setBusy(true)

        val density = activity.resources.displayMetrics.density
        val padH = (24 * density).toInt()
        val padV = (16 * density).toInt()

        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, padV, padH, padV / 2)
        }
        val tvFile = TextView(activity).apply {
            text = fileName
            textSize = 13f
            setTextColor(ContextCompat.getColor(activity, R.color.text_secondary))
        }
        val progressBar = ProgressBar(
            activity,
            null,
            android.R.attr.progressBarStyleHorizontal,
        ).apply {
            isIndeterminate = true
            max = 100
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = (12 * density).toInt()
            }
        }
        val tvProgress = TextView(activity).apply {
            text = "Connecting…"
            textSize = 12f
            setTextColor(ContextCompat.getColor(activity, R.color.text_muted))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = (8 * density).toInt()
            }
        }
        container.addView(tvFile)
        container.addView(progressBar)
        container.addView(tvProgress)

        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(titleLabel)
            .setView(container)
            .setCancelable(false)
            .setNegativeButton(R.string.dialog_cancel) { _, _ ->
                cancelToken.set(true)
            }
            .create()
        dialog.show()

        var lastUiUpdateMs = 0L
        var lastPct = -1

        updateExecutor.execute {
            val outcome = updateManager.downloadAndVerify(
                url = url,
                targetFileName = fileName,
                expectedSha256 = expectedSha256,
                cancelToken = cancelToken,
                fileType = fileType,
            ) { bytesRead, totalBytes ->
                val now = System.currentTimeMillis()
                val pct = if (totalBytes > 0L) {
                    ((bytesRead * 100L) / totalBytes).toInt().coerceIn(0, 100)
                } else {
                    -1
                }
                if (now - lastUiUpdateMs < 100L && pct == lastPct) return@downloadAndVerify
                lastUiUpdateMs = now
                lastPct = pct
                mainHandler.post {
                    if (activity.isFinishing || activity.isDestroyed) return@post
                    if (totalBytes > 0L) {
                        progressBar.isIndeterminate = false
                        progressBar.progress = pct
                        tvProgress.text = "$pct% · ${formatMb(bytesRead)} / ${formatMb(totalBytes)}"
                    } else {
                        progressBar.isIndeterminate = true
                        tvProgress.text = formatMb(bytesRead)
                    }
                }
            }

            mainHandler.post {
                activeDownloadCancel = null
                setBusy(false)
                if (!activity.isFinishing && !activity.isDestroyed && dialog.isShowing) {
                    dialog.dismiss()
                }
                if (activity.isFinishing || activity.isDestroyed) return@post
                when (outcome) {
                    is DownloadOutcome.Success -> onVerified(outcome.file)
                    is DownloadOutcome.ChecksumMismatch -> {
                        showBanner(
                            "Security check failed: SHA-256 mismatch. Temporary file deleted and update aborted.",
                            MainActivity.BannerStatus.ERROR,
                        )
                    }
                    DownloadOutcome.Cancelled -> {
                        showBanner("Update download cancelled.", MainActivity.BannerStatus.INFO)
                    }
                    is DownloadOutcome.Error -> {
                        showBanner(outcome.message, MainActivity.BannerStatus.ERROR)
                    }
                }
            }
        }
    }

    private fun handleApkInstall(apkFile: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !activity.packageManager.canRequestPackageInstalls()
        ) {
            pendingApkInstallFile = apkFile
            MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.update_install_perm_title)
                .setMessage(R.string.update_install_perm_msg)
                .setNegativeButton(R.string.dialog_cancel, null)
                .setPositiveButton(R.string.update_install_perm_open) { _, _ ->
                    try {
                        val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                            data = Uri.parse("package:${activity.packageName}")
                        }
                        activity.startActivity(intent)
                    } catch (t: Throwable) {
                        showBanner(
                            "Cannot open install settings: ${t.message}",
                            MainActivity.BannerStatus.ERROR,
                        )
                    }
                }
                .show()
            return
        }
        launchApkInstaller(apkFile)
    }

    private fun launchApkInstaller(apkFile: File) {
        try {
            val uri = FileProvider.getUriForFile(
                activity,
                "${activity.packageName}.fileprovider",
                apkFile,
            )
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(installIntent)
        } catch (_: ActivityNotFoundException) {
            showBanner(
                "No Android package installer found on this device.",
                MainActivity.BannerStatus.ERROR,
            )
        } catch (t: Throwable) {
            showBanner(
                "Failed to launch APK installer: ${t.message}",
                MainActivity.BannerStatus.ERROR,
            )
        }
    }

    private fun formatMb(bytes: Long): String =
        String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))
}
