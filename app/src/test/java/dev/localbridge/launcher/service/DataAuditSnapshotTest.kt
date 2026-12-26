package dev.localbridge.launcher.service

import dev.localbridge.launcher.game.CheckStatus
import dev.localbridge.launcher.game.GameResourceChecker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DataAuditSnapshotTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun setupActiveCodeDir(withAuditScript: Boolean): File {
        val codeDir = tempFolder.newFolder("active")
        val tablesDir = File(codeDir, "decoded_tables").apply { mkdirs() }
        for (tbl in GameResourceChecker.CORE_DECODED_TABLES) {
            File(tablesDir, tbl).writeText("{\"data\":[]}")
        }
        for (rj in GameResourceChecker.CORE_ROOT_JSONS) {
            File(codeDir, rj).writeText("{}")
        }
        if (withAuditScript) {
            File(codeDir, "admin_data_audit.py").writeText("# stub")
        }
        return codeDir
    }

    @Test
    fun buildDataAuditSnapshotJsonInjectsAndUpdatesSignatureAndTimestamp() {
        val bare = """{"ok":true,"summary":{"OK":17,"WARN":1,"FAIL":0},"checks":[]}"""
        val built = ServerForegroundService.buildDataAuditSnapshotJson(
            rawAuditJson = bare,
            tablesSignature = "abcdef0123456789",
            timestampUtc = "2026-12-25T13:00:00Z",
        )
        assertNotNull(built)
        assertTrue(built!!.contains(""""tables_signature":"abcdef0123456789""""))
        assertTrue(built.contains(""""timestamp_utc":"2026-12-25T13:00:00Z""""))
        assertTrue(built.contains(""""OK":17"""))

        val replaced = ServerForegroundService.buildDataAuditSnapshotJson(
            rawAuditJson = """{"available":true,"tables_signature":"old","timestamp_utc":"old","summary":{"OK":10,"WARN":0,"FAIL":0}}""",
            tablesSignature = "new1234567890abc",
            timestampUtc = "2026-12-25T14:00:00Z",
        )
        assertNotNull(replaced)
        assertTrue(replaced!!.contains(""""tables_signature":"new1234567890abc""""))
        assertTrue(replaced.contains(""""timestamp_utc":"2026-12-25T14:00:00Z""""))
        assertFalse(replaced.contains(""""tables_signature":"old""""))

        assertNull(
            ServerForegroundService.buildDataAuditSnapshotJson(
                rawAuditJson = """{"available":false,"reason":"missing"}""",
                tablesSignature = "abc",
                timestampUtc = "2026-12-25T14:00:00Z",
            ),
        )
        assertNull(
            ServerForegroundService.buildDataAuditSnapshotJson(
                rawAuditJson = "not-json",
                tablesSignature = "abc",
                timestampUtc = "2026-12-25T14:00:00Z",
            ),
        )
    }

    @Test
    fun writeDataAuditSnapshotAtomicMatchesGameResourceCheckerSignature() {
        val codeDir = setupActiveCodeDir(withAuditScript = true)
        val dataDir = tempFolder.newFolder("user_data")

        val wrote = ServerForegroundService.writeDataAuditSnapshotAtomic(
            dataDir = dataDir,
            activeCodeDir = codeDir,
            auditJsonRunner = { _, sig, ts ->
                """{"ok":true,"available":true,"tables_signature":"$sig","timestamp_utc":"$ts","summary":{"OK":17,"WARN":1,"FAIL":0},"checks":[]}"""
            },
            clockMs = { 1_798_200_000_000L },
        )
        assertTrue(wrote)

        val cacheFile = File(dataDir, GameResourceChecker.DATA_AUDIT_CACHE_FILE)
        assertTrue(cacheFile.isFile)
        assertFalse(File(dataDir, ".${GameResourceChecker.DATA_AUDIT_CACHE_FILE}.tmp").exists())

        val readerSig = GameResourceChecker.computeTablesSignature(codeDir)
        val checkResult = GameResourceChecker.defaultAdminAuditProvider(codeDir, dataDir, readerSig)
        assertEquals(CheckStatus.WARN, checkResult.status)
        assertEquals("false", checkResult.details["stale"])
        assertEquals("17", checkResult.details["ok_count"])
        assertEquals("1", checkResult.details["warn_count"])
        assertEquals("0", checkResult.details["fail_count"])

        // When a core table changes, reader must detect staleness against written signature.
        val modified = File(codeDir, "extra_tables.json")
        modified.writeText("{\"changed\":true}")
        val newSig = GameResourceChecker.computeTablesSignature(codeDir)
        val staleResult = GameResourceChecker.defaultAdminAuditProvider(codeDir, dataDir, newSig)
        assertEquals("true", staleResult.details["stale"])
        assertTrue(staleResult.message.contains("tables changed"))
    }

    @Test
    fun writeDataAuditSnapshotAtomicSkipsWhenScriptMissing() {
        val codeDir = setupActiveCodeDir(withAuditScript = false)
        val dataDir = tempFolder.newFolder("user_data_old")

        var invoked = false
        val wrote = ServerForegroundService.writeDataAuditSnapshotAtomic(
            dataDir = dataDir,
            activeCodeDir = codeDir,
            auditJsonRunner = { _, _, _ ->
                invoked = true
                "{}"
            },
        )
        assertFalse(wrote)
        assertFalse(invoked)
        assertFalse(File(dataDir, GameResourceChecker.DATA_AUDIT_CACHE_FILE).exists())
    }

    @Test
    fun appendServiceLogLineCapsLogAtMaxBytes() {
        val dataDir = tempFolder.newFolder("user_data_log")
        val maxBytes = 1024L
        repeat(40) { idx ->
            ServerForegroundService.appendServiceLogLine(
                dataDir = dataDir,
                line = "EVENT_$idx " + "x".repeat(48),
                maxBytes = maxBytes,
                clockMs = { 1000L + idx },
            )
        }

        val logFile = File(dataDir, ServerForegroundService.SERVICE_LOG_FILE)
        assertTrue(logFile.isFile)
        assertTrue("Expected log <= $maxBytes bytes, got ${logFile.length()}", logFile.length() <= maxBytes)
        val text = logFile.readText(Charsets.UTF_8)
        assertTrue(text.contains("EVENT_39"))
        assertFalse(text.contains("EVENT_0 "))
        val leftoverTmps = dataDir.listFiles()?.filter { it.name.endsWith(".tmp") }.orEmpty()
        assertTrue(leftoverTmps.isEmpty())
    }
}
