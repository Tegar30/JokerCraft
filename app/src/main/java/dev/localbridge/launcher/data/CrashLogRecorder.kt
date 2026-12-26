package dev.localbridge.launcher.data

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight on-demand crash recorder (no permissions, no background logcat).
 * Installs a default uncaught exception handler that writes the last 2 crashes
 * to files/logs/last_crash.txt (capped at 16 KB) and queries Android 11+ exit reasons
 * only when diagnostics are exported.
 */
object CrashLogRecorder {
    const val LAST_CRASH_REL_PATH = "logs/last_crash.txt"
    const val MAX_CRASH_FILE_BYTES = 16 * 1024
    const val MAX_CRASH_ENTRIES = 2
    const val MAX_STACK_FRAMES = 30
    const val MAX_LOGCAT_BYTES = 48 * 1024

    private const val ENTRY_SEPARATOR = "\n--- CRASH ENTRY ---\n"
    private val installed = AtomicBoolean(false)

    fun install(context: Context) {
        if (!installed.compareAndSet(false, true)) return
        val appContext = context.applicationContext
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val (verName, verCode) = readVersionInfo(appContext)
                val crashFile = File(appContext.filesDir, LAST_CRASH_REL_PATH)
                recordCrashToFile(
                    crashFile = crashFile,
                    threadName = thread.name,
                    throwable = throwable,
                    versionName = verName,
                    versionCode = verCode,
                    androidApi = Build.VERSION.SDK_INT,
                    timestampEpochMs = System.currentTimeMillis(),
                )
            } catch (_: Throwable) {
                // Never throw from the crash handler, especially on OutOfMemoryError.
            } finally {
                previousHandler?.uncaughtException(thread, throwable)
            }
        }
    }

    internal fun recordCrashToFile(
        crashFile: File,
        threadName: String,
        throwable: Throwable,
        versionName: String,
        versionCode: Long,
        androidApi: Int,
        timestampEpochMs: Long = System.currentTimeMillis(),
        maxFileBytes: Int = MAX_CRASH_FILE_BYTES,
    ) {
        val entry = formatCrashEntry(
            threadName = threadName,
            throwable = throwable,
            versionName = versionName,
            versionCode = versionCode,
            androidApi = androidApi,
            timestampEpochMs = timestampEpochMs,
        )
        val existingEntries = if (crashFile.isFile) {
            runCatching {
                val raw = crashFile.readText(Charsets.UTF_8)
                raw.split(ENTRY_SEPARATOR)
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
            }.getOrDefault(emptyList())
        } else {
            emptyList()
        }

        val combined = (existingEntries + entry).takeLast(MAX_CRASH_ENTRIES)
        var text = combined.joinToString(ENTRY_SEPARATOR)
        if (text.toByteArray(Charsets.UTF_8).size > maxFileBytes) {
            // Keep at least the newest crash entry within maxFileBytes.
            text = boundUtf8Head(entry, maxFileBytes)
        }
        crashFile.parentFile?.mkdirs()
        crashFile.writeText(text, Charsets.UTF_8)
    }

    internal fun formatCrashEntry(
        threadName: String,
        throwable: Throwable,
        versionName: String,
        versionCode: Long,
        androidApi: Int,
        timestampEpochMs: Long = System.currentTimeMillis(),
    ): String {
        val sb = StringBuilder(1024)
        sb.append("timestamp=").append(formatUtcTimestamp(timestampEpochMs)).append('\n')
        sb.append("versionName=").append(versionName).append(" versionCode=").append(versionCode)
            .append(" androidApi=").append(androidApi).append('\n')
        sb.append("thread=").append(threadName).append('\n')

        val rawMsg = throwable.message?.take(240).orEmpty()
        val safeMsg = LogExporter.sanitizeLogText(rawMsg)
        sb.append("exception=").append(throwable.javaClass.name)
        if (safeMsg.isNotEmpty()) {
            sb.append(": ").append(safeMsg)
        }
        sb.append('\n')

        val frames = throwable.stackTrace
        val limit = minOf(frames.size, MAX_STACK_FRAMES)
        for (i in 0 until limit) {
            sb.append("  at ").append(frames[i].toString()).append('\n')
        }
        if (frames.size > limit) {
            sb.append("  ... +").append(frames.size - limit).append(" more frames\n")
        }

        val cause = throwable.cause
        if (cause != null && cause !== throwable) {
            val causeMsg = LogExporter.sanitizeLogText(cause.message?.take(160).orEmpty())
            sb.append("Caused by: ").append(cause.javaClass.name)
            if (causeMsg.isNotEmpty()) {
                sb.append(": ").append(causeMsg)
            }
            sb.append('\n')
            val cFrames = cause.stackTrace
            val cLimit = minOf(cFrames.size, 8)
            for (i in 0 until cLimit) {
                sb.append("  at ").append(cFrames[i].toString()).append('\n')
            }
        }
        return sb.toString().trimEnd()
    }

    fun getRecentExitReasons(context: Context): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return "(exit reasons require Android 11+ / API 30+)"
        }
        return try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                ?: return "(ActivityManager unavailable)"
            val infos = am.getHistoricalProcessExitReasons(null, 0, 5)
            if (infos.isEmpty()) {
                return "(no historical process exit reasons recorded)"
            }
            infos.joinToString("\n") { info -> formatExitInfo(info) }
        } catch (t: Throwable) {
            "(failed to read exit reasons: ${t.javaClass.simpleName})"
        }
    }

    private fun formatExitInfo(info: ApplicationExitInfo): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return ""
        val reasonName = when (info.reason) {
            ApplicationExitInfo.REASON_ANR -> "ANR"
            ApplicationExitInfo.REASON_CRASH -> "CRASH"
            ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
            ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "DEPENDENCY_DIED"
            ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE"
            ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
            ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INIT_FAILURE"
            ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
            ApplicationExitInfo.REASON_OTHER -> "OTHER"
            ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "PERMISSION_CHANGE"
            ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
            ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
            ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
            else -> "REASON_${info.reason}"
        }
        val desc = LogExporter.sanitizeLogText(info.description?.take(180).orEmpty())
        val ts = formatUtcTimestamp(info.timestamp)
        return "ts=$ts proc=${info.processName} reason=$reasonName status=${info.status} " +
            "pssKB=${info.pss} rssKB=${info.rss}" +
            if (desc.isNotEmpty()) " desc=$desc" else ""
    }

    fun filterAndBoundCrashLogcat(
        raw: String,
        maxBytes: Int = MAX_LOGCAT_BYTES,
        extraSecrets: Collection<String> = emptyList(),
    ): String {
        if (raw.isBlank()) return ""
        val filtered = raw.lineSequence()
            .filter { line ->
                line.isNotBlank() && (
                    line.startsWith("===") ||
                        line.contains("dev.localbridge.launcher") ||
                        line.contains("com.vizta.wefly") ||
                        line.contains("Shizuku", ignoreCase = true) ||
                        line.contains("AndroidRuntime") ||
                        line.contains("FATAL EXCEPTION") ||
                        line.contains("DEBUG") ||
                        line.contains("OutOfMemoryError") ||
                        line.contains("TransactionTooLargeException") ||
                        line.contains("SIGSEGV") ||
                        line.contains("SIGABRT") ||
                        line.startsWith("\tat ") ||
                        line.startsWith("Caused by:")
                    )
            }
            .joinToString("\n")
        val sanitized = LogExporter.sanitizeLogText(filtered, extraSecrets)
        return boundUtf8Tail(sanitized, maxBytes.coerceIn(256, MAX_LOGCAT_BYTES))
    }

    internal fun boundUtf8Head(text: String, maxBytes: Int): String {
        val raw = text.toByteArray(Charsets.UTF_8)
        if (raw.size <= maxBytes) return text
        val suffix = "\n...[truncated]".toByteArray(Charsets.UTF_8)
        val keep = (maxBytes - suffix.size).coerceAtLeast(0)
        var end = keep
        while (end > 0 && (raw[end].toInt() and 0xC0) == 0x80) {
            end--
        }
        return String(raw, 0, end, Charsets.UTF_8) + "\n...[truncated]"
    }

    internal fun boundUtf8Tail(text: String, maxBytes: Int): String {
        val raw = text.toByteArray(Charsets.UTF_8)
        if (raw.size <= maxBytes) return text
        val prefix = "...[truncated]\n".toByteArray(Charsets.UTF_8)
        val keep = (maxBytes - prefix.size).coerceAtLeast(0)
        if (keep == 0) return ""
        var start = raw.size - keep
        while (start < raw.size && (raw[start].toInt() and 0xC0) == 0x80) {
            start++
        }
        return "...[truncated]\n" + String(raw, start, raw.size - start, Charsets.UTF_8)
    }

    private fun readVersionInfo(context: Context): Pair<String, Long> {
        return try {
            val pm = context.packageManager
            val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(context.packageName, 0)
            }
            (pkgInfo.versionName ?: "unknown") to PackageInfoCompat.getLongVersionCode(pkgInfo)
        } catch (_: Throwable) {
            "unknown" to -1L
        }
    }

    private fun formatUtcTimestamp(epochMs: Long): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return fmt.format(Date(epochMs))
    }
}
