package dev.localbridge.launcher.ui

import android.Manifest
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
import androidx.core.content.pm.PackageInfoCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.localbridge.launcher.R
import dev.localbridge.launcher.bundle.BundledExtractStatus
import dev.localbridge.launcher.bundle.BundledServerExtractor
import dev.localbridge.launcher.bundle.ZipBundleManager
import dev.localbridge.launcher.data.LauncherPrefs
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
import dev.localbridge.launcher.update.UpdateManager
import rikka.shizuku.Shizuku
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity(), ResourceCheckBottomSheet.Host {
    private lateinit var prefs: LauncherPrefs
    private lateinit var bundleManager: ZipBundleManager
    private lateinit var bundledExtractor: BundledServerExtractor
    private lateinit var updateManager: UpdateManager
    private lateinit var gameBundleManager: GameBundleManager
    private lateinit var serverLifecycle: ServerLifecycle
    private lateinit var updateUiController: UpdateUiController
    private lateinit var logsUiController: LogsUiController
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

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
    private lateinit var btnBatterySettings: LinearLayout
    private lateinit var btnViewLogs: LinearLayout
    private lateinit var btnCheckResources: LinearLayout
    private lateinit var btnCheckUpdates: LinearLayout
    private lateinit var tvUpdateRowSubtitle: TextView
    private lateinit var tvUpdateBadge: TextView
    private lateinit var rowIncludePreReleases: LinearLayout
    private lateinit var switchIncludePreReleases: MaterialSwitch
    private lateinit var rowFullOfflineCdn: LinearLayout
    private lateinit var switchFullOfflineCdn: MaterialSwitch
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
        updateUiController = UpdateUiController(
            activity = this,
            prefs = prefs,
            bundleManager = bundleManager,
            updateManager = updateManager,
            serverLifecycle = serverLifecycle,
            mainHandler = mainHandler,
            isBusy = { isBusy },
            setBusy = { setBusy(it) },
            showBanner = { msg, status -> showStatusBanner(msg, status = status) },
            resolveVersionCode = { resolveVersionCode() },
            resolveVersionName = { resolveVersionName() },
            onUpdateBadgeChanged = { visible, subtitle ->
                tvUpdateBadge.visibility = if (visible) View.VISIBLE else View.GONE
                if (subtitle != null) {
                    tvUpdateRowSubtitle.text = subtitle
                }
            },
            onServerUpdateInstalled = { updateSetupSummaryHeader() },
            onServerUpdateFinished = { ok, portsStatus, message ->
                if (!ok) {
                    updateSetupSummaryHeader()
                }
                lastPortsStatus = portsStatus
                setBusy(false)
                if (ok && !hasUserToggledSetup) {
                    lastGameSnapshot?.let { applyGameBundleSnapshot(it) }
                }
                showStatusBanner(
                    message,
                    status = if (ok) BannerStatus.SUCCESS else BannerStatus.ERROR,
                )
            },
        )
        logsUiController = LogsUiController(
            activity = this,
            prefs = prefs,
            bundleManager = bundleManager,
            gameBundleManager = gameBundleManager,
            ioExecutor = ioExecutor,
            mainHandler = mainHandler,
            isBusy = { isBusy },
            setBusy = { setBusy(it) },
            showBanner = { msg, status -> showStatusBanner(msg, status = status) },
            copyToClipboard = { label, value -> copyToClipboard(label, value) },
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
        btnBatterySettings = findViewById(R.id.btnBatterySettings)
        btnViewLogs = findViewById(R.id.btnViewLogs)
        btnCheckResources = findViewById(R.id.btnCheckResources)
        btnCheckUpdates = findViewById(R.id.btnCheckUpdates)
        tvUpdateRowSubtitle = findViewById(R.id.tvUpdateRowSubtitle)
        tvUpdateBadge = findViewById(R.id.tvUpdateBadge)
        rowIncludePreReleases = findViewById(R.id.rowIncludePreReleases)
        switchIncludePreReleases = findViewById(R.id.switchIncludePreReleases)
        rowFullOfflineCdn = findViewById(R.id.rowFullOfflineCdn)
        switchFullOfflineCdn = findViewById(R.id.switchFullOfflineCdn)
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
        updateSetupSummaryHeader()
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
        btnBatterySettings.setOnClickListener {
            openBatteryUnrestrictedSettings()
        }
        btnViewLogs.setOnClickListener {
            logsUiController.showRecentLogsDialog()
        }
        btnCheckResources.setOnClickListener {
            if (!supportFragmentManager.isStateSaved &&
                supportFragmentManager.findFragmentByTag(ResourceCheckBottomSheet.TAG) == null
            ) {
                runCatching {
                    ResourceCheckBottomSheet.newInstance(gameBundleManager.activeRegion.id)
                        .show(supportFragmentManager, ResourceCheckBottomSheet.TAG)
                }
            }
        }
        btnCheckUpdates.setOnClickListener {
            updateUiController.checkForUpdatesAsync(manual = true)
        }
        switchIncludePreReleases.isChecked = prefs.getIncludePreReleases()
        switchIncludePreReleases.setOnCheckedChangeListener { _, isChecked ->
            prefs.setIncludePreReleases(isChecked)
        }
        rowIncludePreReleases.setOnClickListener {
            switchIncludePreReleases.toggle()
        }
        switchFullOfflineCdn.isChecked = prefs.getUseLocalCdn()
        switchFullOfflineCdn.setOnCheckedChangeListener { _, isChecked ->
            prefs.setUseLocalCdn(isChecked)
            val s = lastPortsStatus
            if (s.login3000 || s.game4000 || s.admin || s.cdn) {
                showStatusBanner(
                    getString(R.string.banner_full_offline_cdn_restart),
                    status = BannerStatus.INFO,
                )
            }
        }
        rowFullOfflineCdn.setOnClickListener {
            switchFullOfflineCdn.toggle()
        }
        btnExportLogs.setOnClickListener {
            logsUiController.exportAndShareLogs()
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
        updateSetupSummaryHeader()
        refreshGameBundleStatusAsync()
        serverLifecycle.startPolling { status ->
            applyPortsStatus(status)
        }
        updateUiController.onResume()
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
        updateUiController.onDestroy()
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
                updateUiController.checkForUpdatesAsync(manual = false)
            }
        }
    }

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
            btnRequestShizuku.isEnabled = false
            setRegionButtonsEnabled(false)
            btnBackupLogic.isEnabled = false
            btnPatchOffline.isEnabled = false
            btnRestoreLogic.isEnabled = false
        } else {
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
        val permReady = snap != null && (
            snap.shizukuStatus == ShizukuStatus.READY ||
                snap.shizukuStatus == ShizukuStatus.LEGACY_READY
            )
        val offlineReady = snap != null && snap.logicStatus == LogicFileStatus.OFFLINE_PATCHED
        val completedSteps = listOf(permReady, offlineReady).count { it }
        val allReady = completedSteps == 2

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
                "Server package is not ready yet. Please wait for extraction or restart the app.",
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

    override fun provideResourceChecker(region: GameRegion): GameResourceChecker =
        gameBundleManager.createResourceChecker(region)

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
            val allReady = shizukuReady &&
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
