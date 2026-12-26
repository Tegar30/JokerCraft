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
        return try {
            val file = File(path)
            if (!file.isFile) return ""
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
        if (length <= 0) return ByteArray(0)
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
            return try {
                if (!tmp.isFile) return false
                target.parentFile?.mkdirs()

                if (target.exists() && !tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                } else if (!target.exists() && !tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
                true
            } catch (_: Throwable) {
                false
            }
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

    override fun readRecentCrashLogcat(maxBytes: Int): String {
        val cap = maxBytes.coerceIn(1024, MAX_LOGCAT_BYTES)
        return try {
            val sb = StringBuilder()
            val crashBuf = runLogcatCommand(arrayOf("logcat", "-d", "-b", "crash", "-t", "300"))
            if (crashBuf.isNotEmpty()) {
                sb.append("=== logcat -b crash ===\n").append(crashBuf).append('\n')
            }
            val mainErrBuf = runLogcatCommand(arrayOf("logcat", "-d", "-b", "main", "-t", "400", "*:E"))
            if (mainErrBuf.isNotEmpty()) {
                sb.append("=== logcat -b main (*:E) ===\n").append(mainErrBuf).append('\n')
            }
            boundUtf8Tail(sb.toString(), cap)
        } catch (_: Throwable) {
            ""
        }
    }

    private fun runLogcatCommand(cmd: Array<String>): String {
        var proc: Process? = null
        return try {
            proc = ProcessBuilder(*cmd)
                .redirectErrorStream(true)
                .start()
            val finished = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                proc.waitFor(LOGCAT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            } else {
                val deadlineMs = System.currentTimeMillis() + LOGCAT_TIMEOUT_SECONDS * 1000L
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
                done
            }
            if (!finished) {
                proc.destroyForcibly()
                return ""
            }
            val out = StringBuilder()
            proc.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                for (line in lines) {
                    if (isRelevantCrashLine(line)) {
                        out.append(line).append('\n')
                        if (out.length >= MAX_LOGCAT_BYTES * 2) break
                    }
                }
            }
            out.toString()
        } catch (_: Throwable) {
            ""
        } finally {
            runCatching { proc?.destroy() }
        }
    }

    private fun isRelevantCrashLine(line: String): Boolean {
        if (line.isBlank()) return false
        return line.contains("dev.localbridge.launcher") ||
            line.contains("com.vizta.wefly") ||
            line.contains("Shizuku", ignoreCase = true) ||
            line.contains("AndroidRuntime") ||
            line.contains("FATAL EXCEPTION") ||
            line.contains("DEBUG") ||
            line.contains("OutOfMemoryError") ||
            line.contains("TransactionTooLargeException") ||
            line.contains("SIGSEGV") ||
            line.contains("SIGABRT") ||
            line.startsWith("\tat ") ||
            line.startsWith("Caused by:")
    }

    private fun boundUtf8Tail(text: String, maxBytes: Int): String {
        val raw = text.toByteArray(Charsets.UTF_8)
        if (raw.size <= maxBytes) return text
        val prefix = "...[truncated]\n".toByteArray(Charsets.UTF_8)
        val keep = (maxBytes - prefix.size).coerceAtLeast(0)
        if (keep == 0) return ""
        var start = raw.size - keep
        // Advance past UTF-8 continuation bytes (10xxxxxx) to avoid splitting a multi-byte char.
        while (start < raw.size && (raw[start].toInt() and 0xC0) == 0x80) {
            start++
        }
        val tail = String(raw, start, raw.size - start, Charsets.UTF_8)
        return "...[truncated]\n$tail"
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
        private const val MAX_LOGCAT_BYTES = 48 * 1024
        private const val LOGCAT_TIMEOUT_SECONDS = 3L
        private const val FORCE_STOP_TIMEOUT_SECONDS = 5L
        private const val FORCE_STOP_POLL_MS = 50L
    }
}
