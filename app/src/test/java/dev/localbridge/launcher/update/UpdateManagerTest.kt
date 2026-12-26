package dev.localbridge.launcher.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

class UpdateManagerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakePrefsStore(
        var lastCheckMs: Long = 0L,
        var customUrl: String = "",
    ) : UpdatePrefsStore {
        override fun getLastUpdateCheckEpochMs(): Long = lastCheckMs
        override fun setLastUpdateCheckEpochMs(epochMs: Long) {
            lastCheckMs = epochMs
        }

        override fun getCustomManifestUrl(): String = customUrl
    }

    private class FakeNetwork(var online: Boolean = true) : NetworkStateProvider {
        override fun isOnlineAndNotAirplaneMode(): Boolean = online
    }

    private class FakeHttp(
        var manifestJson: String = "",
        var fetchError: Throwable? = null,
        var payload: ByteArray = ByteArray(0),
        var cancelDuringDownload: Boolean = false,
    ) : UpdateHttpClient {
        var fetchCalls = 0
        var lastConnectTimeout = 0

        override fun fetchText(url: String, connectTimeoutMs: Int, readTimeoutMs: Int): String {
            fetchCalls++
            lastConnectTimeout = connectTimeoutMs
            fetchError?.let { throw it }
            return manifestJson
        }

        override fun downloadToFile(
            url: String,
            destFile: File,
            connectTimeoutMs: Int,
            readTimeoutMs: Int,
            cancelToken: AtomicBoolean,
            onProgress: (bytesRead: Long, totalBytes: Long) -> Unit,
        ): Long {
            if (cancelDuringDownload) {
                destFile.writeBytes(payload.copyOfRange(0, minOf(4, payload.size)))
                cancelToken.set(true)
                return destFile.length()
            }
            destFile.writeBytes(payload)
            onProgress(payload.size.toLong(), payload.size.toLong())
            return payload.size.toLong()
        }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun manifestWithApk(
        serverVer: String = "0.5.3",
        minFullVer: String = "0.5.3",
        apkCode: Int = 5,
        apkVer: String = "0.5.4",
    ): String =
        """
        {
          "app_version": "$serverVer",
          "min_full_version": "$minFullVer",
          "save_schema_version": 1,
          "generated_at_utc": "2026-12-26T00:00:00Z",
          "channels": {
            "code_only": {
              "filename": "ace_server_code_$serverVer.zip",
              "size_bytes": 1200,
              "file_count": 20,
              "sha256": "${"a".repeat(64)}"
            },
            "full_minimal": {
              "filename": "ace_server_full_$serverVer.zip",
              "size_bytes": 3300000,
              "file_count": 100,
              "sha256": "${"b".repeat(64)}"
            }
          },
          "apk": {
            "version_code": $apkCode,
            "version_name": "$apkVer",
            "download_url": "https://github.com/Tegar30/JokerCraft/releases/download/v$apkVer/Jokercraft-$apkVer.apk",
            "sha256": "${"c".repeat(64)}",
            "size_bytes": 15000000,
            "changelog": "- Fix bugs\n- Add bundled server"
          }
        }
        """.trimIndent()

    @Test
    fun autoCheckRespectsSixHourCooldownAndManualIgnoresIt() {
        val baseTime = 1_700_000_000_000L
        val prefs = FakePrefsStore(lastCheckMs = baseTime)
        val http = FakeHttp(manifestJson = manifestWithApk(serverVer = "0.5.3", apkCode = 4, apkVer = "0.5.3"))
        var now = baseTime + UpdateManager.AUTO_CHECK_INTERVAL_MS - 1_000L
        val manager = UpdateManager(tempFolder.root, prefs, FakeNetwork(true), http) { now }

        // 1s before 6h mark -> skipped silently
        val skipped = manager.checkForUpdates(
            manual = false,
            currentApkVersionCode = 4,
            currentApkVersionName = "0.5.3",
            currentServerVersion = "0.5.3",
            currentFullVersion = "0.5.3",
            hasValidActiveBundle = true,
        )
        assertEquals(UpdateCheckResult.SkippedCooldown, skipped)
        assertEquals(0, http.fetchCalls)

        // Manual ignores cooldown
        val manualRes = manager.checkForUpdates(
            manual = true,
            currentApkVersionCode = 4,
            currentApkVersionName = "0.5.3",
            currentServerVersion = "0.5.3",
            currentFullVersion = "0.5.3",
            hasValidActiveBundle = true,
        )
        assertTrue(manualRes is UpdateCheckResult.UpToDate)
        assertEquals(1, http.fetchCalls)

        // At exactly 6h after last manual check -> auto check runs again
        now += UpdateManager.AUTO_CHECK_INTERVAL_MS
        val autoAfter6h = manager.checkForUpdates(
            manual = false,
            currentApkVersionCode = 4,
            currentApkVersionName = "0.5.3",
            currentServerVersion = "0.5.3",
            currentFullVersion = "0.5.3",
            hasValidActiveBundle = true,
        )
        assertTrue(autoAfter6h is UpdateCheckResult.UpToDate)
        assertEquals(2, http.fetchCalls)
        assertEquals(UpdateManager.AUTO_CONNECT_TIMEOUT_MS, http.lastConnectTimeout)
    }

    @Test
    fun offlineBehaviorDiffersBetweenAutoAndManual() {
        val prefs = FakePrefsStore(lastCheckMs = 0L)
        val http = FakeHttp()
        val manager = UpdateManager(tempFolder.root, prefs, FakeNetwork(false), http)

        val autoOffline = manager.checkForUpdates(false, 4, "0.5.3", "0.5.3", "0.5.3", true)
        assertEquals(UpdateCheckResult.SkippedOffline, autoOffline)
        assertEquals(0, http.fetchCalls)

        val manualOffline = manager.checkForUpdates(true, 4, "0.5.3", "0.5.3", "0.5.3", true)
        assertEquals(UpdateCheckResult.Offline, manualOffline)
        assertEquals(0, http.fetchCalls)

        // Online network failure: auto stays silent, manual reports Error
        val failingHttp = FakeHttp(fetchError = RuntimeException("timeout"))
        val onlineManager = UpdateManager(tempFolder.root, prefs, FakeNetwork(true), failingHttp)
        assertEquals(
            UpdateCheckResult.SkippedOffline,
            onlineManager.checkForUpdates(false, 4, "0.5.3", "0.5.3", "0.5.3", true),
        )
        assertTrue(
            onlineManager.checkForUpdates(true, 4, "0.5.3", "0.5.3", "0.5.3", true) is UpdateCheckResult.Error,
        )
    }

    @Test
    fun comparesApkAndServerVersionsSeparatelyAndSelectsChannel() {
        val manifest = UpdateManager.parseManifest(
            manifestWithApk(serverVer = "0.5.4", minFullVer = "0.5.3", apkCode = 5, apkVer = "0.5.4"),
        )
        val url = UpdateManager.DEFAULT_MANIFEST_URL

        // Both newer, matching min_full_version -> code_only
        val both = UpdateManager.evaluateUpdatePlan(manifest, url, 4, "0.5.3", "0.5.3", "0.5.3", true)
        assertTrue(both.hasApkUpdate)
        assertTrue(both.hasServerUpdate)
        assertEquals("code_only", both.serverChannelName)
        assertEquals(
            "https://github.com/Tegar30/JokerCraft/releases/latest/download/ace_server_code_0.5.4.zip",
            both.serverDownloadUrl,
        )

        // Only server newer, mismatched min_full_version -> full_minimal
        val serverOnly = UpdateManager.evaluateUpdatePlan(manifest, url, 5, "0.5.4", "0.5.2", "0.5.2", true)
        assertFalse(serverOnly.hasApkUpdate)
        assertTrue(serverOnly.hasServerUpdate)
        assertEquals("full_minimal", serverOnly.serverChannelName)

        // Only APK newer
        val apkOnly = UpdateManager.evaluateUpdatePlan(manifest, url, 4, "0.5.3", "0.5.4", "0.5.3", true)
        assertTrue(apkOnly.hasApkUpdate)
        assertFalse(apkOnly.hasServerUpdate)

        // Legacy manifest without apk block parses cleanly
        val legacyJson = """
            {
              "app_version": "0.5.4",
              "min_full_version": "0.5.4",
              "save_schema_version": 1,
              "channels": {
                "full_minimal": {
                  "filename": "ace_server_full_0.5.4.zip",
                  "size_bytes": 1000,
                  "file_count": 10,
                  "sha256": "${"d".repeat(64)}"
                }
              }
            }
        """.trimIndent()
        val legacy = UpdateManager.parseManifest(legacyJson)
        assertNull(legacy.apk)
        val legacyPlan = UpdateManager.evaluateUpdatePlan(legacy, url, 4, "0.5.3", "0.5.3", "0.5.3", true)
        assertFalse(legacyPlan.hasApkUpdate)
        assertTrue(legacyPlan.hasServerUpdate)
        assertEquals("full_minimal", legacyPlan.serverChannelName)
    }

    @Test
    fun downloadVerifiesSha256DeletesMismatchAndRejectsHttp() {
        val bytes = "hello-verified-update".toByteArray(Charsets.UTF_8)
        val goodSha = sha256Hex(bytes)
        val badSha = "f".repeat(64)

        val http = FakeHttp(payload = bytes)
        val manager = UpdateManager(tempFolder.root, FakePrefsStore(), FakeNetwork(true), http)

        // Non-HTTPS rejected
        val httpErr = manager.downloadAndVerify("http://example.com/app.apk", "app.apk", goodSha)
        assertTrue(httpErr is DownloadOutcome.Error)

        // Checksum mismatch deletes temp file
        val mismatch = manager.downloadAndVerify("https://example.com/app.apk", "bad.apk", badSha)
        assertTrue(mismatch is DownloadOutcome.ChecksumMismatch)
        assertFalse(File(manager.updatesTempDir, "bad.apk.tmp").exists())
        assertFalse(File(manager.updatesTempDir, "bad.apk").exists())

        // Matching checksum succeeds and finalizes file
        val ok = manager.downloadAndVerify("https://example.com/app.apk", "good.apk", goodSha)
        assertTrue(ok is DownloadOutcome.Success)
        assertTrue(File(manager.updatesTempDir, "good.apk").isFile)
        assertFalse(File(manager.updatesTempDir, "good.apk.tmp").exists())

        // Cancelled download removes temp file
        val cancelHttp = FakeHttp(payload = bytes, cancelDuringDownload = true)
        val cancelManager = UpdateManager(tempFolder.root, FakePrefsStore(), FakeNetwork(true), cancelHttp)
        val cancelled = cancelManager.downloadAndVerify("https://example.com/app.apk", "cancel.apk", goodSha)
        assertEquals(DownloadOutcome.Cancelled, cancelled)
        assertFalse(File(cancelManager.updatesTempDir, "cancel.apk.tmp").exists())
    }
}
