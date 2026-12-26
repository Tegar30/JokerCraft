package dev.localbridge.launcher.data

import android.content.Context
import android.content.SharedPreferences
import dev.localbridge.launcher.game.GameRegion
import dev.localbridge.launcher.update.SimpleJson
import dev.localbridge.launcher.update.optLong
import dev.localbridge.launcher.update.optObject
import dev.localbridge.launcher.update.optString
import dev.localbridge.launcher.util.FileOps
import java.io.File
import java.security.SecureRandom
import java.util.Locale

data class BundleMetadata(
    val bundleType: String,
    val fileName: String,
    val sha256: String,
    val installedAtEpochMs: Long,
    val appVersion: String = "",
    val fullVersion: String = "",
    val minFullVersion: String = "",
)

internal interface KeyValuePrefsStore {
    fun getString(key: String, default: String?): String?
    fun putString(key: String, value: String)
    fun getInt(key: String, default: Int): Int
    fun putInt(key: String, value: Int)
    fun getLong(key: String, default: Long): Long
    fun putLong(key: String, value: Long)
    fun getBoolean(key: String, default: Boolean): Boolean
    fun putBoolean(key: String, value: Boolean)
}

private class AndroidSharedPrefsStore(
    private val prefs: SharedPreferences,
) : KeyValuePrefsStore {
    override fun getString(key: String, default: String?): String? = prefs.getString(key, default)
    override fun putString(key: String, value: String) = prefs.edit().putString(key, value).apply()
    override fun getInt(key: String, default: Int): Int = prefs.getInt(key, default)
    override fun putInt(key: String, value: Int) = prefs.edit().putInt(key, value).apply()
    override fun getLong(key: String, default: Long): Long = prefs.getLong(key, default)
    override fun putLong(key: String, value: Long) = prefs.edit().putLong(key, value).apply()
    override fun getBoolean(key: String, default: Boolean): Boolean = prefs.getBoolean(key, default)
    override fun putBoolean(key: String, value: Boolean) = prefs.edit().putBoolean(key, value).apply()
}

class LauncherPrefs internal constructor(
    private val prefs: KeyValuePrefsStore,
    private val configFile: File,
) {
    constructor(context: Context) : this(
        prefs = AndroidSharedPrefsStore(
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
        ),
        configFile = File(context.applicationContext.filesDir, CONFIG_FILE_NAME),
    )

    private val random = SecureRandom()

    private sealed class ConfigReadResult {
        data object Missing : ConfigReadResult()
        data class Valid(val map: MutableMap<String, Any?>) : ConfigReadResult()
        data object Corrupt : ConfigReadResult()
    }

    fun getOrCreateAdminPin(): String {
        synchronized(CONFIG_LOCK) {
            when (val read = readConfigJson()) {
                is ConfigReadResult.Valid -> {
                    val fromFile = read.map.optString(KEY_ADMIN_PIN, "")
                    if (isValidPin(fromFile)) {
                        if (prefs.getString(KEY_ADMIN_PIN, null) != fromFile) {
                            prefs.putString(KEY_ADMIN_PIN, fromFile)
                        }
                        return fromFile
                    }
                    val pin = resolveOrGeneratePin()
                    read.map[KEY_ADMIN_PIN] = pin
                    writeConfigJson(read.map)
                    return pin
                }
                ConfigReadResult.Missing -> {
                    val pin = resolveOrGeneratePin()
                    val map = linkedMapOf<String, Any?>(KEY_ADMIN_PIN to pin)
                    writeConfigJson(map)
                    return pin
                }
                ConfigReadResult.Corrupt -> {
                    // Never overwrite an unreadable config file; use SharedPreferences fallback.
                    return resolveOrGeneratePin()
                }
            }
        }
    }

    fun readAdminPinFromFileOnly(): String? {
        synchronized(CONFIG_LOCK) {
            val read = readConfigJson() as? ConfigReadResult.Valid ?: return null
            val fromFile = read.map.optString(KEY_ADMIN_PIN, "")
            return if (isValidPin(fromFile)) fromFile else null
        }
    }

    fun getBundleMetadata(): BundleMetadata? {
        synchronized(CONFIG_LOCK) {
            val read = readConfigJson() as? ConfigReadResult.Valid ?: return null
            return parseBundleMetadata(read.map.optObject(KEY_BUNDLE_META))
        }
    }

    fun saveBundleMetadata(meta: BundleMetadata) {
        synchronized(CONFIG_LOCK) {
            val map = when (val read = readConfigJson()) {
                is ConfigReadResult.Valid -> read.map
                ConfigReadResult.Missing -> linkedMapOf()
                ConfigReadResult.Corrupt -> return
            }
            map[KEY_BUNDLE_META] = serializeBundleMetadata(meta)
            writeConfigJson(map)
        }
    }

    fun getPreviousBundleMetadata(): BundleMetadata? {
        synchronized(CONFIG_LOCK) {
            val read = readConfigJson() as? ConfigReadResult.Valid ?: return null
            return parseBundleMetadata(read.map.optObject(KEY_PREV_BUNDLE_META))
        }
    }

    fun savePreviousBundleMetadata(meta: BundleMetadata?) {
        synchronized(CONFIG_LOCK) {
            val map = when (val read = readConfigJson()) {
                is ConfigReadResult.Valid -> read.map
                ConfigReadResult.Missing -> linkedMapOf()
                ConfigReadResult.Corrupt -> return
            }
            if (meta == null) {
                map.remove(KEY_PREV_BUNDLE_META)
            } else {
                map[KEY_PREV_BUNDLE_META] = serializeBundleMetadata(meta)
            }
            writeConfigJson(map)
        }
    }

    private fun resolveOrGeneratePin(): String {
        val fromPrefs = prefs.getString(KEY_ADMIN_PIN, "") ?: ""
        val pin = if (isValidPin(fromPrefs)) {
            fromPrefs
        } else {
            String.format(Locale.US, "%06d", random.nextInt(1_000_000))
        }
        if (fromPrefs != pin) {
            prefs.putString(KEY_ADMIN_PIN, pin)
        }
        return pin
    }

    private fun parseBundleMetadata(j: Map<String, Any?>?): BundleMetadata? {
        if (j == null) return null
        val type = j.optString("bundleType", "")
        val name = j.optString("fileName", "")
        val sha = j.optString("sha256", "")
        val ts = j.optLong("installedAtEpochMs", 0L)
        if (type.isBlank() || name.isBlank()) return null
        return BundleMetadata(
            bundleType = type,
            fileName = name,
            sha256 = sha,
            installedAtEpochMs = ts,
            appVersion = j.optString("appVersion", ""),
            fullVersion = j.optString("fullVersion", ""),
            minFullVersion = j.optString("minFullVersion", ""),
        )
    }

    private fun serializeBundleMetadata(meta: BundleMetadata): Map<String, Any?> {
        return linkedMapOf(
            "bundleType" to meta.bundleType,
            "fileName" to meta.fileName,
            "sha256" to meta.sha256,
            "installedAtEpochMs" to meta.installedAtEpochMs,
            "appVersion" to meta.appVersion,
            "fullVersion" to meta.fullVersion,
            "minFullVersion" to meta.minFullVersion,
        )
    }

    fun getGameRegion(): GameRegion = GameRegion.fromId(prefs.getString(KEY_GAME_REGION, null))

    fun setGameRegion(region: GameRegion) {
        prefs.putString(KEY_GAME_REGION, region.id)
    }

    fun getThemeMode(): Int = prefs.getInt(KEY_THEME_MODE, -1)

    fun setThemeMode(mode: Int) {
        prefs.putInt(KEY_THEME_MODE, mode)
    }

    fun getLastUpdateCheckEpochMs(): Long = prefs.getLong(KEY_LAST_UPDATE_CHECK_MS, 0L)

    fun setLastUpdateCheckEpochMs(epochMs: Long) {
        prefs.putLong(KEY_LAST_UPDATE_CHECK_MS, epochMs)
    }

    fun getIncludePreReleases(): Boolean = prefs.getBoolean(KEY_INCLUDE_PRE_RELEASES, false)

    fun setIncludePreReleases(enabled: Boolean) {
        prefs.putBoolean(KEY_INCLUDE_PRE_RELEASES, enabled)
    }

    fun getUseLocalCdn(): Boolean = prefs.getBoolean(KEY_USE_LOCAL_CDN, true)

    fun setUseLocalCdn(enabled: Boolean) {
        prefs.putBoolean(KEY_USE_LOCAL_CDN, enabled)
    }

    private fun isValidPin(pin: String): Boolean =
        pin.length == 6 && pin.all { it in '0'..'9' }

    private fun readConfigJson(): ConfigReadResult {
        if (!configFile.isFile) return ConfigReadResult.Missing
        return try {
            val parsed = SimpleJson.parseObject(configFile.readText(Charsets.UTF_8))
            ConfigReadResult.Valid(parsed.toMutableMap())
        } catch (_: Exception) {
            ConfigReadResult.Corrupt
        }
    }

    private fun writeConfigJson(obj: Map<String, Any?>) {
        val parent = configFile.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val tmp = File.createTempFile(".${configFile.name}.", ".tmp", parent)
        try {
            tmp.writeText(encodeJsonObject(obj, indent = 0), Charsets.UTF_8)
            FileOps.replaceFileAtomically(tmp, configFile)
        } catch (t: Throwable) {
            runCatching { tmp.delete() }
            throw t
        }
    }

    private fun encodeJsonObject(map: Map<String, Any?>, indent: Int): String {
        if (map.isEmpty()) return "{}"
        val pad = " ".repeat(indent + 2)
        val closePad = " ".repeat(indent)
        val sb = StringBuilder("{\n")
        val entries = map.entries.toList()
        entries.forEachIndexed { idx, (key, value) ->
            sb.append(pad).append(encodeJsonString(key)).append(": ").append(encodeJsonValue(value, indent + 2))
            if (idx < entries.lastIndex) sb.append(',')
            sb.append('\n')
        }
        sb.append(closePad).append('}')
        return sb.toString()
    }

    private fun encodeJsonValue(value: Any?, indent: Int): String = when (value) {
        null -> "null"
        is Boolean, is Number -> value.toString()
        is Map<*, *> -> {
            @Suppress("UNCHECKED_CAST")
            encodeJsonObject(value as Map<String, Any?>, indent)
        }
        is Iterable<*> -> {
            value.joinToString(prefix = "[", postfix = "]") { encodeJsonValue(it, indent) }
        }
        else -> encodeJsonString(value.toString())
    }

    private fun encodeJsonString(raw: String): String {
        val sb = StringBuilder(raw.length + 2)
        sb.append('"')
        for (ch in raw) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (ch < ' ') {
                    sb.append(String.format(Locale.US, "\\u%04x", ch.code))
                } else {
                    sb.append(ch)
                }
            }
        }
        sb.append('"')
        return sb.toString()
    }

    companion object {
        private val CONFIG_LOCK = Any()
        private const val PREFS_NAME = "local_launcher_prefs"
        private const val CONFIG_FILE_NAME = "launcher_config.json"
        private const val KEY_ADMIN_PIN = "admin_pin"
        private const val KEY_BUNDLE_META = "bundle_meta"
        private const val KEY_PREV_BUNDLE_META = "prev_bundle_meta"
        private const val KEY_GAME_REGION = "game_region"
        private const val KEY_THEME_MODE = "theme_mode"
        private const val KEY_LAST_UPDATE_CHECK_MS = "last_update_check_epoch_ms"
        private const val KEY_INCLUDE_PRE_RELEASES = "include_pre_releases"
        private const val KEY_USE_LOCAL_CDN = "use_local_cdn"
    }
}
