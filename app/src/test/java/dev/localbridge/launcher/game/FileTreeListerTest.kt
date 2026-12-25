package dev.localbridge.launcher.game

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class FileTreeListerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun pathValidationAllowsAsiaAndUsAndRejectsTraversal() {
        assertTrue(FileTreeLister.isAllowedGamePath("/sdcard/Android/data/com.vizta.wefly/files/dragon2019/assets"))
        assertTrue(FileTreeLister.isAllowedGamePath("/storage/emulated/0/Android/data/com.vizta.weflyam/files/dragon2019/assets"))
        assertFalse(FileTreeLister.isAllowedGamePath("/sdcard/Android/data/com.vizta.wefly/files/dragon2019/assets/../evil"))
        assertFalse(FileTreeLister.isAllowedGamePath("/sdcard/Android/data/com.other.app/files/dragon2019/assets"))
        assertFalse(FileTreeLister.isAllowedGamePath("/sdcard/Android/data/com.vizta.wefly/files/dragon2019\\assets"))
        assertFalse(FileTreeLister.isAllowedGamePath(""))
        assertFalse(FileTreeLister.isAllowedGamePath(null))
    }

    @Test
    fun listRelativeFilesGzipNormalTraversalAndRejectsDisallowedRoot() {
        val root = tempFolder.newFolder("assets")
        val sub = File(root, "lua").apply { mkdirs() }
        File(sub, "logic.unity3d").writeBytes(ByteArray(123) { 1 })
        File(root, "art.bundle").writeBytes(ByteArray(0))

        val payload = FileTreeLister.listRelativeFilesGzip(
            rootDir = root.absolutePath,
            validateGameRoot = false,
        )
        val parsed = FileTreeLister.parseGzipListing(payload)
        assertTrue(parsed.ok)
        assertFalse(parsed.truncated)
        assertEquals(2, parsed.declaredCount)
        assertEquals(
            listOf(
                AssetFileEntry("art.bundle", 0L),
                AssetFileEntry("lua/logic.unity3d", 123L),
            ),
            parsed.entries,
        )

        val rejected = FileTreeLister.listRelativeFilesGzip(
            rootDir = "/sdcard/Android/data/com.vizta.wefly/files/dragon2019/../secret",
            validateGameRoot = true,
        )
        val parsedRejected = FileTreeLister.parseGzipListing(rejected)
        assertFalse(parsedRejected.ok)
        assertTrue(parsedRejected.truncated)
        assertEquals("DISALLOWED_ROOT", parsedRejected.truncationReason)
    }

    @Test
    fun skipsSymlinkWhenSupportedByOs() {
        val root = tempFolder.newFolder("sym_root")
        val outside = tempFolder.newFolder("outside")
        val realFile = File(root, "real.unity3d").apply { writeBytes(ByteArray(10)) }
        val outsideFile = File(outside, "secret.txt").apply { writeBytes(ByteArray(20)) }
        val linkFile = File(root, "escape.unity3d")

        val symlinkCreated = try {
            Files.createSymbolicLink(linkFile.toPath(), outsideFile.toPath())
            true
        } catch (_: Throwable) {
            false
        }
        assumeTrue("OS does not permit creating symlinks in test env", symlinkCreated)

        assertTrue(realFile.isFile)
        val parsed = FileTreeLister.parseGzipListing(
            FileTreeLister.listRelativeFilesGzip(
                rootDir = root.absolutePath,
                validateGameRoot = false,
            ),
        )
        assertTrue(parsed.ok)
        assertEquals(listOf("real.unity3d"), parsed.entries.map { it.relativePath })
    }

    @Test
    fun reportsTruncatedWhenEntryDepthOrByteLimitReached() {
        val root = tempFolder.newFolder("limit_root")
        val d1 = File(root, "a").apply { mkdirs() }
        val d2 = File(d1, "b").apply { mkdirs() }
        File(d2, "deep.unity3d").writeBytes(ByteArray(5))
        for (i in 0 until 10) {
            File(root, "file_$i.unity3d").writeBytes(ByteArray(i))
        }

        // Max entries
        val byEntries = FileTreeLister.parseGzipListing(
            FileTreeLister.listRelativeFilesGzip(
                rootDir = root.absolutePath,
                maxEntries = 3,
                validateGameRoot = false,
            ),
        )
        assertTrue(byEntries.ok)
        assertTrue(byEntries.truncated)
        assertEquals("MAX_ENTRIES", byEntries.truncationReason)
        assertEquals(3, byEntries.entries.size)

        // Max depth
        val byDepth = FileTreeLister.parseGzipListing(
            FileTreeLister.listRelativeFilesGzip(
                rootDir = root.absolutePath,
                maxDepth = 1,
                validateGameRoot = false,
            ),
        )
        assertTrue(byDepth.ok)
        assertTrue(byDepth.truncated)
        assertEquals("MAX_DEPTH", byDepth.truncationReason)

        // Max gzip bytes (use pseudo-random distinct hex names so GZIP cannot collapse them)
        val bigRoot = tempFolder.newFolder("big_gzip_root")
        val md = java.security.MessageDigest.getInstance("SHA-256")
        for (i in 0 until 200) {
            val hex = md.digest("entry_$i".toByteArray()).joinToString("") { "%02x".format(it) }.take(24)
            File(bigRoot, "${hex}.unity3d").writeBytes(ByteArray(1))
        }
        val byBytesPayload = FileTreeLister.listRelativeFilesGzip(
            rootDir = bigRoot.absolutePath,
            maxGzipBytes = 1024,
            validateGameRoot = false,
        )
        assertTrue("Expected payload <= 1024 bytes, got ${byBytesPayload.size}", byBytesPayload.size <= 1024)
        val byBytes = FileTreeLister.parseGzipListing(byBytesPayload)
        assertTrue(byBytes.ok)
        assertTrue(byBytes.truncated)
        assertEquals("MAX_GZIP_BYTES", byBytes.truncationReason)
    }
}
