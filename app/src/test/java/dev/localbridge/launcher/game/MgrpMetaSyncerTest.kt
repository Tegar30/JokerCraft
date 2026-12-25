package dev.localbridge.launcher.game

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest

class MgrpMetaSyncerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeReader(
        private val bytes: ByteArray?,
        private val overrideSha256: String? = null,
        private val failAtOffset: Long? = null,
    ) : MgrpSourceReader {
        var readChunkCalls = 0
            private set

        override fun exists(): Boolean = bytes != null

        override fun size(): Long = bytes?.size?.toLong() ?: -1L

        override fun sha256(): String {
            if (overrideSha256 != null) return overrideSha256
            if (bytes == null) return ""
            return MessageDigest.getInstance("SHA-256")
                .digest(bytes)
                .joinToString("") { "%02x".format(it) }
        }

        override fun readChunk(offset: Long, length: Int): ByteArray? {
            readChunkCalls++
            if (failAtOffset != null && offset >= failAtOffset) return null
            val data = bytes ?: return null
            val start = offset.toInt()
            if (start >= data.size) return ByteArray(0)
            val end = minOf(data.size, start + length)
            return data.copyOfRange(start, end)
        }
    }

    @Test
    fun syncCopiesAndVerifiesSha256() {
        val payload = ByteArray(600 * 1024) { idx -> ((idx * 31) and 0xFF).toByte() }
        val reader = FakeReader(payload)
        val destFile = File(tempFolder.root, "mgrp_cache/as/addres.meta")

        val res = MgrpMetaSyncer.sync("Asia", reader, destFile)

        assertEquals(MgrpMetaSyncStatus.COPIED, res.status)
        assertTrue(destFile.isFile)
        assertEquals(payload.size.toLong(), destFile.length())
        assertEquals(reader.sha256(), MgrpMetaSyncer.computeSha256(destFile))
        assertFalse(File(destFile.parentFile, "addres.meta.tmp").exists())
        assertTrue(reader.readChunkCalls >= 3)
    }

    @Test
    fun syncReturnsUpToDateAndSkipsCopyWhenMatching() {
        val payload = "mgrp-meta-test-data".encodeToByteArray()
        val destFile = File(tempFolder.root, "mgrp_cache/us/addres.meta").apply {
            parentFile?.mkdirs()
            writeBytes(payload)
        }
        val reader = FakeReader(payload)

        val res = MgrpMetaSyncer.sync("US", reader, destFile)

        assertEquals(MgrpMetaSyncStatus.UP_TO_DATE, res.status)
        assertEquals(0, reader.readChunkCalls)
    }

    @Test
    fun syncReturnsSourceMissingWithOnlineGuidance() {
        val reader = FakeReader(null)
        val destFile = File(tempFolder.root, "mgrp_cache/as/addres.meta")

        val res = MgrpMetaSyncer.sync("Asia", reader, destFile)

        assertEquals(MgrpMetaSyncStatus.SOURCE_MISSING, res.status)
        assertTrue(res.message.contains("online", ignoreCase = true))
        assertFalse(destFile.exists())
    }

    @Test
    fun syncCleansUpTmpFileOnChunkReadFailureOrHashMismatch() {
        val payload = ByteArray(300 * 1024) { 0x42 }
        val destFile = File(tempFolder.root, "mgrp_cache/us/addres.meta")
        val tmpFile = File(destFile.parentFile, "addres.meta.tmp")

        val chunkFailReader = FakeReader(payload, failAtOffset = 256L * 1024L)
        val failRes1 = MgrpMetaSyncer.sync("US", chunkFailReader, destFile)
        assertEquals(MgrpMetaSyncStatus.FAILED, failRes1.status)
        assertFalse(tmpFile.exists())
        assertFalse(destFile.exists())

        val badHashReader = FakeReader(payload, overrideSha256 = "0".repeat(64))
        val failRes2 = MgrpMetaSyncer.sync("US", badHashReader, destFile)
        assertEquals(MgrpMetaSyncStatus.FAILED, failRes2.status)
        assertFalse(tmpFile.exists())
        assertFalse(destFile.exists())
    }
}
