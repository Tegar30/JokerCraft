package dev.localbridge.launcher.game

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GameRegionTest {
    @Test
    fun defaultRegionIsAsia() {
        assertEquals(GameRegion.ASIA, GameRegion.DEFAULT)
        assertEquals("com.vizta.wefly", GameRegion.DEFAULT.packageName)
        assertEquals("Global", GameRegion.DEFAULT.label)
    }

    @Test
    fun regionMappingMatchesPackagesAndPaths() {
        assertEquals("com.vizta.wefly", GameRegion.ASIA.packageName)
        assertEquals(
            "/sdcard/Android/data/com.vizta.wefly/files/dragon2019/assets/lua/logic.unity3d",
            GameRegion.ASIA.bundlePath,
        )
        assertEquals("com.vizta.weflyam", GameRegion.US.packageName)
        assertEquals(
            "/sdcard/Android/data/com.vizta.weflyam/files/dragon2019/assets/lua/logic.unity3d",
            GameRegion.US.bundlePath,
        )
        assertEquals("US", GameRegion.US.label)
    }

    @Test
    fun fromIdFallsBackToAsia() {
        assertEquals(GameRegion.ASIA, GameRegion.fromId(null))
        assertEquals(GameRegion.ASIA, GameRegion.fromId(""))
        assertEquals(GameRegion.ASIA, GameRegion.fromId("unknown"))
        assertEquals(GameRegion.ASIA, GameRegion.fromId("asia"))
        assertEquals(GameRegion.US, GameRegion.fromId("us"))
        assertEquals(GameRegion.US, GameRegion.fromId(" US "))
    }

    @Test
    fun backupPathsSeparateAndAsiaKeepsLegacyLocation() {
        assertEquals("game_backup/logic_orig.unity3d", GameRegion.ASIA.backupRelativePath())
        assertEquals("game_backup/us/logic_orig.unity3d", GameRegion.US.backupRelativePath())
        assertNotEquals(GameRegion.ASIA.backupRelativePath(), GameRegion.US.backupRelativePath())
    }

    @Test
    fun switchingTargetBundleChangesPathAndPackage() {
        val asia = GameRegion.ASIA
        val us = GameRegion.US
        assertTrue(asia.bundlePath.contains("/com.vizta.wefly/"))
        assertTrue(us.bundlePath.contains("/com.vizta.weflyam/"))
        assertNotEquals(asia.bundlePath, us.bundlePath)
        assertNotEquals(asia.packageName, us.packageName)
    }

    @Test
    fun mgrpCachePathsAndRegionKeysMatchAsAndUs() {
        assertEquals("as", GameRegion.ASIA.regionKey)
        assertEquals("us", GameRegion.US.regionKey)
        assertEquals(
            "/sdcard/Android/data/com.vizta.wefly/files/dragon2019/assets/.mgrp_cache/addres.meta",
            GameRegion.ASIA.mgrpMetaPath,
        )
        assertEquals(
            "/sdcard/Android/data/com.vizta.weflyam/files/dragon2019/assets/.mgrp_cache/addres.meta",
            GameRegion.US.mgrpMetaPath,
        )
        assertEquals("mgrp_cache/as/addres.meta", GameRegion.ASIA.mgrpCacheRelativePath())
        assertEquals("mgrp_cache/us/addres.meta", GameRegion.US.mgrpCacheRelativePath())
    }
}
