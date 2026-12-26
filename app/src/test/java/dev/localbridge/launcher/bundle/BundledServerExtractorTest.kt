package dev.localbridge.launcher.bundle

import dev.localbridge.launcher.data.BundleMetadata
import dev.localbridge.launcher.update.VersionComparator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class BundledServerExtractorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeStore : BundleMetadataStore {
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

    private class FakeAssets(
        private val metaJson: String?,
        private val zipBytes: ByteArray?,
    ) : BundledServerAssetProvider {
        override fun readMetaJson(): String? = metaJson
        override fun openBundleStream(): InputStream? = zipBytes?.let { ByteArrayInputStream(it) }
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

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun makeMeta(version: String, sha256: String, sizeBytes: Long): String =
        """
        {
          "app_version": "$version",
          "full_version": "$version",
          "save_schema_version": 1,
          "filename": "ace_server_full.zip",
          "size_bytes": $sizeBytes,
          "sha256": "$sha256"
        }
        """.trimIndent()

    @Test
    fun versionComparisonHandlesNumericAndPrerelease() {
        assertTrue(VersionComparator.compare("0.5.10", "0.5.2") > 0)
        assertTrue(VersionComparator.compare("v0.5.3", "0.5.3") == 0)
        assertTrue(VersionComparator.compare("0.5", "0.5.0") == 0)
        assertTrue(VersionComparator.compare("0.5.3-beta", "0.5.3") < 0)
        assertTrue(VersionComparator.compare("0.5.3-alpha", "0.5.3-beta") < 0)
        assertTrue(VersionComparator.compare("0.5.2", "0.5.3") < 0)
        assertTrue(VersionComparator.compare("1.0.0", "0.9.9") > 0)
    }

    @Test
    fun extractsInitialBundleWhenActiveMissing() {
        val store = FakeStore()
        val zip = buildZipBytes(
            mapOf(
                "offline_server.py" to "# v0.5.3",
                "constants.py" to """APP_VERSION = "0.5.3"""",
                "static/index.html" to "<html>ok</html>",
                "decoded_tables/Character.json" to "{}",
            ),
        )
        val sha = sha256Hex(zip)
        val extractor = BundledServerExtractor(
            filesDir = tempFolder.root,
            metadataStore = store,
            assetProvider = FakeAssets(makeMeta("0.5.3", sha, zip.size.toLong()), zip),
        )

        val result = extractor.extractIfNeeded()
        assertEquals(BundledExtractStatus.INITIAL_INSTALL, result.status)
        assertEquals("0.5.3", store.current?.appVersion)
        assertEquals(sha, store.current?.sha256)
        assertTrue(File(extractor.activeDir, "offline_server.py").isFile)
        assertFalse(File(tempFolder.root, "server_code/bundled_staging").exists())
    }

    @Test
    fun neverDowngradesWhenLocalOtaVersionIsNewer() {
        val store = FakeStore()
        val newerZip = buildZipBytes(
            mapOf(
                "offline_server.py" to "# ota v0.5.5",
                "constants.py" to """APP_VERSION = "0.5.5"""",
                "static/index.html" to "<html>ota</html>",
                "decoded_tables/Character.json" to "{}",
            ),
        )
        BundledServerExtractor(
            filesDir = tempFolder.root,
            metadataStore = store,
            assetProvider = FakeAssets(makeMeta("0.5.5", sha256Hex(newerZip), newerZip.size.toLong()), newerZip),
        ).extractIfNeeded()

        val olderBundled = buildZipBytes(
            mapOf(
                "offline_server.py" to "# old v0.5.3",
                "constants.py" to """APP_VERSION = "0.5.3"""",
                "static/index.html" to "<html>old</html>",
                "decoded_tables/Character.json" to "{}",
            ),
        )
        val res = BundledServerExtractor(
            filesDir = tempFolder.root,
            metadataStore = store,
            assetProvider = FakeAssets(
                makeMeta("0.5.3", sha256Hex(olderBundled), olderBundled.size.toLong()),
                olderBundled,
            ),
        ).extractIfNeeded()

        assertEquals(BundledExtractStatus.LOCAL_NEWER, res.status)
        assertEquals("0.5.5", store.current?.appVersion)
        assertEquals("# ota v0.5.5", File(tempFolder.root, "server_code/active/offline_server.py").readText())
    }

    @Test
    fun skipsWhenVersionEqualAndUpgradesWhenBundledNewer() {
        val store = FakeStore()
        val v1 = buildZipBytes(
            mapOf(
                "offline_server.py" to "# v0.5.2",
                "constants.py" to """APP_VERSION = "0.5.2"""",
                "static/index.html" to "<html>v1</html>",
                "decoded_tables/Character.json" to "{}",
            ),
        )
        val e1 = BundledServerExtractor(
            filesDir = tempFolder.root,
            metadataStore = store,
            assetProvider = FakeAssets(makeMeta("0.5.2", sha256Hex(v1), v1.size.toLong()), v1),
        )
        assertEquals(BundledExtractStatus.INITIAL_INSTALL, e1.extractIfNeeded().status)
        assertEquals(BundledExtractStatus.ALREADY_CURRENT, e1.extractIfNeeded().status)

        val v2 = buildZipBytes(
            mapOf(
                "offline_server.py" to "# v0.5.3",
                "constants.py" to """APP_VERSION = "0.5.3"""",
                "static/index.html" to "<html>v2</html>",
                "decoded_tables/Character.json" to "{}",
            ),
        )
        val e2 = BundledServerExtractor(
            filesDir = tempFolder.root,
            metadataStore = store,
            assetProvider = FakeAssets(makeMeta("0.5.3", sha256Hex(v2), v2.size.toLong()), v2),
        )

        val deferred = e2.extractIfNeeded(isServerRunning = { true })
        assertEquals(BundledExtractStatus.DEFERRED_SERVER_RUNNING, deferred.status)
        assertEquals("0.5.2", store.current?.appVersion)

        val upgraded = e2.extractIfNeeded(isServerRunning = { false })
        assertEquals(BundledExtractStatus.UPGRADE, upgraded.status)
        assertEquals("0.5.3", store.current?.appVersion)
        assertEquals("0.5.2", store.previous?.appVersion)
        assertEquals("# v0.5.3", File(e2.activeDir, "offline_server.py").readText())
        assertEquals("# v0.5.2", File(e2.previousDir, "offline_server.py").readText())
    }

    @Test
    fun protectsUserDataAndMgrpCacheFoldersAndRejectsProtectedZipEntries() {
        val userDataDir = File(tempFolder.root, "user_data").apply { mkdirs() }
        val mgrpDir = File(tempFolder.root, "mgrp_cache").apply { mkdirs() }
        val saveFile = File(userDataDir, "offline_save.json").apply { writeText("""{"gold":9999}""") }
        val pinFile = File(userDataDir, "admin_pin.json").apply { writeText("""{"pin":"123456"}""") }
        val mgrpFile = File(mgrpDir, "meta.json").apply { writeText("""{"cached":true}""") }

        val zip = buildZipBytes(
            mapOf(
                "offline_server.py" to "# v0.5.3",
                "static/index.html" to "<html/>",
                "decoded_tables/Character.json" to "{}",
                "user_data/offline_save.json" to """{"gold":0}""",
                "mgrp_cache/meta.json" to """{"cached":false}""",
                "offline_save.json" to """{"gold":0}""",
                "admin_pin.json" to """{"pin":"000000"}""",
            ),
        )
        val extractor = BundledServerExtractor(
            filesDir = tempFolder.root,
            metadataStore = FakeStore(),
            assetProvider = FakeAssets(makeMeta("0.5.3", sha256Hex(zip), zip.size.toLong()), zip),
        )

        val result = extractor.extractIfNeeded()
        assertEquals(BundledExtractStatus.INITIAL_INSTALL, result.status)
        assertEquals("""{"gold":9999}""", saveFile.readText())
        assertEquals("""{"pin":"123456"}""", pinFile.readText())
        assertEquals("""{"cached":true}""", mgrpFile.readText())
        assertFalse(File(extractor.activeDir, "user_data").exists())
        assertFalse(File(extractor.activeDir, "mgrp_cache").exists())
        assertFalse(File(extractor.activeDir, "offline_save.json").exists())
        assertFalse(File(extractor.activeDir, "admin_pin.json").exists())
    }

    @Test
    fun rejectsChecksumMismatchWithoutModifyingActive() {
        val store = FakeStore()
        val goodZip = buildZipBytes(
            mapOf(
                "offline_server.py" to "# good",
                "static/index.html" to "<html/>",
                "decoded_tables/Character.json" to "{}",
            ),
        )
        val e1 = BundledServerExtractor(
            filesDir = tempFolder.root,
            metadataStore = store,
            assetProvider = FakeAssets(makeMeta("0.5.2", sha256Hex(goodZip), goodZip.size.toLong()), goodZip),
        )
        assertEquals(BundledExtractStatus.INITIAL_INSTALL, e1.extractIfNeeded().status)

        val badSha = "0".repeat(64)
        val v2 = buildZipBytes(
            mapOf(
                "offline_server.py" to "# bad",
                "static/index.html" to "<html/>",
                "decoded_tables/Character.json" to "{}",
            ),
        )
        val e2 = BundledServerExtractor(
            filesDir = tempFolder.root,
            metadataStore = store,
            assetProvider = FakeAssets(makeMeta("0.5.3", badSha, v2.size.toLong()), v2),
        )
        val failRes = e2.extractIfNeeded()
        assertEquals(BundledExtractStatus.FAILED, failRes.status)
        assertEquals("0.5.2", store.current?.appVersion)
        assertEquals("# good", File(e2.activeDir, "offline_server.py").readText())
        assertFalse(File(tempFolder.root, "server_code/bundled_staging").exists())
    }

    @Test
    fun returnsNotPresentWhenMetadataMissing() {
        val extractor = BundledServerExtractor(
            filesDir = tempFolder.root,
            metadataStore = FakeStore(),
            assetProvider = FakeAssets(null, null),
        )
        assertEquals(BundledExtractStatus.NOT_PRESENT, extractor.extractIfNeeded().status)
    }
}
