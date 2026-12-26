package dev.localbridge.launcher.data

import dev.localbridge.launcher.net.PortsStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipFile

class LogExporterTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun sanitizeLogTextRedactsAllSensitivePatternsAndPreservesDiagnostics() {
        val raw = """
            2026-12-25 15:00:01 [LOGIN] client_ver=1.3.143.375.1 region=us port=3000 err=0
            2026-12-25 15:00:02 [CDN] GET /res_version5_usa/375.1/cdn_version_23/zg_addres.mgrp status=206 bytes=64 port=18082
            [ADMIN] Initial 6-digit PIN: 654321
            {"pin":"654321","did":"1234567890","token":"tok_secret_abc","open_id":"oid_999","sSessionKey":"sess_xyz"}
            did=9000000000000000001 token=offline_secret open_id=abc123 sSessionKey=key999 pin=654321
            Authorization: Bearer super_secret_jwt
            Cookie: admin_sid=sess_cookie_val; other=1
            ACE_ADMIN_PIN=654321
            Normal sentence: did not find mismatch on port 18082
        """.trimIndent()

        val sanitized = LogExporter.sanitizeLogText(raw, extraSecrets = listOf("654321"))

        assertFalse(sanitized.contains("654321"))
        assertFalse(sanitized.contains("1234567890"))
        assertFalse(sanitized.contains("tok_secret_abc"))
        assertFalse(sanitized.contains("oid_999"))
        assertFalse(sanitized.contains("sess_xyz"))
        assertFalse(sanitized.contains("9000000000000000001"))
        assertFalse(sanitized.contains("offline_secret"))
        assertFalse(sanitized.contains("abc123"))
        assertFalse(sanitized.contains("key999"))
        assertFalse(sanitized.contains("super_secret_jwt"))
        assertFalse(sanitized.contains("sess_cookie_val"))

        assertTrue(sanitized.contains("2026-12-25 15:00:01 [LOGIN] client_ver=1.3.143.375.1 region=us port=3000 err=0"))
        assertTrue(sanitized.contains("[CDN] GET /res_version5_usa/375.1/cdn_version_23/zg_addres.mgrp status=206 bytes=64 port=18082"))
        assertTrue(sanitized.contains("did not find mismatch on port 18082"))
        assertTrue(sanitized.contains("[REDACTED]"))
    }

    @Test
    fun exportLogsZipExcludesSaveAndPinFilesAndEnforcesRetention() {
        val userDataDir = File(tempFolder.root, "user_data").apply { mkdirs() }
        val cacheDir = File(tempFolder.root, "cache").apply { mkdirs() }

        File(userDataDir, "dbg.log").writeText("2026-12-25 [LOGIN] token=secret_tok\n", Charsets.UTF_8)
        File(userDataDir, "dbg.log.1").writeText("2026-12-24 [CDN] port=18082\n", Charsets.UTF_8)
        File(userDataDir, "last_start_error.txt").writeText("Port 18082 already in use", Charsets.UTF_8)
        File(userDataDir, "offline_save.json").writeText("{\"save\":1}", Charsets.UTF_8)
        File(userDataDir, "profile_state.json").writeText("{\"profile\":1}", Charsets.UTF_8)
        File(userDataDir, "fresh_profile_state.json").writeText("{\"fresh\":1}", Charsets.UTF_8)
        File(userDataDir, "admin_pin.json").writeText("{\"pin\":\"123456\"}", Charsets.UTF_8)

        val asiaMeta = File(userDataDir, "mgrp_cache/as/addres.meta").apply {
            parentFile?.mkdirs()
            writeBytes("asia-meta".encodeToByteArray())
        }

        val diagnostics = ExportDiagnostics(
            versionName = "0.5.2",
            versionCode = 3L,
            androidSdkInt = 34,
            selectedRegionLabel = "Asia",
            portsStatus = PortsStatus(login3000 = true, game4000 = true, admin = true, cdn = true),
            adminPort = 18081,
            cdnPort = 18082,
            serverCodeExists = true,
        )

        val zip1 = LogExporter.exportLogsZip(userDataDir, cacheDir, diagnostics, listOf("123456"), nowEpochMs = 1_000L)
        val zip2 = LogExporter.exportLogsZip(userDataDir, cacheDir, diagnostics, listOf("123456"), nowEpochMs = 2_000L)
        val zip3 = LogExporter.exportLogsZip(userDataDir, cacheDir, diagnostics, listOf("123456"), nowEpochMs = 3_000L)
        val zip4 = LogExporter.exportLogsZip(userDataDir, cacheDir, diagnostics, listOf("123456"), nowEpochMs = 4_000L)

        val retained = File(cacheDir, "exports").listFiles()?.map { it.name }?.sorted() ?: emptyList()
        assertEquals(3, retained.size)
        assertFalse(retained.contains(zip1.name))
        assertTrue(retained.containsAll(listOf(zip2.name, zip3.name, zip4.name)))

        ZipFile(zip4).use { zf ->
            val names = zf.entries().asSequence().map { it.name }.toSet()
            assertEquals(
                setOf(
                    "dbg.log.sanitized.txt",
                    "dbg.log.1.sanitized.txt",
                    "last_start_error.txt",
                    "launcher_diagnostics.txt",
                ),
                names,
            )
            assertFalse(names.contains("offline_save.json"))
            assertFalse(names.contains("profile_state.json"))
            assertFalse(names.contains("fresh_profile_state.json"))
            assertFalse(names.contains("admin_pin.json"))

            val dbgText = zf.getInputStream(zf.getEntry("dbg.log.sanitized.txt")).bufferedReader().readText()
            assertFalse(dbgText.contains("secret_tok"))
            assertTrue(dbgText.contains("[REDACTED]"))

            val diagText = zf.getInputStream(zf.getEntry("launcher_diagnostics.txt")).bufferedReader().readText()
            assertTrue(diagText.contains("versionName=0.5.2"))
            assertTrue(diagText.contains("versionCode=3"))
            assertTrue(diagText.contains("mgrp_cache/as/addres.meta=exists size=${asiaMeta.length()}"))
            assertTrue(diagText.contains("mgrp_cache/us/addres.meta=missing"))
            assertTrue(diagText.contains("18082:true"))
        }
    }

    @Test
    fun exportLogsZipIncludesSanitizedLastResourceCheckWhenPresentAndSkipsWhenMissing() {
        val filesRoot = File(tempFolder.root, "files_rc").apply { mkdirs() }
        val userDataDir = File(filesRoot, "user_data").apply { mkdirs() }
        val cacheDir = File(tempFolder.root, "cache_rc").apply { mkdirs() }
        val diagnostics = ExportDiagnostics(
            versionName = "0.5.3",
            versionCode = 4L,
            androidSdkInt = 34,
            selectedRegionLabel = "Asia",
            portsStatus = PortsStatus(login3000 = true, game4000 = true, admin = true, cdn = true),
            adminPort = 18081,
            cdnPort = 18082,
            serverCodeExists = true,
        )

        // 1. Missing last_resource_check.txt must not fail export or create entry.
        val zipWithout = LogExporter.exportLogsZip(
            userDataDir = userDataDir,
            cacheDir = cacheDir,
            diagnostics = diagnostics,
            extraSecrets = listOf("654321"),
            nowEpochMs = 10_000L,
            filesDir = filesRoot,
        )
        ZipFile(zipWithout).use { zf ->
            assertEquals(null, zf.getEntry("last_resource_check.txt"))
            assertTrue(zf.getEntry("launcher_diagnostics.txt") != null)
        }

        // 2. Present last_resource_check.txt must be sanitized and included.
        val reportFile = File(filesRoot, LogExporter.LAST_RESOURCE_CHECK_REL_PATH).apply {
            parentFile?.mkdirs()
            writeText(
                """
                ACECRAFT Resource Check Report
                mode=STANDARD region=as
                summary: OK=6 WARN=1 FAIL=0
                did=9000000000000000001 token=secret_rc_tok open_id=oid_rc sSessionKey=sess_rc
                Cookie: admin_sid=cookie_rc
                Authorization: Bearer jwt_rc
                pin=654321
                """.trimIndent(),
                Charsets.UTF_8,
            )
        }
        assertTrue(reportFile.isFile)
        val zipWith = LogExporter.exportLogsZip(
            userDataDir = userDataDir,
            cacheDir = cacheDir,
            diagnostics = diagnostics,
            extraSecrets = listOf("654321"),
            nowEpochMs = 20_000L,
            filesDir = filesRoot,
        )
        ZipFile(zipWith).use { zf ->
            val entry = zf.getEntry("last_resource_check.txt")
            assertTrue(entry != null)
            val text = zf.getInputStream(entry).bufferedReader().readText()
            assertTrue(text.contains("ACECRAFT Resource Check Report"))
            assertTrue(text.contains("summary: OK=6 WARN=1 FAIL=0"))
            assertFalse(text.contains("9000000000000000001"))
            assertFalse(text.contains("secret_rc_tok"))
            assertFalse(text.contains("oid_rc"))
            assertFalse(text.contains("sess_rc"))
            assertFalse(text.contains("cookie_rc"))
            assertFalse(text.contains("jwt_rc"))
            assertFalse(text.contains("654321"))
            assertTrue(text.contains("[REDACTED]"))
        }
    }

    @Test
    fun sanitizeLogTextPreservesLoopbackAndClientVersionWhileRedactingPublicIpv4() {
        val raw = """
            [CDN] vCdnList -> http://127.0.0.1:18082/
            [LOGIN] client_ver=1.3.139.375.1 region=as port=3000
            [LOGIN] redirect=127.0.0.1:3000 adb=192.168.1.10:46785 emu=10.0.2.2:18081
            [NET] remote=41.190.2.15 fallback=203.0.113.45
        """.trimIndent()

        val sanitized = LogExporter.sanitizeLogText(raw)

        assertTrue(sanitized.contains("http://127.0.0.1:18082/"))
        assertTrue(sanitized.contains("client_ver=1.3.139.375.1"))
        assertTrue(sanitized.contains("127.0.0.1:3000"))
        assertTrue(sanitized.contains("192.168.1.10:46785"))
        assertTrue(sanitized.contains("10.0.2.2:18081"))
        assertFalse(sanitized.contains("41.190.2.15"))
        assertFalse(sanitized.contains("203.0.113.45"))
    }
}
