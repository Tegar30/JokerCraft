package dev.localbridge.launcher.service

import android.content.Context
import android.net.Uri
import android.os.Handler
import dev.localbridge.launcher.bundle.ZipBundleManager
import dev.localbridge.launcher.data.LauncherPrefs
import dev.localbridge.launcher.game.GameBundleManager
import dev.localbridge.launcher.net.PortProbe
import dev.localbridge.launcher.net.PortsStatus
import java.io.File
import java.util.concurrent.ExecutorService

data class ServerStartResult(
    val ok: Boolean,
    val portsStatus: PortsStatus,
    val message: String,
)

data class ServerStopResult(
    val allDown: Boolean,
    val portsStatus: PortsStatus,
    val message: String,
)

data class ZipImportLifecycleResult(
    val ok: Boolean,
    val rolledBack: Boolean,
    val importedFileName: String?,
    val portsStatus: PortsStatus,
    val message: String,
)

class ServerLifecycle(
    private val context: Context,
    private val bundleManager: ZipBundleManager,
    private val gameBundleManager: GameBundleManager,
    private val prefs: LauncherPrefs,
    private val ioExecutor: ExecutorService,
    private val mainHandler: Handler,
) {
    @Volatile
    private var isPolling = false

    @Volatile
    private var pollIntervalMs = DEFAULT_POLL_INTERVAL_MS

    @Volatile
    private var pollCallback: ((PortsStatus) -> Unit)? = null

    private val portRefreshRunnable = object : Runnable {
        override fun run() {
            if (!isPolling) return
            ioExecutor.execute {
                if (!isPolling) return@execute
                val status = PortProbe.checkAll()
                mainHandler.post {
                    if (isPolling) {
                        pollCallback?.invoke(status)
                    }
                }
            }
            if (isPolling) {
                mainHandler.postDelayed(this, pollIntervalMs)
            }
        }
    }

    fun clearLastStartError() {
        clearLastStartError(bundleManager.userDataDir)
    }

    fun readLastStartError(): String? = readLastStartError(bundleManager.userDataDir)

    fun waitUntilPortsDown(timeoutMs: Long) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val s = PortProbe.checkAll()
            if (!s.login3000 && !s.game4000 && !s.admin && !s.cdn) return
            Thread.sleep(200L)
        }
    }

    fun startServer(onResult: (ServerStartResult) -> Unit) {
        clearLastStartError()
        val adminPin = prefs.getOrCreateAdminPin()
        ioExecutor.execute {
            try {
                runCatching {
                    val syncResults = gameBundleManager.syncAllRegionsMgrpMetaBestEffort(bundleManager.userDataDir)
                    if (syncResults.isEmpty()) {
                        ServerForegroundService.appendServiceLogLine(
                            bundleManager.userDataDir,
                            "MGRP_SYNC: skipped (backend not ready)",
                        )
                    } else {
                        val summary = syncResults.entries.joinToString(", ") { (region, res) ->
                            "${region.id}=${res.status.name}(${res.sizeBytes}B)"
                        }
                        ServerForegroundService.appendServiceLogLine(
                            bundleManager.userDataDir,
                            "MGRP_SYNC: $summary",
                        )
                    }
                }.onFailure { t ->
                    ServerForegroundService.appendServiceLogLine(
                        bundleManager.userDataDir,
                        "MGRP_SYNC_ERR: ${t.javaClass.simpleName}: ${t.message}",
                    )
                }
                ServerForegroundService.start(
                    context,
                    adminPin,
                    PortProbe.ADMIN_PORT,
                    PortProbe.CDN_PORT,
                    prefs.getUseLocalCdn(),
                )
                val status = PortProbe.waitForAllPorts(timeoutMs = 10_000L)
                val startErr = readLastStartError()
                val outcome = resolveStartOutcome(status, startErr)
                mainHandler.post {
                    onResult(outcome)
                }
            } catch (t: Throwable) {
                mainHandler.post {
                    onResult(
                        ServerStartResult(
                            ok = false,
                            portsStatus = PortsStatus(false, false, false, false),
                            message = "Failed to start server: ${t.message}",
                        ),
                    )
                }
            }
        }
    }

    fun stopServer(onResult: (ServerStopResult) -> Unit) {
        ServerForegroundService.stop(context)
        ioExecutor.execute {
            try {
                waitUntilPortsDown(5000L)
                val status = PortProbe.checkAll()
                val outcome = resolveStopOutcome(status)
                mainHandler.post {
                    onResult(outcome)
                }
            } catch (t: Throwable) {
                mainHandler.post {
                    onResult(
                        ServerStopResult(
                            allDown = false,
                            portsStatus = PortsStatus(false, false, false, false),
                            message = "Error stopping server: ${t.message}",
                        ),
                    )
                }
            }
        }
    }

    fun importZipAndRestart(
        uri: Uri,
        onPackageInstalled: () -> Unit,
        onResult: (ZipImportLifecycleResult) -> Unit,
    ) {
        importWithRestart(
            importer = { bundleManager.importZipFromUri(uri) },
            onPackageInstalled = onPackageInstalled,
            onResult = onResult,
        )
    }

    fun importZipFileAndRestart(
        zipFile: File,
        displayName: String = zipFile.name,
        onPackageInstalled: () -> Unit,
        onResult: (ZipImportLifecycleResult) -> Unit,
    ) {
        importWithRestart(
            importer = { bundleManager.importZipFile(zipFile, displayName) },
            onPackageInstalled = onPackageInstalled,
            onResult = onResult,
        )
    }

    private fun importWithRestart(
        importer: () -> dev.localbridge.launcher.bundle.ImportResult,
        onPackageInstalled: () -> Unit,
        onResult: (ZipImportLifecycleResult) -> Unit,
    ) {
        ioExecutor.execute {
            try {
                val wasRunning = PortProbe.checkAll().let {
                    it.login3000 || it.game4000 || it.admin || it.cdn
                }
                if (wasRunning) {
                    ServerForegroundService.stop(context)
                    waitUntilPortsDown(5000L)
                }

                val imported = importer()
                mainHandler.post {
                    onPackageInstalled()
                }

                clearLastStartError()
                ServerForegroundService.start(
                    context,
                    prefs.getOrCreateAdminPin(),
                    PortProbe.ADMIN_PORT,
                    PortProbe.CDN_PORT,
                    prefs.getUseLocalCdn(),
                )
                val status = PortProbe.waitForAllPorts(timeoutMs = 10_000L)
                val startErr = readLastStartError()
                if (status.allUp && startErr.isNullOrBlank()) {
                    mainHandler.post {
                        onResult(
                            ZipImportLifecycleResult(
                                ok = true,
                                rolledBack = false,
                                importedFileName = imported.metadata.fileName,
                                portsStatus = status,
                                message = "Server package ready (${imported.metadata.fileName}). All services are running.",
                            ),
                        )
                    }
                } else {
                    val failureDetail = startErr
                        ?: ServerForegroundService.formatPortUnavailableMessage(buildFailedPortsList(status))
                    ServerForegroundService.stop(context)
                    waitUntilPortsDown(4000L)
                    val rolledBack = bundleManager.rollbackToPrevious()
                    if (rolledBack) {
                        clearLastStartError()
                        ServerForegroundService.start(
                            context,
                            prefs.getOrCreateAdminPin(),
                            PortProbe.ADMIN_PORT,
                            PortProbe.CDN_PORT,
                            prefs.getUseLocalCdn(),
                        )
                        PortProbe.waitForAllPorts(timeoutMs = 10_000L)
                    }
                    val postStatus = PortProbe.checkAll()
                    mainHandler.post {
                        onResult(
                            ZipImportLifecycleResult(
                                ok = false,
                                rolledBack = rolledBack,
                                importedFileName = imported.metadata.fileName,
                                portsStatus = postStatus,
                                message = if (rolledBack) {
                                    "Server failed to start after import ($failureDetail), so it was restored to the previous working package."
                                } else {
                                    "Server failed to start after import: $failureDetail"
                                },
                            ),
                        )
                    }
                }
            } catch (t: Throwable) {
                mainHandler.post {
                    onResult(
                        ZipImportLifecycleResult(
                            ok = false,
                            rolledBack = false,
                            importedFileName = null,
                            portsStatus = PortsStatus(false, false, false, false),
                            message = "Package import failed: ${t.message}",
                        ),
                    )
                }
            }
        }
    }

    fun startPolling(intervalMs: Long = DEFAULT_POLL_INTERVAL_MS, onStatus: (PortsStatus) -> Unit) {
        stopPolling()
        pollIntervalMs = intervalMs
        pollCallback = onStatus
        isPolling = true
        mainHandler.post(portRefreshRunnable)
    }

    fun stopPolling() {
        isPolling = false
        pollCallback = null
        mainHandler.removeCallbacks(portRefreshRunnable)
    }

    companion object {
        const val DEFAULT_POLL_INTERVAL_MS = 1500L

        fun clearLastStartError(userDataDir: File) {
            try {
                File(userDataDir, ServerForegroundService.LAST_START_ERROR_FILE).delete()
            } catch (_: Exception) {
            }
        }

        fun readLastStartError(userDataDir: File): String? {
            return try {
                val file = File(userDataDir, ServerForegroundService.LAST_START_ERROR_FILE)
                if (!file.isFile) return null
                file.readText(Charsets.UTF_8).trim().takeIf { it.isNotEmpty() }
            } catch (_: Exception) {
                null
            }
        }

        fun buildFailedPortsList(
            status: PortsStatus,
            adminPort: Int = PortProbe.ADMIN_PORT,
            cdnPort: Int = PortProbe.CDN_PORT,
        ): List<Int> = buildList {
            if (!status.login3000) add(3000)
            if (!status.game4000) add(4000)
            if (!status.admin) add(adminPort)
            if (!status.cdn) add(cdnPort)
        }

        fun resolveStartOutcome(
            status: PortsStatus,
            lastStartError: String?,
            adminPort: Int = PortProbe.ADMIN_PORT,
            cdnPort: Int = PortProbe.CDN_PORT,
        ): ServerStartResult {
            return if (status.allUp && lastStartError.isNullOrBlank()) {
                ServerStartResult(
                    ok = true,
                    portsStatus = status,
                    message = "Offline server is running. You can open the game or Account Manager.",
                )
            } else if (!lastStartError.isNullOrBlank()) {
                ServerStartResult(
                    ok = false,
                    portsStatus = status,
                    message = lastStartError,
                )
            } else {
                ServerStartResult(
                    ok = false,
                    portsStatus = status,
                    message = ServerForegroundService.formatPortUnavailableMessage(
                        buildFailedPortsList(status, adminPort, cdnPort),
                    ),
                )
            }
        }

        fun resolveStopOutcome(status: PortsStatus): ServerStopResult {
            val allDown = !status.login3000 && !status.game4000 && !status.admin && !status.cdn
            return ServerStopResult(
                allDown = allDown,
                portsStatus = status,
                message = if (allDown) {
                    "Offline server stopped."
                } else {
                    "Stop requested; some services are still shutting down."
                },
            )
        }
    }
}
