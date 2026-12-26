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
import dev.localbridge.launcher.game.GameResourceChecker
import dev.localbridge.launcher.net.PortProbe
import dev.localbridge.launcher.ui.MainActivity
import dev.localbridge.launcher.util.FileOps
import java.io.File
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class ServerForegroundService : Service() {
    private val executor = Executors.newSingleThreadExecutor()
    private val auditExecutor = Executors.newSingleThreadExecutor()
    private var wakeLock: PowerManager.WakeLock? = null

    @Volatile
    private var isStopping = false

    @Volatile
    private var isServerRunning = false

    private val isAuditInFlight = AtomicBoolean(false)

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
                val intentUseLocalCdn = if (intent != null && intent.hasExtra(EXTRA_USE_LOCAL_CDN)) {
                    intent.getBooleanExtra(EXTRA_USE_LOCAL_CDN, true)
                } else {
                    null
                }
                startAsForeground()
                acquireWakeLock()
                executor.execute {
                    bootPythonServer(intentPin, intentAdminPort, intentCdnPort, intentUseLocalCdn)
                }
                return START_NOT_STICKY
            }
            ACTION_RUN_DATA_AUDIT -> {
                if (isServerRunning && !isStopping && Python.isStarted()) {
                    val codeDir = File(filesDir, "server_code/active")
                    val dataDir = File(filesDir, "user_data")
                    scheduleDataAuditBestEffort(codeDir, dataDir)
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
        intentUseLocalCdn: Boolean? = null,
    ) {
        if (isStopping) return
        val codeDir = File(filesDir, "server_code/active")
        val dataDir = File(filesDir, "user_data")
        dataDir.mkdirs()
        clearLastStartError(dataDir)
        val resolvedAdminPort = intentAdminPort ?: PortProbe.ADMIN_PORT
        val resolvedCdnPort = intentCdnPort ?: PortProbe.CDN_PORT
        val resolvedUseLocalCdn = intentUseLocalCdn ?: LauncherPrefs(this).getUseLocalCdn()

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
                resolvedUseLocalCdn,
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
            } else {
                isServerRunning = true
                scheduleDataAuditBestEffort(codeDir, dataDir)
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
        isServerRunning = false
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
        appendServiceLogLine(dataDir, line)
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

    private fun scheduleDataAuditBestEffort(codeDir: File, dataDir: File) {
        if (!isAuditInFlight.compareAndSet(false, true)) return
        auditExecutor.execute {
            try {
                if (isStopping || !isServerRunning) return@execute
                val auditScript = File(codeDir, "admin_data_audit.py")
                if (!auditScript.isFile) {
                    appendServiceLog(dataDir, "DATA_AUDIT: skipped (admin_data_audit.py not present in active bundle)")
                    return@execute
                }
                if (!Python.isStarted()) {
                    appendServiceLog(dataDir, "DATA_AUDIT: skipped (Python runtime not active)")
                    return@execute
                }
                val wrote = writeDataAuditSnapshotAtomic(
                    dataDir = dataDir,
                    activeCodeDir = codeDir,
                    auditJsonRunner = { dir, signature, timestampUtc ->
                        val bridge = Python.getInstance().getModule("launcher_bridge")
                        bridge.callAttr("run_data_audit", dir.absolutePath, signature, timestampUtc).toString()
                    },
                )
                if (wrote) {
                    appendServiceLog(dataDir, "DATA_AUDIT: wrote ${GameResourceChecker.DATA_AUDIT_CACHE_FILE}")
                } else {
                    appendServiceLog(dataDir, "DATA_AUDIT: skipped (no valid audit snapshot returned)")
                }
            } catch (t: Throwable) {
                appendServiceLog(dataDir, "DATA_AUDIT_ERR: ${t.javaClass.simpleName}: ${t.message}")
            } finally {
                isAuditInFlight.set(false)
            }
        }
    }

    override fun onDestroy() {
        isServerRunning = false
        releaseWakeLock()
        auditExecutor.shutdownNow()
        executor.shutdownNow()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "dev.localbridge.launcher.action.START"
        const val ACTION_STOP = "dev.localbridge.launcher.action.STOP"
        const val ACTION_RUN_DATA_AUDIT = "dev.localbridge.launcher.action.RUN_DATA_AUDIT"
        const val EXTRA_ADMIN_PIN = "dev.localbridge.launcher.extra.ADMIN_PIN"
        const val EXTRA_ADMIN_PORT = "dev.localbridge.launcher.extra.ADMIN_PORT"
        const val EXTRA_CDN_PORT = "dev.localbridge.launcher.extra.CDN_PORT"
        const val EXTRA_USE_LOCAL_CDN = "dev.localbridge.launcher.extra.USE_LOCAL_CDN"
        const val LAST_START_ERROR_FILE = "last_start_error.txt"
        internal const val SERVICE_LOG_FILE = "launcher_service.log"
        internal const val MAX_SERVICE_LOG_BYTES = 256L * 1024L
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
            useLocalCdn: Boolean = true,
        ) {
            val intent = Intent(context, ServerForegroundService::class.java).apply {
                action = ACTION_START
                if (!adminPin.isNullOrBlank()) {
                    putExtra(EXTRA_ADMIN_PIN, adminPin)
                }
                putExtra(EXTRA_ADMIN_PORT, adminPort)
                putExtra(EXTRA_CDN_PORT, cdnPort)
                putExtra(EXTRA_USE_LOCAL_CDN, useLocalCdn)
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

        fun requestDataAudit(context: Context) {
            val intent = Intent(context, ServerForegroundService::class.java).apply {
                action = ACTION_RUN_DATA_AUDIT
            }
            try {
                // Deliberately use startService (never startForegroundService) so this only
                // triggers when :server is already running in foreground.
                context.startService(intent)
            } catch (_: IllegalStateException) {
            } catch (_: SecurityException) {
            }
        }

        internal fun formatUtcTimestamp(epochMs: Long): String {
            val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            return fmt.format(Date(epochMs))
        }

        internal fun buildDataAuditSnapshotJson(
            rawAuditJson: String,
            tablesSignature: String,
            timestampUtc: String,
        ): String? {
            val trimmed = rawAuditJson.trim()
            if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) return null
            if (Regex(""""available"\s*:\s*false""").containsMatchIn(trimmed)) return null
            val hasSummaryCounts = Regex(""""OK"\s*:\s*\d+""").containsMatchIn(trimmed) &&
                Regex(""""WARN"\s*:\s*\d+""").containsMatchIn(trimmed) &&
                Regex(""""FAIL"\s*:\s*\d+""").containsMatchIn(trimmed)
            if (!hasSummaryCounts) return null

            var result = trimmed
            val sigRegex = Regex(""""tables_signature"\s*:\s*"[^"]*"""")
            val escapedSig = escapeJsonString(tablesSignature)
            result = if (sigRegex.containsMatchIn(result)) {
                sigRegex.replaceFirst(result, Regex.escapeReplacement("\"tables_signature\":\"$escapedSig\""))
            } else {
                "{\"tables_signature\":\"$escapedSig\"," + result.substring(1)
            }

            val tsRegex = Regex(""""timestamp_utc"\s*:\s*"[^"]*"""")
            val escapedTs = escapeJsonString(timestampUtc)
            result = if (tsRegex.containsMatchIn(result)) {
                tsRegex.replaceFirst(result, Regex.escapeReplacement("\"timestamp_utc\":\"$escapedTs\""))
            } else {
                "{\"timestamp_utc\":\"$escapedTs\"," + result.substring(1)
            }
            return result
        }

        internal fun writeDataAuditSnapshotAtomic(
            dataDir: File,
            activeCodeDir: File,
            auditJsonRunner: (activeCodeDir: File, tablesSignature: String, timestampUtc: String) -> String,
            clockMs: () -> Long = { System.currentTimeMillis() },
        ): Boolean {
            if (!File(activeCodeDir, "admin_data_audit.py").isFile) return false
            val signature = GameResourceChecker.computeTablesSignature(activeCodeDir)
            val timestampUtc = formatUtcTimestamp(clockMs())
            val rawJson = auditJsonRunner(activeCodeDir, signature, timestampUtc)
            val snapshotJson = buildDataAuditSnapshotJson(rawJson, signature, timestampUtc) ?: return false

            dataDir.mkdirs()
            val target = File(dataDir, GameResourceChecker.DATA_AUDIT_CACHE_FILE)
            val tmp = File(dataDir, ".${GameResourceChecker.DATA_AUDIT_CACHE_FILE}.tmp")
            return try {
                tmp.writeText(snapshotJson, Charsets.UTF_8)
                FileOps.replaceFileAtomically(tmp, target)
                true
            } catch (t: Throwable) {
                runCatching { tmp.delete() }
                throw t
            }
        }

        private fun escapeJsonString(value: String): String =
            value.replace("\\", "\\\\").replace("\"", "\\\"")

        internal fun appendServiceLogLine(
            dataDir: File,
            line: String,
            maxBytes: Long = MAX_SERVICE_LOG_BYTES,
            clockMs: () -> Long = { System.currentTimeMillis() },
        ) {
            try {
                dataDir.mkdirs()
                val logFile = File(dataDir, SERVICE_LOG_FILE)
                logFile.appendText("${clockMs()} $line\n", Charsets.UTF_8)
                val len = logFile.length()
                if (maxBytes > 0L && len > maxBytes) {
                    val keepTarget = maxOf(1L, maxBytes / 2L)
                    val startOffset = maxOf(0L, len - keepTarget)
                    val tailBytes = RandomAccessFile(logFile, "r").use { raf ->
                        raf.seek(startOffset)
                        val buf = ByteArray((len - startOffset).toInt())
                        raf.readFully(buf)
                        buf
                    }
                    val trimmedOffset = if (startOffset > 0L) {
                        val nlIdx = tailBytes.indexOf('\n'.code.toByte())
                        if (nlIdx in 0 until tailBytes.lastIndex) nlIdx + 1 else 0
                    } else {
                        0
                    }
                    val tmp = File.createTempFile(".${logFile.name}.", ".tmp", dataDir)
                    try {
                        tmp.outputStream().use { out ->
                            out.write(tailBytes, trimmedOffset, tailBytes.size - trimmedOffset)
                        }
                        FileOps.replaceFileAtomically(tmp, logFile)
                    } catch (t: Throwable) {
                        runCatching { tmp.delete() }
                        throw t
                    }
                }
            } catch (_: Exception) {
            }
        }
    }
}
