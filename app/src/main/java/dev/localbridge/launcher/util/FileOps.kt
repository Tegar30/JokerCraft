package dev.localbridge.launcher.util

import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest

/**
 * Shared file hashing and atomic replacement helpers used across launcher components.
 * Pure JDK only so it stays reusable in JVM unit tests.
 */
object FileOps {
    private const val HASH_BUFFER_BYTES = 64 * 1024

    fun computeSha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(HASH_BUFFER_BYTES)
        BufferedInputStream(FileInputStream(file)).use { input ->
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                md.update(buf, 0, read)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Atomically moves [source] onto [target] when on the same filesystem,
     * falling back to overwrite-copy + delete if [File.renameTo] returns false.
     */
    fun replaceFileAtomically(source: File, target: File) {
        if (!source.renameTo(target)) {
            source.copyTo(target, overwrite = true)
            source.delete()
        }
    }

    /**
     * Moves directory [sourceDir] into [targetDir], falling back to recursive copy + delete.
     */
    fun moveDirectoryAtomically(sourceDir: File, targetDir: File): Boolean {
        if (sourceDir.renameTo(targetDir)) return true
        return runCatching {
            sourceDir.copyRecursively(targetDir, overwrite = true)
            sourceDir.deleteRecursively()
            true
        }.getOrDefault(false)
    }
}
