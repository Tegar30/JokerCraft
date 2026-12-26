package dev.localbridge.launcher.bundle

import dev.localbridge.launcher.data.BundleMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ZipBundleManagerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeBundleMetadataStore : BundleMetadataStore {
        var current: BundleMetadata? = null
        var previous: BundleMetadata? = null

        override fun getBundleMetadata(): BundleMetadata? = current

        override fun saveBundleMetadata(meta: BundleMetadata) {
            current = meta
        }

        override fun getPreviousBundleMetadata(): BundleMetadata? = previous

        override fun savePreviousBundleMetadata(meta: BundleMetadata?) {
            previous = meta
        }
    }

    private fun buildZipBytes(entries: Map<String, String>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            for ((name, content) in entries) {
                zos.putNextEntry(ZipEntry(name))
                if (!name.endsWith("/")) {
                    zos.write(content.toByteArray(Charsets.UTF_8))
                }
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    private fun createManager(store: FakeBundleMetadataStore = FakeBundleMetadataStore()): ZipBundleManager {
        return ZipBundleManager(tempFolder.root, store)
    }

    @Test
    fun rejectsZipSlipTraversal() {
        val manager = createManager()
        val zipBytes = buildZipBytes(
            mapOf(
                "../escape.txt" to "bad",
                "offline_server.py" to "print('ok')",
                "static/index.html" to "<html/>",
            ),
        )

        try {
            manager.importZipStream(ByteArrayInputStream(zipBytes), "slip.zip")
            fail("Expected SecurityException for ../ entry")
        } catch (expected: SecurityException) {
            assertTrue(expected.message?.contains("Forbidden path segment") == true)
        }
        assertFalse(File(tempFolder.root, "escape.txt").exists())
    }

    @Test
    fun rejectsAbsoluteAndDrivePathsInZip() {
        val manager = createManager()
        for (badName in listOf("/etc/evil.txt", "C:/evil.txt")) {
            val zipBytes = buildZipBytes(
                mapOf(
                    badName to "bad",
                    "offline_server.py" to "print('ok')",
                    "static/index.html" to "<html/>",
                ),
            )
            try {
                manager.importZipStream(ByteArrayInputStream(zipBytes), "abs.zip")
                fail("Expected SecurityException for $badName")
            } catch (expected: SecurityException) {
                assertTrue(expected.message?.contains("Absolute or invalid ZIP entry name") == true)
            }
        }
    }

    @Test
    fun rejectsZipMissingOfflineServerOrStatic() {
        val manager = createManager()
        val noServerZip = buildZipBytes(
            mapOf(
                "static/index.html" to "<html/>",
                "decoded_tables/Character.json" to "{}",
            ),
        )
        try {
            manager.importZipStream(ByteArrayInputStream(noServerZip), "no_server.zip")
            fail("Expected IllegalArgumentException when offline_server.py is missing")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message?.contains("offline_server.py") == true)
        }
        assertFalse(File(tempFolder.root, "server_code/staging").exists())

        val noStaticZip = buildZipBytes(
            mapOf(
                "offline_server.py" to "print('ok')",
                "decoded_tables/Character.json" to "{}",
            ),
        )
        try {
            manager.importZipStream(ByteArrayInputStream(noStaticZip), "no_static.zip")
            fail("Expected IllegalArgumentException when static/ is missing")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message?.contains("static/") == true)
        }
        assertFalse(File(tempFolder.root, "server_code/staging").exists())
    }

    @Test
    fun importsFullBundleAndDetectsMetadata() {
        val store = FakeBundleMetadataStore()
        val manager = createManager(store)
        val zipBytes = buildZipBytes(
            mapOf(
                "offline_server.py" to "# server",
                "static/app.js" to "// js",
                "decoded_tables/Character.json" to """{"1":{"name":"Test"}}""",
                "constants.py" to """APP_VERSION = "1.0.0"""",
            ),
        )

        val res = manager.importZipStream(ByteArrayInputStream(zipBytes), "ace_server_full_1.0.0.zip")

        assertEquals("full", res.metadata.bundleType)
        assertEquals("1.0.0", res.metadata.appVersion)
        assertEquals("1.0.0", res.metadata.fullVersion)
        assertEquals("ace_server_full_1.0.0.zip", res.metadata.fileName)
        assertTrue(manager.isActiveBundleValid())
        assertFalse(res.hadPrevious)
        assertEquals(res.metadata, store.current)
    }

    @Test
    fun codeOnlyValidationAndAssetPreservation() {
        val store = FakeBundleMetadataStore()
        val manager = createManager(store)

        val codeOnlyV1 = buildZipBytes(
            mapOf(
                "offline_server.py" to "# code only v1",
                "static/app.js" to "// v1",
                "constants.py" to """APP_VERSION = "1.0.1"""",
                "manifest.json" to """{"min_full_version":"1.0.0"}""",
            ),
        )

        // Fails without base full bundle
        try {
            manager.importZipStream(ByteArrayInputStream(codeOnlyV1), "code_only.zip")
            fail("Expected IllegalStateException when no full bundle is installed")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message?.contains("base full bundle") == true)
        }

        // Install base full bundle 1.0.0
        val fullZip = buildZipBytes(
            mapOf(
                "offline_server.py" to "# full",
                "static/app.js" to "// full",
                "decoded_tables/Character.json" to """{"1":"ok"}""",
                "extra_data.json" to """{"keep":true}""",
                "constants.py" to """APP_VERSION = "1.0.0"""",
            ),
        )
        manager.importZipStream(ByteArrayInputStream(fullZip), "full_1.0.0.zip")

        // Fails when min_full_version mismatches installed 1.0.0
        val mismatchZip = buildZipBytes(
            mapOf(
                "offline_server.py" to "# mismatch",
                "static/app.js" to "// mismatch",
                "constants.py" to """APP_VERSION = "2.0.1"""",
                "manifest.json" to """{"min_full_version":"2.0.0"}""",
            ),
        )
        try {
            manager.importZipStream(ByteArrayInputStream(mismatchZip), "mismatch.zip")
            fail("Expected IllegalStateException for min_full_version mismatch")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message?.contains("2.0.0") == true)
        }

        // Succeeds when min_full_version matches 1.0.0 and preserves decoded_tables + .json
        val res = manager.importZipStream(ByteArrayInputStream(codeOnlyV1), "code_only_1.0.1.zip")
        assertEquals("code_only", res.metadata.bundleType)
        assertEquals("1.0.1", res.metadata.appVersion)
        assertEquals("1.0.0", res.metadata.fullVersion)
        assertEquals("1.0.0", res.metadata.minFullVersion)
        assertTrue(File(manager.activeDir, "decoded_tables/Character.json").isFile)
        assertTrue(File(manager.activeDir, "extra_data.json").isFile)
    }

    @Test
    fun backsUpOfflineSaveBeforeRotation() {
        val manager = createManager()
        manager.ensureDirectories()
        val saveFile = File(manager.userDataDir, "offline_save.json")
        saveFile.writeText("""{"gold":999}""", Charsets.UTF_8)

        val fullZip = buildZipBytes(
            mapOf(
                "offline_server.py" to "# full",
                "static/app.js" to "// full",
                "decoded_tables/Character.json" to "{}",
            ),
        )
        val res = manager.importZipStream(ByteArrayInputStream(fullZip), "full.zip")

        assertTrue(res.backupCreated)
        assertEquals("""{"gold":999}""", saveFile.readText(Charsets.UTF_8))
        val backups = File(tempFolder.root, "backups").listFiles()?.filter {
            it.name.startsWith("offline_save.json.bak_")
        }.orEmpty()
        assertEquals(1, backups.size)
        assertEquals("""{"gold":999}""", backups.first().readText(Charsets.UTF_8))
    }

    @Test
    fun rollbackToPreviousRestoresFilesAndMetadata() {
        val store = FakeBundleMetadataStore()
        val manager = createManager(store)

        assertFalse(manager.rollbackToPrevious())

        val v1Zip = buildZipBytes(
            mapOf(
                "offline_server.py" to "# v1",
                "static/app.js" to "// v1",
                "decoded_tables/Character.json" to "{}",
                "constants.py" to """APP_VERSION = "1.0.0"""",
            ),
        )
        val v1Res = manager.importZipStream(ByteArrayInputStream(v1Zip), "v1.zip")

        val v2Zip = buildZipBytes(
            mapOf(
                "offline_server.py" to "# v2",
                "static/app.js" to "// v2",
                "decoded_tables/Character.json" to "{}",
                "constants.py" to """APP_VERSION = "1.1.0"""",
            ),
        )
        manager.importZipStream(ByteArrayInputStream(v2Zip), "v2.zip")
        assertEquals("# v2", File(manager.activeDir, "offline_server.py").readText(Charsets.UTF_8))

        val rolledBack = manager.rollbackToPrevious()

        assertTrue(rolledBack)
        assertEquals("# v1", File(manager.activeDir, "offline_server.py").readText(Charsets.UTF_8))
        assertEquals(v1Res.metadata, store.current)
        assertNull(store.previous)
    }

    @Test
    fun prunesSaveBackupsToFiveNewest() {
        val manager = createManager()
        manager.ensureDirectories()
        val saveFile = File(manager.userDataDir, "offline_save.json")
        val fullZip = buildZipBytes(
            mapOf(
                "offline_server.py" to "# full",
                "static/app.js" to "// full",
                "decoded_tables/Character.json" to "{}",
            ),
        )

        repeat(7) { idx ->
            saveFile.writeText("""{"seq":$idx}""", Charsets.UTF_8)
            manager.importZipStream(ByteArrayInputStream(fullZip), "full_$idx.zip")
            Thread.sleep(15L)
        }

        val backups = File(tempFolder.root, "backups").listFiles()?.filter {
            it.isFile && it.name.startsWith("offline_save.json.bak_")
        }.orEmpty()
        assertEquals(5, backups.size)
        val contents = backups.map { it.readText(Charsets.UTF_8) }.toSet()
        assertTrue(contents.contains("""{"seq":6}"""))
        assertFalse(contents.contains("""{"seq":0}"""))
        assertFalse(contents.contains("""{"seq":1}"""))
    }
}
