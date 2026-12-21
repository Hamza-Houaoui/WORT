package com.metrowin.launcher.ecosystem

import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import com.metrowin.launcher.data.SettingsStore
import com.metrowin.launcher.kdeconnect.KdeConnectManager
import com.metrowin.launcher.kdeconnect.KdeConnectPrefs
import com.metrowin.launcher.kdeconnect.isTailscaleIp
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/**
 * Signed ContentProvider sharing Ecosystem config (shared passphrase, Telegram Backup settings,
 * active theme, and LAN/Tailscale peers) with verified satellite apps:
 * - win gallery (com.wingallery.app)
 * - music p&p (app.podium)
 * - BFE file manager (com.the412banner.bfe)
 */
class EcosystemProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val ctx = context ?: throw SecurityException("Missing context")
        verifyCaller(ctx)

        return when (method) {
            "get_config" -> {
                val eco = EcosystemPrefs.read(ctx)
                val kdePrefs = KdeConnectPrefs.read(ctx)
                val launcherSettings = SettingsStore.of(ctx).load()
                val kdeState = KdeConnectManager.state.value

                val peersArr = JSONArray().apply {
                    val knownIps = HashSet<String>()
                    kdeState.devices.filter { it.paired }.forEach { peer ->
                        val activeIp = peer.ipAddress.trim()
                        val isTs = isTailscaleIp(activeIp)
                        val lan = peer.lanIp.ifBlank { if (!isTs) activeIp else "" }.ifBlank { kdePrefs.peerLanIps[peer.deviceId].orEmpty() }
                        val ts = peer.tailscaleIp.ifBlank { if (isTs) activeIp else "" }.ifBlank { kdePrefs.peerTailscaleIps[peer.deviceId].orEmpty() }
                        if (activeIp.isNotEmpty()) knownIps += activeIp
                        if (lan.isNotEmpty()) knownIps += lan
                        if (ts.isNotEmpty()) knownIps += ts
                        put(
                            JSONObject()
                                .put("deviceId", peer.deviceId)
                                .put("name", peer.name)
                                .put("deviceType", peer.deviceType)
                                .put("lanIp", lan)
                                .put("tailscaleIp", ts)
                                .put("online", peer.online),
                        )
                    }
                    kdePrefs.manualIps.forEach { rawIp ->
                        val ip = rawIp.trim()
                        if (ip.isNotEmpty() && ip !in knownIps) {
                            val isTs = isTailscaleIp(ip)
                            val online = kdeState.devices.any { it.online && (it.ipAddress == ip || it.lanIp == ip || it.tailscaleIp == ip) }
                            put(
                                JSONObject()
                                    .put("deviceId", "manual:$ip")
                                    .put("name", ip)
                                    .put("deviceType", "manual")
                                    .put("lanIp", if (!isTs) ip else "")
                                    .put("tailscaleIp", if (isTs) ip else "")
                                    .put("online", online),
                            )
                        }
                    }
                }

                val json = JSONObject()
                    .put("deviceId", kdePrefs.deviceId)
                    .put("deviceName", kdePrefs.deviceName)
                    .put("accentIndex", launcherSettings.accentIndex)
                    .put("themeMode", launcherSettings.themeMode.name.lowercase())
                    .put("themeStyle", launcherSettings.themeStyle.name.lowercase())
                    .put("passphrase", eco.passphrase)
                    .put("telegramBotToken", eco.telegramBotToken)
                    .put("telegramBackupChatId", eco.telegramBackupChatId)
                    .put("syncthingFallback", eco.syncthingFallback)
                    .put("kdeRunning", KdeConnectManager.isRunning())
                    .put("bfeConfig", runCatching { JSONObject(eco.bfeConfigJson) }.getOrNull() ?: JSONObject())
                    .put("galleryManifest", runCatching { JSONObject(eco.galleryManifestJson) }.getOrNull() ?: JSONObject())
                    .put("peers", peersArr)
                    .toString()

                Bundle().apply { putString("json", json) }
            }

            "report_status" -> {
                val appId = arg?.trim().orEmpty().ifEmpty { callingPackage.orEmpty() }
                if (appId.isNotEmpty() && extras != null) {
                    val port = extras.getInt("httpPort", 0)
                    val statusText = extras.getString("status", "")
                    val manifest = extras.getString("manifestJson", "")
                    var galleryManifestChanged = false
                    EcosystemPrefs.update(ctx) { cur ->
                        val updatedStatuses = cur.appStatuses + (appId to EcosystemAppStatus(
                            appId = appId,
                            httpPort = port,
                            status = statusText,
                            lastSyncMs = System.currentTimeMillis(),
                        ))
                        when (appId) {
                            "com.wingallery.app" -> {
                                val merged = if (manifest.isNotBlank()) {
                                    EcosystemBackup.mergeGalleryManifestJson(cur.galleryManifestJson, runCatching { JSONObject(manifest) }.getOrNull())
                                } else cur.galleryManifestJson
                                if (merged != cur.galleryManifestJson) galleryManifestChanged = true
                                cur.copy(
                                    galleryManifestJson = merged,
                                    appStatuses = updatedStatuses,
                                )
                            }
                            "app.podium" -> cur.copy(
                                musicLibraryJson = manifest.ifBlank { cur.musicLibraryJson },
                                appStatuses = updatedStatuses,
                            )
                            "com.the412banner.bfe" -> cur.copy(
                                bfeConfigJson = manifest.ifBlank { cur.bfeConfigJson },
                                appStatuses = updatedStatuses,
                            )
                            else -> cur.copy(appStatuses = updatedStatuses)
                        }
                    }
                    if (galleryManifestChanged) {
                        KdeConnectManager.broadcastEcosystemSyncAsync(ctx)
                    }
                    if (appId == "com.the412banner.bfe" && manifest.isNotBlank()) {
                        com.metrowin.launcher.notifications.ServiceConnectionMonitor.onBfeManifest(ctx, manifest)
                        runCatching {
                            val obj = JSONObject(manifest)
                            val arr = obj.optJSONArray("tailscalePeers")
                            if (arr != null && arr.length() > 0) {
                                val ips = buildList {
                                    for (i in 0 until arr.length()) {
                                        val ip = arr.optJSONObject(i)?.optString("ip").orEmpty().trim()
                                        if (ip.isNotEmpty()) add(ip)
                                    }
                                }
                                if (ips.isNotEmpty()) KdeConnectManager.onTailscalePeersReported(ctx, ips)
                            }
                        }
                    }
                }
                Bundle().apply { putBoolean("ok", true) }
            }

            "wake_peer" -> {
                val targetDeviceId = arg?.trim()?.takeIf { it.isNotEmpty() }
                val targetService = extras?.getString("target")?.ifBlank { "all" } ?: "all"
                val sent = KdeConnectManager.sendEcosystemWake(targetDeviceId, targetService)
                Bundle().apply { putBoolean("ok", sent) }
            }

            else -> Bundle()
        }
    }

    private fun verifyCaller(ctx: android.content.Context) {
        val pkg = callingPackage ?: throw SecurityException("Unknown caller package")
        if (pkg == ctx.packageName) return
        val pm = ctx.packageManager
        val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val info = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES)
            info.signingInfo?.apkContentsSigners.orEmpty()
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES).signatures.orEmpty()
        }
        val shaSet = signatures.map { sig ->
            MessageDigest.getInstance("SHA-256").digest(sig.toByteArray()).joinToString("") { "%02x".format(it) }
        }
        if (shaSet.none { it in ALLOWED_CERT_SHA256 }) {
            throw SecurityException("Caller $pkg not authorized for MetroWin Ecosystem")
        }
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    companion object {
        private val ALLOWED_CERT_SHA256 = setOf(
            // win launcher, win gallery, music p&p
            "e1a930e0de4386326d165bda0610409315bda4dcb25b32ab1d3559c6db9fa4b6",
            // BFE file manager (bfe-test.jks)
            "4693b885e7b260043fc35d0565794525302af5734b511a08011888ac772108fe",
        )
    }
}
