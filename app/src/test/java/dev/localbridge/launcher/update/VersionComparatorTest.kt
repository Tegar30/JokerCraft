package dev.localbridge.launcher.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VersionComparatorTest {

    @Test
    fun ordersDevPrereleasesBeforeFinalRelease() {
        val ordered = listOf("0.5.4", "0.5.5-dev.1", "0.5.5-dev.2", "0.5.5-dev.10", "0.5.5")
        for (i in 0 until ordered.lastIndex) {
            val left = ordered[i]
            val right = ordered[i + 1]
            assertTrue("Expected $left < $right", VersionComparator.compare(left, right) < 0)
            assertTrue("Expected $right > $left", VersionComparator.compare(right, left) > 0)
        }
        assertEquals(0, VersionComparator.compare("0.5.5-dev.1", "0.5.5-dev.1"))
    }

    @Test
    fun handlesPrereleasePrefixesAndBuildMetadata() {
        assertEquals(0, VersionComparator.compare("v0.5.5-dev.1", "0.5.5-dev.1"))
        assertEquals(0, VersionComparator.compare("0.5.5-dev.1+build.42", "0.5.5-dev.1"))
        assertTrue(VersionComparator.compare("0.5.5-alpha.1", "0.5.5-beta.1") < 0)
        assertTrue(VersionComparator.compare("0.5.5-beta.1", "0.5.5-dev.1") < 0)
        assertTrue(VersionComparator.compare("0.5.5-dev.1", "0.5.5-rc.1") < 0)
        assertTrue(VersionComparator.compare("0.5.5-rc.1", "0.5.5") < 0)
        assertTrue(VersionComparator.compare("0.5.5-dev", "0.5.5-dev.1") < 0)
        assertTrue(VersionComparator.compare("0.5.5-1", "0.5.5-alpha") < 0)
    }

    @Test
    fun handlesCoreVersionDifferencesAcrossPrereleaseTags() {
        assertTrue(VersionComparator.compare("0.5.4", "0.5.5-dev.1") < 0)
        assertTrue(VersionComparator.compare("0.5.5-dev.9", "0.5.6-dev.1") < 0)
        assertTrue(VersionComparator.compare("0.5.5", "0.5.5.1") < 0)
        assertEquals(0, VersionComparator.compare("0.5.5", "0.5.5.0"))
        assertTrue(VersionComparator.compare("", "0.5.5-dev.1") < 0)
        assertEquals(0, VersionComparator.compare(null, ""))
    }
}
