package dev.localbridge.launcher

import dev.localbridge.launcher.data.ExportDiagnostics
import dev.localbridge.launcher.data.LogExporter
import dev.localbridge.launcher.game.CheckItem
import dev.localbridge.launcher.game.CheckStatus
import dev.localbridge.launcher.game.GameRegion
import dev.localbridge.launcher.game.GameResourceChecker
import dev.localbridge.launcher.game.MgrpMetaSyncStatus
import dev.localbridge.launcher.game.MgrpMetaSyncer
import dev.localbridge.launcher.game.MgrpSourceReader
import dev.localbridge.launcher.game.ResourceCheckMode
import dev.localbridge.launcher.game.ResourceCheckReport
import dev.localbridge.launcher.game.ResourceCheckSummary
import dev.localbridge.launcher.net.PortsStatus
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.ZipFile

class GlobalLocaleAndRedactionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var originalLocale: Locale

    @Before
    fun saveLocale() {
        originalLocale = Locale.getDefault()
    }

    @After
    fun restoreLocale() {
        Locale.setDefault(originalLocale)
    }

    private class UppercaseShaReader(
        private val bytes: ByteArray,
    ) : MgrpSourceReader {
        override fun exists(): Boolean = true
        override fun size(): Long = bytes.size.toLong()
        override fun sha256(): String =
            MessageDigest.getInstance("SHA-256")
                .digest(bytes)
                .joinToString("") { "%02X".format(Locale.ROOT, it) }

        override fun readChunk(offset: Long, length: Int): ByteArray? {
            val start = offset.toInt()
            if (start >= bytes.size) return ByteArray(0)
            val end = minOf(bytes.size, start + length)
            return bytes.copyOfRange(start, end)
        }
    }

    @Test
    fun sanitizeLogTextRedactsStandaloneBearerInlineCookiesAndPinLengthsWithoutTouchingNumbers() {
        val raw = """
            2026-12-25 [HTTP] using Bearer eyJhbGciOiJIUzI1NiJ9.payload_abc-123.sig_xyz/9+8=
            2026-12-25 [HTTP] req Cookie: admin_sid=cookie_one; session_id=cookie_two; prefs=dark_three
            2026-12-25 [HTTP] resp Set-Cookie: admin_sid=set_one; extra_tok=set_two; Path=/; HttpOnly; SameSite=Lax
            {"set-cookie":"admin_sid=json_set_one; second=json_set_two","port":18081}
            did=9000000000000000009 token=tok_v2 open_id=oid_v2 sSessionKey=skey_v2 admin_sid=sid_v2
            pin=1234
            admin_pin=123456
            PIN: "12345678"
            2026-12-25 [NET] listening on port 18081 size_bytes=5054377 status=200
        """.trimIndent()

        val sanitized = LogExporter.sanitizeLogText(raw)

        // Secrets must be completely absent.
        listOf(
            "eyJhbGciOiJIUzI1NiJ9.payload_abc-123.sig_xyz/9+8=",
            "cookie_one",
            "cookie_two",
            "dark_three",
            "set_one",
            "set_two",
            "HttpOnly",
            "SameSite=Lax",
            "json_set_one",
            "json_set_two",
            "9000000000000000009",
            "tok_v2",
            "oid_v2",
            "skey_v2",
            "sid_v2",
            "12345678",
            "123456",
            "1234",
        ).forEach { secret ->
            assertFalse("Secret leaked: $secret\nOutput:\n$sanitized", sanitized.contains(secret))
        }

        // Redaction markers present for Bearer and inline Cookie/Set-Cookie.
        assertTrue(sanitized.contains("using Bearer [REDACTED]"))
        assertTrue(sanitized.contains("req Cookie: [REDACTED]"))
        assertTrue(sanitized.contains("resp Set-Cookie: [REDACTED]"))
        assertTrue(sanitized.contains(""""set-cookie":"[REDACTED]","port":18081"""))
        assertTrue(sanitized.contains("pin=[REDACTED]"))
        assertTrue(sanitized.contains("admin_pin=[REDACTED]"))
        assertTrue(sanitized.contains("PIN: \"[REDACTED]\""))

        // Normal numbers must remain intact.
        assertTrue(sanitized.contains("port 18081"))
        assertTrue(sanitized.contains("size_bytes=5054377"))
        assertTrue(sanitized.contains("status=200"))
    }

    @Test
    fun exportLogsZipIncludesSanitizedLastResourceCheckAndExcludesSaves() {
        val filesRoot = File(tempFolder.root, "files_stage2").apply { mkdirs() }
        val userDataDir = File(filesRoot, "user_data").apply { mkdirs() }
        val cacheDir = File(filesRoot, "cache").apply { mkdirs() }

        File(userDataDir, "offline_save.json").writeText("{\"save\":1}", Charsets.UTF_8)
        File(userDataDir, "admin_pin.json").writeText("{\"pin\":\"4321\"}", Charsets.UTF_8)
        File(filesRoot, LogExporter.LAST_RESOURCE_CHECK_REL_PATH).apply {
            parentFile?.mkdirs()
            writeText(
                """
                ACECRAFT Resource Check Report
                mode=STANDARD region=as
                diag Cookie: admin_sid=rc_sid_1; session_id=rc_sid_2
                diag Bearer standalone_rc_bearer_tok
                port 18081 size_bytes=5054377
                """.trimIndent(),
                Charsets.UTF_8,
            )
        }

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

        val zipFile = LogExporter.exportLogsZip(
            userDataDir = userDataDir,
            cacheDir = cacheDir,
            diagnostics = diagnostics,
            nowEpochMs = 50_000L,
            filesDir = filesRoot,
        )

        ZipFile(zipFile).use { zf ->
            assertEquals(null, zf.getEntry("offline_save.json"))
            assertEquals(null, zf.getEntry("admin_pin.json"))
            val rcEntry = zf.getEntry("last_resource_check.txt")
            assertNotNull("Expected last_resource_check.txt in export ZIP", rcEntry)
            val rcText = zf.getInputStream(rcEntry).bufferedReader(Charsets.UTF_8).readText()
            assertFalse(rcText.contains("rc_sid_1"))
            assertFalse(rcText.contains("rc_sid_2"))
            assertFalse(rcText.contains("standalone_rc_bearer_tok"))
            assertTrue(rcText.contains("Cookie: [REDACTED]"))
            assertTrue(rcText.contains("Bearer [REDACTED]"))
            assertTrue(rcText.contains("port 18081 size_bytes=5054377"))
        }
    }

    @Test
    fun mgrpSyncParseAndRenderReportAreStableAcrossEuropeanAndTurkishLocales() {
        val locales = listOf(
            Locale("tr", "TR"),
            Locale.GERMANY,
            Locale("pt", "BR"),
        )
        val payload = "global-locale-mgrp-payload-0123456789".encodeToByteArray()
        val expectedLowerSha = MessageDigest.getInstance("SHA-256")
            .digest(payload)
            .joinToString("") { "%02x".format(Locale.ROOT, it) }
        val metaSample = (
            "UI/Icon_Item.unity3d\u0000" +
                "ui/icon_item.unity3d\u0000" +
                "Art/Hero_Idle.unity3d\u0000"
            ).toByteArray(Charsets.ISO_8859_1)

        val report = ResourceCheckReport(
            mode = ResourceCheckMode.STANDARD,
            region = GameRegion.ASIA,
            items = listOf(
                CheckItem(
                    id = "mgrp_meta_sync",
                    title = "MGRP meta cache",
                    status = CheckStatus.OK,
                    message = "Synced port 18081 size_bytes=5054377 Bearer secret_in_msg",
                    details = mapOf("size_bytes" to "5054377"),
                ),
            ),
            summary = ResourceCheckSummary(okCount = 1, warnCount = 0, failCount = 0),
            timestampEpochMs = 1_766_674_800_000L,
        )

        for (locale in locales) {
            val saved = Locale.getDefault()
            Locale.setDefault(locale)
            try {
                // 1. MgrpMetaSyncer with uppercase SHA-256
                val dest = File(tempFolder.root, "mgrp_${locale.toLanguageTag()}/as/addres.meta")
                val reader = UppercaseShaReader(payload)
                val firstSync = MgrpMetaSyncer.sync("Asia", reader, dest)
                assertEquals("COPIED expected for $locale", MgrpMetaSyncStatus.COPIED, firstSync.status)
                assertEquals("Lowercase ROOT sha expected for $locale", expectedLowerSha, firstSync.sha256)

                val secondSync = MgrpMetaSyncer.sync("Asia", reader, dest)
                assertEquals("UP_TO_DATE expected for $locale", MgrpMetaSyncStatus.UP_TO_DATE, secondSync.status)
                assertEquals(expectedLowerSha, secondSync.sha256)

                // 2. GameResourceChecker.parseMgrpMetaEntries() with I/i collision
                val parsed = GameResourceChecker.parseMgrpMetaEntries(metaSample)
                assertEquals("Entry count mismatch for $locale", 3, parsed.entryCount)
                assertEquals("Unique path count mismatch for $locale", 2, parsed.uniquePaths.size)
                assertTrue(
                    "Expected case-duplicate collision for ui/icon_item.unity3d under $locale, got ${parsed.caseDuplicates}",
                    parsed.caseDuplicates.containsKey("ui/icon_item.unity3d"),
                )

                // 3. GameResourceChecker.renderReportText()
                val rendered = GameResourceChecker.renderReportText(report)
                assertTrue("Header missing for $locale", rendered.contains("ACECRAFT Resource Check Report"))
                assertTrue("UTC ISO timestamp missing for $locale", rendered.contains("timestamp=2025-12-25T15:00:00Z"))
                assertTrue("Summary missing for $locale", rendered.contains("summary: OK=1 WARN=0 FAIL=0"))
                assertTrue("Numbers altered for $locale", rendered.contains("port 18081 size_bytes=5054377"))
                assertFalse("Bearer secret leaked for $locale", rendered.contains("secret_in_msg"))
                assertTrue("Bearer redaction missing for $locale", rendered.contains("Bearer [REDACTED]"))
            } finally {
                Locale.setDefault(saved)
            }
        }
    }
}
