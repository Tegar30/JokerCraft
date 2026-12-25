package dev.localbridge.launcher.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.Process
import androidx.core.app.NotificationCompat
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import dev.localbridge.launcher.R
import dev.localbridge.launcher.data.LauncherPrefs
import dev.localbridge.launcher.net.PortProbe
import dev.localbridge.launcher.ui.MainActivity
import java.io.File
import java.util.concurrent.Executors

class ServerForegroundService : Service() {
    private val executor = Executors.newSingleThreadExecutor()
    private var wakeLock: PowerManager.WakeLock? = null

    @Volatile
    private var isStopping = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopServerAndTerminateProcess()
                return START_NOT_STICKY
            }
            ACTION_START, null -> {
                val intentPin = intent?.getStringExtra(EXTRA_ADMIN_PIN)
                val intentAdminPort = intent?.getIntExtra(EXTRA_ADMIN_PORT, -1)?.takeIf { it in 1..65535 }
                val intentCdnPort = intent?.getIntExtra(EXTRA_CDN_PORT, -1)?.takeIf { it in 1..65535 }
                startAsForeground()
                acquireWakeLock()
                executor.execute {
                    bootPythonServer(intentPin, intentAdminPort, intentCdnPort)
                }
                return START_NOT_STICKY
            }
            else -> return START_NOT_STICKY
        }
    }

    private fun startAsForeground() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            100,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val stopIntent = Intent(this, ServerForegroundService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this,
            101,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(getString(R.string.notif_text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPending)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                getString(R.string.action_stop),
                stopPending,
            )
            .build()
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = getString(R.string.notif_channel_desc)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Exception) {
        } finally {
            wakeLock = null
        }
    }

    private fun bootPythonServer(
        intentPin: String? = null,
        intentAdminPort: Int? = null,
        intentCdnPort: Int? = null,
    ) {
        if (isStopping) return
        val codeDir = File(filesDir, "server_code/active")
        val dataDir = File(filesDir, "user_data")
        dataDir.mkdirs()
        clearLastStartError(dataDir)
        val resolvedAdminPort = intentAdminPort ?: PortProbe.ADMIN_PORT
        val resolvedCdnPort = intentCdnPort ?: PortProbe.CDN_PORT

        if (!File(codeDir, "offline_server.py").isFile) {
            val msg = "offline_server.py not found in ${codeDir.absolutePath}"
            appendServiceLog(dataDir, "ERROR: $msg")
            writeLastStartError(dataDir, "Server package is incomplete: $msg")
            stopServerAndTerminateProcess()
            return
        }

        try {
            if (!Python.isStarted()) {
                Python.start(AndroidPlatform(this))
            }
            val py = Python.getInstance()
            val bridge = py.getModule("launcher_bridge")
            val pin = intentPin?.takeIf { it.length == 6 && it.all { ch -> ch in '0'..'9' } }
                ?: LauncherPrefs(this).readAdminPinFromFileOnly()
                ?: ""
            val resultJson = bridge.callAttr(
                "start_embedded_server",
                codeDir.absolutePath,
                dataDir.absolutePath,
                pin,
                resolvedAdminPort,
                resolvedCdnPort,
            ).toString()
            appendServiceLog(dataDir, "STARTED: $resultJson")
            val failedPorts = buildList {
                if (Regex("\"admin_port\"\\s*:\\s*null").containsMatchIn(resultJson)) {
                    add(resolvedAdminPort)
                }
                if (Regex("\"cdn_port\"\\s*:\\s*null").containsMatchIn(resultJson)) {
                    add(resolvedCdnPort)
                }
            }
            if (failedPorts.isNotEmpty()) {
                val friendlyMsg = formatPortUnavailableMessage(failedPorts)
                appendServiceLog(dataDir, "START_FAILED: Failed to bind port(s) ${failedPorts.joinToString(", ")}")
                writeLastStartError(dataDir, friendlyMsg)
                stopServerAndTerminateProcess()
            }
        } catch (t: Throwable) {
            val rawError = buildErrorChainText(t)
            val friendlyMsg = formatStartFailureMessage(rawError, resolvedAdminPort, resolvedCdnPort)
            appendServiceLog(dataDir, "START_FAILED: ${t.javaClass.simpleName}: ${t.message} | $friendlyMsg")
            writeLastStartError(dataDir, friendlyMsg)
            stopServerAndTerminateProcess()
        }
    }

    private fun stopServerAndTerminateProcess() {
        if (isStopping) return
        isStopping = true
        executor.execute {
            val dataDir = File(filesDir, "user_data")
            try {
                if (Python.isStarted()) {
                    Python.getInstance().getModule("launcher_bridge").callAttr("stop_embedded_server")
                }
                appendServiceLog(dataDir, "STOPPED cleanly")
            } catch (t: Throwable) {
                appendServiceLog(dataDir, "STOP_ERR: ${t.message}")
            } finally {
                releaseWakeLock()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                } else {
                    @Suppress("DEPRECATION")
                    stopForeground(true)
                }
                stopSelf()
                // Kill isolated :server process so next start loads a fresh sys.modules state
                Process.killProcess(Process.myPid())
            }
        }
    }

    private fun appendServiceLog(dataDir: File, line: String) {
        try {
            val logFile = File(dataDir, "launcher_service.log")
            logFile.appendText("${System.currentTimeMillis()} $line\n", Charsets.UTF_8)
        } catch (_: Exception) {
        }
    }

    private fun clearLastStartError(dataDir: File) {
        try {
            File(dataDir, LAST_START_ERROR_FILE).delete()
        } catch (_: Exception) {
        }
    }

    private fun writeLastStartError(dataDir: File, message: String) {
        try {
            File(dataDir, LAST_START_ERROR_FILE).writeText(message, Charsets.UTF_8)
        } catch (_: Exception) {
        }
    }

    private fun buildErrorChainText(t: Throwable): String {
        val parts = mutableListOf<String>()
        var cur: Throwable? = t
        var depth = 0
        while (cur != null && depth < 6) {
            val msg = cur.message?.trim()
            if (!msg.isNullOrEmpty()) {
                parts.add(msg)
            }
            cur = cur.cause
            depth++
        }
        return parts.joinToString(" | ")
    }

    override fun onTimeout(startId: Int) {
        appendServiceLog(File(filesDir, "user_data"), "FGS_TIMEOUT(startId=$startId)")
        stopServerAndTerminateProcess()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        appendServiceLog(File(filesDir, "user_data"), "FGS_TIMEOUT(startId=$startId, fgsType=$fgsType)")
        stopServerAndTerminateProcess()
    }

    override fun onDestroy() {
        releaseWakeLock()
        executor.shutdownNow()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "dev.localbridge.launcher.action.START"
        const val ACTION_STOP = "dev.localbridge.launcher.action.STOP"
        const val EXTRA_ADMIN_PIN = "dev.localbridge.launcher.extra.ADMIN_PIN"
        const val EXTRA_ADMIN_PORT = "dev.localbridge.launcher.extra.ADMIN_PORT"
        const val EXTRA_CDN_PORT = "dev.localbridge.launcher.extra.CDN_PORT"
        const val LAST_START_ERROR_FILE = "last_start_error.txt"
        private const val CHANNEL_ID = "local_server_channel"
        private const val NOTIFICATION_ID = 4101
        private const val WAKE_LOCK_TAG = "LocalServerLauncher::ServerWakeLock"

        fun formatStartFailureMessage(
            rawError: String?,
            adminPort: Int = PortProbe.ADMIN_PORT,
            cdnPort: Int = PortProbe.CDN_PORT,
        ): String {
            val text = rawError?.trim().orEmpty()
            val isBindConflict = text.contains("EADDRINUSE", ignoreCase = true) ||
                text.contains("Address already in use", ignoreCase = true) ||
                text.contains("Errno 98", ignoreCase = true) ||
                text.contains("Errno 48", ignoreCase = true) ||
                text.contains("WinError 10048", ignoreCase = true) ||
                text.contains("bind", ignoreCase = true)
            if (isBindConflict) {
                val detectedPort = detectPortFromError(text, adminPort, cdnPort)
                val portLabel = detectedPort?.toString() ?: "3000, 4000, $adminPort, or $cdnPort"
                return "Port $portLabel is already in use or could not be opened. Close any other app or server using port $portLabel, then try again."
            }
            if (text.isBlank()) {
                return "Server failed to start (ports 3000, 4000, $adminPort, or $cdnPort). Check View Logs for details."
            }
            val firstLine = text.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
            return "Server failed to start: $firstLine. Check View Logs for details."
        }

        fun formatPortUnavailableMessage(failedPorts: List<Int>): String {
            if (failedPorts.isEmpty()) {
                return "Server took longer than expected to start. Check View Logs for details."
            }
            val portsText = failedPorts.distinct().joinToString(", ")
            return "Could not open port $portsText (already in use or blocked). Close any other app using port $portsText, or check View Logs for details."
        }

        private fun detectPortFromError(text: String, adminPort: Int, cdnPort: Int): Int? {
            val knownPorts = listOf(3000, 4000, adminPort, cdnPort).distinct()
            for (p in knownPorts) {
                if (Regex("\\b$p\\b").containsMatchIn(text)) {
                    return p
                }
            }
            val portMatch = Regex("(?:port\\s+|:)(\\d{2,5})\\b", RegexOption.IGNORE_CASE).find(text)
            val parsed = portMatch?.groupValues?.getOrNull(1)?.toIntOrNull()
            return parsed?.takeIf { it in 1..65535 }
        }

        fun start(
            context: Context,
            adminPin: String? = null,
            adminPort: Int = PortProbe.ADMIN_PORT,
            cdnPort: Int = PortProbe.CDN_PORT,
        ) {
            val intent = Intent(context, ServerForegroundService::class.java).apply {
                action = ACTION_START
                if (!adminPin.isNullOrBlank()) {
                    putExtra(EXTRA_ADMIN_PIN, adminPin)
                }
                putExtra(EXTRA_ADMIN_PORT, adminPort)
                putExtra(EXTRA_CDN_PORT, cdnPort)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, ServerForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }
}
