package dev.localbridge.launcher.data

import dev.localbridge.launcher.net.PortsStatus
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipFile

class CrashLogRecorderTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun recordCrashToFileCapsEntriesFramesAnd16KbLimit() {
        val crashFile = File(tempFolder.root, "logs/last_crash.txt")
        val longFrames = Array(50) { idx ->
            StackTraceElement("dev.localbridge.launcher.TestClass", "method$idx", "Test.kt", idx + 1)
        }

        val err1 = IllegalStateException("first token=secret_tok_1 PIN: 123456").apply {
            stackTrace = longFrames
        }
        val err2 = RuntimeException("second aid=9000000000000000001 ip=203.0.113.45").apply {
            stackTrace = longFrames
        }
        val err3 = IllegalArgumentException("third cookie=abc_cookie https://example.com/a?tok=xyz").apply {
            stackTrace = longFrames
        }

        CrashLogRecorder.recordCrashToFile(
            crashFile = crashFile,
            threadName = "main",
            throwable = err1,
            versionName = "0.5.5-dev.5",
            versionCode = 10L,
            androidApi = 34,
            timestampEpochMs = 1_000L,
        )
        CrashLogRecorder.recordCrashToFile(
            crashFile = crashFile,
            threadName = "worker-1",
            throwable = err2,
            versionName = "0.5.5-dev.5",
            versionCode = 10L,
            androidApi = 34,
            timestampEpochMs = 2_000L,
        )
        CrashLogRecorder.recordCrashToFile(
            crashFile = crashFile,
            threadName = "worker-2",
            throwable = err3,
            versionName = "0.5.5-dev.5",
            versionCode = 10L,
            androidApi = 34,
            timestampEpochMs = 3_000L,
        )

        val text = crashFile.readText(Charsets.UTF_8)
        assertTrue(text.toByteArray(Charsets.UTF_8).size <= CrashLogRecorder.MAX_CRASH_FILE_BYTES)
        // Only last 2 crashes retained (err2 and err3)
        assertFalse(text.contains("IllegalStateException"))
        assertTrue(text.contains("RuntimeException"))
        assertTrue(text.contains("IllegalArgumentException"))
        // Stack frames capped at 30
        assertFalse(text.contains("method30"))
        assertTrue(text.contains("method29"))
        assertTrue(text.contains("+20 more frames"))
        // Secrets redacted
        assertFalse(text.contains("9000000000000000001"))
        assertFalse(text.contains("203.0.113.45"))
        assertFalse(text.contains("abc_cookie"))
        assertFalse(text.contains("tok=xyz"))
        assertTrue(text.contains("[REDACTED]"))
    }

    @Test
    fun filterAndBoundCrashLogcatRedactsSecretsAndEnforces48KbCap() {
        val spamLine = "E/AndroidRuntime(1234): dev.localbridge.launcher crash token=tok999 aid=88888888 " +
            "serialno=R58X12345 ip=198.51.100.77 https://cdn.test/path?secret=12345\n"
        val bigRaw = buildString {
            append("=== logcat -b crash ===\n")
            repeat(800) {
                append(spamLine)
            }
        }
        val bounded = CrashLogRecorder.filterAndBoundCrashLogcat(
            raw = bigRaw,
            maxBytes = CrashLogRecorder.MAX_LOGCAT_BYTES,
            extraSecrets = listOf("654321"),
        )
        assertTrue(bounded.toByteArray(Charsets.UTF_8).size <= CrashLogRecorder.MAX_LOGCAT_BYTES)
        assertTrue(bounded.startsWith("...[truncated]"))
        assertFalse(bounded.contains("tok999"))
        assertFalse(bounded.contains("88888888"))
        assertFalse(bounded.contains("R58X12345"))
        assertFalse(bounded.contains("198.51.100.77"))
        assertFalse(bounded.contains("secret=12345"))
        assertTrue(bounded.contains("[REDACTED]"))
    }

    @Test
    fun exportLogsZipIncludesLastCrashAndShizukuDiagnostics() {
        val filesRoot = File(tempFolder.root, "files").apply { mkdirs() }
        val userDataDir = File(filesRoot, "user_data").apply { mkdirs() }
        val cacheDir = File(filesRoot, "cache").apply { mkdirs() }
        val crashFile = File(filesRoot, CrashLogRecorder.LAST_CRASH_REL_PATH)
        crashFile.parentFile?.mkdirs()
        crashFile.writeText("timestamp=2026-12-26T00:00:00Z\nexception=OutOfMemoryError\n", Charsets.UTF_8)

        val diagnostics = ExportDiagnostics(
            versionName = "0.5.5-dev.5",
            versionCode = 10L,
            androidSdkInt = 34,
            selectedRegionLabel = "Global",
            portsStatus = PortsStatus(login3000 = true, game4000 = true, admin = true, cdn = true),
            adminPort = 18081,
            cdnPort = 18082,
            serverCodeExists = true,
        )
        val zip = LogExporter.exportLogsZip(
            userDataDir = userDataDir,
            cacheDir = cacheDir,
            diagnostics = diagnostics,
            extraSecrets = listOf("654321"),
            nowEpochMs = 50_000L,
            filesDir = filesRoot,
            recentExitReasons = "ts=2026-12-26T00:00:00Z reason=LOW_MEMORY pssKB=120000",
            shizukuCrashLogcat = "E/AndroidRuntime: com.vizta.wefly FATAL EXCEPTION pin=654321",
        )

        ZipFile(zip).use { zf ->
            assertTrue(zf.getEntry("last_crash.txt") != null)
            val diag = zf.getInputStream(zf.getEntry("launcher_diagnostics.txt")).bufferedReader().readText()
            assertTrue(diag.contains("=== last_crash.txt ==="))
            assertTrue(diag.contains("OutOfMemoryError"))
            assertTrue(diag.contains("=== historical_exit_reasons ==="))
            assertTrue(diag.contains("REASON=LOW_MEMORY", ignoreCase = true))
            assertTrue(diag.contains("=== shizuku_crash_logcat ==="))
            assertFalse(diag.contains("654321"))
            assertTrue(diag.contains("[REDACTED]"))
        }
    }
}
