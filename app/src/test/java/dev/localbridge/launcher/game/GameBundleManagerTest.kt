package dev.localbridge.launcher.game

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest
import java.util.Properties

class GameBundleManagerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeBundleAccessBackend(
        var status: ShizukuStatus = ShizukuStatus.READY,
        var targetInfo: TargetFileInfo = TargetFileInfo(exists = false, sizeBytes = 0L, sha256 = ""),
        var forceStopResult: BackendOpResult = BackendOpResult(true, "Stopped"),
        var sourceBytesForBackup: ByteArray = ByteArray(0),
        var postWriteTargetInfo: TargetFileInfo? = null,
    ) : BundleAccessBackend {
        var backupCalls = 0
        var restoreCalls = 0

        override fun checkStatus(): ShizukuStatus = status
        override fun requestPermission(requestCode: Int) {}
        override fun inspectTargetFile(region: GameRegion): TargetFileInfo = targetInfo
        override fun forceStopGame(region: GameRegion): BackendOpResult = forceStopResult

        override fun backupOriginalTo(region: GameRegion, destFile: File): BackendOpResult {
            backupCalls++
            destFile.parentFile?.mkdirs()
            destFile.writeBytes(sourceBytesForBackup)
            return BackendOpResult(true, "Copied")
        }

        override fun writePatchedFrom(region: GameRegion, sourceFile: File): BackendOpResult =
            BackendOpResult(true, "Patched")

        override fun restoreOriginalFrom(region: GameRegion, backupFile: File): BackendOpResult {
            restoreCalls++
            postWriteTargetInfo?.let { targetInfo = it }
            return BackendOpResult(true, "Restored")
        }

        override fun syncMgrpMeta(region: GameRegion, dataDir: File): MgrpMetaSyncResult =
            MgrpMetaSyncResult(MgrpMetaSyncStatus.UP_TO_DATE, "ok")

        override fun release() {}
    }

    private object PropertiesBackupMetadataCodec : BackupMetadataCodec {
        override fun read(file: File): GameBackupMetadata? {
            if (!file.isFile) return null
            val props = Properties()
            file.inputStream().use { props.load(it) }
            val size = props.getProperty("sizeBytes")?.toLongOrNull() ?: return null
            val sha = props.getProperty("sha256").orEmpty()
            if (size <= 0L || sha.isBlank()) return null
            return GameBackupMetadata(
                sizeBytes = size,
                sha256 = sha,
                gameVersionCode = props.getProperty("gameVersionCode")?.toLongOrNull() ?: -1L,
                gameVersionName = props.getProperty("gameVersionName").orEmpty(),
                backedUpAtEpochMs = props.getProperty("backedUpAtEpochMs")?.toLongOrNull() ?: 0L,
                lastPatchedSha256 = props.getProperty("lastPatchedSha256").orEmpty(),
            )
        }

        override fun write(file: File, meta: GameBackupMetadata) {
            file.parentFile?.mkdirs()
            val props = Properties().apply {
                setProperty("sizeBytes", meta.sizeBytes.toString())
                setProperty("sha256", meta.sha256)
                setProperty("gameVersionCode", meta.gameVersionCode.toString())
                setProperty("gameVersionName", meta.gameVersionName)
                setProperty("backedUpAtEpochMs", meta.backedUpAtEpochMs.toString())
                setProperty("lastPatchedSha256", meta.lastPatchedSha256)
            }
            file.outputStream().use { props.store(it, null) }
        }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun createManager(
        backend: FakeBundleAccessBackend,
        installedVersion: Pair<Long?, String?> = Pair(375L, "1.3.139.375.1"),
    ): GameBundleManager {
        val filesDir = tempFolder.newFolder("files_${System.nanoTime()}")
        val cacheDir = tempFolder.newFolder("cache_${System.nanoTime()}")
        return GameBundleManager(
            filesDir = filesDir,
            cacheDir = cacheDir,
            backend = backend,
            shizukuMode = true,
            installedVersionProvider = { installedVersion },
            metadataCodec = PropertiesBackupMetadataCodec,
        )
    }

    @Test
    fun classifyLogicFileCoversAllStatuses() {
        val manager = createManager(FakeBundleAccessBackend())

        assertEquals(
            LogicFileStatus.UNREADABLE,
            manager.classifyLogicFile(TargetFileInfo(false, -1L, "", error = "boom"), null),
        )
        assertEquals(
            LogicFileStatus.MISSING,
            manager.classifyLogicFile(TargetFileInfo(false, 0L, ""), null),
        )
        assertEquals(
            LogicFileStatus.ORIGINAL,
            manager.classifyLogicFile(
                TargetFileInfo(true, GameBundleConstants.KNOWN_ORIG_SIZE_BYTES, GameBundleConstants.KNOWN_ORIG_SHA256),
                null,
            ),
        )
        val meta = GameBackupMetadata(
            sizeBytes = 1234L,
            sha256 = "abcd1234",
            gameVersionCode = 375L,
            gameVersionName = "375.1",
            backedUpAtEpochMs = 1L,
            lastPatchedSha256 = "deadbeef",
        )
        assertEquals(
            LogicFileStatus.ORIGINAL,
            manager.classifyLogicFile(TargetFileInfo(true, 1234L, "abcd1234"), meta),
        )
        assertEquals(
            LogicFileStatus.OFFLINE_PATCHED,
            manager.classifyLogicFile(
                TargetFileInfo(true, GameBundleConstants.KNOWN_PATCHED_SIZE_BYTES, GameBundleConstants.KNOWN_PATCHED_SHA256),
                null,
            ),
        )
        assertEquals(
            LogicFileStatus.OFFLINE_PATCHED,
            manager.classifyLogicFile(TargetFileInfo(true, 999L, "deadbeef"), meta),
        )
        assertEquals(
            LogicFileStatus.UNKNOWN_MODIFIED,
            manager.classifyLogicFile(TargetFileInfo(true, 5555L, "11112222"), meta),
        )
    }

    @Test
    fun backupOriginalRejectsAlreadyPatchedTargetAndPreservesExistingBackup() {
        val backend = FakeBundleAccessBackend(
            targetInfo = TargetFileInfo(
                exists = true,
                sizeBytes = GameBundleConstants.KNOWN_PATCHED_SIZE_BYTES,
                sha256 = GameBundleConstants.KNOWN_PATCHED_SHA256,
            ),
        )
        val manager = createManager(backend)

        // Without existing backup
        val resNoBackup = manager.backupOriginal()
        assertFalse(resNoBackup.ok)
        assertTrue(resNoBackup.message.contains("matches the patched file"))
        assertEquals(0, backend.backupCalls)

        // With existing backup -> preserves existing original backup
        val backupFile = manager.backupFilePath()
        backupFile.parentFile?.mkdirs()
        backupFile.writeText("orig-content")
        PropertiesBackupMetadataCodec.write(
            File(backupFile.parentFile, "backup_meta.json"),
            GameBackupMetadata(
                sizeBytes = 12L,
                sha256 = "orig-sha",
                gameVersionCode = 375L,
                gameVersionName = "375.1",
                backedUpAtEpochMs = 100L,
            ),
        )

        val resWithBackup = manager.backupOriginal()
        assertFalse(resWithBackup.ok)
        assertTrue(resWithBackup.message.contains("Offline Mode"))
        assertEquals("orig-content", backupFile.readText())
        assertEquals(0, backend.backupCalls)
    }

    @Test
    fun backupOriginalRejectsOverwritingKnownOrigBackupWithUnknownTarget() {
        val backend = FakeBundleAccessBackend(
            targetInfo = TargetFileInfo(
                exists = true,
                sizeBytes = 7777L,
                sha256 = "unknown_new_hash",
            ),
        )
        val manager = createManager(backend)
        val backupFile = manager.backupFilePath()
        backupFile.parentFile?.mkdirs()
        backupFile.writeText("verified-orig")
        PropertiesBackupMetadataCodec.write(
            File(backupFile.parentFile, "backup_meta.json"),
            GameBackupMetadata(
                sizeBytes = GameBundleConstants.KNOWN_ORIG_SIZE_BYTES,
                sha256 = GameBundleConstants.KNOWN_ORIG_SHA256,
                gameVersionCode = 375L,
                gameVersionName = "375.1",
                backedUpAtEpochMs = 100L,
            ),
        )

        val res = manager.backupOriginal()

        assertFalse(res.ok)
        assertTrue(res.message.contains("verified original backup already exists"))
        assertEquals(0, backend.backupCalls)
    }

    @Test
    fun backupOriginalSucceedsAndWritesVerifiedBackup() {
        val origBytes = "original-bundle-bytes".toByteArray()
        val origSha = sha256Hex(origBytes)
        val backend = FakeBundleAccessBackend(
            targetInfo = TargetFileInfo(true, origBytes.size.toLong(), origSha),
            sourceBytesForBackup = origBytes,
        )
        val manager = createManager(backend)

        val res = manager.backupOriginal()

        assertTrue(res.ok)
        assertEquals(1, backend.backupCalls)
        assertTrue(manager.backupFilePath().isFile)
        assertEquals(origSha, res.snapshot.backupMetadata?.sha256)
    }

    @Test
    fun restoreOriginalGuardsAgainstNewerGameVersionAndCorruptedBackup() {
        val origBytes = "original-bundle-bytes".toByteArray()
        val origSha = sha256Hex(origBytes)
        val backend = FakeBundleAccessBackend(
            targetInfo = TargetFileInfo(true, 100L, "patched"),
            postWriteTargetInfo = TargetFileInfo(true, origBytes.size.toLong(), origSha),
        )

        // Newer installed game version -> rejected
        val newerManager = createManager(backend, installedVersion = Pair(400L, "1.4.0"))
        val backupFile1 = newerManager.backupFilePath()
        backupFile1.parentFile?.mkdirs()
        backupFile1.writeBytes(origBytes)
        PropertiesBackupMetadataCodec.write(
            File(backupFile1.parentFile, "backup_meta.json"),
            GameBackupMetadata(
                sizeBytes = origBytes.size.toLong(),
                sha256 = origSha,
                gameVersionCode = 375L,
                gameVersionName = "375.1",
                backedUpAtEpochMs = 100L,
            ),
        )
        val versionMismatch = newerManager.restoreOriginal()
        assertFalse(versionMismatch.ok)
        assertTrue(versionMismatch.message.contains("Version mismatch warning"))
        assertEquals(0, backend.restoreCalls)

        // Corrupted local backup -> rejected
        val sameVerManager = createManager(backend, installedVersion = Pair(375L, "375.1"))
        val backupFile2 = sameVerManager.backupFilePath()
        backupFile2.parentFile?.mkdirs()
        backupFile2.writeBytes("corrupted".toByteArray())
        PropertiesBackupMetadataCodec.write(
            File(backupFile2.parentFile, "backup_meta.json"),
            GameBackupMetadata(
                sizeBytes = origBytes.size.toLong(),
                sha256 = origSha,
                gameVersionCode = 375L,
                gameVersionName = "375.1",
                backedUpAtEpochMs = 100L,
            ),
        )
        val corruptedRes = sameVerManager.restoreOriginal()
        assertFalse(corruptedRes.ok)
        assertTrue(corruptedRes.message.contains("corrupted"))
        assertEquals(0, backend.restoreCalls)

        // Valid backup and matching version -> succeeds
        backupFile2.writeBytes(origBytes)
        val okRes = sameVerManager.restoreOriginal()
        assertTrue(okRes.ok)
        assertEquals(1, backend.restoreCalls)
    }
}
