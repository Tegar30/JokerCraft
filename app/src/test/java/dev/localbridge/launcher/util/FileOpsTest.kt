package dev.localbridge.launcher.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest

class FileOpsTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun computeSha256MatchesJdkDigestAcrossBufferSizes() {
        val empty = File(tempFolder.root, "empty.bin").apply { writeBytes(ByteArray(0)) }
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            FileOps.computeSha256(empty),
        )

        val largeBytes = ByteArray(150 * 1024) { idx -> (idx % 251).toByte() }
        val largeFile = File(tempFolder.root, "large.bin").apply { writeBytes(largeBytes) }
        val expected = MessageDigest.getInstance("SHA-256")
            .digest(largeBytes)
            .joinToString("") { "%02x".format(it) }
        assertEquals(expected, FileOps.computeSha256(largeFile))
    }

    @Test
    fun replaceFileAtomicallyCreatesAndOverwritesTarget() {
        val src1 = File(tempFolder.root, "a.tmp").apply { writeText("first", Charsets.UTF_8) }
        val dst = File(tempFolder.root, "out.txt")

        FileOps.replaceFileAtomically(src1, dst)
        assertFalse(src1.exists())
        assertEquals("first", dst.readText(Charsets.UTF_8))

        val src2 = File(tempFolder.root, "b.tmp").apply { writeText("second", Charsets.UTF_8) }
        FileOps.replaceFileAtomically(src2, dst)
        assertFalse(src2.exists())
        assertEquals("second", dst.readText(Charsets.UTF_8))
    }

    @Test
    fun moveDirectoryAtomicallyMovesContentsAndRemovesSource() {
        val srcDir = File(tempFolder.root, "src").apply { mkdirs() }
        File(srcDir, "nested/file.txt").apply {
            parentFile?.mkdirs()
            writeText("payload", Charsets.UTF_8)
        }
        val dstDir = File(tempFolder.root, "dst")

        assertTrue(FileOps.moveDirectoryAtomically(srcDir, dstDir))
        assertFalse(srcDir.exists())
        assertEquals("payload", File(dstDir, "nested/file.txt").readText(Charsets.UTF_8))
    }
}
