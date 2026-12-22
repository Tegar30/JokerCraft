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
    private lateinit var tvVersionBadge: TextView
    private lateinit var tvBundleInfo: TextView
    private lateinit var tvServerStatus: TextView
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
    private lateinit var tvActionMessage: TextView
    private lateinit var tvShizukuStatus: TextView
    private lateinit var tvLogicStatus: TextView
    private lateinit var tvGameBackupInfo: TextView
    private lateinit var btnRequestShizuku: MaterialButton
    private lateinit var btnBackupLogic: MaterialButton
    private lateinit var btnPatchOffline: MaterialButton
    private lateinit var btnRestoreLogic: MaterialButton
    private lateinit var tvGameActionMessage: TextView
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
    private lateinit var pillPort8080: LinearLayout
    private lateinit var dotPort8080: View
    private lateinit var tvPort8080: TextView

    private var isPinVisible = false
    private var isBusy = false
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
                    setActionMessage(
                        tvGameActionMessage,
                        if (grantResult == PackageManager.PERMISSION_GRANTED) {
                            "Shizuku permission granted."
                        } else {
                            "Shizuku permission denied."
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

        val rootScrollView = findViewById<ScrollView>(R.id.rootScrollView)
        val initialLeft = rootScrollView.paddingLeft
        val initialTop = rootScrollView.paddingTop
        val initialRight = rootScrollView.paddingRight
        val initialBottom = rootScrollView.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(rootScrollView) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            view.setPadding(
                initialLeft + bars.left,
                initialTop + bars.top,
                initialRight + bars.right,
                initialBottom + bars.bottom,
            )
            insets
        }
        ViewCompat.requestApplyInsets(rootScrollView)

        prefs = LauncherPrefs(this)
        bundleManager = ZipBundleManager(this, prefs)
        bundleManager.ensureDirectories()
        gameBundleManager = GameBundleManager(this)

        progressBusy = findViewById(R.id.progressBusy)
        tvVersionBadge = findViewById(R.id.tvVersionBadge)
        tvBundleInfo = findViewById(R.id.tvBundleInfo)
        tvServerStatus = findViewById(R.id.tvServerStatus)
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
        tvActionMessage = findViewById(R.id.tvActionMessage)
        tvShizukuStatus = findViewById(R.id.tvShizukuStatus)
        tvLogicStatus = findViewById(R.id.tvLogicStatus)
        tvGameBackupInfo = findViewById(R.id.tvGameBackupInfo)
        btnRequestShizuku = findViewById(R.id.btnRequestShizuku)
        btnBackupLogic = findViewById(R.id.btnBackupLogic)
        btnPatchOffline = findViewById(R.id.btnPatchOffline)
        btnRestoreLogic = findViewById(R.id.btnRestoreLogic)
        tvGameActionMessage = findViewById(R.id.tvGameActionMessage)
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
        pillPort8080 = findViewById(R.id.pillPort8080)
        dotPort8080 = findViewById(R.id.dotPort8080)
        tvPort8080 = findViewById(R.id.tvPort8080)

        tvVersionBadge.text = resolveVersionLabel()
        prefs.getOrCreateAdminPin()
        renderPinDisplay()
        etManifestUrl.setText(prefs.getCustomManifestUrl())
        etEd25519PubKey.setText(prefs.getEd25519PublicKey())
        updateOtaBadge()
        refreshBundleLabel()
        applyPortsStatus(lastPortsStatus)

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
            runGameBundleAction("Applying offline mode patch...") {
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

    private fun setActionMessage(tv: TextView, message: String?) {
        if (message.isNullOrBlank()) {
            tv.text = ""
            tv.visibility = View.GONE
        } else {
            tv.text = message
            tv.visibility = View.VISIBLE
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
            setActionMessage(
                tvActionMessage,
                "Please import a full ZIP bundle first before starting the server.",
            )
            return
        }
        setBusy(true)
        setActionMessage(tvActionMessage, "Starting server in :server process...")
        ServerForegroundService.start(this, prefs.getOrCreateAdminPin())
        ioExecutor.execute {
            try {
                val status = PortProbe.waitForAllPorts(timeoutMs = 10_000L)
                mainHandler.post {
                    lastPortsStatus = status
                    setBusy(false)
                    setActionMessage(
                        tvActionMessage,
                        if (status.allUp) {
                            "Server active on 127.0.0.1 (3000, 4000, 8080)."
                        } else {
                            "Warning: some ports are not ready within 10 seconds. Check View Log."
                        },
                    )
                }
            } catch (t: Throwable) {
                mainHandler.post {
                    setBusy(false)
                    setActionMessage(tvActionMessage, "Failed to start server: ${t.message}")
                }
            }
        }
    }

    private fun stopServerWithCheck() {
        if (isBusy) return
        setBusy(true)
        setActionMessage(tvActionMessage, "Stopping server service...")
        ServerForegroundService.stop(this)
        ioExecutor.execute {
            try {
                waitUntilPortsDown(5000L)
                val status = PortProbe.checkAll()
                mainHandler.post {
                    lastPortsStatus = status
                    setBusy(false)
                    setActionMessage(
                        tvActionMessage,
                        if (!status.login3000 && !status.game4000 && !status.admin8080) {
                            "Server stopped."
                        } else {
                            "Stop requested; some ports are still shutting down."
                        },
                    )
                }
            } catch (t: Throwable) {
                mainHandler.post {
                    setBusy(false)
                    setActionMessage(tvActionMessage, "Error stopping server: ${t.message}")
                }
            }
        }
    }

    private fun handleZipImport(uri: Uri) {
        if (isBusy) return
        setBusy(true)
        setActionMessage(tvActionMessage, "Validating and extracting ZIP...")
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
                    setActionMessage(
                        tvActionMessage,
                        "${imported.metadata.bundleType} ZIP installed. Starting server & checking ports (10s)...",
                    )
                }

                ServerForegroundService.start(this, prefs.getOrCreateAdminPin())
                val status = PortProbe.waitForAllPorts(timeoutMs = 10_000L)
                if (status.allUp) {
                    mainHandler.post {
                        lastPortsStatus = status
                        setBusy(false)
                        setActionMessage(
                            tvActionMessage,
                            "Import successful (${imported.metadata.fileName}). All ports are active.",
                        )
                    }
                } else {
                    ServerForegroundService.stop(this)
                    waitUntilPortsDown(4000L)
                    val rolledBack = bundleManager.rollbackToPrevious()
                    if (rolledBack) {
                        ServerForegroundService.start(this, prefs.getOrCreateAdminPin())
                        PortProbe.waitForAllPorts(timeoutMs = 10_000L)
                    }
                    val postStatus = PortProbe.checkAll()
                    mainHandler.post {
                        refreshBundleLabel()
                        lastPortsStatus = postStatus
                        setBusy(false)
                        setActionMessage(
                            tvActionMessage,
                            if (rolledBack) {
                                "ERROR: Server failed to bind ports 3000/4000/8080 within 10 seconds. Automatically rolled back to previous version."
                            } else {
                                "ERROR: Server failed to bind ports 3000/4000/8080 within 10 seconds. Check logs for details."
                            },
                        )
                    }
                }
            } catch (t: Throwable) {
                mainHandler.post {
                    setBusy(false)
                    setActionMessage(tvActionMessage, "ZIP import failed: ${t.message}")
                }
            }
        }
    }

    private fun waitUntilPortsDown(timeoutMs: Long) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val s = PortProbe.checkAll()
            if (!s.login3000 && !s.game4000 && !s.admin8080) return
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
        val p8 = if (status.admin8080) "ON" else "OFF"
        tvPortsStatus.text = "Ports: 3000: $p3 | 4000: $p4 | 8080: $p8"

        updatePortPill(pillPort3000, dotPort3000, tvPort3000, "3000", status.login3000)
        updatePortPill(pillPort4000, dotPort4000, tvPort4000, "4000", status.game4000)
        updatePortPill(pillPort8080, dotPort8080, tvPort8080, "8080", status.admin8080)

        val anyPortUp = status.login3000 || status.game4000 || status.admin8080
        if (status.allUp) {
            tvServerStatus.text = "Running"
            tvServerStatus.setBackgroundResource(R.drawable.bg_pill_green)
            tvServerStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_green_text))
        } else if (anyPortUp) {
            tvServerStatus.text = "Partial"
            tvServerStatus.setBackgroundResource(R.drawable.bg_pill_yellow)
            tvServerStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_yellow))
        } else {
            tvServerStatus.text = "Stopped"
            tvServerStatus.setBackgroundResource(R.drawable.bg_pill_neutral)
            tvServerStatus.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
        }

        if (!isBusy) {
            if (anyPortUp) {
                styleSolidButton(btnStartServer, R.color.bg_surface_alt, R.color.text_muted, enabled = false)
                styleSolidButton(btnStopServer, R.color.accent_red, R.color.text_primary, enabled = true)
            } else {
                styleSolidButton(btnStartServer, R.color.accent_primary, R.color.text_primary, enabled = true)
                styleSolidButton(btnStopServer, R.color.bg_surface_alt, R.color.text_muted, enabled = false)
            }

            if (status.admin8080) {
                styleOutlinedButton(
                    btnOpenAdmin,
                    bgColor = R.color.bg_surface_alt,
                    strokeColor = R.color.accent_primary_light,
                    textColor = R.color.accent_primary_light,
                    enabled = true,
                )
            } else {
                styleOutlinedButton(
                    btnOpenAdmin,
                    bgColor = R.color.bg_surface_alt,
                    strokeColor = R.color.border_subtle,
                    textColor = R.color.text_muted,
                    enabled = false,
                )
            }
        }
    }

    private fun updatePortPill(
        pill: LinearLayout,
        dot: View,
        label: TextView,
        port: String,
        isUp: Boolean,
    ) {
        if (isUp) {
            pill.setBackgroundResource(R.drawable.bg_pill_green)
            dot.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.accent_green_text))
            label.text = "$port ON"
            label.setTextColor(ContextCompat.getColor(this, R.color.accent_green_text))
        } else {
            pill.setBackgroundResource(R.drawable.bg_pill_neutral)
            dot.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.text_muted))
            label.text = "$port OFF"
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
            "Active bundle: ${meta.bundleType} (${meta.fileName})"
        } else if (bundleManager.isActiveBundleValid()) {
            "Active bundle: installed"
        } else {
            "Active bundle: not installed (Import ace_server_full_*.zip)"
        }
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
                    .setTitle("Recent Server Logs")
                    .setView(vScroll)
                    .setNeutralButton("Copy Log") { _, _ ->
                        val pin = prefs.getOrCreateAdminPin()
                        val sanitized = if (pin.isNotBlank()) content.replace(pin, "••••••") else content
                        copyToClipboard("Server Logs", sanitized)
                    }
                    .setPositiveButton("Close", null)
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
            setActionMessage(tvActionMessage, "Manifest URL rejected: only https:// scheme is allowed.")
            return
        }
        val pubKey = etEd25519PubKey.text.toString().trim()
        prefs.setEd25519PublicKey(pubKey)
        updateOtaBadge()
        val sigStatus = if (Ed25519Verifier.isEnabled(pubKey)) "enabled" else "disabled (stub)"
        setActionMessage(tvActionMessage, "OTA configuration saved. Ed25519 verification: $sigStatus.")
    }

    private fun updateOtaBadge() {
        val configured = prefs.getCustomManifestUrl().isNotBlank() || prefs.getEd25519PublicKey().isNotBlank()
        if (configured) {
            tvOtaBadge.text = "Configured"
            tvOtaBadge.setBackgroundResource(R.drawable.bg_pill_green)
            tvOtaBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_green_text))
        } else {
            tvOtaBadge.text = "Disabled"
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
                setActionMessage(
                    tvGameActionMessage,
                    "Shizuku is not installed. Please install the Shizuku app first.",
                )
            }
            ShizukuStatus.NOT_RUNNING -> {
                setActionMessage(
                    tvGameActionMessage,
                    "Shizuku is not running. Please enable Shizuku first.",
                )
            }
            ShizukuStatus.PERMISSION_REQUIRED -> {
                setActionMessage(tvGameActionMessage, "Requesting Shizuku permission...")
                gameBundleManager.requestPermission(SHIZUKU_PERM_REQUEST_CODE)
            }
            ShizukuStatus.READY -> {
                setActionMessage(tvGameActionMessage, "Shizuku permission is already granted.")
                refreshGameBundleStatusAsync()
            }
            else -> refreshGameBundleStatusAsync()
        }
    }

    private fun confirmAndBackupOriginal() {
        if (isBusy) return
        if (lastGameSnapshot?.backupFileExists == true) {
            MaterialAlertDialogBuilder(this)
                .setTitle("Overwrite Backup?")
                .setMessage("An original logic.unity3d backup already exists. Overwrite it with the current game file?")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Overwrite") { _, _ ->
                    runGameBundleAction("Creating original logic.unity3d backup...") {
                        gameBundleManager.backupOriginal()
                    }
                }
                .show()
        } else {
            runGameBundleAction("Creating original logic.unity3d backup...") {
                gameBundleManager.backupOriginal()
            }
        }
    }

    private fun confirmAndRestoreOriginal() {
        if (isBusy) return
        MaterialAlertDialogBuilder(this)
            .setTitle("Restore Original?")
            .setMessage("This will replace the current logic.unity3d with your saved original backup.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Restore") { _, _ ->
                runGameBundleAction("Restoring original logic.unity3d...") {
                    gameBundleManager.restoreOriginal()
                }
            }
            .show()
    }

    private fun runGameBundleAction(progressText: String, action: () -> GameBundleActionResult) {
        if (isBusy) return
        setBusy(true)
        setActionMessage(tvGameActionMessage, progressText)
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
                setActionMessage(tvGameActionMessage, result.message)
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
            snap.shizukuStatus == ShizukuStatus.LEGACY_READY ||
            !gameBundleManager.isShizukuMode()
        btnRequestShizuku.visibility = if (hidePermBtn) View.GONE else View.VISIBLE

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
