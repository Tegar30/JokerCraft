package dev.localbridge.launcher.ui

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.localbridge.launcher.R
import dev.localbridge.launcher.bundle.BundledExtractStatus
import dev.localbridge.launcher.bundle.BundledServerExtractor
import dev.localbridge.launcher.bundle.ZipBundleManager
import dev.localbridge.launcher.data.ExportDiagnostics
import dev.localbridge.launcher.data.LauncherPrefs
import dev.localbridge.launcher.data.LogExporter
import dev.localbridge.launcher.game.GameBundleActionResult
import dev.localbridge.launcher.game.GameBundleManager
import dev.localbridge.launcher.game.GameBundleSnapshot
import dev.localbridge.launcher.game.GameRegion
import dev.localbridge.launcher.game.GameResourceChecker
import dev.localbridge.launcher.game.LogicFileStatus
import dev.localbridge.launcher.game.ShizukuStatus
import dev.localbridge.launcher.game.TargetFileInfo
import dev.localbridge.launcher.net.PortProbe
import dev.localbridge.launcher.net.PortsStatus
import dev.localbridge.launcher.service.ServerForegroundService
import dev.localbridge.launcher.service.ServerLifecycle
import dev.localbridge.launcher.update.DownloadOutcome
import dev.localbridge.launcher.update.UpdateCheckResult
import dev.localbridge.launcher.update.UpdateManager
import dev.localbridge.launcher.update.UpdatePlan
import rikka.shizuku.Shizuku
import java.io.File
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : AppCompatActivity(), ResourceCheckBottomSheet.Host {
    private lateinit var prefs: LauncherPrefs
    private lateinit var bundleManager: ZipBundleManager
    private lateinit var bundledExtractor: BundledServerExtractor
    private lateinit var updateManager: UpdateManager
    private lateinit var gameBundleManager: GameBundleManager
    private lateinit var serverLifecycle: ServerLifecycle
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val updateExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var activeDownloadCancel: AtomicBoolean? = null
    private var pendingApkInstallFile: File? = null
    private var isUpdateCheckInFlight = false

    private lateinit var progressBusy: ProgressBar
    private lateinit var statusBanner: LinearLayout
    private lateinit var tvStatusBanner: TextView
    private lateinit var btnDismissBanner: ImageButton
    private lateinit var setupHeader: LinearLayout
    private lateinit var tvSetupTitle: TextView
    private lateinit var tvSetupBadge: TextView
    private lateinit var tvSetupToggle: TextView
    private lateinit var ivSetupChevron: ImageView
    private lateinit var setupContent: LinearLayout
    private lateinit var tvVersionBadge: TextView
    private lateinit var btnToggleTheme: ImageButton
    private lateinit var tvBundleInfo: TextView
    private lateinit var tvServerStatus: TextView
    private lateinit var dotTopStatus: View
    private lateinit var dotDeckState: View
    private lateinit var tvServerSubtitle: TextView
    private lateinit var tvStartHelper: TextView
    private lateinit var rowRunningSecondary: LinearLayout
    private lateinit var tvSetupSubtitle: TextView
    private lateinit var tvPortsStatus: TextView
    private lateinit var tvPin: TextView
    private lateinit var btnTogglePin: ImageButton
    private lateinit var btnCopyPin: MaterialButton
    private lateinit var btnStartServer: MaterialButton
    private lateinit var btnStopServer: MaterialButton
    private lateinit var btnOpenAdmin: MaterialButton
    private lateinit var btnImportZip: MaterialButton
    private lateinit var btnBatterySettings: LinearLayout
    private lateinit var btnViewLogs: LinearLayout
    private lateinit var btnCheckResources: LinearLayout
    private lateinit var btnCheckUpdates: LinearLayout
    private lateinit var tvUpdateRowSubtitle: TextView
    private lateinit var tvUpdateBadge: TextView
    private lateinit var btnExportLogs: LinearLayout
    private lateinit var tvShizukuStatus: TextView
    private lateinit var tvLogicStatus: TextView
    private lateinit var tvGameBackupInfo: TextView
    private lateinit var btnRequestShizuku: MaterialButton
    private lateinit var btnRegionAsia: MaterialButton
    private lateinit var btnRegionUs: MaterialButton
    private lateinit var tvRegionHint: TextView
    private lateinit var btnOpenGame: MaterialButton
    private lateinit var btnBackupLogic: MaterialButton
    private lateinit var btnPatchOffline: MaterialButton
    private lateinit var btnRestoreLogic: MaterialButton
    private lateinit var etManifestUrl: EditText
    private lateinit var btnSaveOtaSettings: MaterialButton
    private lateinit var otaHeader: LinearLayout
    private lateinit var otaContent: LinearLayout
    private lateinit var tvOtaBadge: TextView
    private lateinit var ivOtaChevron: ImageView

    private lateinit var pillPort3000: LinearLayout
    private lateinit var dotPort3000: View
    private lateinit var tvPort3000: TextView
    private lateinit var pillPort4000: LinearLayout
    private lateinit var dotPort4000: View
    private lateinit var tvPort4000: TextView
    private lateinit var pillPortAdmin: LinearLayout
    private lateinit var dotPortAdmin: View
    private lateinit var tvPortAdmin: TextView
    private lateinit var pillPortCdn: LinearLayout
    private lateinit var dotPortCdn: View
    private lateinit var tvPortCdn: TextView

    private var isPinVisible = false
    private var isBusy = false
    private var isSetupExpanded = true
    private var hasUserToggledSetup = false
    private var isOtaExpanded = false
    private var lastPortsStatus = PortsStatus(false, false, false, false)
    private var lastGameSnapshot: GameBundleSnapshot? = null

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { _ -> }

    private val legacyStoragePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { _ ->
        refreshGameBundleStatusAsync()
    }

    private val shizukuPermissionListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == SHIZUKU_PERM_REQUEST_CODE) {
                mainHandler.post {
                    showStatusBanner(
                        if (grantResult == PackageManager.PERMISSION_GRANTED) {
                            "File access permission granted."
                        } else {
                            "File access permission denied."
                        },
                        status = if (grantResult == PackageManager.PERMISSION_GRANTED) {
                            BannerStatus.SUCCESS
                        } else {
                            BannerStatus.ERROR
                        },
                    )
                    refreshGameBundleStatusAsync()
                }
            }
        }

    private val shizukuBinderReceivedListener = Shizuku.OnBinderReceivedListener {
        mainHandler.post { refreshGameBundleStatusAsync() }
    }

    private val shizukuBinderDeadListener = Shizuku.OnBinderDeadListener {
        mainHandler.post { refreshGameBundleStatusAsync() }
    }

    private val zipPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri != null) {
            handleZipImport(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        prefs = LauncherPrefs(this)
        AppCompatDelegate.setDefaultNightMode(prefs.getThemeMode())
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val mainRootLayout = findViewById<LinearLayout>(R.id.mainRootLayout)
        val rootScrollView = findViewById<ScrollView>(R.id.rootScrollView)
        val rootInitialLeft = mainRootLayout.paddingLeft
        val rootInitialTop = mainRootLayout.paddingTop
        val rootInitialRight = mainRootLayout.paddingRight
        val scrollInitialBottom = rootScrollView.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(mainRootLayout) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            view.setPadding(
                rootInitialLeft + bars.left,
                rootInitialTop + bars.top,
                rootInitialRight + bars.right,
                view.paddingBottom,
            )
            rootScrollView.setPadding(
                rootScrollView.paddingLeft,
                rootScrollView.paddingTop,
                rootScrollView.paddingRight,
                scrollInitialBottom + bars.bottom,
            )
            insets
        }
        ViewCompat.requestApplyInsets(mainRootLayout)

        bundleManager = ZipBundleManager(this, prefs)
        bundleManager.ensureDirectories()
        bundledExtractor = BundledServerExtractor(this, prefs)
        updateManager = UpdateManager(this, prefs)
        gameBundleManager = GameBundleManager(this)
        gameBundleManager.setRegion(prefs.getGameRegion())
        serverLifecycle = ServerLifecycle(
            context = this,
            bundleManager = bundleManager,
            gameBundleManager = gameBundleManager,
            prefs = prefs,
            ioExecutor = ioExecutor,
            mainHandler = mainHandler,
        )

        progressBusy = findViewById(R.id.progressBusy)
        statusBanner = findViewById(R.id.statusBanner)
        tvStatusBanner = findViewById(R.id.tvStatusBanner)
        btnDismissBanner = findViewById(R.id.btnDismissBanner)
        setupHeader = findViewById(R.id.setupHeader)
        tvSetupTitle = findViewById(R.id.tvSetupTitle)
        tvSetupBadge = findViewById(R.id.tvSetupBadge)
        tvSetupToggle = findViewById(R.id.tvSetupToggle)
        ivSetupChevron = findViewById(R.id.ivSetupChevron)
        setupContent = findViewById(R.id.setupContent)
        tvVersionBadge = findViewById(R.id.tvVersionBadge)
        btnToggleTheme = findViewById(R.id.btnToggleTheme)
        tvBundleInfo = findViewById(R.id.tvBundleInfo)
        tvServerStatus = findViewById(R.id.tvServerStatus)
        dotTopStatus = findViewById(R.id.dotTopStatus)
        dotDeckState = findViewById(R.id.dotDeckState)
        tvServerSubtitle = findViewById(R.id.tvServerSubtitle)
        tvStartHelper = findViewById(R.id.tvStartHelper)
        rowRunningSecondary = findViewById(R.id.rowRunningSecondary)
        tvSetupSubtitle = findViewById(R.id.tvSetupSubtitle)
        tvPortsStatus = findViewById(R.id.tvPortsStatus)
        tvPin = findViewById(R.id.tvPin)
        btnTogglePin = findViewById(R.id.btnTogglePin)
        btnCopyPin = findViewById(R.id.btnCopyPin)
        btnStartServer = findViewById(R.id.btnStartServer)
        btnStopServer = findViewById(R.id.btnStopServer)
        btnOpenAdmin = findViewById(R.id.btnOpenAdmin)
        btnImportZip = findViewById(R.id.btnImportZip)
        btnBatterySettings = findViewById(R.id.btnBatterySettings)
        btnViewLogs = findViewById(R.id.btnViewLogs)
        btnCheckResources = findViewById(R.id.btnCheckResources)
        btnCheckUpdates = findViewById(R.id.btnCheckUpdates)
        tvUpdateRowSubtitle = findViewById(R.id.tvUpdateRowSubtitle)
        tvUpdateBadge = findViewById(R.id.tvUpdateBadge)
        btnExportLogs = findViewById(R.id.btnExportLogs)
        tvShizukuStatus = findViewById(R.id.tvShizukuStatus)
        tvLogicStatus = findViewById(R.id.tvLogicStatus)
        tvGameBackupInfo = findViewById(R.id.tvGameBackupInfo)
        btnRequestShizuku = findViewById(R.id.btnRequestShizuku)
        btnRegionAsia = findViewById(R.id.btnRegionAsia)
        btnRegionUs = findViewById(R.id.btnRegionUs)
        tvRegionHint = findViewById(R.id.tvRegionHint)
        btnOpenGame = findViewById(R.id.btnOpenGame)
        btnBackupLogic = findViewById(R.id.btnBackupLogic)
        btnPatchOffline = findViewById(R.id.btnPatchOffline)
        btnRestoreLogic = findViewById(R.id.btnRestoreLogic)
        etManifestUrl = findViewById(R.id.etManifestUrl)
        btnSaveOtaSettings = findViewById(R.id.btnSaveOtaSettings)
        otaHeader = findViewById(R.id.otaHeader)
        otaContent = findViewById(R.id.otaContent)
        tvOtaBadge = findViewById(R.id.tvOtaBadge)
        ivOtaChevron = findViewById(R.id.ivOtaChevron)

        pillPort3000 = findViewById(R.id.pillPort3000)
        dotPort3000 = findViewById(R.id.dotPort3000)
        tvPort3000 = findViewById(R.id.tvPort3000)
        pillPort4000 = findViewById(R.id.pillPort4000)
        dotPort4000 = findViewById(R.id.dotPort4000)
        tvPort4000 = findViewById(R.id.tvPort4000)
        pillPortAdmin = findViewById(R.id.pillPortAdmin)
        dotPortAdmin = findViewById(R.id.dotPortAdmin)
        tvPortAdmin = findViewById(R.id.tvPortAdmin)
        pillPortCdn = findViewById(R.id.pillPortCdn)
        dotPortCdn = findViewById(R.id.dotPortCdn)
        tvPortCdn = findViewById(R.id.tvPortCdn)

        tvVersionBadge.text = resolveVersionLabel()
        updateThemeToggleIcon()
        prefs.getOrCreateAdminPin()
        renderPinDisplay()
        etManifestUrl.setText(prefs.getCustomManifestUrl())
        updateOtaBadge()
        refreshBundleLabel()
        applyPortsStatus(lastPortsStatus)

        btnToggleTheme.setOnClickListener {
            val isCurrentlyDark = isDarkModeActive()
            val nextMode = if (isCurrentlyDark) {
                AppCompatDelegate.MODE_NIGHT_NO
            } else {
                AppCompatDelegate.MODE_NIGHT_YES
            }
            prefs.setThemeMode(nextMode)
            AppCompatDelegate.setDefaultNightMode(nextMode)
        }
        btnDismissBanner.setOnClickListener {
            showStatusBanner(null)
        }
        setupHeader.setOnClickListener {
            hasUserToggledSetup = true
            setSetupExpanded(!isSetupExpanded)
        }
        btnTogglePin.setOnClickListener {
            isPinVisible = !isPinVisible
            renderPinDisplay()
        }
        btnCopyPin.setOnClickListener {
            copyToClipboard("Admin PIN", prefs.getOrCreateAdminPin())
        }
        btnStartServer.setOnClickListener {
            startServerWithCheck()
        }
        btnStopServer.setOnClickListener {
            stopServerWithCheck()
        }
        btnOpenAdmin.setOnClickListener {
            startActivity(Intent(this, AdminWebViewActivity::class.java))
        }
        btnImportZip.setOnClickListener {
            zipPickerLauncher.launch(arrayOf("application/zip", "application/x-zip-compressed", "*/*"))
        }
        btnBatterySettings.setOnClickListener {
            openBatteryUnrestrictedSettings()
        }
        btnViewLogs.setOnClickListener {
            showRecentLogsDialog()
        }
        btnCheckResources.setOnClickListener {
            if (!supportFragmentManager.isStateSaved &&
                supportFragmentManager.findFragmentByTag(ResourceCheckBottomSheet.TAG) == null
            ) {
                ResourceCheckBottomSheet.newInstance(gameBundleManager.activeRegion.id)
                    .show(supportFragmentManager, ResourceCheckBottomSheet.TAG)
            }
        }
        btnCheckUpdates.setOnClickListener {
            checkForUpdatesAsync(manual = true)
        }
        btnExportLogs.setOnClickListener {
            exportAndShareLogs()
        }
        btnSaveOtaSettings.setOnClickListener {
            saveOtaSettings()
        }
        otaHeader.setOnClickListener {
            isOtaExpanded = !isOtaExpanded
            otaContent.visibility = if (isOtaExpanded) View.VISIBLE else View.GONE
            ivOtaChevron.rotation = if (isOtaExpanded) 180f else 0f
        }
        btnRequestShizuku.setOnClickListener {
            requestGameAccessPermission()
        }
        btnRegionAsia.setOnClickListener {
            selectRegion(GameRegion.ASIA)
        }
        btnRegionUs.setOnClickListener {
            selectRegion(GameRegion.US)
        }
        btnOpenGame.setOnClickListener {
            openGameForActiveRegion()
        }
        updateRegionSelection()
        btnBackupLogic.setOnClickListener {
            confirmAndBackupOriginal()
        }
        btnPatchOffline.setOnClickListener {
            runGameBundleAction("Switching game to offline mode…") {
                gameBundleManager.applyOfflinePatch()
            }
        }
        btnRestoreLogic.setOnClickListener {
            confirmAndRestoreOriginal()
        }

        if (gameBundleManager.isShizukuMode()) {
            Shizuku.addRequestPermissionResultListener(shizukuPermissionListener)
            Shizuku.addBinderReceivedListenerSticky(shizukuBinderReceivedListener)
            Shizuku.addBinderDeadListener(shizukuBinderDeadListener)
        }

        requestNotificationPermissionIfNeeded()
        runBundledServerExtractOnStartup()
    }

    override fun onResume() {
        super.onResume()
        refreshBundleLabel()
        refreshGameBundleStatusAsync()
        serverLifecycle.startPolling { status ->
            applyPortsStatus(status)
        }
        pendingApkInstallFile?.let { apkFile ->
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || packageManager.canRequestPackageInstalls()) {
                pendingApkInstallFile = null
                if (apkFile.isFile) {
                    launchApkInstaller(apkFile)
                }
            }
        }
    }

    override fun onPause() {
        serverLifecycle.stopPolling()
        super.onPause()
    }

    override fun onStop() {
        serverLifecycle.stopPolling()
        super.onStop()
    }

    override fun onDestroy() {
        serverLifecycle.stopPolling()
        if (gameBundleManager.isShizukuMode()) {
            Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
            Shizuku.removeBinderReceivedListener(shizukuBinderReceivedListener)
            Shizuku.removeBinderDeadListener(shizukuBinderDeadListener)
        }
        gameBundleManager.release()
        activeDownloadCancel?.set(true)
        updateExecutor.shutdownNow()
        ioExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun resolveVersionCode(): Long {
        return try {
            val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(packageName, 0)
            }
            PackageInfoCompat.getLongVersionCode(pkgInfo)
        } catch (_: Exception) {
            0L
        }
    }

    private fun resolveVersionName(): String {
        return try {
            val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(packageName, 0)
            }
            pkgInfo.versionName ?: "0.5.3"
        } catch (_: Exception) {
            "0.5.3"
        }
    }

    private fun runBundledServerExtractOnStartup() {
        ioExecutor.execute {
            val res = try {
                bundledExtractor.extractIfNeeded {
                    val s = PortProbe.checkAll()
                    s.login3000 || s.game4000 || s.admin || s.cdn
                }
            } catch (_: Throwable) {
                null
            }
            mainHandler.post {
                if (isFinishing || isDestroyed) return@post
                if (res != null) {
                    when (res.status) {
                        BundledExtractStatus.INITIAL_INSTALL,
                        BundledExtractStatus.UPGRADE -> {
                            refreshBundleLabel()
                            updateSetupSummaryHeader()
                            showStatusBanner(res.message, status = BannerStatus.SUCCESS)
                        }
                        BundledExtractStatus.DEFERRED_SERVER_RUNNING -> {
                            showStatusBanner(res.message, status = BannerStatus.INFO)
                        }
                        BundledExtractStatus.FAILED -> {
                            showStatusBanner(res.message, status = BannerStatus.ERROR)
                        }
                        else -> Unit
                    }
                }
                checkForUpdatesAsync(manual = false)
            }
        }
    }

    private fun checkForUpdatesAsync(manual: Boolean) {
        if (isUpdateCheckInFlight) return
        if (manual && isBusy) return
        isUpdateCheckInFlight = true
        if (manual) {
            setBusy(true)
            showStatusBanner("Checking for updates…")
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
                    if (isFinishing || isDestroyed) return@post
                    handleUpdateCheckResult(result, manual)
                }
            }
        } catch (t: Throwable) {
            isUpdateCheckInFlight = false
            if (manual) {
                setBusy(false)
                showStatusBanner("Unable to start update check: ${t.message}", status = BannerStatus.ERROR)
            }
        }
    }

    private fun handleUpdateCheckResult(result: UpdateCheckResult, manual: Boolean) {
        when (result) {
            UpdateCheckResult.SkippedCooldown,
            UpdateCheckResult.SkippedOffline -> Unit
            UpdateCheckResult.Offline -> {
                showStatusBanner(
                    "No internet connection or Airplane Mode is active. Check skipped.",
                    status = BannerStatus.INFO,
                )
            }
            is UpdateCheckResult.UpToDate -> {
                tvUpdateBadge.visibility = View.GONE
                val srvLabel = if (result.currentServerVersion.isNotBlank()) {
                    "server v${result.currentServerVersion}"
                } else {
                    "server ready"
                }
                tvUpdateRowSubtitle.text = "Up to date (v${result.currentApkVersionName})"
                if (manual) {
                    showStatusBanner(
                        "You are up to date (APK v${result.currentApkVersionName}, $srvLabel).",
                        status = BannerStatus.SUCCESS,
                    )
                }
            }
            is UpdateCheckResult.Error -> {
                if (manual) {
                    showStatusBanner(result.message, status = BannerStatus.ERROR)
                }
            }
            is UpdateCheckResult.UpdateAvailable -> {
                val plan = result.plan
                tvUpdateBadge.visibility = View.VISIBLE
                tvUpdateRowSubtitle.text = buildUpdateSummaryLine(plan)
                if (manual) {
                    showStatusBanner(null)
                }
                if (!isBusy) {
                    showUpdateAvailableDialog(plan)
                }
            }
        }
    }

    private fun buildUpdateSummaryLine(plan: UpdatePlan): String {
        val parts = mutableListOf<String>()
        if (plan.hasApkUpdate && plan.manifest.apk != null) {
            parts.add("APK v${plan.manifest.apk.versionName}")
        }
        if (plan.hasServerUpdate) {
            parts.add("Server v${plan.manifest.appVersion}")
        }
        return if (parts.isEmpty()) getString(R.string.tools_sub_updates) else "Available: ${parts.joinToString(" · ")}"
    }

    private fun showUpdateAvailableDialog(plan: UpdatePlan) {
        if (isFinishing || isDestroyed) return
        val details = buildString {
            if (plan.hasApkUpdate && plan.manifest.apk != null) {
                val apk = plan.manifest.apk
                append("Launcher APK: v${plan.currentApkVersionName} → v${apk.versionName}")
                if (apk.sizeBytes > 0L) {
                    append(" (${formatMb(apk.sizeBytes)})")
                }
                append("\n")
            }
            if (plan.hasServerUpdate && plan.serverChannel != null) {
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

        val msgView = TextView(this).apply {
            text = details
            textSize = 13.5f
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
            setPadding(48, 24, 48, 12)
        }
        val scroll = ScrollView(this).apply { addView(msgView) }

        val builder = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.update_dialog_title)
            .setView(scroll)
            .setNegativeButton(R.string.update_btn_later, null)

        when {
            plan.hasApkUpdate && plan.hasServerUpdate -> {
                builder.setPositiveButton(R.string.update_btn_apk) { _, _ ->
                    startApkUpdateDownload(plan)
                }
                builder.setNeutralButton(R.string.update_btn_server) { _, _ ->
                    startServerUpdateDownload(plan)
                }
            }
            plan.hasApkUpdate -> {
                builder.setPositiveButton(R.string.update_btn_apk) { _, _ ->
                    startApkUpdateDownload(plan)
                }
            }
            plan.hasServerUpdate -> {
                builder.setPositiveButton(R.string.update_btn_server) { _, _ ->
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
            titleLabel = "Downloading server v${plan.manifest.appVersion}",
        ) { verifiedFile ->
            if (isFinishing || isDestroyed) return@downloadUpdateWithProgress
            setBusy(true)
            showStatusBanner("Applying server update v${plan.manifest.appVersion}…")
            serverLifecycle.importZipFileAndRestart(
                zipFile = verifiedFile,
                displayName = channel.filename,
                onPackageInstalled = {
                    refreshBundleLabel()
                    updateSetupSummaryHeader()
                    showStatusBanner("Server update installed. Restarting server…")
                },
                onResult = { res ->
                    updateManager.cleanupTempFiles()
                    if (!res.ok) {
                        refreshBundleLabel()
                    } else {
                        tvUpdateBadge.visibility = View.GONE
                        tvUpdateRowSubtitle.text = "Up to date (server v${plan.manifest.appVersion})"
                    }
                    lastPortsStatus = res.portsStatus
                    setBusy(false)
                    if (res.ok && !hasUserToggledSetup) {
                        lastGameSnapshot?.let { applyGameBundleSnapshot(it) }
                    }
                    showStatusBanner(
                        res.message,
                        status = if (res.ok) BannerStatus.SUCCESS else BannerStatus.ERROR,
                    )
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
            titleLabel = "Downloading APK v${apk.versionName}",
        ) { verifiedApk ->
            if (isFinishing || isDestroyed) return@downloadUpdateWithProgress
            showStatusBanner("APK verified. Opening installer…", status = BannerStatus.SUCCESS)
            handleApkInstall(verifiedApk)
        }
    }

    private fun downloadUpdateWithProgress(
        url: String,
        fileName: String,
        expectedSha256: String,
        titleLabel: String,
        onVerified: (File) -> Unit,
    ) {
        if (isBusy || isFinishing || isDestroyed) return
        val cancelToken = AtomicBoolean(false)
        activeDownloadCancel = cancelToken
        setBusy(true)

        val density = resources.displayMetrics.density
        val padH = (24 * density).toInt()
        val padV = (16 * density).toInt()

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, padV, padH, padV / 2)
        }
        val tvFile = TextView(this).apply {
            text = fileName
            textSize = 13f
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
        }
        val progressBar = ProgressBar(
            this,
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
        val tvProgress = TextView(this).apply {
            text = "Connecting…"
            textSize = 12f
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_muted))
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

        val dialog = MaterialAlertDialogBuilder(this)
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
            ) { bytesRead, totalBytes ->
                val now = System.currentTimeMillis()
                val pct = if (totalBytes > 0L) ((bytesRead * 100L) / totalBytes).toInt().coerceIn(0, 100) else -1
                if (now - lastUiUpdateMs < 100L && pct == lastPct) return@downloadAndVerify
                lastUiUpdateMs = now
                lastPct = pct
                mainHandler.post {
                    if (isFinishing || isDestroyed) return@post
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
                if (!isFinishing && !isDestroyed && dialog.isShowing) {
                    dialog.dismiss()
                }
                if (isFinishing || isDestroyed) return@post
                when (outcome) {
                    is DownloadOutcome.Success -> onVerified(outcome.file)
                    is DownloadOutcome.ChecksumMismatch -> {
                        showStatusBanner(
                            "Security check failed: SHA-256 mismatch. Temporary file deleted and update aborted.",
                            status = BannerStatus.ERROR,
                        )
                    }
                    DownloadOutcome.Cancelled -> {
                        showStatusBanner("Update download cancelled.", status = BannerStatus.INFO)
                    }
                    is DownloadOutcome.Error -> {
                        showStatusBanner(outcome.message, status = BannerStatus.ERROR)
                    }
                }
            }
        }
    }

    private fun handleApkInstall(apkFile: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
            pendingApkInstallFile = apkFile
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.update_install_perm_title)
                .setMessage(R.string.update_install_perm_msg)
                .setNegativeButton(R.string.dialog_cancel, null)
                .setPositiveButton(R.string.update_install_perm_open) { _, _ ->
                    try {
                        val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                            data = Uri.parse("package:$packageName")
                        }
                        startActivity(intent)
                    } catch (t: Throwable) {
                        showStatusBanner("Cannot open install settings: ${t.message}", status = BannerStatus.ERROR)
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
                this,
                "$packageName.fileprovider",
                apkFile,
            )
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(installIntent)
        } catch (t: ActivityNotFoundException) {
            showStatusBanner("No Android package installer found on this device.", status = BannerStatus.ERROR)
        } catch (t: Throwable) {
            showStatusBanner("Failed to launch APK installer: ${t.message}", status = BannerStatus.ERROR)
        }
    }

    private fun formatMb(bytes: Long): String =
        String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))

    private fun resolveVersionLabel(): String {
        val ver = resolveVersionName()
        return if (ver.startsWith("v", ignoreCase = true)) ver else "v$ver"
    }

    private fun renderPinDisplay() {
        val pin = prefs.getOrCreateAdminPin()
        tvPin.text = if (isPinVisible && pin.length == 6) {
            "${pin.substring(0, 3)} ${pin.substring(3, 6)}"
        } else if (isPinVisible) {
            pin
        } else {
            "••••••"
        }
        btnTogglePin.setImageResource(
            if (isPinVisible) R.drawable.ic_visibility_off else R.drawable.ic_visibility,
        )
    }

    private fun setBusy(busy: Boolean) {
        isBusy = busy
        progressBusy.visibility = if (busy) View.VISIBLE else View.GONE
        if (busy) {
            btnStartServer.isEnabled = false
            btnStopServer.isEnabled = false
            btnOpenAdmin.isEnabled = false
            btnImportZip.isEnabled = false
            btnRequestShizuku.isEnabled = false
            setRegionButtonsEnabled(false)
            btnBackupLogic.isEnabled = false
            btnPatchOffline.isEnabled = false
            btnRestoreLogic.isEnabled = false
        } else {
            btnImportZip.isEnabled = true
            setRegionButtonsEnabled(true)
            updateRegionSelection()
            applyPortsStatus(lastPortsStatus)
            lastGameSnapshot?.let { applyGameBundleSnapshot(it) }
        }
    }

    private fun setRegionButtonsEnabled(enabled: Boolean) {
        btnRegionAsia.isEnabled = enabled
        btnRegionAsia.isClickable = enabled
        btnRegionUs.isEnabled = enabled
        btnRegionUs.isClickable = enabled
    }

    private fun showStatusBanner(
        message: String?,
        status: BannerStatus = BannerStatus.INFO,
    ) {
        if (message.isNullOrBlank()) {
            tvStatusBanner.text = ""
            statusBanner.visibility = View.GONE
            return
        }
        tvStatusBanner.text = message
        when (status) {
            BannerStatus.ERROR -> {
                statusBanner.setBackgroundResource(R.drawable.bg_pill_red)
                tvStatusBanner.setTextColor(ContextCompat.getColor(this, R.color.accent_red_text))
            }
            BannerStatus.SUCCESS -> {
                statusBanner.setBackgroundResource(R.drawable.bg_pill_green)
                tvStatusBanner.setTextColor(ContextCompat.getColor(this, R.color.accent_green_text))
            }
            BannerStatus.INFO -> {
                statusBanner.setBackgroundResource(R.drawable.bg_pin_box)
                tvStatusBanner.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
            }
        }
        statusBanner.visibility = View.VISIBLE
    }

    enum class BannerStatus { INFO, SUCCESS, ERROR }

    private fun setSetupExpanded(expanded: Boolean) {
        isSetupExpanded = expanded
        setupContent.visibility = if (expanded) View.VISIBLE else View.GONE
        ivSetupChevron.rotation = if (expanded) 180f else 0f
        tvSetupToggle.text = getString(if (expanded) R.string.setup_hide else R.string.setup_manage)
        updateSetupSummaryHeader()
    }

    private fun updateSetupSummaryHeader() {
        val snap = lastGameSnapshot
        val bundleReady = bundleManager.isActiveBundleValid()
        val permReady = snap != null && (
            snap.shizukuStatus == ShizukuStatus.READY ||
                snap.shizukuStatus == ShizukuStatus.LEGACY_READY
            )
        val offlineReady = snap != null && snap.logicStatus == LogicFileStatus.OFFLINE_PATCHED
        val completedSteps = listOf(bundleReady, permReady, offlineReady).count { it }
        val allReady = completedSteps == 3

        if (allReady) {
            tvSetupBadge.text = getString(R.string.setup_badge_ready)
            tvSetupBadge.setBackgroundResource(R.drawable.bg_pill_green)
            tvSetupBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_green_text))
            tvSetupBadge.visibility = View.GONE
            tvSetupTitle.text = getString(
                if (isSetupExpanded) R.string.setup_title else R.string.setup_ready_summary,
            )
            tvSetupSubtitle.text = getString(R.string.setup_sub_ready)
            tvSetupSubtitle.visibility = if (isSetupExpanded) View.GONE else View.VISIBLE
        } else {
            tvSetupBadge.text = getString(R.string.setup_badge_steps, completedSteps)
            tvSetupBadge.setBackgroundResource(R.drawable.bg_pill_yellow)
            tvSetupBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_yellow))
            tvSetupBadge.visibility = View.VISIBLE
            tvSetupTitle.text = getString(R.string.setup_title)
            tvSetupSubtitle.visibility = View.GONE
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun startServerWithCheck() {
        if (isBusy) return
        if (!bundleManager.isActiveBundleValid()) {
            showStatusBanner(
                "Please import the server package (ZIP) in Quick Setup first.",
                status = BannerStatus.ERROR,
            )
            return
        }
        setBusy(true)
        showStatusBanner("Starting offline server…")
        serverLifecycle.startServer { result ->
            lastPortsStatus = result.portsStatus
            setBusy(false)
            showStatusBanner(
                result.message,
                status = if (result.ok) BannerStatus.SUCCESS else BannerStatus.ERROR,
            )
        }
    }

    private fun stopServerWithCheck() {
        if (isBusy) return
        setBusy(true)
        showStatusBanner("Stopping offline server…")
        serverLifecycle.stopServer { result ->
            lastPortsStatus = result.portsStatus
            setBusy(false)
            showStatusBanner(result.message)
        }
    }

    private fun handleZipImport(uri: Uri) {
        if (isBusy) return
        setBusy(true)
        showStatusBanner("Checking and extracting server package…")
        serverLifecycle.importZipAndRestart(
            uri = uri,
            onPackageInstalled = {
                refreshBundleLabel()
                updateSetupSummaryHeader()
                showStatusBanner("Server package installed. Starting server…")
            },
            onResult = { result ->
                if (!result.ok) {
                    refreshBundleLabel()
                }
                lastPortsStatus = result.portsStatus
                setBusy(false)
                if (result.ok && !hasUserToggledSetup) {
                    lastGameSnapshot?.let { applyGameBundleSnapshot(it) }
                }
                showStatusBanner(
                    result.message,
                    status = if (result.ok) BannerStatus.SUCCESS else BannerStatus.ERROR,
                )
            },
        )
    }

    private fun applyPortsStatus(status: PortsStatus) {
        lastPortsStatus = status
        val p3 = if (status.login3000) "ON" else "OFF"
        val p4 = if (status.game4000) "ON" else "OFF"
        val pAdmin = if (status.admin) "ON" else "OFF"
        val pCdn = if (status.cdn) "ON" else "OFF"
        tvPortsStatus.text =
            "Ports: 3000: $p3 | 4000: $p4 | ${PortProbe.ADMIN_PORT}: $pAdmin | ${PortProbe.CDN_PORT}: $pCdn"

        updatePortPill(pillPort3000, dotPort3000, tvPort3000, getString(R.string.port_login), status.login3000)
        updatePortPill(pillPort4000, dotPort4000, tvPort4000, getString(R.string.port_game), status.game4000)
        updatePortPill(pillPortAdmin, dotPortAdmin, tvPortAdmin, getString(R.string.port_admin), status.admin)
        updatePortPill(pillPortCdn, dotPortCdn, tvPortCdn, "CDN ${PortProbe.CDN_PORT}", status.cdn)

        val anyPortUp = status.login3000 || status.game4000 || status.admin || status.cdn
        if (status.allUp) {
            tvServerStatus.text = getString(R.string.status_running)
            tvServerStatus.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            dotTopStatus.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.accent_green_text))
            dotDeckState.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.accent_green_text))
            tvServerSubtitle.text = getString(R.string.server_hint_ready)
        } else if (anyPortUp) {
            tvServerStatus.text = getString(R.string.status_partial)
            tvServerStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_yellow))
            dotTopStatus.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.accent_yellow))
            dotDeckState.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.accent_yellow))
            tvServerSubtitle.text = getString(R.string.server_hint_partial)
        } else {
            tvServerStatus.text = getString(R.string.status_stopped)
            tvServerStatus.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            dotTopStatus.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.text_muted))
            dotDeckState.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.text_muted))
            tvServerSubtitle.text = getString(R.string.server_hint_stopped)
        }

        if (!isBusy) {
            when {
                status.admin -> {
                    btnStartServer.visibility = View.GONE
                    tvStartHelper.visibility = View.GONE
                    btnOpenGame.visibility = View.VISIBLE
                    rowRunningSecondary.visibility = View.VISIBLE
                    btnOpenAdmin.visibility = View.VISIBLE
                    btnStopServer.visibility = View.VISIBLE
                    styleSolidButton(btnOpenGame, R.color.btn_primary_bg, R.color.btn_primary_fg, enabled = true)
                    styleOutlinedButton(
                        btnOpenAdmin,
                        R.color.bg_surface_alt,
                        R.color.border_subtle,
                        R.color.text_primary,
                        enabled = true,
                    )
                    styleOutlinedButton(
                        btnStopServer,
                        R.color.accent_red_bg,
                        R.color.accent_red_border,
                        R.color.accent_red_text,
                        enabled = true,
                    )
                }
                anyPortUp -> {
                    btnStartServer.visibility = View.GONE
                    tvStartHelper.visibility = View.GONE
                    btnOpenGame.visibility = View.GONE
                    rowRunningSecondary.visibility = View.VISIBLE
                    btnOpenAdmin.visibility = View.GONE
                    btnStopServer.visibility = View.VISIBLE
                    styleOutlinedButton(
                        btnStopServer,
                        R.color.accent_red_bg,
                        R.color.accent_red_border,
                        R.color.accent_red_text,
                        enabled = true,
                    )
                }
                else -> {
                    btnStartServer.visibility = View.VISIBLE
                    tvStartHelper.visibility = View.VISIBLE
                    btnOpenGame.visibility = View.GONE
                    rowRunningSecondary.visibility = View.GONE
                    btnOpenAdmin.visibility = View.GONE
                    btnStopServer.visibility = View.GONE
                    styleSolidButton(btnStartServer, R.color.btn_primary_bg, R.color.btn_primary_fg, enabled = true)
                }
            }
        }
    }

    private fun updatePortPill(
        pill: LinearLayout,
        dot: View,
        label: TextView,
        serviceName: String,
        isUp: Boolean,
    ) {
        if (isUp) {
            pill.setBackgroundColor(android.graphics.Color.TRANSPARENT)
            dot.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.accent_green_text))
            label.text = serviceName
            label.setTextColor(ContextCompat.getColor(this, R.color.text_muted))
        } else {
            pill.setBackgroundColor(android.graphics.Color.TRANSPARENT)
            dot.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.border_strong))
            label.text = serviceName
            label.setTextColor(ContextCompat.getColor(this, R.color.text_muted))
        }
    }

    private fun styleSolidButton(
        btn: MaterialButton,
        bgColorRes: Int,
        textColorRes: Int,
        enabled: Boolean,
    ) {
        btn.isEnabled = enabled
        btn.alpha = if (enabled) 1.0f else 0.55f
        btn.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, bgColorRes))
        btn.strokeWidth = 0
        btn.setTextColor(ContextCompat.getColor(this, textColorRes))
    }

    private fun styleOutlinedButton(
        btn: MaterialButton,
        bgColor: Int,
        strokeColor: Int,
        textColor: Int,
        enabled: Boolean,
    ) {
        btn.isEnabled = enabled
        btn.alpha = if (enabled) 1.0f else 0.55f
        btn.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, bgColor))
        btn.strokeColor = ColorStateList.valueOf(ContextCompat.getColor(this, strokeColor))
        btn.strokeWidth = resources.displayMetrics.density.toInt().coerceAtLeast(1)
        btn.setTextColor(ContextCompat.getColor(this, textColor))
    }

    private fun refreshBundleLabel() {
        val meta = prefs.getBundleMetadata()
        tvBundleInfo.text = if (bundleManager.isActiveBundleValid() && meta != null) {
            "Installed: ${meta.fileName}"
        } else if (bundleManager.isActiveBundleValid()) {
            "Server package installed"
        } else {
            "Not installed yet — tap below to import the server ZIP"
        }
        updateSetupSummaryHeader()
    }

    private fun openBatteryUnrestrictedSettings() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !pm.isIgnoringBatteryOptimizations(packageName)) {
            try {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
                return
            } catch (_: Exception) {
            }
        }
        try {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        } catch (_: Exception) {
            val details = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(details)
        }
    }

    private fun showRecentLogsDialog() {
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
                val tv = TextView(this).apply {
                    text = content
                    textSize = 11.5f
                    typeface = android.graphics.Typeface.MONOSPACE
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
                    setPadding(28, 24, 28, 24)
                    setTextIsSelectable(true)
                }
                val hScroll = HorizontalScrollView(this).apply {
                    isHorizontalScrollBarEnabled = true
                    addView(tv)
                }
                val vScroll = ScrollView(this).apply {
                    setBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.bg_surface_alt))
                    addView(hScroll)
                }
                MaterialAlertDialogBuilder(this)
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

    override fun provideResourceChecker(region: GameRegion): GameResourceChecker =
        gameBundleManager.createResourceChecker(region)

    private fun exportAndShareLogs() {
        if (isBusy) return
        setBusy(true)
        showStatusBanner("Preparing sanitized log archive…")
        ioExecutor.execute {
            try {
                val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    packageManager.getPackageInfo(
                        packageName,
                        PackageManager.PackageInfoFlags.of(0),
                    )
                } else {
                    @Suppress("DEPRECATION")
                    packageManager.getPackageInfo(packageName, 0)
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
                val zipFile = LogExporter.exportLogsZip(
                    userDataDir = bundleManager.userDataDir,
                    cacheDir = cacheDir,
                    diagnostics = diagnostics,
                    extraSecrets = extraSecrets,
                )
                val uri = FileProvider.getUriForFile(
                    this,
                    "$packageName.fileprovider",
                    zipFile,
                )
                mainHandler.post {
                    setBusy(false)
                    showStatusBanner("Sanitized logs ready: ${zipFile.name}", status = BannerStatus.SUCCESS)
                    val shareIntent = Intent(Intent.ACTION_SEND).apply {
                        type = "application/zip"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        putExtra(Intent.EXTRA_SUBJECT, zipFile.name)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(
                        Intent.createChooser(shareIntent, getString(R.string.export_logs_chooser_title)),
                    )
                }
            } catch (t: Throwable) {
                mainHandler.post {
                    setBusy(false)
                    showStatusBanner("Export logs failed: ${t.message}", status = BannerStatus.ERROR)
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

    private fun saveOtaSettings() {
        val urlOk = prefs.setCustomManifestUrl(etManifestUrl.text.toString())
        if (!urlOk) {
            showStatusBanner("Update address rejected: please use an https:// link.", status = BannerStatus.ERROR)
            return
        }
        updateOtaBadge()
        showStatusBanner("Online update settings saved.", status = BannerStatus.SUCCESS)
    }

    private fun updateOtaBadge() {
        val configured = prefs.getCustomManifestUrl().isNotBlank()
        if (configured) {
            tvOtaBadge.text = getString(R.string.ota_configured)
            tvOtaBadge.setBackgroundResource(R.drawable.bg_pill_green)
            tvOtaBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_green_text))
        } else {
            tvOtaBadge.text = getString(R.string.ota_disabled)
            tvOtaBadge.setBackgroundResource(R.drawable.bg_pill_neutral)
            tvOtaBadge.setTextColor(ContextCompat.getColor(this, R.color.text_muted))
        }
    }

    private fun requestGameAccessPermission() {
        if (!gameBundleManager.isShizukuMode()) {
            legacyStoragePermissionLauncher.launch(
                arrayOf(
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE,
                ),
            )
            return
        }
        when (gameBundleManager.checkBackendStatus()) {
            ShizukuStatus.NOT_INSTALLED -> {
                showStatusBanner(
                    "Shizuku app is not installed. Install Shizuku first to manage game files.",
                    status = BannerStatus.ERROR,
                )
            }
            ShizukuStatus.NOT_RUNNING -> {
                showStatusBanner(
                    "Shizuku is not running. Open Shizuku and start the service first.",
                    status = BannerStatus.ERROR,
                )
            }
            ShizukuStatus.PERMISSION_REQUIRED -> {
                showStatusBanner("Requesting Shizuku permission…")
                gameBundleManager.requestPermission(SHIZUKU_PERM_REQUEST_CODE)
            }
            ShizukuStatus.READY -> {
                showStatusBanner("File access permission is already granted.", status = BannerStatus.SUCCESS)
                refreshGameBundleStatusAsync()
            }
            else -> refreshGameBundleStatusAsync()
        }
    }

    private fun confirmAndBackupOriginal() {
        if (isBusy) return
        if (lastGameSnapshot?.backupFileExists == true) {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.dialog_overwrite_title)
                .setMessage(R.string.dialog_overwrite_msg)
                .setNegativeButton(R.string.dialog_cancel, null)
                .setPositiveButton(R.string.dialog_overwrite_confirm) { _, _ ->
                    runGameBundleAction("Backing up original game file…") {
                        gameBundleManager.backupOriginal()
                    }
                }
                .show()
        } else {
            runGameBundleAction("Backing up original game file…") {
                gameBundleManager.backupOriginal()
            }
        }
    }

    private fun confirmAndRestoreOriginal() {
        if (isBusy) return
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dialog_restore_title)
            .setMessage(R.string.dialog_restore_msg)
            .setNegativeButton(R.string.dialog_cancel, null)
            .setPositiveButton(R.string.dialog_restore_confirm) { _, _ ->
                runGameBundleAction("Restoring original game file…") {
                    gameBundleManager.restoreOriginal()
                }
            }
            .show()
    }

    private fun runGameBundleAction(progressText: String, action: () -> GameBundleActionResult) {
        if (isBusy) return
        setBusy(true)
        showStatusBanner(progressText)
        try {
            ioExecutor.execute {
                var result: GameBundleActionResult? = null
                try {
                    result = try {
                        action()
                    } catch (t: Throwable) {
                        GameBundleActionResult(
                            ok = false,
                            message = "Failed: ${t.message}",
                            snapshot = safeGameSnapshot(),
                        )
                    }
                } finally {
                    val finalResult = result ?: GameBundleActionResult(
                        ok = false,
                        message = "Action cancelled.",
                        snapshot = safeGameSnapshot(),
                    )
                    mainHandler.post {
                        lastGameSnapshot = finalResult.snapshot
                        setBusy(false)
                        setRegionButtonsEnabled(true)
                        showStatusBanner(
                            finalResult.message,
                            status = if (finalResult.ok) BannerStatus.SUCCESS else BannerStatus.ERROR,
                        )
                    }
                }
            }
        } catch (t: Throwable) {
            setBusy(false)
            setRegionButtonsEnabled(true)
            showStatusBanner("Failed to start action: ${t.message}", status = BannerStatus.ERROR)
        }
    }

    private fun safeGameSnapshot(): GameBundleSnapshot {
        return try {
            gameBundleManager.getSnapshot()
        } catch (_: Throwable) {
            lastGameSnapshot ?: GameBundleSnapshot(
                shizukuStatus = ShizukuStatus.NOT_RUNNING,
                logicStatus = LogicFileStatus.UNREADABLE,
                targetFileInfo = TargetFileInfo(false, -1L, "", "Status unavailable."),
                backupMetadata = null,
                backupFileExists = false,
                installedGameVersionCode = null,
                installedGameVersionName = null,
            )
        }
    }

    private fun refreshGameBundleStatusAsync() {
        if (isBusy) return
        val region = gameBundleManager.activeRegion
        ioExecutor.execute {
            val snap = gameBundleManager.getSnapshot()
            mainHandler.post {
                if (gameBundleManager.activeRegion != region) return@post
                applyGameBundleSnapshot(snap)
            }
        }
    }

    private fun selectRegion(region: GameRegion) {
        if (isBusy) return
        if (gameBundleManager.activeRegion == region) return
        prefs.setGameRegion(region)
        gameBundleManager.setRegion(region)
        lastGameSnapshot = null
        updateRegionSelection()
        tvRegionHint.text = "Checking ${region.label} (${region.packageName})…"
        showStatusBanner("Region switched to ${region.label} (${region.packageName}).")
        refreshGameBundleStatusAsync()
    }

    private fun updateRegionSelection() {
        val active = gameBundleManager.activeRegion
        styleRegionButton(btnRegionAsia, selected = active == GameRegion.ASIA)
        styleRegionButton(btnRegionUs, selected = active == GameRegion.US)
        btnOpenGame.text = getString(R.string.btn_open_game)
    }

    private fun isDarkModeActive(): Boolean {
        val uiMode = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return uiMode == Configuration.UI_MODE_NIGHT_YES
    }

    private fun updateThemeToggleIcon() {
        btnToggleTheme.setImageResource(
            if (isDarkModeActive()) R.drawable.ic_theme_light else R.drawable.ic_theme_dark,
        )
    }

    private fun styleRegionButton(btn: MaterialButton, selected: Boolean) {
        btn.alpha = 1.0f
        btn.backgroundTintList = ColorStateList.valueOf(
            ContextCompat.getColor(this, if (selected) R.color.bg_surface else android.R.color.transparent),
        )
        btn.strokeColor = ColorStateList.valueOf(
            ContextCompat.getColor(this, if (selected) R.color.border_strong else android.R.color.transparent),
        )
        btn.strokeWidth = if (selected) resources.displayMetrics.density.toInt().coerceAtLeast(1) else 0
        btn.setTextColor(
            ContextCompat.getColor(this, if (selected) R.color.text_primary else R.color.text_muted),
        )
    }

    private fun openGameForActiveRegion() {
        if (isBusy) return
        val region = gameBundleManager.activeRegion
        val launchIntent = packageManager.getLaunchIntentForPackage(region.packageName)
        if (launchIntent == null) {
            showStatusBanner(
                "Game for ${region.label} (${region.packageName}) is not installed on this device.",
                status = BannerStatus.ERROR,
            )
            return
        }
        try {
            startActivity(launchIntent)
        } catch (t: Throwable) {
            showStatusBanner(
                "Failed to open ${region.label} game: ${t.message}",
                status = BannerStatus.ERROR,
            )
        }
    }

    private fun applyGameBundleSnapshot(snap: GameBundleSnapshot) {
        lastGameSnapshot = snap

        val shizukuReady = snap.shizukuStatus == ShizukuStatus.READY ||
            snap.shizukuStatus == ShizukuStatus.LEGACY_READY
        val shizukuBadgeText = when (snap.shizukuStatus) {
            ShizukuStatus.NOT_INSTALLED -> "Not Installed"
            ShizukuStatus.NOT_RUNNING -> "Not Running"
            ShizukuStatus.PERMISSION_REQUIRED -> "Needed"
            ShizukuStatus.READY -> "Ready"
            ShizukuStatus.LEGACY_PERMISSION_REQUIRED -> "Needed"
            ShizukuStatus.LEGACY_READY -> "Ready"
        }
        tvShizukuStatus.text = shizukuBadgeText
        if (shizukuReady) {
            tvShizukuStatus.setBackgroundResource(R.drawable.bg_pill_green)
            tvShizukuStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_green_text))
        } else {
            tvShizukuStatus.setBackgroundResource(R.drawable.bg_pill_yellow)
            tvShizukuStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_yellow))
        }

        val sizeMb = if (snap.targetFileInfo.sizeBytes > 0L) {
            String.format(Locale.US, " (%.2f MB)", snap.targetFileInfo.sizeBytes / (1024.0 * 1024.0))
        } else {
            ""
        }
        when (snap.logicStatus) {
            LogicFileStatus.ORIGINAL -> {
                tvLogicStatus.text = "Official$sizeMb"
                tvLogicStatus.setBackgroundResource(R.drawable.bg_pill_neutral)
                tvLogicStatus.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
            }
            LogicFileStatus.OFFLINE_PATCHED -> {
                tvLogicStatus.text = "Offline$sizeMb"
                tvLogicStatus.setBackgroundResource(R.drawable.bg_pill_green)
                tvLogicStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_green_text))
            }
            LogicFileStatus.UNKNOWN_MODIFIED -> {
                tvLogicStatus.text = "Modified$sizeMb"
                tvLogicStatus.setBackgroundResource(R.drawable.bg_pill_yellow)
                tvLogicStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_yellow))
            }
            LogicFileStatus.MISSING -> {
                tvLogicStatus.text = "Missing"
                tvLogicStatus.setBackgroundResource(R.drawable.bg_pill_red)
                tvLogicStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_red_text))
            }
            LogicFileStatus.UNREADABLE -> {
                tvLogicStatus.text = "Unreadable"
                tvLogicStatus.setBackgroundResource(R.drawable.bg_pill_neutral)
                tvLogicStatus.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            }
        }

        val meta = snap.backupMetadata
        tvGameBackupInfo.text = if (snap.backupFileExists && meta != null) {
            val timeStr = SimpleDateFormat("dd/MM HH:mm", Locale.US).format(Date(meta.backedUpAtEpochMs))
            val verStr = if (meta.gameVersionCode > 0L) "v${meta.gameVersionCode}" else "v?"
            "Backup: ready ($verStr, $timeStr)"
        } else if (snap.backupFileExists) {
            "Backup: ready"
        } else {
            "Backup: not found"
        }

        val hidePermBtn = snap.shizukuStatus == ShizukuStatus.READY ||
            snap.shizukuStatus == ShizukuStatus.LEGACY_READY

        val activeRegion = gameBundleManager.activeRegion
        val gameInstalled = snap.installedGameVersionCode != null
        if (gameInstalled) {
            val verName = snap.installedGameVersionName
            tvRegionHint.text = if (!verName.isNullOrBlank()) {
                "Game installed: ${activeRegion.label} (${activeRegion.packageName}) v$verName"
            } else {
                "Game installed: ${activeRegion.label} (${activeRegion.packageName})"
            }
            tvRegionHint.setTextColor(ContextCompat.getColor(this, R.color.text_muted))
        } else {
            tvRegionHint.text =
                "Game for ${activeRegion.label} (${activeRegion.packageName}) is not installed on this device."
            tvRegionHint.setTextColor(ContextCompat.getColor(this, R.color.accent_yellow))
        }
        btnRequestShizuku.visibility = if (hidePermBtn) View.GONE else View.VISIBLE
        btnRequestShizuku.text = getString(
            if (gameBundleManager.isShizukuMode()) R.string.btn_grant_shizuku else R.string.btn_grant_storage,
        )

        if (!hasUserToggledSetup) {
            val allReady = bundleManager.isActiveBundleValid() &&
                shizukuReady &&
                snap.logicStatus == LogicFileStatus.OFFLINE_PATCHED
            setSetupExpanded(!allReady)
        } else {
            updateSetupSummaryHeader()
        }

        if (!isBusy) {
            btnRequestShizuku.isEnabled = !hidePermBtn

            val hasBackup = snap.backupFileExists
            val isOffline = snap.logicStatus == LogicFileStatus.OFFLINE_PATCHED

            when {
                !hasBackup -> {
                    styleSolidButton(btnBackupLogic, R.color.btn_primary_bg, R.color.btn_primary_fg, enabled = true)
                    styleSolidButton(btnPatchOffline, R.color.bg_surface_alt, R.color.text_secondary, enabled = true)
                    styleOutlinedButton(
                        btnRestoreLogic,
                        R.color.bg_surface_alt,
                        R.color.border_subtle,
                        R.color.text_muted,
                        enabled = false,
                    )
                }
                !isOffline -> {
                    styleSolidButton(btnBackupLogic, R.color.bg_surface_alt, R.color.text_secondary, enabled = true)
                    styleSolidButton(btnPatchOffline, R.color.btn_primary_bg, R.color.btn_primary_fg, enabled = true)
                    styleOutlinedButton(
                        btnRestoreLogic,
                        R.color.bg_surface_alt,
                        R.color.border_subtle,
                        R.color.text_secondary,
                        enabled = true,
                    )
                }
                else -> {
                    styleSolidButton(btnBackupLogic, R.color.bg_surface_alt, R.color.text_muted, enabled = true)
                    styleSolidButton(btnPatchOffline, R.color.bg_surface_alt, R.color.text_muted, enabled = true)
                    styleOutlinedButton(
                        btnRestoreLogic,
                        R.color.accent_yellow_bg,
                        R.color.accent_yellow_border,
                        R.color.accent_yellow,
                        enabled = true,
                    )
                }
            }
        }
    }

    private fun copyToClipboard(label: String, value: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, value))
        Toast.makeText(this, "$label copied", Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val SHIZUKU_PERM_REQUEST_CODE = 4001
    }
}
