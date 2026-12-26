package dev.localbridge.launcher.game

import dev.localbridge.launcher.net.PortsStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class GameResourceCheckerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeCheckBackend(
        var status: ShizukuStatus = ShizukuStatus.READY,
        var realVersion: RealVersionReadResult = RealVersionReadResult(
            exists = true,
            content = """<root realversion="1.3.141.373.5" />""",
            sizeBytes = 35L,
        ),
        var remoteMeta: TargetFileInfo = TargetFileInfo(exists = false, sizeBytes = 0L, sha256 = ""),
        var assetListing: AssetFileListing = AssetFileListing(ok = true, truncated = false),
    ) : BundleAccessBackend {
        var listCallCount = 0

        override fun checkStatus(): ShizukuStatus = status
        override fun requestPermission(requestCode: Int) {}
        override fun inspectTargetFile(region: GameRegion): TargetFileInfo =
            TargetFileInfo(
                exists = true,
                sizeBytes = GameBundleConstants.KNOWN_PATCHED_SIZE_BYTES,
                sha256 = GameBundleConstants.KNOWN_PATCHED_SHA256,
            )

        override fun forceStopGame(region: GameRegion): BackendOpResult = BackendOpResult(true, "ok")
        override fun backupOriginalTo(region: GameRegion, destFile: File): BackendOpResult = BackendOpResult(true, "ok")
        override fun writePatchedFrom(region: GameRegion, sourceFile: File): BackendOpResult = BackendOpResult(true, "ok")
        override fun restoreOriginalFrom(region: GameRegion, backupFile: File): BackendOpResult = BackendOpResult(true, "ok")
        override fun syncMgrpMeta(region: GameRegion, dataDir: File): MgrpMetaSyncResult =
            MgrpMetaSyncResult(MgrpMetaSyncStatus.UP_TO_DATE, "ok")

        override fun readRealVersionXml(region: GameRegion): RealVersionReadResult = realVersion
        override fun inspectMgrpMeta(region: GameRegion): TargetFileInfo = remoteMeta
        override fun listGameAssetFiles(region: GameRegion): AssetFileListing {
            listCallCount++
            return assetListing
        }

        override fun release() {}
    }

    private fun setupActiveCodeDir(includeAuditScript: Boolean = false): File {
        val codeDir = tempFolder.newFolder("active")
        val tablesDir = File(codeDir, "decoded_tables").apply { mkdirs() }
        for (tbl in GameResourceChecker.CORE_DECODED_TABLES) {
            File(tablesDir, tbl).writeText("{\"data\":[{\"_key\":1}]}")
        }
        for (rj in GameResourceChecker.CORE_ROOT_JSONS) {
            File(codeDir, rj).writeText("{}")
        }
        if (includeAuditScript) {
            File(codeDir, "admin_data_audit.py").writeText("# stub")
        }
        return codeDir
    }

    private fun writeLocalMeta(dataDir: File, region: GameRegion, content: String): File {
        val meta = File(dataDir, region.mgrpCacheRelativePath())
        meta.parentFile?.mkdirs()
        meta.writeBytes(content.toByteArray(Charsets.ISO_8859_1))
        return meta
    }

    private fun patchedSnapshot(): GameBundleSnapshot = GameBundleSnapshot(
        shizukuStatus = ShizukuStatus.READY,
        logicStatus = LogicFileStatus.OFFLINE_PATCHED,
        targetFileInfo = TargetFileInfo(
            exists = true,
            sizeBytes = GameBundleConstants.KNOWN_PATCHED_SIZE_BYTES,
            sha256 = GameBundleConstants.KNOWN_PATCHED_SHA256,
        ),
        backupMetadata = null,
        backupFileExists = true,
        installedGameVersionCode = 1313937131L,
        installedGameVersionName = "1.3.139",
    )

    private fun findItem(report: ResourceCheckReport, id: String): CheckItem =
        report.items.firstOrNull { it.id == id }
            ?: throw AssertionError("Check item '$id' not found in ${report.items.map { it.id }}")

    @Test
    fun standardCheckAllOkWithoutForcingStreamVersion() {
        val codeDir = setupActiveCodeDir()
        val dataDir = tempFolder.newFolder("user_data")
        val localMeta = writeLocalMeta(dataDir, GameRegion.ASIA, "Art/Ekko.unity3d\u0000Audio/sfx.bnk\u0000")
        val sha = MgrpMetaSyncer.computeSha256(localMeta)
        val backend = FakeCheckBackend(
            remoteMeta = TargetFileInfo(true, localMeta.length(), sha),
            assetListing = AssetFileListing(
                ok = true,
                truncated = false,
                entries = listOf(
                    AssetFileEntry("Art/Ekko.unity3d", 100L),
                    AssetFileEntry("Audio/sfx.bnk", 50L),
                ),
            ),
        )
        val checker = GameResourceChecker(
            backend = backend,
            bundleSnapshotProvider = { patchedSnapshot() },
            portsStatusProvider = { PortsStatus(login3000 = true, game4000 = true, admin = true, cdn = true) },
            clockMs = { 1_700_000_000_000L },
        )

        val report = checker.runStandardCheck(GameRegion.ASIA, codeDir, dataDir)
        assertEquals(ResourceCheckMode.STANDARD, report.mode)
        assertEquals(0, report.summary.failCount)
        assertEquals(0, report.summary.warnCount)
        assertEquals(0, backend.listCallCount)
        assertEquals(CheckStatus.OK, findItem(report, "realversion_xml").status)
        assertTrue(findItem(report, "realversion_xml").message.contains("1.3.141.373.5"))
        assertEquals(CheckStatus.OK, findItem(report, "mgrp_meta_sync").status)
        assertEquals("true", findItem(report, "part_remnants").details["skipped"])
        assertEquals(CheckStatus.OK, findItem(report, "mgrp_meta_case_duplicates").status)
    }

    @Test
    fun standardCheckWarnsOnMetaMismatchBadXmlAndCaseDuplicatesAndSkipsFullListing() {
        val codeDir = setupActiveCodeDir()
        val dataDir = tempFolder.newFolder("user_data_warn")
        writeLocalMeta(
            dataDir,
            GameRegion.US,
            "Art/DarkClaw.unity3d\u0000Art/darkclaw.unity3d\u0000",
        )
        val backend = FakeCheckBackend(
            realVersion = RealVersionReadResult(exists = true, content = "not-xml", sizeBytes = 7L),
            remoteMeta = TargetFileInfo(true, 9999L, "deadbeef"),
            assetListing = AssetFileListing(
                ok = true,
                truncated = false,
                entries = listOf(AssetFileEntry("lua/temp.unity3d.part", 12L)),
            ),
        )
        val progressSteps = mutableListOf<Int>()
        val checker = GameResourceChecker(
            backend = backend,
            bundleSnapshotProvider = { patchedSnapshot() },
            portsStatusProvider = { PortsStatus(login3000 = true, game4000 = true, admin = true, cdn = true) },
        )

        val report = checker.runStandardCheck(
            region = GameRegion.US,
            activeCodeDir = codeDir,
            dataDir = dataDir,
            onProgress = { pct, _ -> progressSteps.add(pct) },
        )
        assertEquals(0, report.summary.failCount)
        assertEquals(0, backend.listCallCount)
        assertTrue("Expected incremental progress steps, got $progressSteps", progressSteps.size >= 5)
        assertEquals(100, progressSteps.last())
        assertEquals(CheckStatus.WARN, findItem(report, "realversion_xml").status)
        assertEquals(CheckStatus.WARN, findItem(report, "mgrp_meta_sync").status)
        val stdPartItem = findItem(report, "part_remnants")
        assertEquals(CheckStatus.OK, stdPartItem.status)
        assertEquals("true", stdPartItem.details["skipped"])
        val dupItem = findItem(report, "mgrp_meta_case_duplicates")
        assertEquals(CheckStatus.WARN, dupItem.status)
        assertTrue(dupItem.details["samples"].orEmpty().contains("Art/DarkClaw.unity3d"))

        // Full mode still runs asset listing and flags .part remnants.
        val fullReport = checker.runFullCheck(GameRegion.US, codeDir, dataDir)
        assertEquals(1, backend.listCallCount)
        val fullPartItem = findItem(fullReport, "part_remnants")
        assertEquals(CheckStatus.WARN, fullPartItem.status)
        assertTrue(fullPartItem.details["samples"].orEmpty().contains("lua/temp.unity3d.part"))
    }

    @Test
    fun parseMgrpMetaEntriesHandlesSpacesApostrophesAndConcatenatedPathsWithoutMerging() {
        val sample = (
            "\u0006\u0041\u0087UI/Form_WeFly_SDLogin.unity3d" +
                "Art/flymouse.unity3d" +
                "Art/monster_line_pink 1.unity3d" +
                "Art/bolthammer_skill2_effect_2.unity3d" +
                "Art/nightmarebarrel _monster1.unity3d" +
                "Art/meanfool_bullet1.unity3d" +
                "Animations/Ani_SDLogin_ComBtn - Copy.unity3d" +
                "Animations/Ani_SDLogin_ComBtn.unity3d" +
                "Art/Hero'sArrival.unity3d" +
                "Art/Hero'sArrivalPlus.unity3d" +
                "Material/GenSenMaruGothicRUTTF-Bold Atlas Material_white.unity3d" +
                "Material/Dracula_skill_item_line.unity3d" +
                "Material/UIVFX_Pet_Glow_6 1.unity3d" +
                "Material/UIVFX_Pet_Glow_6.unity3d" +
                "Art/DarkClaw.unity3d" +
                "Art/darkclaw.unity3d" +
                "UnityFS\u0000"
            ).toByteArray(Charsets.ISO_8859_1)

        val parsed = GameResourceChecker.parseMgrpMetaEntries(sample)
        assertEquals(
            listOf(
                "UI/Form_WeFly_SDLogin.unity3d",
                "Art/flymouse.unity3d",
                "Art/monster_line_pink 1.unity3d",
                "Art/bolthammer_skill2_effect_2.unity3d",
                "Art/nightmarebarrel _monster1.unity3d",
                "Art/meanfool_bullet1.unity3d",
                "Animations/Ani_SDLogin_ComBtn - Copy.unity3d",
                "Animations/Ani_SDLogin_ComBtn.unity3d",
                "Art/Hero'sArrival.unity3d",
                "Art/Hero'sArrivalPlus.unity3d",
                "Material/GenSenMaruGothicRUTTF-Bold Atlas Material_white.unity3d",
                "Material/Dracula_skill_item_line.unity3d",
                "Material/UIVFX_Pet_Glow_6 1.unity3d",
                "Material/UIVFX_Pet_Glow_6.unity3d",
                "Art/DarkClaw.unity3d",
            ),
            parsed.uniquePaths,
        )
        assertEquals(16, parsed.entryCount)
        assertTrue(parsed.uniquePaths.none { it.indexOf(".unity3d") != it.lastIndexOf(".unity3d") })
        assertEquals(
            listOf("Art/DarkClaw.unity3d", "Art/darkclaw.unity3d"),
            parsed.caseDuplicates["art/darkclaw.unity3d"],
        )

        // Also guard against a standalone corrupted tail prefix from the old regex output.
        val tailPrefix = "1.unity3dArt/bolthammer_skill2_effect_2.unity3d".toByteArray(Charsets.ISO_8859_1)
        val tailParsed = GameResourceChecker.parseMgrpMetaEntries(tailPrefix)
        assertEquals(listOf("Art/bolthammer_skill2_effect_2.unity3d"), tailParsed.uniquePaths)
    }

    @Test
    fun fullCheckMatchesAllMissingZeroByteAndReusesSingleListingCall() {
        val codeDir = setupActiveCodeDir(includeAuditScript = true)
        val dataDir = tempFolder.newFolder("user_data_full")
        val sig = GameResourceChecker.computeTablesSignature(codeDir)
        File(dataDir, GameResourceChecker.DATA_AUDIT_CACHE_FILE).writeText(
            """{"summary":{"OK":17,"WARN":1,"FAIL":0},"tables_signature":"$sig"}""",
        )
        val localMeta = writeLocalMeta(
            dataDir,
            GameRegion.ASIA,
            "Art/A.unity3d\u0000Art/B.unity3d\u0000Art/C.unity3d\u0000",
        )
        val sha = MgrpMetaSyncer.computeSha256(localMeta)
        val backend = FakeCheckBackend(
            remoteMeta = TargetFileInfo(true, localMeta.length(), sha),
            assetListing = AssetFileListing(
                ok = true,
                truncated = false,
                entries = listOf(
                    AssetFileEntry("Art/A.unity3d", 10L),
                    AssetFileEntry("Art/B.unity3d", 0L),
                ),
            ),
        )
        val checker = GameResourceChecker(
            backend = backend,
            bundleSnapshotProvider = { patchedSnapshot() },
            portsStatusProvider = { PortsStatus(login3000 = true, game4000 = true, admin = true, cdn = true) },
        )

        val report = checker.runFullCheck(GameRegion.ASIA, codeDir, dataDir)
        assertFalse(report.cancelled)
        assertEquals(1, backend.listCallCount)
        val comp = findItem(report, "asset_completeness")
        assertEquals(CheckStatus.WARN, comp.status)
        assertEquals("1", comp.details["matched_count"])
        assertEquals("1", comp.details["missing_count"])
        assertEquals("1", comp.details["zero_byte_count"])
        assertEquals("Art/C.unity3d", comp.details["missing_samples"])
        assertEquals("Art/B.unity3d", comp.details["zero_byte_samples"])
        assertEquals(CheckStatus.WARN, findItem(report, "admin_data_audit").status)

        // All matching case
        backend.assetListing = AssetFileListing(
            ok = true,
            truncated = false,
            entries = listOf(
                AssetFileEntry("Art/A.unity3d", 10L),
                AssetFileEntry("Art/B.unity3d", 20L),
                AssetFileEntry("Art/C.unity3d", 30L),
            ),
        )
        val okReport = checker.runFullCheck(GameRegion.ASIA, codeDir, dataDir)
        assertEquals(CheckStatus.OK, findItem(okReport, "asset_completeness").status)
    }

    @Test
    fun fullCheckSupportsCancellationAndWarnsWhenAuditScriptMissing() {
        val codeDir = setupActiveCodeDir(includeAuditScript = false)
        val dataDir = tempFolder.newFolder("user_data_cancel")
        val localMeta = writeLocalMeta(dataDir, GameRegion.ASIA, "Art/A.unity3d\u0000")
        val sha = MgrpMetaSyncer.computeSha256(localMeta)
        val backend = FakeCheckBackend(
            remoteMeta = TargetFileInfo(true, localMeta.length(), sha),
            assetListing = AssetFileListing(
                ok = true,
                truncated = false,
                entries = listOf(AssetFileEntry("Art/A.unity3d", 10L)),
            ),
        )
        val checker = GameResourceChecker(
            backend = backend,
            bundleSnapshotProvider = { patchedSnapshot() },
            portsStatusProvider = { PortsStatus(login3000 = true, game4000 = true, admin = true, cdn = true) },
        )

        // Cancel immediately on second progress step
        val checks = AtomicInteger(0)
        val cancelledReport = checker.runFullCheck(
            region = GameRegion.ASIA,
            activeCodeDir = codeDir,
            dataDir = dataDir,
            isCancelled = { checks.incrementAndGet() >= 2 },
        )
        assertTrue(cancelledReport.cancelled)

        // Missing admin_data_audit.py (legacy v0.5.2 OTA) -> WARN, no crash
        val fullReport = checker.runFullCheck(GameRegion.ASIA, codeDir, dataDir)
        assertFalse(fullReport.cancelled)
        val auditItem = findItem(fullReport, "admin_data_audit")
        assertEquals(CheckStatus.WARN, auditItem.status)
        assertTrue(auditItem.message.contains("v0.5.2"))

        // renderReportText sanitizes secrets
        val dirtyReport = fullReport.copy(
            items = fullReport.items + CheckItem(
                id = "secret_test",
                title = "Secret Test",
                status = CheckStatus.WARN,
                message = "token=abc123 did=did-and_999 open_id=xyz Cookie: admin_sid=s3cr3t PIN: 123456",
            ),
        )
        val rendered = GameResourceChecker.renderReportText(dirtyReport)
        assertFalse(rendered.contains("abc123"))
        assertFalse(rendered.contains("did-and_999"))
        assertFalse(rendered.contains("s3cr3t"))
        assertFalse(rendered.contains("123456"))
        assertTrue(rendered.contains("[REDACTED]"))
    }

    @Test
    fun standardAndFullCheckIsolateExceptionsPerStep() {
        val codeDir = setupActiveCodeDir(includeAuditScript = false)
        val dataDir = tempFolder.newFolder("user_data_errors")
        writeLocalMeta(dataDir, GameRegion.ASIA, "Art/A.unity3d\u0000")

        // 1. checkStatus() throws -> adds shizuku_status WARN and continues remaining checks.
        val statusThrowBackend = object : BundleAccessBackend by FakeCheckBackend() {
            override fun checkStatus(): ShizukuStatus = throw SecurityException("binder denied")
        }
        val statusChecker = GameResourceChecker(
            backend = statusThrowBackend,
            bundleSnapshotProvider = { patchedSnapshot() },
            portsStatusProvider = { PortsStatus(login3000 = true, game4000 = true, admin = true, cdn = true) },
        )
        val statusReport = statusChecker.runStandardCheck(GameRegion.ASIA, codeDir, dataDir)
        val shizukuItem = findItem(statusReport, "shizuku_status")
        assertEquals(CheckStatus.WARN, shizukuItem.status)
        assertEquals("SecurityException", shizukuItem.details["error_type"])
        assertEquals(CheckStatus.OK, findItem(statusReport, "server_core_files").status)
        assertEquals(CheckStatus.OK, findItem(statusReport, "server_ports").status)

        // 2. Individual step failures in Full mode become WARN items without aborting the report.
        val stepThrowBackend = object : BundleAccessBackend by FakeCheckBackend() {
            override fun readRealVersionXml(region: GameRegion): RealVersionReadResult =
                throw IllegalStateException("xml boom")
            override fun inspectMgrpMeta(region: GameRegion): TargetFileInfo =
                throw RuntimeException("meta boom")
            override fun listGameAssetFiles(region: GameRegion): AssetFileListing =
                throw IllegalStateException("list boom")
        }
        val stepChecker = GameResourceChecker(
            backend = stepThrowBackend,
            bundleSnapshotProvider = { throw RuntimeException("snapshot boom") },
            portsStatusProvider = { throw IllegalStateException("ports boom") },
        )
        val fullReport = stepChecker.runFullCheck(GameRegion.ASIA, codeDir, dataDir)
        assertFalse(fullReport.cancelled)
        assertEquals(CheckStatus.WARN, findItem(fullReport, "realversion_xml").status)
        assertEquals("IllegalStateException", findItem(fullReport, "realversion_xml").details["error_type"])
        assertEquals(CheckStatus.WARN, findItem(fullReport, "logic_bundle").status)
        assertEquals("RuntimeException", findItem(fullReport, "logic_bundle").details["error_type"])
        assertEquals(CheckStatus.WARN, findItem(fullReport, "mgrp_meta_sync").status)
        assertEquals("RuntimeException", findItem(fullReport, "mgrp_meta_sync").details["error_type"])
        assertEquals(CheckStatus.WARN, findItem(fullReport, "part_remnants").status)
        assertEquals("IllegalStateException", findItem(fullReport, "part_remnants").details["error_type"])
        assertEquals(CheckStatus.OK, findItem(fullReport, "server_core_files").status)
        assertEquals(CheckStatus.WARN, findItem(fullReport, "server_ports").status)
        assertEquals("IllegalStateException", findItem(fullReport, "server_ports").details["error_type"])
        assertEquals(CheckStatus.OK, findItem(fullReport, "mgrp_meta_case_duplicates").status)
        assertEquals(CheckStatus.WARN, findItem(fullReport, "asset_completeness").status)
    }

    @Test
    fun emptyLocalMetaFileReturnsWarnWithoutCrash() {
        val codeDir = setupActiveCodeDir()
        val dataDir = tempFolder.newFolder("user_data_empty_meta")
        writeLocalMeta(dataDir, GameRegion.ASIA, "")

        val checker = GameResourceChecker(
            backend = FakeCheckBackend(),
            bundleSnapshotProvider = { patchedSnapshot() },
            portsStatusProvider = { PortsStatus(login3000 = true, game4000 = true, admin = true, cdn = true) },
        )

        val report = checker.runStandardCheck(GameRegion.ASIA, codeDir, dataDir)
        val dupItem = findItem(report, "mgrp_meta_case_duplicates")
        assertEquals(CheckStatus.WARN, dupItem.status)
        assertTrue(dupItem.message.contains("empty (0 bytes)"))
        assertEquals("0", dupItem.details["size_bytes"])
    }

    @Test
    fun fullCheckIsolatesAdminAuditProviderExceptionAndRedactsSecrets() {
        val codeDir = setupActiveCodeDir(includeAuditScript = true)
        val dataDir = tempFolder.newFolder("user_data_audit_throw")
        val localMeta = writeLocalMeta(dataDir, GameRegion.ASIA, "Art/A.unity3d\u0000")
        val sha = MgrpMetaSyncer.computeSha256(localMeta)
        val backend = FakeCheckBackend(
            remoteMeta = TargetFileInfo(true, localMeta.length(), sha),
            assetListing = AssetFileListing(
                ok = true,
                truncated = false,
                entries = listOf(AssetFileEntry("Art/A.unity3d", 10L)),
            ),
        )
        val checker = GameResourceChecker(
            backend = backend,
            bundleSnapshotProvider = { patchedSnapshot() },
            portsStatusProvider = { PortsStatus(login3000 = true, game4000 = true, admin = true, cdn = true) },
            adminAuditProvider = { _, _, _ ->
                throw IllegalStateException("audit crash token=secret123 PIN: 654321")
            },
        )

        val report = checker.runFullCheck(GameRegion.ASIA, codeDir, dataDir)
        assertFalse(report.cancelled)
        val auditItem = findItem(report, "admin_data_audit")
        assertEquals(CheckStatus.WARN, auditItem.status)
        assertEquals("IllegalStateException", auditItem.details["error_type"])
        assertFalse(auditItem.message.contains("secret123"))
        assertFalse(auditItem.message.contains("654321"))
        assertTrue(auditItem.message.contains("[REDACTED]"))
    }

    @Test
    fun standardCheckRedactsSensitiveExceptionMessages() {
        val codeDir = setupActiveCodeDir()
        val dataDir = tempFolder.newFolder("user_data_redact_std")
        writeLocalMeta(dataDir, GameRegion.ASIA, "Art/A.unity3d\u0000")

        val backend = object : BundleAccessBackend by FakeCheckBackend() {
            override fun readRealVersionXml(region: GameRegion): RealVersionReadResult =
                throw RuntimeException("ipc failed sSessionKey=deadbeef")
        }
        val checker = GameResourceChecker(
            backend = backend,
            bundleSnapshotProvider = { patchedSnapshot() },
            portsStatusProvider = { PortsStatus(login3000 = true, game4000 = true, admin = true, cdn = true) },
        )

        val report = checker.runStandardCheck(GameRegion.ASIA, codeDir, dataDir)
        val xmlItem = findItem(report, "realversion_xml")
        assertEquals(CheckStatus.WARN, xmlItem.status)
        assertFalse(xmlItem.message.contains("deadbeef"))
        assertTrue(xmlItem.message.contains("[REDACTED]"))
    }

    @Test
    fun streamingParseMgrpMetaEntriesHandlesChunkBoundaryCaseDuplicatesAndCancel() {
        val metaFile = tempFolder.newFile("boundary_addres.meta")
        // Place paths so an entry straddles the 64-byte chunk boundary and includes a case duplicate.
        val payload = (
            "Art/alpha_unit_01.unity3d" +
                "Audio/bgm_lobby_theme.bnk" +
                "Art/CrossBoundary_VeryLongAssetName_Part1.unity3d" +
                "Art/Alpha_Unit_01.unity3d" +
                "Art/final_tail.unity3d"
            )
        metaFile.writeBytes(payload.toByteArray(Charsets.ISO_8859_1))

        val parsed = GameResourceChecker.parseMgrpMetaEntries(
            metaFile = metaFile,
            isCancelled = { false },
            chunkSizeBytes = 64,
            overlapBytes = 48,
        )!!
        assertEquals(5, parsed.entryCount)
        assertEquals(
            listOf(
                "Art/alpha_unit_01.unity3d",
                "Audio/bgm_lobby_theme.bnk",
                "Art/CrossBoundary_VeryLongAssetName_Part1.unity3d",
                "Art/final_tail.unity3d",
            ),
            parsed.uniquePaths,
        )
        assertEquals(1, parsed.caseDuplicates.size)
        assertEquals(
            listOf("Art/Alpha_Unit_01.unity3d", "Art/alpha_unit_01.unity3d"),
            parsed.caseDuplicates["art/alpha_unit_01.unity3d"],
        )

        val cancelled = GameResourceChecker.parseMgrpMetaEntries(
            metaFile = metaFile,
            isCancelled = { true },
            chunkSizeBytes = 64,
            overlapBytes = 48,
        )
        assertEquals(null, cancelled)
    }
}
