package dev.localbridge.launcher.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.widget.Button
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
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

    private lateinit var tvBundleInfo: TextView
    private lateinit var tvServerStatus: TextView
    private lateinit var tvPortsStatus: TextView
    private lateinit var tvPin: TextView
    private lateinit var tvActionMessage: TextView
    private lateinit var tvShizukuStatus: TextView
    private lateinit var tvLogicStatus: TextView
    private lateinit var tvGameBackupInfo: TextView
    private lateinit var tvGameActionMessage: TextView
    private lateinit var etManifestUrl: EditText
    private lateinit var etEd25519PubKey: EditText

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
                    tvGameActionMessage.text = if (grantResult == PackageManager.PERMISSION_GRANTED) {
                        "Shizuku permission granted."
                    } else {
                        "Shizuku permission denied."
                    }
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
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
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

        tvBundleInfo = findViewById(R.id.tvBundleInfo)
        tvServerStatus = findViewById(R.id.tvServerStatus)
        tvPortsStatus = findViewById(R.id.tvPortsStatus)
        tvPin = findViewById(R.id.tvPin)
        tvActionMessage = findViewById(R.id.tvActionMessage)
        tvShizukuStatus = findViewById(R.id.tvShizukuStatus)
        tvLogicStatus = findViewById(R.id.tvLogicStatus)
        tvGameBackupInfo = findViewById(R.id.tvGameBackupInfo)
        tvGameActionMessage = findViewById(R.id.tvGameActionMessage)
        etManifestUrl = findViewById(R.id.etManifestUrl)
        etEd25519PubKey = findViewById(R.id.etEd25519PubKey)

        val pin = prefs.getOrCreateAdminPin()
        tvPin.text = "Admin PIN: $pin"
        etManifestUrl.setText(prefs.getCustomManifestUrl())
        etEd25519PubKey.setText(prefs.getEd25519PublicKey())
        refreshBundleLabel()

        findViewById<Button>(R.id.btnCopyPin).setOnClickListener {
            copyToClipboard("Admin PIN", prefs.getOrCreateAdminPin())
        }
        findViewById<Button>(R.id.btnStartServer).setOnClickListener {
            startServerWithCheck()
        }
        findViewById<Button>(R.id.btnStopServer).setOnClickListener {
            ServerForegroundService.stop(this)
            tvActionMessage.text = "Stopping server service..."
        }
        findViewById<Button>(R.id.btnOpenAdmin).setOnClickListener {
            startActivity(Intent(this, AdminWebViewActivity::class.java))
        }
        findViewById<Button>(R.id.btnImportZip).setOnClickListener {
            zipPickerLauncher.launch(arrayOf("application/zip", "application/x-zip-compressed", "*/*"))
        }
        findViewById<Button>(R.id.btnBatterySettings).setOnClickListener {
            openBatteryUnrestrictedSettings()
        }
        findViewById<Button>(R.id.btnViewLogs).setOnClickListener {
            showRecentLogsDialog()
        }
        findViewById<Button>(R.id.btnSaveOtaSettings).setOnClickListener {
            saveOtaSettings()
        }
        findViewById<Button>(R.id.btnRequestShizuku).setOnClickListener {
            requestGameAccessPermission()
        }
        findViewById<Button>(R.id.btnBackupLogic).setOnClickListener {
            runGameBundleAction("Creating original logic.unity3d backup...") {
                gameBundleManager.backupOriginal()
            }
        }
        findViewById<Button>(R.id.btnPatchOffline).setOnClickListener {
            runGameBundleAction("Applying offline mode patch...") {
                gameBundleManager.applyOfflinePatch()
            }
        }
        findViewById<Button>(R.id.btnRestoreLogic).setOnClickListener {
            runGameBundleAction("Restoring original logic.unity3d...") {
                gameBundleManager.restoreOriginal()
            }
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
        if (!bundleManager.isActiveBundleValid()) {
            tvActionMessage.text = "Please import a full ZIP bundle first before starting the server."
            return
        }
        tvActionMessage.text = "Starting server in :server process..."
        ServerForegroundService.start(this, prefs.getOrCreateAdminPin())
        ioExecutor.execute {
            val status = PortProbe.waitForAllPorts(timeoutMs = 10_000L)
            mainHandler.post {
                applyPortsStatus(status)
                tvActionMessage.text = if (status.allUp) {
                    "Server active on 127.0.0.1 (3000, 4000, 8080)."
                } else {
                    "Warning: some ports are not ready within 10 seconds. Check dbg.log."
                }
            }
        }
    }

    private fun handleZipImport(uri: Uri) {
        tvActionMessage.text = "Validating and extracting ZIP..."
        ioExecutor.execute {
            val wasRunning = PortProbe.checkAll().allUp
            if (wasRunning) {
                ServerForegroundService.stop(this)
                waitUntilPortsDown(5000L)
            }

            try {
                val imported = bundleManager.importZipFromUri(uri)
                mainHandler.post {
                    refreshBundleLabel()
                    tvActionMessage.text = "${imported.metadata.bundleType} ZIP installed. Starting server & checking ports (10s)..."
                }

                ServerForegroundService.start(this, prefs.getOrCreateAdminPin())
                val status = PortProbe.waitForAllPorts(timeoutMs = 10_000L)
                if (status.allUp) {
                    mainHandler.post {
                        applyPortsStatus(status)
                        tvActionMessage.text = "Import successful (${imported.metadata.fileName}). All ports are active."
                    }
                } else {
                    ServerForegroundService.stop(this)
                    waitUntilPortsDown(4000L)
                    val rolledBack = bundleManager.rollbackToPrevious()
                    if (rolledBack) {
                        ServerForegroundService.start(this, prefs.getOrCreateAdminPin())
                        PortProbe.waitForAllPorts(timeoutMs = 10_000L)
                    }
                    mainHandler.post {
                        refreshBundleLabel()
                        tvActionMessage.text = if (rolledBack) {
                            "ERROR: Server failed to bind ports 3000/4000/8080 within 10 seconds. Automatically rolled back to previous version."
                        } else {
                            "ERROR: Server failed to bind ports 3000/4000/8080 within 10 seconds. Check logs for details."
                        }
                    }
                }
            } catch (t: Throwable) {
                mainHandler.post {
                    tvActionMessage.text = "ZIP import failed: ${t.message}"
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
        val p3 = if (status.login3000) "ON" else "OFF"
        val p4 = if (status.game4000) "ON" else "OFF"
        val p8 = if (status.admin8080) "ON" else "OFF"
        tvPortsStatus.text = "Ports: 3000: $p3 | 4000: $p4 | 8080: $p8"
        if (status.allUp) {
            tvServerStatus.text = "Status: Active (127.0.0.1)"
            tvServerStatus.setTextColor(ContextCompat.getColor(this, R.color.status_ok))
        } else {
            tvServerStatus.text = "Status: Stopped / Incomplete"
            tvServerStatus.setTextColor(ContextCompat.getColor(this, R.color.status_warn))
        }
    }

    private fun refreshBundleLabel() {
        val meta = prefs.getBundleMetadata()
        tvBundleInfo.text = if (bundleManager.isActiveBundleValid() && meta != null) {
            "Active bundle: ${meta.bundleType} (${meta.fileName}, sha256=${meta.sha256.take(12)}...)"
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
                    setPadding(32, 24, 32, 24)
                    setTextIsSelectable(true)
                }
                val scroll = ScrollView(this).apply { addView(tv) }
                AlertDialog.Builder(this)
                    .setTitle("Recent Server Logs")
                    .setView(scroll)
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
            tvActionMessage.text = "Manifest URL rejected: only https:// scheme is allowed."
            return
        }
        val pubKey = etEd25519PubKey.text.toString().trim()
        prefs.setEd25519PublicKey(pubKey)
        val sigStatus = if (Ed25519Verifier.isEnabled(pubKey)) "enabled" else "disabled (stub)"
        tvActionMessage.text = "OTA configuration saved. Ed25519 verification: $sigStatus."
    }

    private fun requestGameAccessPermission() {
        if (!gameBundleManager.isShizukuMode()) {
            legacyStoragePermissionLauncher.launch(
                arrayOf(
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE,
                )
            )
            return
        }
        when (gameBundleManager.checkBackendStatus()) {
            ShizukuStatus.NOT_INSTALLED -> {
                tvGameActionMessage.text = "Shizuku is not installed. Please install the Shizuku app first."
            }
            ShizukuStatus.NOT_RUNNING -> {
                tvGameActionMessage.text = "Shizuku is not running. Please enable Shizuku first."
            }
            ShizukuStatus.PERMISSION_REQUIRED -> {
                tvGameActionMessage.text = "Requesting Shizuku permission..."
                gameBundleManager.requestPermission(SHIZUKU_PERM_REQUEST_CODE)
            }
            ShizukuStatus.READY -> {
                tvGameActionMessage.text = "Shizuku permission is already granted."
                refreshGameBundleStatusAsync()
            }
            else -> refreshGameBundleStatusAsync()
        }
    }

    private fun runGameBundleAction(progressText: String, action: () -> GameBundleActionResult) {
        tvGameActionMessage.text = progressText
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
                applyGameBundleSnapshot(result.snapshot)
                tvGameActionMessage.text = result.message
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
        val shizukuText = when (snap.shizukuStatus) {
            ShizukuStatus.NOT_INSTALLED -> "Shizuku: not installed"
            ShizukuStatus.NOT_RUNNING -> "Shizuku: not running"
            ShizukuStatus.PERMISSION_REQUIRED -> "Shizuku: permission needed"
            ShizukuStatus.READY -> "Shizuku: ready"
            ShizukuStatus.LEGACY_PERMISSION_REQUIRED -> "Storage access (API <= 29): permission needed"
            ShizukuStatus.LEGACY_READY -> "Storage access (API <= 29): ready"
        }
        tvShizukuStatus.text = shizukuText
        val shizukuOk = snap.shizukuStatus == ShizukuStatus.READY ||
            snap.shizukuStatus == ShizukuStatus.LEGACY_READY
        tvShizukuStatus.setTextColor(
            ContextCompat.getColor(this, if (shizukuOk) R.color.status_ok else R.color.status_warn)
        )

        val logicText = when (snap.logicStatus) {
            LogicFileStatus.ORIGINAL -> "logic.unity3d: original (${snap.targetFileInfo.sizeBytes} bytes)"
            LogicFileStatus.OFFLINE_PATCHED -> "logic.unity3d: offline mode (${snap.targetFileInfo.sizeBytes} bytes)"
            LogicFileStatus.UNKNOWN_MODIFIED -> "logic.unity3d: modified (${snap.targetFileInfo.sizeBytes} bytes)"
            LogicFileStatus.MISSING -> "logic.unity3d: not found in game folder"
            LogicFileStatus.UNREADABLE -> "logic.unity3d: unreadable"
        }
        tvLogicStatus.text = logicText

        val meta = snap.backupMetadata
        tvGameBackupInfo.text = if (snap.backupFileExists && meta != null) {
            val timeStr = SimpleDateFormat("dd/MM HH:mm", Locale.US).format(Date(meta.backedUpAtEpochMs))
            val verStr = if (meta.gameVersionCode > 0L) meta.gameVersionCode.toString() else "?"
            "Original backup: available (vCode $verStr, $timeStr)"
        } else {
            "Original backup: not found"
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
