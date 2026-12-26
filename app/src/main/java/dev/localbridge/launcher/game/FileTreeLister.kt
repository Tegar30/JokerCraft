package dev.localbridge.launcher.game

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.util.ArrayDeque
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

data class AssetFileEntry(
    val relativePath: String,
    val sizeBytes: Long,
)

data class AssetFileListing(
    val ok: Boolean,
    val truncated: Boolean,
    val truncationReason: String = "",
    val declaredCount: Int = 0,
    val entries: List<AssetFileEntry> = emptyList(),
    val error: String = "",
)

object FileTreeLister {
    const val MAX_ENTRIES = 50_000
    const val MAX_DEPTH = 16
    const val MAX_GZIP_BYTES = 512 * 1024
    const val MAX_REAL_VERSION_BYTES = 64 * 1024

    private const val HEADER_RESERVE_BYTES = 256
    private const val GZIP_CHECK_INTERVAL = 256

    private val ALLOWED_GAME_ROOTS: List<String> = listOf(
        "/sdcard/Android/data/com.vizta.wefly/files/dragon2019",
        "/storage/emulated/0/Android/data/com.vizta.wefly/files/dragon2019",
        "/sdcard/Android/data/com.vizta.weflyam/files/dragon2019",
        "/storage/emulated/0/Android/data/com.vizta.weflyam/files/dragon2019",
    )

    fun isAllowedGamePath(rawPath: String?): Boolean {
        if (rawPath.isNullOrBlank()) return false
        if (rawPath.indexOf('\u0000') >= 0 || rawPath.contains('\\')) return false
        val normalized = rawPath.trimEnd('/')
        val segments = normalized.split('/')
        if (segments.any { it == ".." }) return false
        return ALLOWED_GAME_ROOTS.any { root ->
            normalized == root || normalized.startsWith("$root/")
        }
    }

    fun listRelativeFilesGzip(
        rootDir: String?,
        maxEntries: Int = MAX_ENTRIES,
        maxDepth: Int = MAX_DEPTH,
        maxGzipBytes: Int = MAX_GZIP_BYTES,
        validateGameRoot: Boolean = true,
    ): ByteArray {
        if (rootDir.isNullOrBlank()) {
            return gzipStatusOnly("#TRUNCATED\t0\tINVALID_ROOT\n")
        }
        if (validateGameRoot && !isAllowedGamePath(rootDir)) {
            return gzipStatusOnly("#TRUNCATED\t0\tDISALLOWED_ROOT\n")
        }
        val rawFile = File(rootDir)
        if (!rawFile.exists() || !rawFile.isDirectory) {
            return gzipStatusOnly("#TRUNCATED\t0\tNOT_FOUND\n")
        }

        val rootCanonical = try {
            rawFile.canonicalFile
        } catch (_: Throwable) {
            return gzipStatusOnly("#TRUNCATED\t0\tCANONICAL_ERROR\n")
        }
        val rootPath = rootCanonical.path
        val rootPrefix = if (rootPath.endsWith(File.separator)) rootPath else "$rootPath${File.separator}"

        val bodyLines = StringBuilder(minOf(64 * 1024, maxGzipBytes * 2))
        var count = 0
        var truncatedReason: String? = null
        val budgetBytes = (maxGzipBytes - HEADER_RESERVE_BYTES).coerceAtLeast(64)
        val countingSink = CountingSinkOutputStream()
        val liveGzip = GZIPOutputStream(countingSink)

        val stack = ArrayDeque<Pair<File, Int>>()
        stack.push(rootCanonical to 0)

        try {
            while (stack.isNotEmpty() && truncatedReason == null) {
                val (dir, depth) = stack.pop()
                val children = try {
                    dir.listFiles()
                } catch (_: Throwable) {
                    continue
                } ?: continue

                children.sortBy { it.name }

                for (child in children) {
                    if (isSymbolicLinkCompat(child)) continue
                    val expectedAbs = File(dir, child.name).path
                    val childCanonical = try {
                        child.canonicalFile
                    } catch (_: Throwable) {
                        continue
                    }
                    // Skip symlinks / escapes outside the directory or root tree.
                    if (childCanonical.path != expectedAbs) continue
                    if (!childCanonical.path.startsWith(rootPrefix)) continue

                    if (childCanonical.isDirectory) {
                        if (depth >= maxDepth) {
                            truncatedReason = "MAX_DEPTH"
                            continue
                        }
                        stack.push(childCanonical to (depth + 1))
                    } else if (childCanonical.isFile) {
                        if (count >= maxEntries) {
                            truncatedReason = "MAX_ENTRIES"
                            break
                        }
                        val relPath = childCanonical.path
                            .removePrefix(rootPrefix)
                            .replace('\\', '/')
                        val sizeBytes = try {
                            childCanonical.length()
                        } catch (_: Throwable) {
                            -1L
                        }
                        val line = "$relPath\t$sizeBytes\n"
                        bodyLines.append(line)
                        liveGzip.write(line.toByteArray(Charsets.UTF_8))
                        count++

                        if (count % GZIP_CHECK_INTERVAL == 0 && bodyLines.length >= budgetBytes) {
                            liveGzip.flush()
                            if (countingSink.count >= budgetBytes) {
                                truncatedReason = "MAX_GZIP_BYTES"
                                break
                            }
                        }
                    }
                }
            }
        } finally {
            runCatching { liveGzip.close() }
        }

        val bodyStr = bodyLines.toString()
        var finalBytes = buildGzipReport(truncatedReason, count, bodyStr)
        // Strict guarantee: shrink trailing entries if final gzipped payload exceeds maxGzipBytes.
        if (finalBytes.size > maxGzipBytes) {
            truncatedReason = "MAX_GZIP_BYTES"
            val lines = bodyStr.lineSequence().filter { it.isNotEmpty() }.toList()
            var low = 0
            var high = lines.size
            var best = gzipStatusOnly("#TRUNCATED\t0\tMAX_GZIP_BYTES\n")
            while (low <= high) {
                val mid = (low + high) / 2
                val candidateBody = if (mid == 0) "" else lines.subList(0, mid).joinToString("\n") + "\n"
                val candidateBytes = buildGzipReport(truncatedReason, mid, candidateBody)
                if (candidateBytes.size <= maxGzipBytes) {
                    best = candidateBytes
                    low = mid + 1
                } else {
                    high = mid - 1
                }
            }
            finalBytes = best
        }
        return finalBytes
    }

    fun parseGzipListing(gzipBytes: ByteArray?): AssetFileListing {
        if (gzipBytes == null || gzipBytes.isEmpty()) {
            return AssetFileListing(
                ok = false,
                truncated = false,
                error = "Empty listing payload.",
            )
        }
        return try {
            var headerLine: String? = null
            var declaredCount = 0
            var truncated = false
            var reason = ""
            var headerError: AssetFileListing? = null
            val entries = ArrayList<AssetFileEntry>()

            GZIPInputStream(ByteArrayInputStream(gzipBytes)).bufferedReader(Charsets.UTF_8).useLines { lines ->
                for (line in lines) {
                    if (line.isEmpty()) continue
                    if (headerLine == null) {
                        headerLine = line
                        val headerParts = line.split('\t')
                        val statusTag = headerParts.getOrNull(0).orEmpty()
                        declaredCount = headerParts.getOrNull(1)?.toIntOrNull() ?: 0
                        when (statusTag) {
                            "#OK" -> {
                                truncated = false
                                reason = ""
                            }
                            "#TRUNCATED" -> {
                                truncated = true
                                reason = headerParts.getOrNull(2).orEmpty().ifBlank { "UNKNOWN" }
                            }
                            else -> {
                                headerError = AssetFileListing(
                                    ok = false,
                                    truncated = false,
                                    error = "Unexpected listing header: ${line.take(64)}",
                                )
                                return@useLines
                            }
                        }
                        if (truncated && reason in setOf("INVALID_ROOT", "DISALLOWED_ROOT", "NOT_FOUND", "CANONICAL_ERROR")) {
                            headerError = AssetFileListing(
                                ok = false,
                                truncated = true,
                                truncationReason = reason,
                                declaredCount = declaredCount,
                                error = "Asset listing failed: $reason",
                            )
                            return@useLines
                        }
                        continue
                    }

                    val tabIdx = line.lastIndexOf('\t')
                    if (tabIdx <= 0) continue
                    val rel = line.substring(0, tabIdx)
                    val size = line.substring(tabIdx + 1).toLongOrNull() ?: -1L
                    entries.add(AssetFileEntry(relativePath = rel, sizeBytes = size))
                }
            }

            if (headerError != null) {
                return headerError!!
            }
            if (headerLine == null) {
                return AssetFileListing(
                    ok = false,
                    truncated = false,
                    error = "Missing status header in listing payload.",
                )
            }

            AssetFileListing(
                ok = true,
                truncated = truncated,
                truncationReason = reason,
                declaredCount = declaredCount,
                entries = entries,
            )
        } catch (t: Throwable) {
            AssetFileListing(
                ok = false,
                truncated = false,
                error = "Failed to decode gzipped asset listing: ${t.message}",
            )
        }
    }

    private class CountingSinkOutputStream : OutputStream() {
        var count: Int = 0
            private set

        override fun write(b: Int) {
            count++
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            count += len
        }
    }

    private val nioSymlinkMethods: Pair<java.lang.reflect.Method, java.lang.reflect.Method>? by lazy {
        try {
            val filesCls = Class.forName("java.nio.file.Files")
            val pathCls = Class.forName("java.nio.file.Path")
            File::class.java.getMethod("toPath") to filesCls.getMethod("isSymbolicLink", pathCls)
        } catch (_: Throwable) {
            null
        }
    }

    private fun isSymbolicLinkCompat(file: File): Boolean {
        val (toPathMethod, isSymlinkMethod) = nioSymlinkMethods ?: return false
        return try {
            val nioPath = toPathMethod.invoke(file)
            (isSymlinkMethod.invoke(null, nioPath) as? Boolean) == true
        } catch (_: Throwable) {
            false
        }
    }

    private fun buildGzipReport(truncatedReason: String?, count: Int, body: String): ByteArray {
        val header = if (truncatedReason == null) {
            "#OK\t$count\n"
        } else {
            "#TRUNCATED\t$count\t$truncatedReason\n"
        }
        return gzipUtf8(header + body)
    }

    private fun gzipStatusOnly(header: String): ByteArray = gzipUtf8(header)

    private fun gzipUtf8(text: String): ByteArray {
        val baos = ByteArrayOutputStream()
        GZIPOutputStream(baos).use { gz ->
            gz.write(text.toByteArray(Charsets.UTF_8))
        }
        return baos.toByteArray()
    }
}
