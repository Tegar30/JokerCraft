package dev.localbridge.launcher.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.Executors

class LauncherPrefsTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class InMemoryPrefsStore : KeyValuePrefsStore {
        private val strings = mutableMapOf<String, String>()
        private val ints = mutableMapOf<String, Int>()
        private val longs = mutableMapOf<String, Long>()
        private val booleans = mutableMapOf<String, Boolean>()

        @Synchronized
        override fun getString(key: String, default: String?): String? = strings[key] ?: default

        @Synchronized
        override fun putString(key: String, value: String) {
            strings[key] = value
        }

        @Synchronized
        override fun getInt(key: String, default: Int): Int = ints[key] ?: default

        @Synchronized
        override fun putInt(key: String, value: Int) {
            ints[key] = value
        }

        @Synchronized
        override fun getLong(key: String, default: Long): Long = longs[key] ?: default

        @Synchronized
        override fun putLong(key: String, value: Long) {
            longs[key] = value
        }

        @Synchronized
        override fun getBoolean(key: String, default: Boolean): Boolean = booleans[key] ?: default

        @Synchronized
        override fun putBoolean(key: String, value: Boolean) {
            booleans[key] = value
        }
    }

    @Test
    fun pinGenerationPersistsToConfigAndReloads() {
        val store = InMemoryPrefsStore()
        val configFile = File(tempFolder.root, "launcher_config.json")
        val prefs = LauncherPrefs(store, configFile)

        val pin = prefs.getOrCreateAdminPin()
        assertEquals(6, pin.length)
        assertTrue(pin.all { it in '0'..'9' })
        assertEquals(pin, prefs.readAdminPinFromFileOnly())

        // Fresh prefs instance with empty SharedPreferences must recover the same PIN from file.
        val reloaded = LauncherPrefs(InMemoryPrefsStore(), configFile)
        assertEquals(pin, reloaded.getOrCreateAdminPin())
        assertEquals(pin, reloaded.readAdminPinFromFileOnly())
    }

    @Test
    fun bundleMetadataRoundTripLeavesNoTempFiles() {
        val configFile = File(tempFolder.root, "launcher_config.json")
        val prefs = LauncherPrefs(InMemoryPrefsStore(), configFile)

        val current = BundleMetadata(
            bundleType = "full",
            fileName = "ace_server_full_0.5.4.zip",
            sha256 = "a".repeat(64),
            installedAtEpochMs = 1_700_000_000_000L,
            appVersion = "0.5.4",
            fullVersion = "0.5.4",
            minFullVersion = "0.5.4",
        )
        val previous = current.copy(appVersion = "0.5.3", fileName = "ace_server_full_0.5.3.zip")

        prefs.saveBundleMetadata(current)
        prefs.savePreviousBundleMetadata(previous)

        assertEquals(current, prefs.getBundleMetadata())
        assertEquals(previous, prefs.getPreviousBundleMetadata())

        prefs.savePreviousBundleMetadata(null)
        assertNull(prefs.getPreviousBundleMetadata())
        assertEquals(current, prefs.getBundleMetadata())

        val leftoverTmps = tempFolder.root.listFiles()?.filter { it.name.endsWith(".tmp") }.orEmpty()
        assertTrue("Unexpected temp files: $leftoverTmps", leftoverTmps.isEmpty())
    }

    @Test
    fun corruptConfigFileIsNotOverwrittenOnReadOrWrite() {
        val configFile = File(tempFolder.root, "launcher_config.json")
        val corruptText = "{corrupt-json-do-not-wipe"
        configFile.writeText(corruptText, Charsets.UTF_8)

        val prefs = LauncherPrefs(InMemoryPrefsStore(), configFile)
        assertNull(prefs.readAdminPinFromFileOnly())
        assertNull(prefs.getBundleMetadata())
        assertNull(prefs.getPreviousBundleMetadata())

        val fallbackPin = prefs.getOrCreateAdminPin()
        assertEquals(6, fallbackPin.length)
        prefs.saveBundleMetadata(
            BundleMetadata("full", "bundle.zip", "b".repeat(64), 1L, "0.5.4", "0.5.4", "0.5.4"),
        )
        prefs.savePreviousBundleMetadata(null)

        assertEquals(corruptText, configFile.readText(Charsets.UTF_8))
    }

    @Test
    fun concurrentConfigWritesStayValidWithoutTempLeftovers() {
        val store = InMemoryPrefsStore()
        val configFile = File(tempFolder.root, "launcher_config.json")
        val prefs = LauncherPrefs(store, configFile)
        val pin = prefs.getOrCreateAdminPin()

        val pool = Executors.newFixedThreadPool(4)
        try {
            val tasks = (1..24).map { idx ->
                Callable {
                    prefs.saveBundleMetadata(
                        BundleMetadata(
                            bundleType = "code_only",
                            fileName = "patch_$idx.zip",
                            sha256 = "c".repeat(64),
                            installedAtEpochMs = idx.toLong(),
                            appVersion = "0.5.$idx",
                            fullVersion = "0.5.4",
                            minFullVersion = "0.5.4",
                        ),
                    )
                    prefs.getBundleMetadata()
                }
            }
            pool.invokeAll(tasks).forEach { future ->
                assertNotNull(future.get())
            }
        } finally {
            pool.shutdownNow()
        }

        assertEquals(pin, prefs.readAdminPinFromFileOnly())
        assertNotNull(prefs.getBundleMetadata())
        val leftoverTmps = tempFolder.root.listFiles()?.filter { it.name.endsWith(".tmp") }.orEmpty()
        assertTrue("Unexpected temp files: $leftoverTmps", leftoverTmps.isEmpty())
    }

    @Test
    fun includePreReleasesDefaultsFalseAndPersists() {
        val store = InMemoryPrefsStore()
        val configFile = File(tempFolder.root, "launcher_config.json")
        val prefs = LauncherPrefs(store, configFile)

        assertEquals(false, prefs.getIncludePreReleases())
        prefs.setIncludePreReleases(true)
        assertEquals(true, prefs.getIncludePreReleases())
        prefs.setIncludePreReleases(false)
        assertEquals(false, prefs.getIncludePreReleases())
    }

    @Test
    fun useLocalCdnDefaultsTrueAndPersists() {
        val store = InMemoryPrefsStore()
        val configFile = File(tempFolder.root, "launcher_config.json")
        val prefs = LauncherPrefs(store, configFile)

        assertEquals(true, prefs.getUseLocalCdn())
        prefs.setUseLocalCdn(false)
        assertEquals(false, prefs.getUseLocalCdn())
        prefs.setUseLocalCdn(true)
        assertEquals(true, prefs.getUseLocalCdn())
    }
}
