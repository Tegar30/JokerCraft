package dev.localbridge.launcher.update

/**
 * Compares server version strings such as "0.5.3", "v0.5.10", or "0.5.3-beta".
 * Returns negative if [a] < [b], zero if equal, positive if [a] > [b].
 */
object VersionComparator {
    private data class ParsedVersion(
        val numbers: List<Int>,
        val prerelease: List<String>,
    )

    fun compare(a: String?, b: String?): Int {
        val normA = a?.trim().orEmpty()
        val normB = b?.trim().orEmpty()
        if (normA.isEmpty() && normB.isEmpty()) return 0
        if (normA.isEmpty()) return -1
        if (normB.isEmpty()) return 1

        val pa = parse(normA)
        val pb = parse(normB)
        if (pa == null || pb == null) {
            return normA.compareTo(normB, ignoreCase = true)
        }

        val maxLen = maxOf(pa.numbers.size, pb.numbers.size)
        for (i in 0 until maxLen) {
            val na = pa.numbers.getOrElse(i) { 0 }
            val nb = pb.numbers.getOrElse(i) { 0 }
            if (na != nb) return na.compareTo(nb)
        }

        val preA = pa.prerelease
        val preB = pb.prerelease
        if (preA.isEmpty() && preB.isEmpty()) return 0
        // Stable release (no prerelease tag) is newer than any prerelease of same core version.
        if (preA.isEmpty()) return 1
        if (preB.isEmpty()) return -1

        val maxPre = maxOf(preA.size, preB.size)
        for (i in 0 until maxPre) {
            if (i >= preA.size) return -1
            if (i >= preB.size) return 1
            val sa = preA[i]
            val sb = preB[i]
            val ia = sa.toIntOrNull()
            val ib = sb.toIntOrNull()
            val cmp = when {
                ia != null && ib != null -> ia.compareTo(ib)
                ia != null -> -1
                ib != null -> 1
                else -> sa.compareTo(sb, ignoreCase = true)
            }
            if (cmp != 0) return cmp
        }
        return 0
    }

    private fun parse(raw: String): ParsedVersion? {
        val stripped = raw.removePrefix("v").removePrefix("V").substringBefore('+').trim()
        if (stripped.isEmpty()) return null
        val core = stripped.substringBefore('-')
        val pre = if ('-' in stripped) {
            stripped.substringAfter('-').split('.').filter { it.isNotBlank() }
        } else {
            emptyList()
        }
        val nums = core.split('.').map { seg -> seg.toIntOrNull() ?: return null }
        if (nums.isEmpty()) return null
        return ParsedVersion(nums, pre)
    }
}
