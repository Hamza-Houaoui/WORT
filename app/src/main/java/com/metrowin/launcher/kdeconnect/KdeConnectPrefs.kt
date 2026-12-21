package com.metrowin.launcher.kdeconnect

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class KdePrefsState(
    val deviceId: String,
    val deviceName: String,
    val trustedIds: Set<String>,
    val peerCerts: Map<String, String>,
    val peerNames: Map<String, String>,
    val peerLanIps: Map<String, String> = emptyMap(),
    val peerTailscaleIps: Map<String, String> = emptyMap(),
    val discoveredTailscaleIps: List<String> = emptyList(),
    val manualIps: List<String>,
    val autoStart: Boolean,
    val notifSync: Boolean,
    val clipboardSync: Boolean,
    val silenced: Boolean,
    val pendingSyncPeers: Set<String>,
)

/**
 * Persistent preferences for KDE Connect stored in dedicated SharedPreferences
 * (keeps frozen LauncherSettings untouched).
 */
object KdeConnectPrefs {
    private const val PREF_NAME = "kdeconnect_prefs"
    private const val KEY_DEVICE_ID = "device_id"
    private const val KEY_DEVICE_NAME = "device_name"
    private const val KEY_TRUSTED_IDS = "trusted_ids"
    private const val KEY_PEER_CERTS = "peer_certs"
    private const val KEY_PEER_NAMES = "peer_names"
    private const val KEY_PEER_LAN_IPS = "peer_lan_ips"
    private const val KEY_PEER_TAILSCALE_IPS = "peer_tailscale_ips"
    private const val KEY_DISCOVERED_TAILSCALE_IPS = "discovered_tailscale_ips"
    private const val KEY_MANUAL_IPS = "manual_ips"
    private const val KEY_AUTO_START = "auto_start"
    private const val KEY_NOTIF_SYNC = "notif_sync"
    private const val KEY_CLIPBOARD_SYNC = "clipboard_sync"
    private const val KEY_SILENCED = "silenced"
    private const val KEY_PENDING_SYNC_PEERS = "pending_sync_peers"

    private val lock = Any()
    private var flow: MutableStateFlow<KdePrefsState>? = null

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    fun state(context: Context): StateFlow<KdePrefsState> {
        flow?.let { return it.asStateFlow() }
        synchronized(lock) {
            flow?.let { return it.asStateFlow() }
            val created = MutableStateFlow(read(context))
            flow = created
            return created.asStateFlow()
        }
    }

    fun current(context: Context): KdePrefsState = state(context).value

    fun read(context: Context): KdePrefsState = synchronized(lock) {
        val sp = prefs(context)
        var id = sp.getString(KEY_DEVICE_ID, null).orEmpty().trim()
        if (!isValidDeviceId(id)) {
            id = generateDeviceId()
            sp.edit().putString(KEY_DEVICE_ID, id).apply()
        }
        val defaultName = Build.MODEL?.takeIf { it.isNotBlank() } ?: "MetroWin"
        val name = sp.getString(KEY_DEVICE_NAME, null)?.trim()?.ifBlank { defaultName } ?: defaultName
        val trusted = sp.getStringSet(KEY_TRUSTED_IDS, emptySet()).orEmpty().toSet()
        val certs = decodeStringMap(sp.getString(KEY_PEER_CERTS, null))
        val names = decodeStringMap(sp.getString(KEY_PEER_NAMES, null))
        val lanIps = decodeStringMap(sp.getString(KEY_PEER_LAN_IPS, null))
        val tsIps = decodeStringMap(sp.getString(KEY_PEER_TAILSCALE_IPS, null))
        val discoveredTs = decodeStringList(sp.getString(KEY_DISCOVERED_TAILSCALE_IPS, null))
        val ips = decodeStringList(sp.getString(KEY_MANUAL_IPS, null))
        return KdePrefsState(
            deviceId = id,
            deviceName = name,
            trustedIds = trusted,
            peerCerts = certs,
            peerNames = names,
            peerLanIps = lanIps,
            peerTailscaleIps = tsIps,
            discoveredTailscaleIps = discoveredTs,
            manualIps = ips,
            autoStart = sp.getBoolean(KEY_AUTO_START, true),
            notifSync = sp.getBoolean(KEY_NOTIF_SYNC, true),
            clipboardSync = sp.getBoolean(KEY_CLIPBOARD_SYNC, true),
            silenced = sp.getBoolean(KEY_SILENCED, false),
            pendingSyncPeers = sp.getStringSet(KEY_PENDING_SYNC_PEERS, emptySet()).orEmpty().toSet(),
        )
    }

    fun update(context: Context, transform: (KdePrefsState) -> KdePrefsState): KdePrefsState = synchronized(lock) {
        val current = flow?.value ?: read(context)
        val next = transform(current).let {
            it.copy(
                deviceName = it.deviceName.trim().ifBlank { Build.MODEL ?: "MetroWin" },
                manualIps = it.manualIps.map { ip -> ip.trim() }.filter { ip -> ip.isNotEmpty() }.distinct(),
                discoveredTailscaleIps = it.discoveredTailscaleIps.map { ip -> ip.trim() }.filter { ip -> ip.isNotEmpty() }.distinct(),
            )
        }
        prefs(context).edit()
            .putString(KEY_DEVICE_ID, next.deviceId)
            .putString(KEY_DEVICE_NAME, next.deviceName)
            .putStringSet(KEY_TRUSTED_IDS, next.trustedIds)
            .putString(KEY_PEER_CERTS, encodeStringMap(next.peerCerts))
            .putString(KEY_PEER_NAMES, encodeStringMap(next.peerNames))
            .putString(KEY_PEER_LAN_IPS, encodeStringMap(next.peerLanIps))
            .putString(KEY_PEER_TAILSCALE_IPS, encodeStringMap(next.peerTailscaleIps))
            .putString(KEY_DISCOVERED_TAILSCALE_IPS, encodeStringList(next.discoveredTailscaleIps))
            .putString(KEY_MANUAL_IPS, encodeStringList(next.manualIps))
            .putBoolean(KEY_AUTO_START, next.autoStart)
            .putBoolean(KEY_NOTIF_SYNC, next.notifSync)
            .putBoolean(KEY_CLIPBOARD_SYNC, next.clipboardSync)
            .putBoolean(KEY_SILENCED, next.silenced)
            .putStringSet(KEY_PENDING_SYNC_PEERS, next.pendingSyncPeers)
            .apply()
        flow?.value = next
        next
    }

    internal fun generateDeviceId(): String =
        UUID.randomUUID().toString().replace("-", "")

    internal fun isValidDeviceId(id: String): Boolean =
        id.length in 16..64 && id.all { it.isLetterOrDigit() || it == '_' || it == '-' }

    private fun decodeStringMap(raw: String?): Map<String, String> {
        if (raw.isNullOrBlank()) return emptyMap()
        return runCatching {
            val obj = JSONObject(raw)
            buildMap {
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    put(k, obj.optString(k))
                }
            }
        }.getOrDefault(emptyMap())
    }

    private fun encodeStringMap(map: Map<String, String>): String =
        JSONObject().apply { map.forEach { (k, v) -> put(k, v) } }.toString()

    private fun decodeStringList(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    arr.optString(i).trim().takeIf { it.isNotEmpty() }?.let(::add)
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun encodeStringList(list: List<String>): String =
        JSONArray().apply { list.forEach(::put) }.toString()
}
