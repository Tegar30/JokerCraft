package dev.localbridge.launcher.game

import dev.localbridge.launcher.data.LogExporter
import dev.localbridge.launcher.net.PortProbe
import dev.localbridge.launcher.net.PortsStatus
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicBoolean

enum class CheckStatus {
    OK,
    WARN,
    FAIL,
}

enum class ResourceCheckMode {
    STANDARD,
    FULL,
}

data class CheckItem(
    val id: String,
    val title: String,
    val status: CheckStatus,
    val message: String,
    val details: Map<String, String> = emptyMap(),
)

data class ResourceCheckSummary(
    val okCount: Int,
    val warnCount: Int,
    val failCount: Int,
) {
    val total: Int get() = okCount + warnCount + failCount
}

data class ResourceCheckReport(
    val mode: ResourceCheckMode,
    val region: GameRegion,
    val items: List<CheckItem>,
    val summary: ResourceCheckSummary,
    val timestampEpochMs: Long,
    val cancelled: Boolean = false,
)

data class MetaParseResult(
    val entryCount: Int,
    val uniquePaths: List<String>,
    val caseDuplicates: Map<String, List<String>>,
)

data class AdminAuditCheckResult(
    val status: CheckStatus,
    val message: String,
    val details: Map<String, String> = emptyMap(),
)

class GameResourceChecker(
    private val backend: BundleAccessBackend,
    private val bundleSnapshotProvider: (GameRegion) -> GameBundleSnapshot,
    private val portsStatusProvider: () -> PortsStatus = { PortProbe.checkAll() },
    private val adminAuditProvider: (activeCodeDir: File, dataDir: File, tablesSignature: String) -> AdminAuditCheckResult =
        ::defaultAdminAuditProvider,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    fun runStandardCheck(
        region: GameRegion,
        activeCodeDir: File,
        dataDir: File,
        isCancelled: AtomicBoolean = AtomicBoolean(false),
        onProgress: (percent: Int, stepLabel: String) -> Unit = { _, _ -> },
    ): ResourceCheckReport = runStandardCheck(
        region = region,
        activeCodeDir = activeCodeDir,
        dataDir = dataDir,
        isCancelled = { isCancelled.get() },
        onProgress = onProgress,
    )

    fun runStandardCheck(
        region: GameRegion,
        activeCodeDir: File,
        dataDir: File,
        isCancelled: () -> Boolean,
        onProgress: (percent: Int, stepLabel: String) -> Unit = { _, _ -> },
    ): ResourceCheckReport {
        val outcome = runStandardChecksInternal(
            region = region,
            activeCodeDir = activeCodeDir,
            dataDir = dataDir,
            includeAssetListing = false,
            isCancelled = isCancelled,
            onProgress = onProgress,
        )
        if (!outcome.cancelled) {
            onProgress(100, "Resource check completed.")
        }
        return buildReport(
            mode = ResourceCheckMode.STANDARD,
            region = region,
            items = outcome.items,
            cancelled = outcome.cancelled,
        )
    }

    fun runFullCheck(
        region: GameRegion,
        activeCodeDir: File,
        dataDir: File,
        isCancelled: AtomicBoolean = AtomicBoolean(false),
        onProgress: (percent: Int, stepLabel: String) -> Unit = { _, _ -> },
    ): ResourceCheckReport = runFullCheck(
        region = region,
        activeCodeDir = activeCodeDir,
        dataDir = dataDir,
        isCancelled = { isCancelled.get() },
        onProgress = onProgress,
    )

    fun runFullCheck(
        region: GameRegion,
        activeCodeDir: File,
        dataDir: File,
        isCancelled: () -> Boolean,
        onProgress: (percent: Int, stepLabel: String) -> Unit = { _, _ -> },
    ): ResourceCheckReport {
        val items = mutableListOf<CheckItem>()
        onProgress(5, "Running standard checks...")
        if (isCancelled()) {
            return buildReport(ResourceCheckMode.FULL, region, items, cancelled = true)
        }

        var std: StandardRunOutcome? = runStandardChecksInternal(
            region = region,
            activeCodeDir = activeCodeDir,
            dataDir = dataDir,
            includeAssetListing = true,
            isCancelled = isCancelled,
            onProgress = { pct, label ->
                // Map standard sub-steps (0..100) into 5..48% for Full mode.
                val mapped = 5 + ((pct.coerceIn(0, 100) * 43) / 100)
                onProgress(mapped, label)
            },
        )
        items.addAll(std!!.items)
        if (std.cancelled) {
            return buildReport(ResourceCheckMode.FULL, region, items, cancelled = true)
        }

        onProgress(50, "Comparing addres.meta entries against device files...")
        if (isCancelled()) {
            return buildReport(ResourceCheckMode.FULL, region, items, cancelled = true)
        }

        var localMetaRef: MetaParseResult? = std.localMeta
        var assetListingRef: AssetFileListing? = std.assetListing
        std = null

        val completenessItem = try {
            val item = checkAssetCompleteness(
                localMeta = localMetaRef,
                listing = assetListingRef,
                isCancelled = isCancelled,
            )
            if (item == null) {
                return buildReport(ResourceCheckMode.FULL, region, items, cancelled = true)
            }
            item
        } catch (t: Throwable) {
            CheckItem(
                id = "asset_completeness",
                title = "Full Asset Completeness",
                status = CheckStatus.WARN,
                message = "Failed to compare device assets: ${sanitizeErrorMessage(t)}.",
                details = mapOf("error_type" to t.javaClass.simpleName),
            )
        } finally {
            localMetaRef = null
            assetListingRef = null
        }
        items.add(completenessItem)

        onProgress(80, "Checking Admin UI data audit...")
        if (isCancelled()) {
            return buildReport(ResourceCheckMode.FULL, region, items, cancelled = true)
        }

        items.add(
            safeCheckItem("admin_data_audit", "Admin Data Audit") {
                val tablesSignature = computeTablesSignature(activeCodeDir)
                val auditRes = adminAuditProvider(activeCodeDir, dataDir, tablesSignature)
                CheckItem(
                    id = "admin_data_audit",
                    title = "Admin Data Audit",
                    status = auditRes.status,
                    message = auditRes.message,
                    details = auditRes.details,
                )
            },
        )

        onProgress(100, "Resource check completed.")
        return buildReport(ResourceCheckMode.FULL, region, items, cancelled = false)
    }

    private data class StandardRunOutcome(
        val items: List<CheckItem>,
        val localMeta: MetaParseResult?,
        val assetListing: AssetFileListing?,
        val cancelled: Boolean = false,
    )

    private fun sanitizeErrorMessage(t: Throwable): String {
        val raw = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
        return LogExporter.sanitizeLogText(raw).take(MAX_ERROR_MESSAGE_CHARS)
    }

    private fun safeCheckItem(
        id: String,
        title: String,
        block: () -> CheckItem,
    ): CheckItem {
        return try {
            block()
        } catch (t: Throwable) {
            CheckItem(
                id = id,
                title = title,
                status = CheckStatus.WARN,
                message = "Check failed unexpectedly: ${sanitizeErrorMessage(t)}.",
                details = mapOf("error_type" to t.javaClass.simpleName),
            )
        }
    }

    private fun runStandardChecksInternal(
        region: GameRegion,
        activeCodeDir: File,
        dataDir: File,
        includeAssetListing: Boolean,
        isCancelled: () -> Boolean = { false },
        onProgress: (percent: Int, stepLabel: String) -> Unit = { _, _ -> },
    ): StandardRunOutcome {
        val items = mutableListOf<CheckItem>()
        val backendStatus = try {
            backend.checkStatus()
        } catch (t: Throwable) {
            items.add(
                CheckItem(
                    id = "shizuku_status",
                    title = "File Access Status",
                    status = CheckStatus.WARN,
                    message = "Failed to check file access status: ${sanitizeErrorMessage(t)}.",
                    details = mapOf("error_type" to t.javaClass.simpleName),
                ),
            )
            ShizukuStatus.NOT_RUNNING
        }
        val backendReady = isBackendReady(backendStatus)

        // 1. realversion.xml (informational only; never force match 1.3.139.375.1 vs 1.3.143.375.1).
        onProgress(15, "Checking realversion.xml...")
        if (isCancelled()) return StandardRunOutcome(items, null, null, cancelled = true)
        items.add(
            safeCheckItem("realversion_xml", "Game realversion.xml") {
                checkRealVersionXml(region, backendReady)
            },
        )

        // 2. logic.unity3d & backup status via GameBundleManager.getSnapshot().
        onProgress(35, "Checking logic.unity3d & backup...")
        if (isCancelled()) return StandardRunOutcome(items, null, null, cancelled = true)
        items.add(
            safeCheckItem("logic_bundle", "Game logic.unity3d & Backup") {
                val snapshot = bundleSnapshotProvider(region)
                checkLogicBundle(snapshot)
            },
        )

        // 3. Game addres.meta vs local cache copy.
        onProgress(55, "Checking MGRP addres.meta sync...")
        if (isCancelled()) return StandardRunOutcome(items, null, null, cancelled = true)
        val localMetaFile = File(dataDir, region.mgrpCacheRelativePath())
        items.add(
            safeCheckItem("mgrp_meta_sync", "MGRP addres.meta Sync") {
                checkMgrpMetaSync(region, backendReady, localMetaFile)
            },
        )

        // 4. .part remnants scan: skip full device traversal in Standard mode so it stays fast on Android 11+.
        onProgress(75, if (includeAssetListing) "Scanning game assets for .part files..." else "Skipping full .part scan in Standard mode...")
        if (isCancelled()) return StandardRunOutcome(items, null, null, cancelled = true)
        var assetListing: AssetFileListing? = null
        items.add(
            safeCheckItem("part_remnants", "Incomplete .part Files") {
                if (includeAssetListing) {
                    val listing = if (backendReady) backend.listGameAssetFiles(region) else null
                    assetListing = listing
                    checkPartRemnants(backendReady, listing)
                } else {
                    CheckItem(
                        id = "part_remnants",
                        title = "Incomplete .part Files",
                        status = CheckStatus.OK,
                        message = "Skipped in Standard mode — run Full Check to scan all assets.",
                        details = mapOf("skipped" to "true"),
                    )
                }
            },
        )

        // 5. Server core files in active/ + 4 ports.
        onProgress(85, "Checking server tables & ports...")
        if (isCancelled()) return StandardRunOutcome(items, null, null, cancelled = true)
        items.add(
            safeCheckItem("server_core_files", "Server Core Tables & Config") {
                checkServerCoreFiles(activeCodeDir)
            },
        )
        items.add(
            safeCheckItem("server_ports", "Local Server Ports") {
                checkServerPorts(portsStatusProvider())
            },
        )

        // 6. Local addres.meta case-duplicate scan (identical regex rule to check_ace_symptoms.py).
        onProgress(95, "Scanning local addres.meta...")
        if (isCancelled()) return StandardRunOutcome(items, null, null, cancelled = true)
        var parsedMeta: MetaParseResult? = null
        items.add(
            safeCheckItem("mgrp_meta_case_duplicates", "addres.meta Case Duplicates") {
                val (dupItem, meta) = checkLocalMetaCaseDuplicates(region, localMetaFile, isCancelled)
                parsedMeta = meta
                dupItem
            },
        )

        return StandardRunOutcome(items = items, localMeta = parsedMeta, assetListing = assetListing)
    }

    private fun checkRealVersionXml(region: GameRegion, backendReady: Boolean): CheckItem {
        if (!backendReady) {
            return CheckItem(
                id = "realversion_xml",
                title = "Game realversion.xml",
                status = CheckStatus.WARN,
                message = "File access not ready; skipped reading realversion.xml.",
            )
        }
        val read = backend.readRealVersionXml(region)
        if (!read.exists) {
            val suffix = if (read.error.isNotBlank()) " (${read.error})" else ""
            return CheckItem(
                id = "realversion_xml",
                title = "Game realversion.xml",
                status = CheckStatus.WARN,
                message = "realversion.xml not found for ${region.label}$suffix.",
            )
        }
        if (read.error.isNotBlank() || read.content.isBlank()) {
            val reason = read.error.ifBlank { "file is empty" }
            return CheckItem(
                id = "realversion_xml",
                title = "Game realversion.xml",
                status = CheckStatus.WARN,
                message = "realversion.xml could not be read: $reason.",
            )
        }
        val parsedVersion = parseRealVersionFromXml(read.content)
        if (parsedVersion == null) {
            return CheckItem(
                id = "realversion_xml",
                title = "Game realversion.xml",
                status = CheckStatus.WARN,
                message = "realversion.xml is unreadable or missing version value.",
                details = mapOf("size_bytes" to read.sizeBytes.toString()),
            )
        }
        val details = mutableMapOf(
            "real_version" to parsedVersion,
            "size_bytes" to read.sizeBytes.toString(),
        )
        if (read.truncated) details["truncated"] = "true"
        return CheckItem(
            id = "realversion_xml",
            title = "Game realversion.xml",
            status = CheckStatus.OK,
            message = "Detected realversion.xml value: $parsedVersion",
            details = details,
        )
    }

    private fun checkLogicBundle(snapshot: GameBundleSnapshot): CheckItem {
        val backupLabel = if (snapshot.backupFileExists) "backup present" else "backup missing"
        val (status, message) = when (snapshot.logicStatus) {
            LogicFileStatus.OFFLINE_PATCHED ->
                CheckStatus.OK to "logic.unity3d is offline-patched ($backupLabel)."
            LogicFileStatus.ORIGINAL ->
                CheckStatus.OK to "logic.unity3d is original/unpatched ($backupLabel)."
            LogicFileStatus.UNKNOWN_MODIFIED ->
                CheckStatus.WARN to "logic.unity3d has an unrecognized hash/size ($backupLabel)."
            LogicFileStatus.MISSING ->
                CheckStatus.FAIL to "logic.unity3d is missing ($backupLabel)."
            LogicFileStatus.UNREADABLE ->
                CheckStatus.WARN to "logic.unity3d could not be read ($backupLabel)."
        }
        val details = mutableMapOf(
            "logic_status" to snapshot.logicStatus.name,
            "backup_exists" to snapshot.backupFileExists.toString(),
        )
        if (snapshot.targetFileInfo.sizeBytes >= 0L) {
            details["size_bytes"] = snapshot.targetFileInfo.sizeBytes.toString()
        }
        if (snapshot.targetFileInfo.sha256.isNotBlank()) {
            details["sha256_prefix"] = snapshot.targetFileInfo.sha256.take(12)
        }
        snapshot.installedGameVersionName?.takeIf { it.isNotBlank() }?.let {
            details["game_version_name"] = it
        }
        return CheckItem(
            id = "logic_bundle",
            title = "Game logic.unity3d & Backup",
            status = status,
            message = message,
            details = details,
        )
    }

    private fun checkMgrpMetaSync(
        region: GameRegion,
        backendReady: Boolean,
        localMetaFile: File,
    ): CheckItem {
        val localExists = localMetaFile.isFile
        val localSize = if (localExists) localMetaFile.length() else -1L
        val localSha = if (localExists) runCatching { MgrpMetaSyncer.computeSha256(localMetaFile) }.getOrDefault("") else ""

        if (!backendReady) {
            return CheckItem(
                id = "mgrp_meta_sync",
                title = "MGRP addres.meta Sync",
                status = CheckStatus.WARN,
                message = "File access not ready; local cache ${if (localExists) "exists ($localSize bytes)" else "missing"}.",
                details = mapOf("local_exists" to localExists.toString()),
            )
        }

        val remote = backend.inspectMgrpMeta(region)
        if (remote.error.isNotBlank()) {
            return CheckItem(
                id = "mgrp_meta_sync",
                title = "MGRP addres.meta Sync",
                status = CheckStatus.WARN,
                message = "Failed to inspect game addres.meta: ${remote.error}",
            )
        }
        if (!remote.exists) {
            return CheckItem(
                id = "mgrp_meta_sync",
                title = "MGRP addres.meta Sync",
                status = CheckStatus.WARN,
                message = "Game addres.meta not found for ${region.label}. Open the official game online once.",
                details = mapOf("local_exists" to localExists.toString()),
            )
        }
        if (!localExists) {
            return CheckItem(
                id = "mgrp_meta_sync",
                title = "MGRP addres.meta Sync",
                status = CheckStatus.WARN,
                message = "Local mgrp_cache/${region.regionKey}/addres.meta is missing (game has ${remote.sizeBytes} bytes).",
                details = mapOf("game_size_bytes" to remote.sizeBytes.toString()),
            )
        }

        val sizeMatch = remote.sizeBytes == localSize
        val shaMatch = remote.sha256.isNotBlank() && localSha.isNotBlank() &&
            remote.sha256.equals(localSha, ignoreCase = true)
        return if (sizeMatch && shaMatch) {
            CheckItem(
                id = "mgrp_meta_sync",
                title = "MGRP addres.meta Sync",
                status = CheckStatus.OK,
                message = "addres.meta matches local cache ($localSize bytes, ${localSha.take(12)}...).",
                details = mapOf(
                    "size_bytes" to localSize.toString(),
                    "sha256_prefix" to localSha.take(12),
                ),
            )
        } else {
            CheckItem(
                id = "mgrp_meta_sync",
                title = "MGRP addres.meta Sync",
                status = CheckStatus.WARN,
                message = "addres.meta differs from local cache (game=${remote.sizeBytes}B ${remote.sha256.take(12)}, local=${localSize}B ${localSha.take(12)}).",
                details = mapOf(
                    "game_size_bytes" to remote.sizeBytes.toString(),
                    "local_size_bytes" to localSize.toString(),
                    "game_sha256_prefix" to remote.sha256.take(12),
                    "local_sha256_prefix" to localSha.take(12),
                ),
            )
        }
    }

    private fun checkPartRemnants(backendReady: Boolean, listing: AssetFileListing?): CheckItem {
        if (!backendReady) {
            return CheckItem(
                id = "part_remnants",
                title = "Incomplete .part Files",
                status = CheckStatus.WARN,
                message = "File access not ready; skipped .part remnant scan.",
            )
        }
        if (listing == null || !listing.ok) {
            val err = listing?.error?.ifBlank { "unknown error" } ?: "listing unavailable"
            return CheckItem(
                id = "part_remnants",
                title = "Incomplete .part Files",
                status = CheckStatus.WARN,
                message = "Could not scan .part files: $err",
            )
        }
        val partFiles = listing.entries
            .map { it.relativePath }
            .filter { it.endsWith(PART_EXTENSION, ignoreCase = true) }
            .sorted()
        val details = mutableMapOf(
            "scanned_files" to listing.entries.size.toString(),
            "part_count" to partFiles.size.toString(),
        )
        if (listing.truncated) {
            details["truncated"] = listing.truncationReason.ifBlank { "true" }
        }
        if (partFiles.isNotEmpty()) {
            details["samples"] = partFiles.take(MAX_SAMPLE_PATHS).joinToString(", ")
            return CheckItem(
                id = "part_remnants",
                title = "Incomplete .part Files",
                status = CheckStatus.WARN,
                message = "Found ${partFiles.size} leftover .part file(s).",
                details = details,
            )
        }
        if (listing.truncated) {
            return CheckItem(
                id = "part_remnants",
                title = "Incomplete .part Files",
                status = CheckStatus.WARN,
                message = "No .part files in scanned range, but listing was truncated (${listing.truncationReason}).",
                details = details,
            )
        }
        return CheckItem(
            id = "part_remnants",
            title = "Incomplete .part Files",
            status = CheckStatus.OK,
            message = "No leftover .part files found (${listing.entries.size} files scanned).",
            details = details,
        )
    }

    private fun checkServerCoreFiles(activeCodeDir: File): CheckItem {
        val tablesDir = File(activeCodeDir, "decoded_tables")
        val missing = mutableListOf<String>()
        for (tbl in CORE_DECODED_TABLES) {
            val f = File(tablesDir, tbl)
            if (!f.isFile || f.length() <= 0L) missing.add("decoded_tables/$tbl")
        }
        for (rootJson in CORE_ROOT_JSONS) {
            val f = File(activeCodeDir, rootJson)
            if (!f.isFile || f.length() <= 0L) missing.add(rootJson)
        }
        val total = CORE_DECODED_TABLES.size + CORE_ROOT_JSONS.size
        return if (missing.isEmpty()) {
            CheckItem(
                id = "server_core_files",
                title = "Server Core Tables & Config",
                status = CheckStatus.OK,
                message = "All $total core server files present in active/.",
                details = mapOf("checked_count" to total.toString()),
            )
        } else {
            CheckItem(
                id = "server_core_files",
                title = "Server Core Tables & Config",
                status = CheckStatus.FAIL,
                message = "Missing or empty ${missing.size}/$total core server file(s).",
                details = mapOf(
                    "missing_count" to missing.size.toString(),
                    "samples" to missing.take(MAX_SAMPLE_PATHS).joinToString(", "),
                ),
            )
        }
    }

    private fun checkServerPorts(ports: PortsStatus): CheckItem {
        val down = buildList {
            if (!ports.login3000) add("3000")
            if (!ports.game4000) add("4000")
            if (!ports.admin) add(PortProbe.ADMIN_PORT.toString())
            if (!ports.cdn) add(PortProbe.CDN_PORT.toString())
        }
        return if (down.isEmpty()) {
            CheckItem(
                id = "server_ports",
                title = "Local Server Ports",
                status = CheckStatus.OK,
                message = "All 4 ports are listening (3000, 4000, ${PortProbe.ADMIN_PORT}, ${PortProbe.CDN_PORT}).",
            )
        } else {
            CheckItem(
                id = "server_ports",
                title = "Local Server Ports",
                status = CheckStatus.WARN,
                message = "Stopped port(s): ${down.joinToString(", ")}.",
                details = mapOf("down_ports" to down.joinToString(",")),
            )
        }
    }

    private fun checkLocalMetaCaseDuplicates(
        region: GameRegion,
        localMetaFile: File,
        isCancelled: () -> Boolean = { false },
    ): Pair<CheckItem, MetaParseResult?> {
        if (!localMetaFile.isFile) {
            return CheckItem(
                id = "mgrp_meta_case_duplicates",
                title = "addres.meta Case Duplicates",
                status = CheckStatus.WARN,
                message = "Local mgrp_cache/${region.regionKey}/addres.meta not found; skipped duplicate scan.",
            ) to null
        }
        val fileSize = localMetaFile.length()
        if (fileSize <= 0L) {
            return CheckItem(
                id = "mgrp_meta_case_duplicates",
                title = "addres.meta Case Duplicates",
                status = CheckStatus.WARN,
                message = "Local mgrp_cache/${region.regionKey}/addres.meta is empty (0 bytes); skipped duplicate scan.",
                details = mapOf("size_bytes" to "0"),
            ) to null
        }
        if (fileSize > MAX_LOCAL_META_SCAN_BYTES) {
            return CheckItem(
                id = "mgrp_meta_case_duplicates",
                title = "addres.meta Case Duplicates",
                status = CheckStatus.WARN,
                message = "Local mgrp_cache/${region.regionKey}/addres.meta is too large to scan ($fileSize bytes).",
                details = mapOf("size_bytes" to fileSize.toString()),
            ) to null
        }
        val parsed = try {
            parseMgrpMetaEntries(localMetaFile, isCancelled = isCancelled)
                ?: return CheckItem(
                    id = "mgrp_meta_case_duplicates",
                    title = "addres.meta Case Duplicates",
                    status = CheckStatus.WARN,
                    message = "Scan cancelled while reading local addres.meta.",
                ) to null
        } catch (t: Throwable) {
            return CheckItem(
                id = "mgrp_meta_case_duplicates",
                title = "addres.meta Case Duplicates",
                status = CheckStatus.WARN,
                message = "Failed to scan local addres.meta: ${sanitizeErrorMessage(t)}",
                details = mapOf("error_type" to t.javaClass.simpleName),
            ) to null
        }
        val dupCount = parsed.caseDuplicates.size
        val details = mutableMapOf(
            "entry_count" to parsed.entryCount.toString(),
            "unique_path_count" to parsed.uniquePaths.size.toString(),
            "duplicate_group_count" to dupCount.toString(),
        )
        return if (dupCount > 0) {
            val samplePairs = parsed.caseDuplicates.entries
                .take(MAX_SAMPLE_PATHS)
                .joinToString("; ") { (_, variants) -> variants.joinToString(" vs ") }
            details["samples"] = samplePairs
            CheckItem(
                id = "mgrp_meta_case_duplicates",
                title = "addres.meta Case Duplicates",
                status = CheckStatus.WARN,
                message = "Found $dupCount case-duplicate group(s) across ${parsed.entryCount} addres.meta entries.",
                details = details,
            ) to parsed
        } else {
            CheckItem(
                id = "mgrp_meta_case_duplicates",
                title = "addres.meta Case Duplicates",
                status = CheckStatus.OK,
                message = "0 case duplicates across ${parsed.entryCount} addres.meta entries.",
                details = details,
            ) to parsed
        }
    }

    private fun checkAssetCompleteness(
        localMeta: MetaParseResult?,
        listing: AssetFileListing?,
        isCancelled: () -> Boolean,
    ): CheckItem? {
        if (localMeta == null || localMeta.uniquePaths.isEmpty()) {
            return CheckItem(
                id = "asset_completeness",
                title = "Full Asset Completeness",
                status = CheckStatus.WARN,
                message = "Local addres.meta has no parsed entries; cannot compare device assets.",
            )
        }
        if (listing == null || !listing.ok) {
            return CheckItem(
                id = "asset_completeness",
                title = "Full Asset Completeness",
                status = CheckStatus.WARN,
                message = "Device asset listing unavailable: ${listing?.error ?: "backend not ready"}.",
            )
        }

        val capacity = ((listing.entries.size.coerceAtMost(FileTreeLister.MAX_ENTRIES) * 4) / 3) + 16
        val deviceSizes = HashMap<String, Long>(capacity)
        var partCount = 0
        for (entry in listing.entries) {
            val norm = entry.relativePath.replace('\\', '/').trimStart('/')
            deviceSizes[norm] = entry.sizeBytes
            if (norm.endsWith(PART_EXTENSION, ignoreCase = true)) {
                partCount++
            }
        }

        var matched = 0
        val missing = mutableListOf<String>()
        val zeroByte = mutableListOf<String>()

        for ((idx, rawPath) in localMeta.uniquePaths.withIndex()) {
            if (idx % CANCEL_CHECK_INTERVAL == 0 && isCancelled()) {
                return null
            }
            val norm = rawPath.replace('\\', '/').trimStart('/')
            val size = deviceSizes[norm]
            if (size == null) {
                missing.add(norm)
            } else if (size <= 0L) {
                zeroByte.add(norm)
            } else {
                matched++
            }
        }

        val details = mutableMapOf(
            "expected_count" to localMeta.uniquePaths.size.toString(),
            "matched_count" to matched.toString(),
            "missing_count" to missing.size.toString(),
            "zero_byte_count" to zeroByte.size.toString(),
            "part_count" to partCount.toString(),
            "device_file_count" to listing.entries.size.toString(),
        )
        if (listing.truncated) {
            details["truncated"] = listing.truncationReason.ifBlank { "true" }
        }
        if (missing.isNotEmpty()) {
            details["missing_samples"] = missing.take(MAX_SAMPLE_PATHS).joinToString(", ")
        }
        if (zeroByte.isNotEmpty()) {
            details["zero_byte_samples"] = zeroByte.take(MAX_SAMPLE_PATHS).joinToString(", ")
        }

        val hasIssue = missing.isNotEmpty() || zeroByte.isNotEmpty() || listing.truncated || partCount > 0
        val status = if (hasIssue) CheckStatus.WARN else CheckStatus.OK
        val message = buildString {
            append("Matched $matched/${localMeta.uniquePaths.size}")
            append(" (missing=${missing.size}, zero_byte=${zeroByte.size}")
            if (partCount > 0) append(", part=$partCount")
            if (listing.truncated) append(", TRUNCATED:${listing.truncationReason}")
            append(").")
        }
        return CheckItem(
            id = "asset_completeness",
            title = "Full Asset Completeness",
            status = status,
            message = message,
            details = details,
        )
    }

    private fun buildReport(
        mode: ResourceCheckMode,
        region: GameRegion,
        items: List<CheckItem>,
        cancelled: Boolean,
    ): ResourceCheckReport {
        val okCount = items.count { it.status == CheckStatus.OK }
        val warnCount = items.count { it.status == CheckStatus.WARN }
        val failCount = items.count { it.status == CheckStatus.FAIL }
        return ResourceCheckReport(
            mode = mode,
            region = region,
            items = items,
            summary = ResourceCheckSummary(okCount, warnCount, failCount),
            timestampEpochMs = clockMs(),
            cancelled = cancelled,
        )
    }

    private fun isBackendReady(status: ShizukuStatus): Boolean =
        status == ShizukuStatus.READY || status == ShizukuStatus.LEGACY_READY

    companion object {
        const val MAX_SAMPLE_PATHS = 10
        const val PART_EXTENSION = ".part"
        const val DATA_AUDIT_CACHE_FILE = "data_audit_latest.json"
        private const val CANCEL_CHECK_INTERVAL = 500
        private const val MAX_LOCAL_META_SCAN_BYTES = 32L * 1024L * 1024L
        internal const val META_SCAN_CHUNK_BYTES = 256 * 1024
        internal const val META_SCAN_OVERLAP_BYTES = 512
        private const val MAX_ERROR_MESSAGE_CHARS = 200

        // Matches CORE_DECODED_TABLES in C:\ace_work\admin_data_audit.py
        val CORE_DECODED_TABLES: List<String> = listOf(
            "Character.json",
            "Skin.json",
            "UnitStar.json",
            "Wingman.json",
            "WingmanGallery.json",
            "WingmanStar.json",
            "Pet.json",
            "PetStar.json",
            "PrivateArt.json",
            "PrivateArtStar.json",
            "PrivateArtSkill.json",
            "Stage.json",
            "ArmbandStone.json",
            "ArmbandEntry.json",
            "AcecardPool.json",
            "Phase.json",
            "Items.json",
            "CommonConfig.json",
        )

        // Matches CORE_ROOT_JSONS in C:\ace_work\admin_data_audit.py
        val CORE_ROOT_JSONS: List<String> = listOf(
            "extra_tables.json",
            "admin_names.json",
            "admin_name_overrides.json",
            "admin_curation_config.json",
            "gacha_pools.json",
            "gacha_weights.json",
            "gacha_costs.json",
            "gacha_banner_pools.json",
            "gacha_template_pools.json",
        )

        // Matches realversion\s*=\s*"([^"]+)" from game metadata literals
        private val REAL_VERSION_ATTR_REGEX = Regex("""realversion\s*=\s*"([^"]+)"""", RegexOption.IGNORE_CASE)
        private val REAL_VERSION_TAG_REGEX = Regex(
            """<(?:realversion|version|ClientRealVersion)\b[^>]*>([^<]+)</(?:realversion|version|ClientRealVersion)>""",
            RegexOption.IGNORE_CASE,
        )

        // Matches _META_ASSET_PAT in C:\ace_work\tools\check_ace_symptoms.py
        // MGRP addres.meta concatenates asset paths with no delimiter, and some filenames contain spaces/apostrophes
        // (e.g. "Art/monster_line_pink 1.unity3dArt/bolthammer_skill2_effect_2.unity3d").
        // Prevent any match from crossing an earlier asset extension or stopping mid-filename on spaces.
        private val META_ASSET_REGEX = Regex(
            """(?:^|(?<=[^A-Za-z0-9_./' -])|(?<=\.unity3d)|(?<=\.bnk)|(?<=\.wem)|(?<=\.mp4)|(?<=\.bytes))((?:(?!\.(?:unity3d|bnk|wem|mp4|bytes))[A-Za-z0-9_.'-])+/(?:(?!\.(?:unity3d|bnk|wem|mp4|bytes))[A-Za-z0-9_./' -])*?\.(?:unity3d|bnk|wem|mp4|bytes))""",
        )

        private val AUDIT_OK_REGEX = Regex(""""OK"\s*:\s*(\d+)""")
        private val AUDIT_WARN_REGEX = Regex(""""WARN"\s*:\s*(\d+)""")
        private val AUDIT_FAIL_REGEX = Regex(""""FAIL"\s*:\s*(\d+)""")
        private val AUDIT_SIG_REGEX = Regex(""""tables_signature"\s*:\s*"([^"]*)"""")

        fun parseRealVersionFromXml(xmlText: String): String? {
            val trimmed = xmlText.trim()
            if (trimmed.isEmpty() || !trimmed.contains('<')) return null
            val attrMatch = REAL_VERSION_ATTR_REGEX.find(trimmed)?.groupValues?.getOrNull(1)?.trim()
            if (!attrMatch.isNullOrEmpty()) return attrMatch
            val tagMatch = REAL_VERSION_TAG_REGEX.find(trimmed)?.groupValues?.getOrNull(1)?.trim()
            if (!tagMatch.isNullOrEmpty()) return tagMatch
            return null
        }

        fun parseMgrpMetaEntries(rawBytes: ByteArray): MetaParseResult {
            return parseMgrpMetaStream(ByteArrayInputStream(rawBytes))
                ?: MetaParseResult(0, emptyList(), emptyMap())
        }

        fun parseMgrpMetaEntries(
            metaFile: File,
            isCancelled: () -> Boolean = { false },
            chunkSizeBytes: Int = META_SCAN_CHUNK_BYTES,
            overlapBytes: Int = META_SCAN_OVERLAP_BYTES,
        ): MetaParseResult? {
            if (isCancelled()) return null
            BufferedInputStream(FileInputStream(metaFile), 64 * 1024).use { input ->
                return parseMgrpMetaStream(
                    input = input,
                    isCancelled = isCancelled,
                    chunkSizeBytes = chunkSizeBytes,
                    overlapBytes = overlapBytes,
                )
            }
        }

        internal fun parseMgrpMetaStream(
            input: InputStream,
            isCancelled: () -> Boolean = { false },
            chunkSizeBytes: Int = META_SCAN_CHUNK_BYTES,
            overlapBytes: Int = META_SCAN_OVERLAP_BYTES,
        ): MetaParseResult? {
            val safeChunk = chunkSizeBytes.coerceAtLeast(16)
            val safeOverlap = overlapBytes.coerceIn(1, safeChunk)
            val buf = ByteArray(safeChunk + safeOverlap)
            var carry = 0
            var globalOffset = 0L
            var lastConsumedGlobalEnd = 0L

            var entryCount = 0
            val firstByLower = LinkedHashMap<String, String>()
            var dupVariants: HashMap<String, LinkedHashSet<String>>? = null

            while (true) {
                if (isCancelled()) return null
                val readResult = readUpTo(input, buf, carry, buf.size - carry)
                val bytesRead = readResult.first
                val eof = readResult.second
                val validLen = carry + bytesRead
                if (validLen <= 0) break

                val commitEnd = if (eof) validLen else (validLen - safeOverlap).coerceAtLeast(1)
                val iso = String(buf, 0, validLen, Charsets.ISO_8859_1)
                var deferredStart = -1
                var matchIdx = 0

                for (match in META_ASSET_REGEX.findAll(iso)) {
                    if (matchIdx % CANCEL_CHECK_INTERVAL == 0 && isCancelled()) {
                        return null
                    }
                    matchIdx++
                    val mStart = match.range.first
                    val mEnd = match.range.last + 1
                    if (!eof && mEnd > commitEnd) {
                        deferredStart = mStart
                        break
                    }
                    val globalStart = globalOffset + mStart
                    if (globalStart < lastConsumedGlobalEnd) {
                        continue
                    }

                    val entry = match.groupValues[1]
                    entryCount++
                    lastConsumedGlobalEnd = globalOffset + mEnd

                    val lower = entry.lowercase(Locale.ROOT)
                    val first = firstByLower[lower]
                    if (first == null) {
                        firstByLower[lower] = entry
                    } else if (first != entry) {
                        val map = dupVariants ?: HashMap<String, LinkedHashSet<String>>().also { dupVariants = it }
                        val set = map.getOrPut(lower) {
                            LinkedHashSet<String>().apply { add(first) }
                        }
                        set.add(entry)
                    }
                }

                if (eof) break

                val carryFrom = if (deferredStart in 1 until commitEnd) {
                    deferredStart
                } else {
                    commitEnd
                }
                carry = validLen - carryFrom
                if (carry > 0) {
                    System.arraycopy(buf, carryFrom, buf, 0, carry)
                }
                globalOffset += carryFrom
            }

            val caseDuplicates = sortedMapOf<String, List<String>>()
            dupVariants?.forEach { (lower, variants) ->
                if (variants.size > 1) {
                    caseDuplicates[lower] = variants.sorted()
                }
            }
            return MetaParseResult(
                entryCount = entryCount,
                uniquePaths = ArrayList(firstByLower.values),
                caseDuplicates = caseDuplicates,
            )
        }

        private fun readUpTo(input: InputStream, buf: ByteArray, offset: Int, maxLen: Int): Pair<Int, Boolean> {
            var total = 0
            while (total < maxLen) {
                val n = input.read(buf, offset + total, maxLen - total)
                if (n < 0) {
                    return total to true
                }
                if (n == 0) continue
                total += n
            }
            return total to false
        }

        fun computeTablesSignature(activeCodeDir: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            val tablesDir = File(activeCodeDir, "decoded_tables")
            for (tbl in CORE_DECODED_TABLES) {
                val f = File(tablesDir, tbl)
                val token = if (f.isFile) "${tbl}:${f.length()}:${f.lastModified()}\n" else "${tbl}:MISSING\n"
                md.update(token.toByteArray(Charsets.UTF_8))
            }
            for (rj in CORE_ROOT_JSONS) {
                val f = File(activeCodeDir, rj)
                val token = if (f.isFile) "${rj}:${f.length()}:${f.lastModified()}\n" else "${rj}:MISSING\n"
                md.update(token.toByteArray(Charsets.UTF_8))
            }
            return md.digest().joinToString("") { "%02x".format(it) }.take(16)
        }

        fun defaultAdminAuditProvider(
            activeCodeDir: File,
            dataDir: File,
            tablesSignature: String,
        ): AdminAuditCheckResult {
            val auditScript = File(activeCodeDir, "admin_data_audit.py")
            if (!auditScript.isFile) {
                return AdminAuditCheckResult(
                    status = CheckStatus.WARN,
                    message = "admin_data_audit.py not found in active server bundle (e.g. v0.5.2). Import OTA v0.5.3 to enable full Admin UI data audit.",
                    details = mapOf("script_present" to "false"),
                )
            }
            val cachedFile = File(dataDir, DATA_AUDIT_CACHE_FILE)
            if (!cachedFile.isFile) {
                return AdminAuditCheckResult(
                    status = CheckStatus.WARN,
                    message = "admin_data_audit.py is installed, but no cached audit report exists yet. Start or restart the server to generate it.",
                    details = mapOf(
                        "script_present" to "true",
                        "cache_present" to "false",
                        "tables_signature" to tablesSignature,
                    ),
                )
            }
            val raw = runCatching { cachedFile.readText(Charsets.UTF_8) }.getOrNull().orEmpty()
            val okCount = AUDIT_OK_REGEX.find(raw)?.groupValues?.getOrNull(1)?.toIntOrNull()
            val warnCount = AUDIT_WARN_REGEX.find(raw)?.groupValues?.getOrNull(1)?.toIntOrNull()
            val failCount = AUDIT_FAIL_REGEX.find(raw)?.groupValues?.getOrNull(1)?.toIntOrNull()
            if (okCount == null || warnCount == null || failCount == null) {
                return AdminAuditCheckResult(
                    status = CheckStatus.WARN,
                    message = "Cached admin data audit report is unreadable or corrupted.",
                    details = mapOf("script_present" to "true", "cache_valid" to "false"),
                )
            }
            val cachedSig = AUDIT_SIG_REGEX.find(raw)?.groupValues?.getOrNull(1)
            val stale = !cachedSig.isNullOrBlank() && cachedSig != tablesSignature
            val status = when {
                failCount > 0 -> CheckStatus.FAIL
                stale || warnCount > 0 -> CheckStatus.WARN
                else -> CheckStatus.OK
            }
            val staleNote = if (stale) " (tables changed since last audit)" else ""
            return AdminAuditCheckResult(
                status = status,
                message = "Admin data audit: OK=$okCount, WARN=$warnCount, FAIL=$failCount$staleNote.",
                details = mapOf(
                    "ok_count" to okCount.toString(),
                    "warn_count" to warnCount.toString(),
                    "fail_count" to failCount.toString(),
                    "stale" to stale.toString(),
                ),
            )
        }

        fun renderReportText(report: ResourceCheckReport): String {
            val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            val sb = StringBuilder()
            sb.append("ACECRAFT Resource Check Report\n")
            sb.append("mode=").append(report.mode.name)
                .append(" region=").append(report.region.id)
                .append(" cancelled=").append(report.cancelled)
                .append(" timestamp=").append(fmt.format(Date(report.timestampEpochMs)))
                .append('\n')
            sb.append("summary: OK=").append(report.summary.okCount)
                .append(" WARN=").append(report.summary.warnCount)
                .append(" FAIL=").append(report.summary.failCount)
                .append('\n')
            for (item in report.items) {
                sb.append('[').append(item.status.name).append("] ")
                    .append(item.id).append(" (").append(item.title).append("): ")
                    .append(item.message).append('\n')
                for ((k, v) in item.details) {
                    sb.append("  ").append(k).append('=').append(v).append('\n')
                }
            }
            return LogExporter.sanitizeLogText(sb.toString())
        }
    }
}
