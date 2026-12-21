package com.metrowin.launcher.ecosystem

import android.content.Context
import android.content.SharedPreferences
import com.metrowin.launcher.data.SecureStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

data class EcosystemAppStatus(
    val appId: String,
    val httpPort: Int = 0,
    val status: String = "",
    val lastSyncMs: Long = 0L,
)

data class EcosystemConfig(
    val passphrase: String = "",
    val telegramBotToken: String = "",
    val telegramBackupChatId: String = "",
    val dailyBackupEnabled: Boolean = false,
    val wifiOnlyBackup: Boolean = true,
    val lastBackupMs: Long = 0L,
    val syncthingFallback: Boolean = false,
    val preferEcosystemApps: Boolean = true,
    val galleryManifestJson: String = "{}",
    val musicLibraryJson: String = "{}",
    val bfeConfigJson: String = "{}",
    val appStatuses: Map<String, EcosystemAppStatus> = emptyMap(),
)

/**
 * Dedicated preferences store for the MetroWin Ecosystem Hub.
 * Kept separate from LauncherSettings to stay under the JVM 255-parameter ceiling.
 */
object EcosystemPrefs {
    private const val PREFS_NAME = "ecosystem_prefs"
    private val lock = Any()
    private val _state = MutableStateFlow(EcosystemConfig())

    @Volatile
    private var loaded = false

    fun state(context: Context): StateFlow<EcosystemConfig> {
        if (!loaded) {
            synchronized(lock) {
                if (!loaded) {
                    _state.value = read(context)
                    loaded = true
                }
            }
        }
        return _state.asStateFlow()
    }

    private const val KEY_PASSPHRASE = "passphrase"
    private const val KEY_TG_BOT_TOKEN = "tg_bot_token"
    private const val KEY_PASSPHRASE_ENC = "passphrase_enc"
    private const val KEY_TG_BOT_TOKEN_ENC = "tg_bot_token_enc"

    private fun readSecret(sp: SharedPreferences, encKey: String, legacyKey: String): String {
        val enc = sp.getString(encKey, null)
        if (!enc.isNullOrEmpty()) return SecureStore.decrypt(enc).orEmpty()
        val legacy = sp.getString(legacyKey, null).orEmpty()
        if (legacy.isNotEmpty()) {
            if (SecureStore.putSecure(sp, encKey, legacy)) sp.edit().remove(legacyKey).apply()
            return legacy
        }
        return ""
    }

    private fun writeSecret(sp: SharedPreferences, encKey: String, legacyKey: String, value: String): Boolean {
        if (value.isEmpty()) {
            sp.edit().remove(legacyKey).remove(encKey).apply()
            return true
        }
        val ok = SecureStore.putSecure(sp, encKey, value)
        if (ok) sp.edit().remove(legacyKey).apply()
        return ok
    }

    fun read(context: Context): EcosystemConfig = synchronized(lock) {
        val p = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val passphrase = readSecret(p, KEY_PASSPHRASE_ENC, KEY_PASSPHRASE)
        val telegramBotToken = readSecret(p, KEY_TG_BOT_TOKEN_ENC, KEY_TG_BOT_TOKEN)
        val statuses = runCatching {
            val raw = p.getString("app_statuses", null) ?: return@runCatching emptyMap<String, EcosystemAppStatus>()
            val obj = JSONObject(raw)
            buildMap {
                obj.keys().forEach { k ->
                    val o = obj.optJSONObject(k) ?: return@forEach
                    put(
                        k,
                        EcosystemAppStatus(
                            appId = k,
                            httpPort = o.optInt("httpPort", 0),
                            status = o.optString("status", ""),
                            lastSyncMs = o.optLong("lastSyncMs", 0L),
                        ),
                    )
                }
            }
        }.getOrDefault(emptyMap())

        return EcosystemConfig(
            passphrase = passphrase,
            telegramBotToken = telegramBotToken,
            telegramBackupChatId = p.getString("tg_backup_chat", "").orEmpty(),
            dailyBackupEnabled = p.getBoolean("daily_backup", false),
            wifiOnlyBackup = p.getBoolean("wifi_only_backup", true),
            lastBackupMs = p.getLong("last_backup_ms", 0L),
            syncthingFallback = p.getBoolean("syncthing_fallback", false),
            preferEcosystemApps = p.getBoolean("prefer_eco_apps", true),
            galleryManifestJson = p.getString("gallery_manifest", "{}").orEmpty(),
            musicLibraryJson = p.getString("music_library", "{}").orEmpty(),
            bfeConfigJson = p.getString("bfe_config", "{}").orEmpty(),
            appStatuses = statuses,
        )
    }

    fun update(context: Context, transform: (EcosystemConfig) -> EcosystemConfig) = synchronized(lock) {
        val app = context.applicationContext
        val current = if (loaded) _state.value else read(app)
        val next = transform(current)
        val statusObj = JSONObject().apply {
            next.appStatuses.forEach { (k, v) ->
                put(
                    k,
                    JSONObject()
                        .put("httpPort", v.httpPort)
                        .put("status", v.status)
                        .put("lastSyncMs", v.lastSyncMs),
                )
            }
        }
        val sp = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val savedPass = if (next.passphrase != current.passphrase) {
            if (writeSecret(sp, KEY_PASSPHRASE_ENC, KEY_PASSPHRASE, next.passphrase)) next.passphrase else current.passphrase
        } else next.passphrase
        val savedToken = if (next.telegramBotToken != current.telegramBotToken) {
            if (writeSecret(sp, KEY_TG_BOT_TOKEN_ENC, KEY_TG_BOT_TOKEN, next.telegramBotToken)) next.telegramBotToken else current.telegramBotToken
        } else next.telegramBotToken
        sp.edit()
            .putString("tg_backup_chat", next.telegramBackupChatId)
            .putBoolean("daily_backup", next.dailyBackupEnabled)
            .putBoolean("wifi_only_backup", next.wifiOnlyBackup)
            .putLong("last_backup_ms", next.lastBackupMs)
            .putBoolean("syncthing_fallback", next.syncthingFallback)
            .putBoolean("prefer_eco_apps", next.preferEcosystemApps)
            .putString("gallery_manifest", next.galleryManifestJson)
            .putString("music_library", next.musicLibraryJson)
            .putString("bfe_config", next.bfeConfigJson)
            .putString("app_statuses", statusObj.toString())
            .apply()
        loaded = true
        _state.value = next.copy(passphrase = savedPass, telegramBotToken = savedToken)
    }
}
