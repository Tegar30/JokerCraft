package dev.localbridge.launcher.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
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
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.localbridge.launcher.R
import dev.localbridge.launcher.bundle.ZipBundleManager
import dev.localbridge.launcher.crypto.Ed25519Verifier
import dev.localbridge.launcher.data.LauncherPrefs
import dev.localbridge.launcher.game.GameBundleActionResult
import dev.localbridge.launcher.game.GameBundleManager
import dev.localbridge.launcher.game.GameBundleSnapshot
import dev.localbridge.launcher.game.LogicFileStatus
import dev.localbridge.launcher.game.ShizukuStatus
import dev.localbridge.launcher.net.PortProbe
import dev.localbridge.launcher.net.PortsStatus
import dev.localbridge.launcher.service.ServerForegroundService
import rikka.shizuku.Shizuku
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {
    private lateinit var prefs: LauncherPrefs
    private lateinit var bundleManager: ZipBundleManager
    private lateinit var gameBundleManager: GameBundleManager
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
    private lateinit var tvBundleInfo: TextView
    private lateinit var tvServerStatus: TextView
    private lateinit var tvServerSubtitle: TextView
    private lateinit var tvPortsStatus: TextView
    private lateinit var tvPin: TextView
    private lateinit var btnTogglePin: ImageButton
    private lateinit var btnCopyPin: MaterialButton
    private lateinit var btnStartServer: MaterialButton
    private lateinit var btnStopServer: MaterialButton
    private lateinit var btnOpenAdmin: MaterialButton
    private lateinit var btnImportZip: MaterialButton
    private lateinit var btnBatterySettings: MaterialButton
    private lateinit var btnViewLogs: MaterialButton
    private lateinit var tvShizukuStatus: TextView
    private lateinit var tvLogicStatus: TextView
    private lateinit var tvGameBackupInfo: TextView
    private lateinit var btnRequestShizuku: MaterialButton
    private lateinit var btnBackupLogic: MaterialButton
    private lateinit var btnPatchOffline: MaterialButton
    private lateinit var btnRestoreLogic: MaterialButton
    private lateinit var etManifestUrl: EditText
    private lateinit var etEd25519PubKey: EditText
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

    private var isPinVisible = false
    private var isBusy = false
    private var isSetupExpanded = true
    private var hasUserToggledSetup = false
    private var isOtaExpanded = false
    private var lastPortsStatus = PortsStatus(false, false, false)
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

    private val portRefreshRunnable = object : Runnable {
        override fun run() {
            refreshPortStatusAsync()
            mainHandler.postDelayed(this, 1500L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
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

        prefs = LauncherPrefs(this)
        bundleManager = ZipBundleManager(this, prefs)
        bundleManager.ensureDirectories()
        gameBundleManager = GameBundleManager(this)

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
        tvBundleInfo = findViewById(R.id.tvBundleInfo)
        tvServerStatus = findViewById(R.id.tvServerStatus)
        tvServerSubtitle = findViewById(R.id.tvServerSubtitle)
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
        tvShizukuStatus = findViewById(R.id.tvShizukuStatus)
        tvLogicStatus = findViewById(R.id.tvLogicStatus)
        tvGameBackupInfo = findViewById(R.id.tvGameBackupInfo)
        btnRequestShizuku = findViewById(R.id.btnRequestShizuku)
        btnBackupLogic = findViewById(R.id.btnBackupLogic)
        btnPatchOffline = findViewById(R.id.btnPatchOffline)
        btnRestoreLogic = findViewById(R.id.btnRestoreLogic)
        etManifestUrl = findViewById(R.id.etManifestUrl)
        etEd25519PubKey = findViewById(R.id.etEd25519PubKey)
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

        tvVersionBadge.text = resolveVersionLabel()
        prefs.getOrCreateAdminPin()
        renderPinDisplay()
        etManifestUrl.setText(prefs.getCustomManifestUrl())
        etEd25519PubKey.setText(prefs.getEd25519PublicKey())
        updateOtaBadge()
        refreshBundleLabel()
        applyPortsStatus(lastPortsStatus)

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
    }

    override fun onResume() {
        super.onResume()
        refreshBundleLabel()
        refreshGameBundleStatusAsync()
        mainHandler.post(portRefreshRunnable)
    }

    override fun onPause() {
        mainHandler.removeCallbacks(portRefreshRunnable)
        super.onPause()
    }

    override fun onDestroy() {
        if (gameBundleManager.isShizukuMode()) {
            Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
            Shizuku.removeBinderReceivedListener(shizukuBinderReceivedListener)
            Shizuku.removeBinderDeadListener(shizukuBinderDeadListener)
        }
        gameBundleManager.release()
        ioExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun resolveVersionLabel(): String {
        return try {
            val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(packageName, 0)
            }
            val ver = pkgInfo.versionName ?: "0.5.0"
            if (ver.startsWith("v", ignoreCase = true)) ver else "v$ver"
        } catch (_: Exception) {
            "v0.5.0"
        }
    }

    private fun renderPinDisplay() {
        val pin = prefs.getOrCreateAdminPin()
        tvPin.text = if (isPinVisible) pin else "••••••"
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
            btnBackupLogic.isEnabled = false
            btnPatchOffline.isEnabled = false
            btnRestoreLogic.isEnabled = false
        } else {
            btnImportZip.isEnabled = true
            applyPortsStatus(lastPortsStatus)
            lastGameSnapshot?.let { applyGameBundleSnapshot(it) }
        }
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
            tvSetupTitle.text = getString(
                if (isSetupExpanded) R.string.setup_title else R.string.setup_ready_summary,
            )
        } else {
            tvSetupBadge.text = getString(R.string.setup_badge_steps, completedSteps)
            tvSetupBadge.setBackgroundResource(R.drawable.bg_pill_yellow)
            tvSetupBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_yellow))
            tvSetupTitle.text = getString(R.string.setup_title)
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
        ServerForegroundService.start(this, prefs.getOrCreateAdminPin(), PortProbe.ADMIN_PORT)
        ioExecutor.execute {
            try {
                val status = PortProbe.waitForAllPorts(timeoutMs = 10_000L)
                mainHandler.post {
                    lastPortsStatus = status
                    setBusy(false)
                    if (status.allUp) {
                        showStatusBanner("Offline server is running. You can open the game or Account Manager.", status = BannerStatus.SUCCESS)
                    } else {
                        showStatusBanner("Server took longer than expected to start. Check View Logs for details.", status = BannerStatus.ERROR)
                    }
                }
            } catch (t: Throwable) {
                mainHandler.post {
                    setBusy(false)
                    showStatusBanner("Failed to start server: ${t.message}", status = BannerStatus.ERROR)
                }
            }
        }
    }

    private fun stopServerWithCheck() {
        if (isBusy) return
        setBusy(true)
        showStatusBanner("Stopping offline server…")
        ServerForegroundService.stop(this)
        ioExecutor.execute {
            try {
                waitUntilPortsDown(5000L)
                val status = PortProbe.checkAll()
                mainHandler.post {
                    lastPortsStatus = status
                    setBusy(false)
                    if (!status.login3000 && !status.game4000 && !status.admin) {
                        showStatusBanner("Offline server stopped.")
                    } else {
                        showStatusBanner("Stop requested; some services are still shutting down.")
                    }
                }
            } catch (t: Throwable) {
                mainHandler.post {
                    setBusy(false)
                    showStatusBanner("Error stopping server: ${t.message}", status = BannerStatus.ERROR)
                }
            }
        }
    }

    private fun handleZipImport(uri: Uri) {
        if (isBusy) return
        setBusy(true)
        showStatusBanner("Checking and extracting server package…")
        ioExecutor.execute {
            try {
                val wasRunning = PortProbe.checkAll().allUp
                if (wasRunning) {
                    ServerForegroundService.stop(this)
                    waitUntilPortsDown(5000L)
                }

                val imported = bundleManager.importZipFromUri(uri)
                mainHandler.post {
                    refreshBundleLabel()
                    updateSetupSummaryHeader()
                    showStatusBanner("Server package installed. Starting server…")
                }

                ServerForegroundService.start(this, prefs.getOrCreateAdminPin(), PortProbe.ADMIN_PORT)
                val status = PortProbe.waitForAllPorts(timeoutMs = 10_000L)
                if (status.allUp) {
                    mainHandler.post {
                        lastPortsStatus = status
                        setBusy(false)
                        if (!hasUserToggledSetup) {
                            lastGameSnapshot?.let { applyGameBundleSnapshot(it) }
                        }
                        showStatusBanner(
                            "Server package ready (${imported.metadata.fileName}). All services are running.",
                            status = BannerStatus.SUCCESS,
                        )
                    }
                } else {
                    ServerForegroundService.stop(this)
                    waitUntilPortsDown(4000L)
                    val rolledBack = bundleManager.rollbackToPrevious()
                    if (rolledBack) {
                        ServerForegroundService.start(this, prefs.getOrCreateAdminPin(), PortProbe.ADMIN_PORT)
                        PortProbe.waitForAllPorts(timeoutMs = 10_000L)
                    }
                    val postStatus = PortProbe.checkAll()
                    mainHandler.post {
                        refreshBundleLabel()
                        lastPortsStatus = postStatus
                        setBusy(false)
                        showStatusBanner(
                            if (rolledBack) {
                                "Server failed to start after import, so it was restored to the previous working package."
                            } else {
                                "Server failed to start after import. Check View Logs for details."
                            },
                            status = BannerStatus.ERROR,
                        )
                    }
                }
            } catch (t: Throwable) {
                mainHandler.post {
                    setBusy(false)
                    showStatusBanner("Package import failed: ${t.message}", status = BannerStatus.ERROR)
                }
            }
        }
    }

    private fun waitUntilPortsDown(timeoutMs: Long) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val s = PortProbe.checkAll()
            if (!s.login3000 && !s.game4000 && !s.admin) return
            Thread.sleep(200L)
        }
    }

    private fun refreshPortStatusAsync() {
        ioExecutor.execute {
            val status = PortProbe.checkAll()
            mainHandler.post {
                applyPortsStatus(status)
            }
        }
    }

    private fun applyPortsStatus(status: PortsStatus) {
        lastPortsStatus = status
        val p3 = if (status.login3000) "ON" else "OFF"
        val p4 = if (status.game4000) "ON" else "OFF"
        val pAdmin = if (status.admin) "ON" else "OFF"
        tvPortsStatus.text = "Ports: 3000: $p3 | 4000: $p4 | ${PortProbe.ADMIN_PORT}: $pAdmin"

        updatePortPill(pillPort3000, dotPort3000, tvPort3000, getString(R.string.port_login), status.login3000)
        updatePortPill(pillPort4000, dotPort4000, tvPort4000, getString(R.string.port_game), status.game4000)
        updatePortPill(pillPortAdmin, dotPortAdmin, tvPortAdmin, getString(R.string.port_admin), status.admin)

        val anyPortUp = status.login3000 || status.game4000 || status.admin
        if (status.allUp) {
            tvServerStatus.text = getString(R.string.status_running)
            tvServerStatus.setBackgroundResource(R.drawable.bg_pill_green)
            tvServerStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_green_text))
            tvServerSubtitle.text = getString(R.string.server_hint_ready)
        } else if (anyPortUp) {
            tvServerStatus.text = getString(R.string.status_partial)
            tvServerStatus.setBackgroundResource(R.drawable.bg_pill_yellow)
            tvServerStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_yellow))
            tvServerSubtitle.text = getString(R.string.server_hint_partial)
        } else {
            tvServerStatus.text = getString(R.string.status_stopped)
            tvServerStatus.setBackgroundResource(R.drawable.bg_pill_neutral)
            tvServerStatus.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            tvServerSubtitle.text = getString(R.string.server_hint_stopped)
        }

        if (!isBusy) {
            when {
                status.admin -> {
                    btnStartServer.visibility = View.GONE
                    btnOpenAdmin.visibility = View.VISIBLE
                    btnStopServer.visibility = View.VISIBLE
                    styleSolidButton(btnOpenAdmin, R.color.accent_primary, R.color.text_primary, enabled = true)
                    styleSolidButton(btnStopServer, R.color.accent_red, R.color.text_primary, enabled = true)
                }
                anyPortUp -> {
                    btnStartServer.visibility = View.GONE
                    btnOpenAdmin.visibility = View.GONE
                    btnStopServer.visibility = View.VISIBLE
                    styleSolidButton(btnStopServer, R.color.accent_red, R.color.text_primary, enabled = true)
                }
                else -> {
                    btnStartServer.visibility = View.VISIBLE
                    btnOpenAdmin.visibility = View.GONE
                    btnStopServer.visibility = View.GONE
                    styleSolidButton(btnStartServer, R.color.accent_primary, R.color.text_primary, enabled = true)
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
            pill.setBackgroundResource(R.drawable.bg_pill_green)
            dot.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.accent_green_text))
            label.text = serviceName
            label.setTextColor(ContextCompat.getColor(this, R.color.accent_green_text))
        } else {
            pill.setBackgroundResource(R.drawable.bg_pill_neutral)
            dot.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.text_muted))
            label.text = serviceName
            label.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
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
                        val sanitized = if (pin.isNotBlank()) content.replace(pin, "••••••") else content
                        copyToClipboard("Server Logs", sanitized)
                    }
                    .setPositiveButton(R.string.dialog_close, null)
                    .show()
            }
        }
    }

    private fun tailLines(file: File, maxLines: Int): String {
        return try {
            val lines = file.readLines(Charsets.UTF_8)
            lines.takeLast(maxLines).joinToString("\n")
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
        val pubKey = etEd25519PubKey.text.toString().trim()
        prefs.setEd25519PublicKey(pubKey)
        updateOtaBadge()
        val sigStatus = if (Ed25519Verifier.isEnabled(pubKey)) "enabled" else "off"
        showStatusBanner("Online update settings saved (signature check: $sigStatus).", status = BannerStatus.SUCCESS)
    }

    private fun updateOtaBadge() {
        val configured = prefs.getCustomManifestUrl().isNotBlank() || prefs.getEd25519PublicKey().isNotBlank()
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
        ioExecutor.execute {
            val result = try {
                action()
            } catch (t: Throwable) {
                GameBundleActionResult(
                    ok = false,
                    message = "Failed: ${t.message}",
                    snapshot = gameBundleManager.getSnapshot(),
                )
            }
            mainHandler.post {
                lastGameSnapshot = result.snapshot
                setBusy(false)
                showStatusBanner(
                    result.message,
                    status = if (result.ok) BannerStatus.SUCCESS else BannerStatus.ERROR,
                )
            }
        }
    }

    private fun refreshGameBundleStatusAsync() {
        ioExecutor.execute {
            val snap = gameBundleManager.getSnapshot()
            mainHandler.post {
                applyGameBundleSnapshot(snap)
            }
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
                    styleSolidButton(btnBackupLogic, R.color.accent_primary, R.color.text_primary, enabled = true)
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
                    styleSolidButton(btnPatchOffline, R.color.accent_green, R.color.text_primary, enabled = true)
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
                        R.color.accent_yellow,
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
