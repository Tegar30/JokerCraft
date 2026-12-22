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
import dev.localbridge.launcher.R
import dev.localbridge.launcher.bundle.ZipBundleManager
import dev.localbridge.launcher.crypto.Ed25519Verifier
import dev.localbridge.launcher.data.LauncherPrefs
import dev.localbridge.launcher.net.PortProbe
import dev.localbridge.launcher.net.PortsStatus
import dev.localbridge.launcher.service.ServerForegroundService
import java.io.File
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {
    private lateinit var prefs: LauncherPrefs
    private lateinit var bundleManager: ZipBundleManager
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var tvBundleInfo: TextView
    private lateinit var tvServerStatus: TextView
    private lateinit var tvPortsStatus: TextView
    private lateinit var tvPin: TextView
    private lateinit var tvActionMessage: TextView
    private lateinit var etManifestUrl: EditText
    private lateinit var etEd25519PubKey: EditText

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { _ -> }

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

        prefs = LauncherPrefs(this)
        bundleManager = ZipBundleManager(this, prefs)
        bundleManager.ensureDirectories()

        tvBundleInfo = findViewById(R.id.tvBundleInfo)
        tvServerStatus = findViewById(R.id.tvServerStatus)
        tvPortsStatus = findViewById(R.id.tvPortsStatus)
        tvPin = findViewById(R.id.tvPin)
        tvActionMessage = findViewById(R.id.tvActionMessage)
        etManifestUrl = findViewById(R.id.etManifestUrl)
        etEd25519PubKey = findViewById(R.id.etEd25519PubKey)

        val pin = prefs.getOrCreateAdminPin()
        tvPin.text = "PIN Admin: $pin"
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
            tvActionMessage.text = "Menghentikan layanan server..."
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

        requestNotificationPermissionIfNeeded()
    }

    override fun onResume() {
        super.onResume()
        refreshBundleLabel()
        mainHandler.post(portRefreshRunnable)
    }

    override fun onPause() {
        mainHandler.removeCallbacks(portRefreshRunnable)
        super.onPause()
    }

    override fun onDestroy() {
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
            tvActionMessage.text = "Import paket full ZIP terlebih dahulu sebelum menyalakan server."
            return
        }
        tvActionMessage.text = "Menyalakan server di proses :server..."
        ServerForegroundService.start(this, prefs.getOrCreateAdminPin())
        ioExecutor.execute {
            val status = PortProbe.waitForAllPorts(timeoutMs = 10_000L)
            mainHandler.post {
                applyPortsStatus(status)
                tvActionMessage.text = if (status.allUp) {
                    "Server aktif pada 127.0.0.1 (3000, 4000, 8080)."
                } else {
                    "Peringatan: sebagian port belum siap dalam 10 detik. Cek dbg.log."
                }
            }
        }
    }

    private fun handleZipImport(uri: Uri) {
        tvActionMessage.text = "Memvalidasi dan mengekstrak ZIP..."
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
                    tvActionMessage.text = "ZIP ${imported.metadata.bundleType} terpasang. Menyalakan server & cek port (10d)..."
                }

                ServerForegroundService.start(this, prefs.getOrCreateAdminPin())
                val status = PortProbe.waitForAllPorts(timeoutMs = 10_000L)
                if (status.allUp) {
                    mainHandler.post {
                        applyPortsStatus(status)
                        tvActionMessage.text = "Import sukses (${imported.metadata.fileName}). Semua port aktif."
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
                            "ERROR: Server gagal mengikat port 3000/4000/8080 dalam 10 detik. Otomatis rollback ke versi sebelumnya."
                        } else {
                            "ERROR: Server gagal mengikat port 3000/4000/8080 dalam 10 detik. Cek log untuk detail."
                        }
                    }
                }
            } catch (t: Throwable) {
                mainHandler.post {
                    tvActionMessage.text = "Import ZIP gagal: ${t.message}"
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
        tvPortsStatus.text = "3000: $p3 | 4000: $p4 | 8080: $p8"
        if (status.allUp) {
            tvServerStatus.text = "Status: Aktif (127.0.0.1)"
            tvServerStatus.setTextColor(ContextCompat.getColor(this, R.color.status_ok))
        } else {
            tvServerStatus.text = "Status: Berhenti / Belum Lengkap"
            tvServerStatus.setTextColor(ContextCompat.getColor(this, R.color.status_warn))
        }
    }

    private fun refreshBundleLabel() {
        val meta = prefs.getBundleMetadata()
        tvBundleInfo.text = if (bundleManager.isActiveBundleValid() && meta != null) {
            "Paket aktif: ${meta.bundleType} (${meta.fileName}, sha256=${meta.sha256.take(12)}...)"
        } else if (bundleManager.isActiveBundleValid()) {
            "Paket aktif: terpasang"
        } else {
            "Paket aktif: belum terpasang (Import ace_server_full_*.zip)"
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
                append("=== dbg.log (120 baris terakhir) ===\n")
                if (dbgLog.isFile) {
                    append(tailLines(dbgLog, 120))
                } else {
                    append("(dbg.log belum dibuat)")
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
                    .setTitle("Log Server Terbaru")
                    .setView(scroll)
                    .setPositiveButton("Tutup", null)
                    .show()
            }
        }
    }

    private fun tailLines(file: File, maxLines: Int): String {
        return try {
            val lines = file.readLines(Charsets.UTF_8)
            lines.takeLast(maxLines).joinToString("\n")
        } catch (e: Exception) {
            "Gagal membaca ${file.name}: ${e.message}"
        }
    }

    private fun saveOtaSettings() {
        val urlOk = prefs.setCustomManifestUrl(etManifestUrl.text.toString())
        if (!urlOk) {
            tvActionMessage.text = "Manifest URL ditolak: hanya skema https:// yang diizinkan."
            return
        }
        val pubKey = etEd25519PubKey.text.toString().trim()
        prefs.setEd25519PublicKey(pubKey)
        val sigStatus = if (Ed25519Verifier.isEnabled(pubKey)) "aktif" else "nonaktif (stub)"
        tvActionMessage.text = "Konfigurasi OTA disimpan. Verifikasi Ed25519: $sigStatus."
    }

    private fun copyToClipboard(label: String, value: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, value))
        Toast.makeText(this, "$label disalin", Toast.LENGTH_SHORT).show()
    }
}
