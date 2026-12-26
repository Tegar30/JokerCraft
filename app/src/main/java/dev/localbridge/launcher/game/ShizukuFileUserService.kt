package dev.localbridge.launcher.game

import android.content.Context
import android.os.Build
import androidx.annotation.Keep
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

@Keep
class ShizukuFileUserService : IShizukuFileService.Stub {

    constructor() : super()

    @Keep
    constructor(@Suppress("UNUSED_PARAMETER") context: Context) : super()

    private val writeLock = Any()
    private var writeOut: BufferedOutputStream? = null
    private var writeTargetPath: String? = null

    override fun targetExists(path: String?): Boolean {
        if (path.isNullOrBlank()) return false
        return try {
            File(path).isFile
        } catch (_: Throwable) {
            false
        }
    }

    override fun getTargetSize(path: String?): Long {
        if (path.isNullOrBlank()) return -1L
        return try {
            val file = File(path)
            if (file.isFile) file.length() else -1L
        } catch (_: Throwable) {
            -1L
        }
    }

    override fun getTargetSha256(path: String?): String {
        if (path.isNullOrBlank()) return ""
        val file = File(path)
        if (!file.isFile) return ""
        return try {
            val md = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(64 * 1024)
            BufferedInputStream(FileInputStream(file)).use { input ->
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    md.update(buf, 0, read)
                }
            }
            md.digest().joinToString("") { "%02x".format(it) }
        } catch (_: Throwable) {
            ""
        }
    }

    override fun readTargetChunk(path: String?, offset: Long, length: Int): ByteArray? {
        if (path.isNullOrBlank()) return null
        return try {
            val file = File(path)
            if (!file.isFile || offset < 0L) return null
            val totalLen = file.length()
            if (offset >= totalLen) return ByteArray(0)
            val clampedLen = length.coerceIn(1, MAX_CHUNK_BYTES)
            val toRead = minOf(clampedLen.toLong(), totalLen - offset).toInt()
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(offset)
                val out = ByteArray(toRead)
                raf.readFully(out)
                out
            }
        } catch (_: Throwable) {
            null
        }
    }

    override fun beginWriteTarget(path: String?): Boolean {
        if (path.isNullOrBlank()) return false
        synchronized(writeLock) {
            closeWriteStreamQuietly()
            return try {
                val tmp = File("$path.tmp")
                tmp.parentFile?.mkdirs()
                if (tmp.exists()) {
                    tmp.delete()
                }
                writeOut = BufferedOutputStream(FileOutputStream(tmp, false), 64 * 1024)
                writeTargetPath = path
                true
            } catch (_: Throwable) {
                closeWriteStreamQuietly()
                false
            }
        }
    }

    override fun writeTargetChunk(data: ByteArray?): Boolean {
        if (data == null) return false
        synchronized(writeLock) {
            val out = writeOut ?: return false
            return try {
                out.write(data)
                true
            } catch (_: Throwable) {
                closeWriteStreamQuietly()
                false
            }
        }
    }

    override fun commitWriteTarget(): Boolean {
        synchronized(writeLock) {
            val out = writeOut ?: return false
            val path = writeTargetPath
            if (path.isNullOrBlank()) {
                closeWriteStreamQuietly()
                return false
            }
            try {
                out.flush()
            } catch (_: Throwable) {
                closeWriteStreamQuietly()
                return false
            }
            closeWriteStreamQuietly()

            val tmp = File("$path.tmp")
            val target = File(path)
            if (!tmp.isFile) return false
            target.parentFile?.mkdirs()

            if (target.exists() && !tmp.renameTo(target)) {
                return try {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                    true
                } catch (_: Throwable) {
                    false
                }
            }
            if (!target.exists() && !tmp.renameTo(target)) {
                return try {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                    true
                } catch (_: Throwable) {
                    false
                }
            }
            return true
        }
    }

    override fun abortWriteTarget() {
        synchronized(writeLock) {
            val path = writeTargetPath
            closeWriteStreamQuietly()
            try {
                if (!path.isNullOrBlank()) File("$path.tmp").delete()
            } catch (_: Throwable) {
            }
        }
    }

    override fun forceStopGame(packageName: String?): Int {
        if (packageName.isNullOrBlank()) return -1
        return try {
            val proc = ProcessBuilder("am", "force-stop", packageName)
                .redirectErrorStream(true)
                .start()
            val finished = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                if (!proc.waitFor(FORCE_STOP_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    proc.destroyForcibly()
                    return -1
                }
                true
            } else {
                val deadlineMs = System.currentTimeMillis() + FORCE_STOP_TIMEOUT_SECONDS * 1000L
                var done = false
                while (System.currentTimeMillis() < deadlineMs) {
                    try {
                        proc.exitValue()
                        done = true
                        break
                    } catch (_: IllegalThreadStateException) {
                        Thread.sleep(FORCE_STOP_POLL_MS)
                    }
                }
                if (!done) {
                    try {
                        proc.exitValue()
                        done = true
                    } catch (_: IllegalThreadStateException) {
                        proc.destroy()
                    }
                }
                done
            }
            if (!finished) return -1
            proc.inputStream.bufferedReader().use { it.readText() }
            proc.exitValue()
        } catch (_: Throwable) {
            -1
        }
    }

    override fun listRelativeFilesGzip(rootDir: String?): ByteArray {
        return try {
            FileTreeLister.listRelativeFilesGzip(rootDir)
        } catch (_: Throwable) {
            ByteArray(0)
        }
    }

    override fun destroy() {
        synchronized(writeLock) {
            closeWriteStreamQuietly()
        }
        exitProcess(0)
    }

    private fun closeWriteStreamQuietly() {
        try {
            writeOut?.close()
        } catch (_: Throwable) {
        } finally {
            writeOut = null
            writeTargetPath = null
        }
    }

    companion object {
        private const val MAX_CHUNK_BYTES = 256 * 1024
        private const val FORCE_STOP_TIMEOUT_SECONDS = 5L
        private const val FORCE_STOP_POLL_MS = 50L
    }
}
