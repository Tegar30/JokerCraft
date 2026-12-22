package dev.localbridge.launcher.game

import android.content.Context
import androidx.annotation.Keep
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import kotlin.system.exitProcess

@Keep
class ShizukuFileUserService : IShizukuFileService.Stub {

    constructor() : super()

    @Keep
    constructor(@Suppress("UNUSED_PARAMETER") context: Context) : super()

    private val writeLock = Any()
    private var writeOut: BufferedOutputStream? = null

    override fun targetExists(): Boolean {
        return File(TARGET_PATH).isFile
    }

    override fun getTargetSize(): Long {
        val file = File(TARGET_PATH)
        return if (file.isFile) file.length() else -1L
    }

    override fun getTargetSha256(): String {
        val file = File(TARGET_PATH)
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

    override fun readTargetChunk(offset: Long, length: Int): ByteArray? {
        val file = File(TARGET_PATH)
        if (!file.isFile || offset < 0L) return null
        val totalLen = file.length()
        if (offset >= totalLen) return ByteArray(0)
        val clampedLen = length.coerceIn(1, MAX_CHUNK_BYTES)
        val toRead = minOf(clampedLen.toLong(), totalLen - offset).toInt()
        return try {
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

    override fun beginWriteTarget(): Boolean {
        synchronized(writeLock) {
            closeWriteStreamQuietly()
            return try {
                val tmp = File(TARGET_TMP_PATH)
                tmp.parentFile?.mkdirs()
                if (tmp.exists()) {
                    tmp.delete()
                }
                writeOut = BufferedOutputStream(FileOutputStream(tmp, false), 64 * 1024)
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
            try {
                out.flush()
            } catch (_: Throwable) {
                closeWriteStreamQuietly()
                return false
            }
            closeWriteStreamQuietly()

            val tmp = File(TARGET_TMP_PATH)
            val target = File(TARGET_PATH)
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
            closeWriteStreamQuietly()
            try {
                File(TARGET_TMP_PATH).delete()
            } catch (_: Throwable) {
            }
        }
    }

    override fun forceStopGame(): Int {
        return try {
            val proc = ProcessBuilder("am", "force-stop", GAME_PACKAGE)
                .redirectErrorStream(true)
                .start()
            proc.inputStream.bufferedReader().use { it.readText() }
            proc.waitFor()
        } catch (_: Throwable) {
            -1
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
        }
    }

    companion object {
        private const val GAME_PACKAGE = "com.vizta.wefly"
        private const val TARGET_PATH =
            "/sdcard/Android/data/com.vizta.wefly/files/dragon2019/assets/lua/logic.unity3d"
        private const val TARGET_TMP_PATH = "$TARGET_PATH.tmp"
        private const val MAX_CHUNK_BYTES = 256 * 1024
    }
}
