package dev.localbridge.launcher.game

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Locale

enum class MgrpMetaSyncStatus {
    COPIED,
    UP_TO_DATE,
    SOURCE_MISSING,
    FAILED,
}

data class MgrpMetaSyncResult(
    val status: MgrpMetaSyncStatus,
    val message: String,
    val sizeBytes: Long = 0L,
    val sha256: String = "",
)

interface MgrpSourceReader {
    fun exists(): Boolean
    fun size(): Long
    fun sha256(): String
    fun readChunk(offset: Long, length: Int): ByteArray?
}

object MgrpMetaSyncer {
    const val CHUNK_SIZE_BYTES = 256 * 1024

    fun computeSha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        BufferedInputStream(FileInputStream(file)).use { input ->
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                md.update(buf, 0, read)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    fun sync(regionLabel: String, reader: MgrpSourceReader, destFile: File): MgrpMetaSyncResult {
        if (!reader.exists()) {
            return MgrpMetaSyncResult(
                status = MgrpMetaSyncStatus.SOURCE_MISSING,
                message = "MGRP cache (addres.meta) for $regionLabel not found. Open the official game online once to create it.",
            )
        }

        val srcSize = reader.size()
        val srcSha = reader.sha256().trim().lowercase(Locale.ROOT)
        if (srcSize <= 0L || srcSha.isBlank()) {
            return MgrpMetaSyncResult(
                status = MgrpMetaSyncStatus.FAILED,
                message = "Invalid MGRP cache source metadata for $regionLabel (size=$srcSize).",
            )
        }

        if (destFile.isFile && destFile.length() == srcSize) {
            val destSha = runCatching { computeSha256(destFile) }.getOrDefault("")
            if (destSha.equals(srcSha, ignoreCase = true)) {
                return MgrpMetaSyncResult(
                    status = MgrpMetaSyncStatus.UP_TO_DATE,
                    message = "MGRP cache for $regionLabel is already up to date ($srcSize bytes).",
                    sizeBytes = srcSize,
                    sha256 = srcSha,
                )
            }
        }

        val parent = destFile.parentFile
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            return MgrpMetaSyncResult(
                status = MgrpMetaSyncStatus.FAILED,
                message = "Failed to create MGRP cache directory for $regionLabel.",
            )
        }

        val tmpFile = File(parent, "${destFile.name}.tmp")
        if (tmpFile.exists()) {
            tmpFile.delete()
        }

        try {
            var chunkErrorMsg: String? = null
            BufferedOutputStream(FileOutputStream(tmpFile, false), 64 * 1024).use { out ->
                var offset = 0L
                while (offset < srcSize) {
                    val toRead = minOf(CHUNK_SIZE_BYTES.toLong(), srcSize - offset).toInt()
                    val chunk = reader.readChunk(offset, toRead)
                    if (chunk == null || chunk.isEmpty()) {
                        chunkErrorMsg = "Failed to read MGRP cache chunk for $regionLabel at offset $offset."
                        return@use
                    }
                    out.write(chunk)
                    offset += chunk.size
                }
                out.flush()
            }

            if (chunkErrorMsg != null) {
                tmpFile.delete()
                return MgrpMetaSyncResult(
                    status = MgrpMetaSyncStatus.FAILED,
                    message = chunkErrorMsg!!,
                )
            }

            val actualSize = tmpFile.length()
            if (actualSize != srcSize) {
                tmpFile.delete()
                return MgrpMetaSyncResult(
                    status = MgrpMetaSyncStatus.FAILED,
                    message = "MGRP cache size mismatch for $regionLabel ($actualSize != $srcSize).",
                )
            }

            val actualSha = computeSha256(tmpFile)
            if (!actualSha.equals(srcSha, ignoreCase = true)) {
                tmpFile.delete()
                return MgrpMetaSyncResult(
                    status = MgrpMetaSyncStatus.FAILED,
                    message = "MGRP cache SHA-256 mismatch for $regionLabel.",
                )
            }

            if (!tmpFile.renameTo(destFile)) {
                tmpFile.copyTo(destFile, overwrite = true)
                tmpFile.delete()
            }

            return MgrpMetaSyncResult(
                status = MgrpMetaSyncStatus.COPIED,
                message = "Synced MGRP cache for $regionLabel ($srcSize bytes).",
                sizeBytes = srcSize,
                sha256 = srcSha,
            )
        } catch (t: Throwable) {
            tmpFile.delete()
            return MgrpMetaSyncResult(
                status = MgrpMetaSyncStatus.FAILED,
                message = "Failed to sync MGRP cache for $regionLabel: ${t.message}",
            )
        }
    }
}
