package dev.localbridge.launcher.update

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.provider.Settings
import dev.localbridge.launcher.data.LauncherPrefs
import dev.localbridge.launcher.util.FileOps
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

data class ChannelArtifact(
    val filename: String,
    val sizeBytes: Long,
    val fileCount: Long,
    val sha256: String,
    val downloadUrl: String = "",
)

data class ApkArtifact(
    val versionCode: Long,
    val versionName: String,
    val downloadUrl: String,
    val sha256: String,
    val sizeBytes: Long,
    val changelog: String = "",
)

data class UpdateManifest(
    val appVersion: String,
    val minFullVersion: String,
    val saveSchemaVersion: Long,
    val generatedAtUtc: String,
    val codeOnly: ChannelArtifact?,
    val fullMinimal: ChannelArtifact?,
    val apk: ApkArtifact?,
)

data class UpdatePlan(
    val manifest: UpdateManifest,
    val manifestUrl: String,
    val hasApkUpdate: Boolean,
    val hasServerUpdate: Boolean,
    val serverChannel: ChannelArtifact?,
    val serverChannelName: String?,
    val serverDownloadUrl: String?,
    val currentApkVersionCode: Long,
    val currentApkVersionName: String,
    val currentServerVersion: String,
) {
    val hasAnyUpdate: Boolean get() = hasApkUpdate || hasServerUpdate
}

sealed class UpdateCheckResult {
    data object SkippedCooldown : UpdateCheckResult()
    data object SkippedOffline : UpdateCheckResult()
    data object Offline : UpdateCheckResult()
    data class UpToDate(
        val currentApkVersionName: String,
        val currentServerVersion: String,
    ) : UpdateCheckResult()
    data class UpdateAvailable(val plan: UpdatePlan) : UpdateCheckResult()
    data class Error(val message: String) : UpdateCheckResult()
}

sealed class DownloadOutcome {
    data class Success(
        val file: File,
        val sha256: String,
        val sizeBytes: Long,
    ) : DownloadOutcome()
    data class ChecksumMismatch(
        val expected: String,
        val actual: String,
        val fileType: String = "unknown",
        val downloadedBytes: Long = 0L,
    ) : DownloadOutcome()
    data object Cancelled : DownloadOutcome()
    data class Error(val message: String) : DownloadOutcome()
}

internal interface UpdatePrefsStore {
    fun getLastUpdateCheckEpochMs(): Long
    fun setLastUpdateCheckEpochMs(epochMs: Long)
    fun getIncludePreReleases(): Boolean = false
}

internal interface NetworkStateProvider {
    fun isOnlineAndNotAirplaneMode(): Boolean
}

internal interface UpdateHttpClient {
    fun fetchText(url: String, connectTimeoutMs: Int, readTimeoutMs: Int): String
    fun downloadToFile(
        url: String,
        destFile: File,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        cancelToken: AtomicBoolean,
        onProgress: (bytesRead: Long, totalBytes: Long) -> Unit,
    ): Long
}

class UpdateManager internal constructor(
    private val cacheDir: File,
    private val prefsStore: UpdatePrefsStore,
    private val networkState: NetworkStateProvider,
    private val httpClient: UpdateHttpClient,
    private val onDiagnosticLog: (String) -> Unit = { msg ->
        runCatching { android.util.Log.w(LOG_TAG, msg) }
    },
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    constructor(context: Context, prefs: LauncherPrefs) : this(
        cacheDir = context.applicationContext.cacheDir,
        prefsStore = object : UpdatePrefsStore {
            override fun getLastUpdateCheckEpochMs(): Long = prefs.getLastUpdateCheckEpochMs()
            override fun setLastUpdateCheckEpochMs(epochMs: Long) =
                prefs.setLastUpdateCheckEpochMs(epochMs)
            override fun getIncludePreReleases(): Boolean = prefs.getIncludePreReleases()
        },
        networkState = AndroidNetworkStateProvider(context.applicationContext),
        httpClient = HttpsUpdateHttpClient(),
    )

    val updatesTempDir: File get() = File(cacheDir, UPDATES_DIR_NAME)

    fun resolveManifestUrl(): String =
        if (prefsStore.getIncludePreReleases()) RELEASES_API_URL else DEFAULT_MANIFEST_URL

    fun checkForUpdates(
        manual: Boolean,
        currentApkVersionCode: Long,
        currentApkVersionName: String,
        currentServerVersion: String,
        currentFullVersion: String,
        hasValidActiveBundle: Boolean,
    ): UpdateCheckResult {
        val nowMs = clock()
        if (!manual && !shouldRunAutoCheck(nowMs, prefsStore.getLastUpdateCheckEpochMs())) {
            return UpdateCheckResult.SkippedCooldown
        }

        if (!networkState.isOnlineAndNotAirplaneMode()) {
            return if (manual) UpdateCheckResult.Offline else UpdateCheckResult.SkippedOffline
        }

        val connectTimeout = if (manual) MANUAL_CONNECT_TIMEOUT_MS else AUTO_CONNECT_TIMEOUT_MS
        val readTimeout = if (manual) MANUAL_READ_TIMEOUT_MS else AUTO_READ_TIMEOUT_MS

        val manifestUrl = if (prefsStore.getIncludePreReleases()) {
            val releasesJson = try {
                httpClient.fetchText(RELEASES_API_URL, connectTimeout, readTimeout)
            } catch (t: Throwable) {
                return if (manual) {
                    UpdateCheckResult.Error("Failed to check pre-releases: ${t.message ?: "network error"}")
                } else {
                    UpdateCheckResult.SkippedOffline
                }
            }
            val selected = try {
                selectLatestManifestUrlFromReleases(releasesJson)
            } catch (t: Throwable) {
                return if (manual) {
                    UpdateCheckResult.Error("Invalid releases response: ${t.message}")
                } else {
                    UpdateCheckResult.SkippedOffline
                }
            }
            if (selected.isNullOrBlank()) {
                return if (manual) {
                    UpdateCheckResult.Error("No release with manifest.json found.")
                } else {
                    UpdateCheckResult.SkippedOffline
                }
            }
            selected
        } else {
            DEFAULT_MANIFEST_URL
        }

        val rawJson = try {
            httpClient.fetchText(manifestUrl, connectTimeout, readTimeout)
        } catch (t: Throwable) {
            return if (manual) {
                UpdateCheckResult.Error("Failed to check updates: ${t.message ?: "network error"}")
            } else {
                // Silent bail-out on auto check.
                UpdateCheckResult.SkippedOffline
            }
        }

        val manifest = try {
            parseManifest(rawJson)
        } catch (t: Throwable) {
            return if (manual) {
                UpdateCheckResult.Error("Invalid update manifest: ${t.message}")
            } else {
                UpdateCheckResult.SkippedOffline
            }
        }

        prefsStore.setLastUpdateCheckEpochMs(nowMs)

        val plan = evaluateUpdatePlan(
            manifest = manifest,
            manifestUrl = manifestUrl,
            currentApkVersionCode = currentApkVersionCode,
            currentApkVersionName = currentApkVersionName,
            currentServerVersion = currentServerVersion,
            currentFullVersion = currentFullVersion,
            hasValidActiveBundle = hasValidActiveBundle,
        )

        return if (plan.hasAnyUpdate) {
            UpdateCheckResult.UpdateAvailable(plan)
        } else {
            UpdateCheckResult.UpToDate(currentApkVersionName, currentServerVersion)
        }
    }

    fun downloadAndVerify(
        url: String,
        targetFileName: String,
        expectedSha256: String,
        cancelToken: AtomicBoolean = AtomicBoolean(false),
        fileType: String = inferFileType(targetFileName),
        onProgress: (bytesRead: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): DownloadOutcome {
        val safeUrl = url.trim()
        if (!safeUrl.startsWith("https://", ignoreCase = true)) {
            return DownloadOutcome.Error("Download URL must use HTTPS.")
        }
        val expectedDigest = expectedSha256.trim().lowercase(Locale.ROOT)
        if (!SHA256_RE.matches(expectedDigest)) {
            return DownloadOutcome.Error("Manifest is missing a valid SHA-256 checksum.")
        }

        val safeName = sanitizeFileName(targetFileName)
        updatesTempDir.mkdirs()
        val tmpFile = File(updatesTempDir, "$safeName.tmp")
        val finalFile = File(updatesTempDir, safeName)
        tmpFile.delete()

        return try {
            if (cancelToken.get()) {
                return DownloadOutcome.Cancelled
            }
            val bytesDownloaded = httpClient.downloadToFile(
                url = safeUrl,
                destFile = tmpFile,
                connectTimeoutMs = DOWNLOAD_CONNECT_TIMEOUT_MS,
                readTimeoutMs = DOWNLOAD_READ_TIMEOUT_MS,
                cancelToken = cancelToken,
                onProgress = onProgress,
            )
            if (cancelToken.get()) {
                tmpFile.delete()
                return DownloadOutcome.Cancelled
            }
            if (!tmpFile.isFile || bytesDownloaded <= 0L) {
                tmpFile.delete()
                return DownloadOutcome.Error("Downloaded file is empty.")
            }

            val actualDigest = computeSha256(tmpFile)
            if (actualDigest != expectedDigest) {
                val actualBytes = tmpFile.length().takeIf { it > 0L } ?: bytesDownloaded
                val normalizedType = fileType.trim().lowercase(Locale.ROOT).let {
                    if (it == "apk" || it == "server") it else inferFileType(safeName)
                }
                onDiagnosticLog(
                    formatSha256MismatchLog(
                        fileType = normalizedType,
                        downloadedBytes = actualBytes,
                        expectedSha256 = expectedDigest,
                        actualSha256 = actualDigest,
                    ),
                )
                tmpFile.delete()
                return DownloadOutcome.ChecksumMismatch(
                    expected = expectedDigest,
                    actual = actualDigest,
                    fileType = normalizedType,
                    downloadedBytes = actualBytes,
                )
            }

            if (finalFile.exists()) {
                finalFile.delete()
            }
            FileOps.replaceFileAtomically(tmpFile, finalFile)
            if (!finalFile.isFile) {
                tmpFile.delete()
                return DownloadOutcome.Error("Failed to finalize downloaded update file.")
            }
            DownloadOutcome.Success(finalFile, actualDigest, finalFile.length())
        } catch (_: DownloadCancelledException) {
            tmpFile.delete()
            DownloadOutcome.Cancelled
        } catch (t: Throwable) {
            tmpFile.delete()
            DownloadOutcome.Error("Download failed: ${t.message ?: "unknown error"}")
        }
    }

    fun cleanupTempFiles() {
        updatesTempDir.listFiles()?.forEach { child ->
            if (child.name.endsWith(".tmp", ignoreCase = true) || child.name.endsWith(".zip", ignoreCase = true)) {
                child.delete()
            }
        }
    }

    class DownloadCancelledException : RuntimeException("Download cancelled")

    private class AndroidNetworkStateProvider(private val context: Context) : NetworkStateProvider {
        override fun isOnlineAndNotAirplaneMode(): Boolean {
            return try {
                val airplaneOn = Settings.Global.getInt(
                    context.contentResolver,
                    Settings.Global.AIRPLANE_MODE_ON,
                    0,
                ) != 0
                if (airplaneOn) return false

                val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                    ?: return false
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    val net = cm.activeNetwork ?: return false
                    val caps = cm.getNetworkCapabilities(net) ?: return false
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                } else {
                    @Suppress("DEPRECATION")
                    cm.activeNetworkInfo?.isConnected == true
                }
            } catch (_: Exception) {
                false
            }
        }
    }

    internal class HttpsUpdateHttpClient(
        private val connectionOpener: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
    ) : UpdateHttpClient {
        override fun fetchText(url: String, connectTimeoutMs: Int, readTimeoutMs: Int): String {
            val conn = openHttpsWithRedirects(url, connectTimeoutMs, readTimeoutMs)
            return try {
                val code = conn.responseCode
                if (code !in 200..299) {
                    throw IllegalStateException("HTTP $code")
                }
                conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            } finally {
                conn.disconnect()
            }
        }

        override fun downloadToFile(
            url: String,
            destFile: File,
            connectTimeoutMs: Int,
            readTimeoutMs: Int,
            cancelToken: AtomicBoolean,
            onProgress: (bytesRead: Long, totalBytes: Long) -> Unit,
        ): Long {
            val conn = openHttpsWithRedirects(url, connectTimeoutMs, readTimeoutMs)
            return try {
                val code = conn.responseCode
                if (code !in 200..299) {
                    throw IllegalStateException("HTTP $code")
                }
                val totalBytes = conn.contentLengthLong
                var downloaded = 0L
                val buffer = ByteArray(16 * 1024)
                BufferedInputStream(conn.inputStream).use { input ->
                    FileOutputStream(destFile).use { output ->
                        while (true) {
                            if (cancelToken.get()) {
                                throw DownloadCancelledException()
                            }
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            onProgress(downloaded, totalBytes)
                        }
                    }
                }
                downloaded
            } finally {
                conn.disconnect()
            }
        }

        internal fun openHttpsWithRedirects(
            initialUrl: String,
            connectTimeoutMs: Int,
            readTimeoutMs: Int,
        ): HttpURLConnection {
            var current = initialUrl.trim()
            repeat(MAX_REDIRECTS + 1) {
                val parsed = URL(current)
                if (!parsed.protocol.equals("https", ignoreCase = true)) {
                    throw SecurityException("Refusing non-HTTPS URL: $current")
                }
                val conn = connectionOpener(parsed).apply {
                    instanceFollowRedirects = false
                    connectTimeout = connectTimeoutMs
                    readTimeout = readTimeoutMs
                    setRequestProperty("User-Agent", "Jokercraft-Launcher")
                    setRequestProperty("Accept", "application/json, application/octet-stream, */*")
                }
                val code = conn.responseCode
                if (code in setOf(301, 302, 303, 307, 308)) {
                    val location = conn.getHeaderField("Location")?.trim().orEmpty()
                    conn.disconnect()
                    if (location.isEmpty()) {
                        throw IllegalStateException("Redirect missing Location header (HTTP $code)")
                    }
                    current = URL(parsed, location).toString()
                } else {
                    return conn
                }
            }
            throw IllegalStateException("Too many redirects while fetching $initialUrl")
        }
    }

    companion object {
        const val DEFAULT_MANIFEST_URL =
            "https://github.com/Tegar30/JokerCraft/releases/latest/download/manifest.json"
        const val RELEASES_API_URL =
            "https://api.github.com/repos/Tegar30/JokerCraft/releases?per_page=10"
        const val AUTO_CHECK_INTERVAL_MS = 6L * 60L * 60L * 1000L
        const val AUTO_CONNECT_TIMEOUT_MS = 4_000
        const val AUTO_READ_TIMEOUT_MS = 4_000
        const val MANUAL_CONNECT_TIMEOUT_MS = 10_000
        const val MANUAL_READ_TIMEOUT_MS = 15_000
        const val DOWNLOAD_CONNECT_TIMEOUT_MS = 15_000
        const val DOWNLOAD_READ_TIMEOUT_MS = 30_000
        const val UPDATES_DIR_NAME = "updates"
        private const val LOG_TAG = "UpdateManager"
        private const val MAX_REDIRECTS = 6

        fun inferFileType(fileName: String): String {
            return if (fileName.trim().endsWith(".apk", ignoreCase = true)) "apk" else "server"
        }

        fun formatSha256MismatchLog(
            fileType: String,
            downloadedBytes: Long,
            expectedSha256: String,
            actualSha256: String,
        ): String {
            val normalizedType = if (fileType.equals("apk", ignoreCase = true)) "apk" else "server"
            return "SHA-256 mismatch type=$normalizedType downloaded_bytes=$downloadedBytes " +
                "expected=${expectedSha256.take(8)} actual=${actualSha256.take(8)}"
        }

        private val SHA256_RE = Regex("^[0-9a-f]{64}$")

        fun shouldRunAutoCheck(
            nowEpochMs: Long,
            lastCheckEpochMs: Long,
            intervalMs: Long = AUTO_CHECK_INTERVAL_MS,
        ): Boolean {
            if (lastCheckEpochMs <= 0L) return true
            if (nowEpochMs < lastCheckEpochMs) return true
            return (nowEpochMs - lastCheckEpochMs) >= intervalMs
        }

        fun parseManifest(rawJson: String): UpdateManifest {
            val obj = SimpleJson.parseObject(rawJson)
            val appVersion = obj.optString("app_version").trim()
            val minFullVersion = obj.optString("min_full_version").trim()
            val schemaVersion = obj.optLong("save_schema_version", 1L)
            val generatedAt = obj.optString("generated_at_utc").trim()

            val channels = obj.optObject("channels")
            val codeOnly = (channels?.optObject("code_only") ?: obj.optObject("code_only"))
                ?.let { parseChannel(it) }
            val fullMinimal = (channels?.optObject("full_minimal") ?: obj.optObject("full_minimal"))
                ?.let { parseChannel(it) }

            val apk = obj.optObject("apk")?.let { a ->
                val verCode = a.optLong("version_code", 0L)
                val verName = a.optString("version_name").trim()
                val dlUrl = a.optString("download_url").trim()
                val sha = a.optString("sha256").trim().lowercase(Locale.ROOT)
                val size = a.optLong("size_bytes", 0L)
                val changelog = a.optString("changelog").trim()
                if (verCode > 0L && verName.isNotEmpty() && dlUrl.isNotEmpty()) {
                    ApkArtifact(verCode, verName, dlUrl, sha, size, changelog)
                } else {
                    null
                }
            }

            return UpdateManifest(
                appVersion = appVersion,
                minFullVersion = minFullVersion,
                saveSchemaVersion = schemaVersion,
                generatedAtUtc = generatedAt,
                codeOnly = codeOnly,
                fullMinimal = fullMinimal,
                apk = apk,
            )
        }

        private fun parseChannel(obj: Map<String, Any?>): ChannelArtifact? {
            val filename = obj.optString("filename").trim()
            if (filename.isEmpty()) return null
            return ChannelArtifact(
                filename = filename,
                sizeBytes = obj.optLong("size_bytes", 0L),
                fileCount = obj.optLong("file_count", 0L),
                sha256 = obj.optString("sha256").trim().lowercase(Locale.ROOT),
                downloadUrl = obj.optString("download_url").trim(),
            )
        }

        fun evaluateUpdatePlan(
            manifest: UpdateManifest,
            manifestUrl: String,
            currentApkVersionCode: Long,
            currentApkVersionName: String,
            currentServerVersion: String,
            currentFullVersion: String,
            hasValidActiveBundle: Boolean,
        ): UpdatePlan {
            val hasApkUpdate = manifest.apk != null && manifest.apk.versionCode > currentApkVersionCode

            val hasNewerServerVersion = manifest.appVersion.isNotBlank() && (
                !hasValidActiveBundle ||
                    currentServerVersion.isBlank() ||
                    VersionComparator.compare(manifest.appVersion, currentServerVersion) > 0
                )

            val canUseCodeOnly = hasValidActiveBundle &&
                manifest.codeOnly != null &&
                manifest.minFullVersion.isNotBlank() &&
                currentFullVersion.isNotBlank() &&
                VersionComparator.compare(currentFullVersion, manifest.minFullVersion) == 0

            val chosenChannelName: String?
            val chosenChannel: ChannelArtifact?
            if (hasNewerServerVersion) {
                if (canUseCodeOnly) {
                    chosenChannelName = "code_only"
                    chosenChannel = manifest.codeOnly
                } else if (manifest.fullMinimal != null) {
                    chosenChannelName = "full_minimal"
                    chosenChannel = manifest.fullMinimal
                } else {
                    chosenChannelName = null
                    chosenChannel = null
                }
            } else {
                chosenChannelName = null
                chosenChannel = null
            }

            val serverDownloadUrl = chosenChannel?.let {
                resolveArtifactUrl(manifestUrl, it.downloadUrl, it.filename)
            }

            return UpdatePlan(
                manifest = manifest,
                manifestUrl = manifestUrl,
                hasApkUpdate = hasApkUpdate,
                hasServerUpdate = chosenChannel != null && !serverDownloadUrl.isNullOrBlank(),
                serverChannel = chosenChannel,
                serverChannelName = chosenChannelName,
                serverDownloadUrl = serverDownloadUrl,
                currentApkVersionCode = currentApkVersionCode,
                currentApkVersionName = currentApkVersionName,
                currentServerVersion = currentServerVersion,
            )
        }

        fun selectLatestManifestUrlFromReleases(rawJson: String): String? {
            val releases = SimpleJson.parseArray(rawJson)
            var bestVersion: String? = null
            var bestUrl: String? = null
            for (item in releases) {
                @Suppress("UNCHECKED_CAST")
                val release = item as? Map<String, Any?> ?: continue
                if (release.optBoolean("draft", false)) continue
                val version = release.optString("tag_name").trim()
                    .ifEmpty { release.optString("name").trim() }
                if (version.isEmpty()) continue
                val assets = release.optArray("assets") ?: continue
                val manifestUrl = assets.firstNotNullOfOrNull { assetItem ->
                    @Suppress("UNCHECKED_CAST")
                    val asset = assetItem as? Map<String, Any?> ?: return@firstNotNullOfOrNull null
                    val name = asset.optString("name").trim()
                    val url = asset.optString("browser_download_url").trim()
                    if (name == "manifest.json" && url.startsWith("https://", ignoreCase = true)) {
                        url
                    } else {
                        null
                    }
                } ?: continue
                if (bestVersion == null || VersionComparator.compare(version, bestVersion) > 0) {
                    bestVersion = version
                    bestUrl = manifestUrl
                }
            }
            return bestUrl
        }

        fun resolveArtifactUrl(manifestUrl: String, explicitUrl: String, filename: String): String {
            val trimmedExplicit = explicitUrl.trim()
            if (trimmedExplicit.isNotEmpty()) return trimmedExplicit
            val cleanBase = manifestUrl.substringBefore('?').substringBeforeLast('/')
            return "$cleanBase/$filename"
        }

        fun computeSha256(file: File): String = FileOps.computeSha256(file)

        fun sanitizeFileName(raw: String): String {
            val base = raw.replace('\\', '/').substringAfterLast('/').trim()
            val cleaned = base.replace(Regex("[^A-Za-z0-9._-]"), "_")
            return cleaned.ifEmpty { "update_payload.bin" }
        }
    }
}
