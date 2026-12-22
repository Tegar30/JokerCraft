package dev.localbridge.launcher.data

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom
import java.util.Locale

data class BundleMetadata(
    val bundleType: String,
    val fileName: String,
    val sha256: String,
    val installedAtEpochMs: Long,
)

class LauncherPrefs(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val configFile = File(appContext.filesDir, CONFIG_FILE_NAME)
    private val random = SecureRandom()

    fun getOrCreateAdminPin(): String {
        val fileJson = readConfigJson()
        val fromFile = fileJson.optString(KEY_ADMIN_PIN, "")
        if (isValidPin(fromFile)) {
            if (prefs.getString(KEY_ADMIN_PIN, null) != fromFile) {
                prefs.edit().putString(KEY_ADMIN_PIN, fromFile).apply()
            }
            return fromFile
        }
        val fromPrefs = prefs.getString(KEY_ADMIN_PIN, "") ?: ""
        val pin = if (isValidPin(fromPrefs)) {
            fromPrefs
        } else {
            String.format(Locale.US, "%06d", random.nextInt(1_000_000))
        }
        prefs.edit().putString(KEY_ADMIN_PIN, pin).apply()
        fileJson.put(KEY_ADMIN_PIN, pin)
        writeConfigJson(fileJson)
        return pin
    }

    fun getBundleMetadata(): BundleMetadata? {
        val j = readConfigJson().optJSONObject(KEY_BUNDLE_META) ?: return null
        val type = j.optString("bundleType", "")
        val name = j.optString("fileName", "")
        val sha = j.optString("sha256", "")
        val ts = j.optLong("installedAtEpochMs", 0L)
        if (type.isBlank() || name.isBlank()) return null
        return BundleMetadata(type, name, sha, ts)
    }

    fun saveBundleMetadata(meta: BundleMetadata) {
        val j = readConfigJson()
        j.put(
            KEY_BUNDLE_META,
            JSONObject()
                .put("bundleType", meta.bundleType)
                .put("fileName", meta.fileName)
                .put("sha256", meta.sha256)
                .put("installedAtEpochMs", meta.installedAtEpochMs),
        )
        writeConfigJson(j)
    }

    fun getCustomManifestUrl(): String = prefs.getString(KEY_MANIFEST_URL, "") ?: ""

    fun setCustomManifestUrl(rawUrl: String): Boolean {
        val trimmed = rawUrl.trim()
        if (trimmed.isNotEmpty() && !trimmed.startsWith("https://", ignoreCase = true)) {
            return false
        }
        prefs.edit().putString(KEY_MANIFEST_URL, trimmed).apply()
        return true
    }

    fun getEd25519PublicKey(): String = prefs.getString(KEY_ED25519_PUB, "") ?: ""

    fun setEd25519PublicKey(key: String) {
        prefs.edit().putString(KEY_ED25519_PUB, key.trim()).apply()
    }

    private fun isValidPin(pin: String): Boolean =
        pin.length == 6 && pin.all { it in '0'..'9' }

    private fun readConfigJson(): JSONObject {
        if (!configFile.isFile) return JSONObject()
        return try {
            JSONObject(configFile.readText(Charsets.UTF_8))
        } catch (_: Exception) {
            JSONObject()
        }
    }

    private fun writeConfigJson(obj: JSONObject) {
        val tmp = File(configFile.parentFile, ".${configFile.name}.tmp")
        tmp.writeText(obj.toString(2), Charsets.UTF_8)
        if (!tmp.renameTo(configFile)) {
            tmp.copyTo(configFile, overwrite = true)
            tmp.delete()
        }
    }

    companion object {
        private const val PREFS_NAME = "local_launcher_prefs"
        private const val CONFIG_FILE_NAME = "launcher_config.json"
        private const val KEY_ADMIN_PIN = "admin_pin"
        private const val KEY_BUNDLE_META = "bundle_meta"
        private const val KEY_MANIFEST_URL = "custom_manifest_url"
        private const val KEY_ED25519_PUB = "ed25519_public_key"
    }
}
