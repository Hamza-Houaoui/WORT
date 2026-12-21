package com.metrowin.launcher.kdeconnect

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets

/**
 * KDE Connect Protocol v7 packet definitions, parsers, and UI state models.
 */
object KdePacket {
    const val PROTOCOL_VERSION = 7
    const val DEFAULT_PORT = 1716

    const val TYPE_IDENTITY = "kdeconnect.identity"
    const val TYPE_PAIR = "kdeconnect.pair"
    const val TYPE_PING = "kdeconnect.ping"
    const val TYPE_BATTERY = "kdeconnect.battery"
    const val TYPE_BATTERY_REQUEST = "kdeconnect.battery.request"
    const val TYPE_CLIPBOARD = "kdeconnect.clipboard"
    const val TYPE_CLIPBOARD_CONNECT = "kdeconnect.clipboard.connect"
    const val TYPE_FINDMYPHONE_REQUEST = "kdeconnect.findmyphone.request"
    const val TYPE_MOUSEPAD_REQUEST = "kdeconnect.mousepad.request"
    const val TYPE_MPRIS = "kdeconnect.mpris"
    const val TYPE_MPRIS_REQUEST = "kdeconnect.mpris.request"
    const val TYPE_RUNCOMMAND = "kdeconnect.runcommand"
    const val TYPE_RUNCOMMAND_REQUEST = "kdeconnect.runcommand.request"
    const val TYPE_NOTIFICATION = "kdeconnect.notification"
    const val TYPE_NOTIFICATION_REQUEST = "kdeconnect.notification.request"
    const val TYPE_NOTIFICATION_REPLY = "kdeconnect.notification.reply"
    const val TYPE_SHARE_REQUEST = "kdeconnect.share.request"
    const val TYPE_ECOSYSTEM_SYNC = "kdeconnect.ecosystem.sync"
    const val TYPE_ECOSYSTEM_WAKE = "kdeconnect.ecosystem.wake"

    // Standard KDE Connect touchpad/keyboard specialKey codes.
    const val KEY_BACKSPACE = 1
    const val KEY_TAB = 2
    const val KEY_LEFT = 4
    const val KEY_UP = 5
    const val KEY_RIGHT = 6
    const val KEY_DOWN = 7
    const val KEY_PAGE_UP = 8
    const val KEY_PAGE_DOWN = 9
    const val KEY_HOME = 10
    const val KEY_END = 11
    const val KEY_ENTER = 12
    const val KEY_DELETE = 13
    const val KEY_ESCAPE = 14

    val INCOMING_CAPABILITIES = listOf(
        TYPE_PING,
        TYPE_BATTERY,
        TYPE_BATTERY_REQUEST,
        TYPE_CLIPBOARD,
        TYPE_CLIPBOARD_CONNECT,
        TYPE_FINDMYPHONE_REQUEST,
        TYPE_MPRIS,
        TYPE_RUNCOMMAND,
        TYPE_NOTIFICATION,
        TYPE_NOTIFICATION_REQUEST,
        TYPE_MOUSEPAD_REQUEST,
        TYPE_MPRIS_REQUEST,
        TYPE_SHARE_REQUEST,
        TYPE_ECOSYSTEM_SYNC,
        TYPE_ECOSYSTEM_WAKE,
    )

    val OUTGOING_CAPABILITIES = listOf(
        TYPE_PING,
        TYPE_BATTERY,
        TYPE_BATTERY_REQUEST,
        TYPE_CLIPBOARD,
        TYPE_CLIPBOARD_CONNECT,
        TYPE_FINDMYPHONE_REQUEST,
        TYPE_MOUSEPAD_REQUEST,
        TYPE_MPRIS_REQUEST,
        TYPE_RUNCOMMAND_REQUEST,
        TYPE_NOTIFICATION,
        TYPE_NOTIFICATION_REPLY,
        TYPE_SHARE_REQUEST,
        TYPE_ECOSYSTEM_SYNC,
        TYPE_ECOSYSTEM_WAKE,
    )

    fun packet(type: String, body: JSONObject = JSONObject()): JSONObject = JSONObject().apply {
        put("id", System.currentTimeMillis())
        put("type", type)
        put("body", body)
    }

    fun identityPacket(deviceId: String, deviceName: String, deviceType: String, tcpPort: Int = DEFAULT_PORT): JSONObject =
        packet(
            TYPE_IDENTITY,
            JSONObject().apply {
                put("deviceId", deviceId)
                put("deviceName", deviceName)
                put("protocolVersion", PROTOCOL_VERSION)
                put("deviceType", deviceType)
                put("tcpPort", tcpPort)
                put("incomingCapabilities", JSONArray(INCOMING_CAPABILITIES))
                put("outgoingCapabilities", JSONArray(OUTGOING_CAPABILITIES))
            },
        )

    fun pairPacket(pair: Boolean, timestamp: Long = System.currentTimeMillis() / 1000L): JSONObject =
        packet(
            TYPE_PAIR,
            JSONObject().apply {
                put("pair", pair)
                if (pair) put("timestamp", timestamp)
            },
        )

    fun ecosystemSyncPacket(encryptedBase64: String): JSONObject =
        packet(TYPE_ECOSYSTEM_SYNC, JSONObject().put("payload", encryptedBase64))

    fun ecosystemWakePacket(target: String = "all"): JSONObject =
        packet(TYPE_ECOSYSTEM_WAKE, JSONObject().put("target", target))

    fun shareFilePacket(
        filename: String,
        size: Long,
        port: Int,
        numberOfFiles: Int = 1,
        totalPayloadSize: Long = size,
    ): JSONObject = packet(
        TYPE_SHARE_REQUEST,
        JSONObject().apply {
            put("filename", filename)
            put("numberOfFiles", numberOfFiles)
            put("totalPayloadSize", totalPayloadSize)
        },
    ).apply {
        put("payloadSize", size)
        put("payloadTransferInfo", JSONObject().put("port", port))
    }

    fun shareTextPacket(text: String): JSONObject =
        packet(TYPE_SHARE_REQUEST, JSONObject().put("text", text))

    fun shareUrlPacket(url: String): JSONObject =
        packet(TYPE_SHARE_REQUEST, JSONObject().put("url", url))

    fun pingPacket(message: String? = null): JSONObject =
        packet(TYPE_PING, JSONObject().apply { if (!message.isNullOrBlank()) put("message", message) })

    fun batteryPacket(percent: Int, isCharging: Boolean, lowThreshold: Boolean): JSONObject =
        packet(
            TYPE_BATTERY,
            JSONObject().apply {
                put("currentCharge", percent.coerceIn(0, 100))
                put("isCharging", isCharging)
                put("thresholdEvent", if (lowThreshold) 1 else 0)
            },
        )

    fun batteryRequestPacket(): JSONObject =
        packet(TYPE_BATTERY_REQUEST, JSONObject().put("request", true))

    fun clipboardPacket(content: String): JSONObject =
        packet(TYPE_CLIPBOARD, JSONObject().put("content", content))

    fun clipboardConnectPacket(content: String, timestampMs: Long = System.currentTimeMillis()): JSONObject =
        packet(
            TYPE_CLIPBOARD_CONNECT,
            JSONObject().apply {
                put("content", content)
                put("timestamp", timestampMs)
            },
        )

    fun findMyPhoneRequestPacket(): JSONObject =
        packet(TYPE_FINDMYPHONE_REQUEST, JSONObject())

    fun mousepadMovePacket(dx: Float, dy: Float): JSONObject =
        packet(
            TYPE_MOUSEPAD_REQUEST,
            JSONObject().apply {
                put("dx", dx.toDouble())
                put("dy", dy.toDouble())
            },
        )

    fun mousepadClickPacket(kind: String): JSONObject =
        packet(TYPE_MOUSEPAD_REQUEST, JSONObject().put(kind, true))

    fun mousepadScrollPacket(dx: Float = 0f, dy: Float): JSONObject =
        packet(
            TYPE_MOUSEPAD_REQUEST,
            JSONObject().apply {
                put("scroll", true)
                put("dx", dx.toDouble())
                put("dy", dy.toDouble())
            },
        )

    fun mousepadKeyPacket(text: String): JSONObject =
        packet(TYPE_MOUSEPAD_REQUEST, JSONObject().put("key", text))

    fun mousepadPastePacket(): JSONObject =
        packet(
            TYPE_MOUSEPAD_REQUEST,
            JSONObject().apply {
                put("key", "v")
                put("ctrl", true)
            },
        )

    fun isDesktopDeviceType(deviceType: String): Boolean =
        deviceType.trim().lowercase() in setOf("desktop", "laptop")

    fun mousepadSpecialKeyPacket(specialKey: Int): JSONObject =
        packet(TYPE_MOUSEPAD_REQUEST, JSONObject().put("specialKey", specialKey))

    fun mprisRequestPlayers(): JSONObject =
        packet(TYPE_MPRIS_REQUEST, JSONObject().put("requestPlayerList", true))

    fun mprisRequestStatus(player: String): JSONObject =
        packet(
            TYPE_MPRIS_REQUEST,
            JSONObject().apply {
                put("player", player)
                put("requestNowPlaying", true)
                put("requestVolume", true)
            },
        )

    fun mprisAction(player: String, action: String): JSONObject =
        packet(
            TYPE_MPRIS_REQUEST,
            JSONObject().apply {
                put("player", player)
                put("action", action)
            },
        )

    fun mprisSetVolume(player: String, volume: Int): JSONObject =
        packet(
            TYPE_MPRIS_REQUEST,
            JSONObject().apply {
                put("player", player)
                put("setVolume", volume.coerceIn(0, 100))
            },
        )

    fun runCommandListRequest(): JSONObject =
        packet(TYPE_RUNCOMMAND_REQUEST, JSONObject().put("requestCommandList", true))

    fun runCommandExecute(key: String): JSONObject =
        packet(TYPE_RUNCOMMAND_REQUEST, JSONObject().put("key", key))

    fun notificationPostPacket(
        id: String,
        appName: String,
        title: String,
        text: String,
        isClearable: Boolean,
        timeMs: Long,
        silent: Boolean = false,
    ): JSONObject = packet(
        TYPE_NOTIFICATION,
        JSONObject().apply {
            put("id", id)
            put("appName", appName)
            put("title", title)
            put("text", text)
            put("ticker", if (title.isNotBlank() && text.isNotBlank()) "$title: $text" else title.ifBlank { text })
            put("isClearable", isClearable)
            put("time", timeMs.toString())
            if (silent) put("silent", true)
        },
    )

    fun notificationCancelPacket(id: String): JSONObject =
        packet(
            TYPE_NOTIFICATION,
            JSONObject().apply {
                put("id", id)
                put("isCancel", true)
            },
        )

    data class Identity(
        val deviceId: String,
        val deviceName: String,
        val deviceType: String,
        val protocolVersion: Int,
        val tcpPort: Int,
    )

    fun parseIdentity(json: JSONObject): Identity? {
        if (json.optString("type") != TYPE_IDENTITY) return null
        val body = json.optJSONObject("body") ?: return null
        val id = body.optString("deviceId").trim()
        if (id.isEmpty()) return null
        val name = body.optString("deviceName").trim().ifEmpty { id.take(8) }
        val type = body.optString("deviceType").trim().ifEmpty { "desktop" }
        val proto = body.optInt("protocolVersion", PROTOCOL_VERSION)
        val port = body.optInt("tcpPort", DEFAULT_PORT).let { if (it in 1..65535) it else DEFAULT_PORT }
        return Identity(id, name, type, proto, port)
    }

    /**
     * Parses `kdeconnect.runcommand`'s `commandList`, supporting both the official stringified JSON
     * and a direct JSONObject (used by some GSConnect versions).
     */
    fun parseCommandList(body: JSONObject): List<RunCommandItem> {
        val raw = body.opt("commandList") ?: return emptyList()
        val obj = when (raw) {
            is JSONObject -> raw
            is String -> if (raw.isBlank()) null else runCatching { JSONObject(raw) }.getOrNull()
            else -> null
        } ?: return emptyList()
        return buildList {
            val keys = obj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val item = obj.optJSONObject(key) ?: continue
                val name = item.optString("name").trim().ifEmpty { key }
                val cmd = item.optString("command").trim()
                add(RunCommandItem(key = key, name = name, command = cmd))
            }
        }.sortedBy { it.name.lowercase() }
    }

    /**
     * Reads one newline-terminated UTF-8 packet directly from [input] without buffering ahead,
     * which is essential before upgrading a cleartext TCP socket to TLS so TLS ClientHello bytes
     * are never swallowed by a buffered reader.
     */
    fun readLineRaw(input: InputStream, maxBytes: Int = 65_536): String? {
        val buf = ByteArrayOutputStream(256)
        while (buf.size() < maxBytes) {
            val b = input.read()
            if (b == -1) return if (buf.size() == 0) null else buf.toString(StandardCharsets.UTF_8.name())
            if (b == '\n'.code) break
            if (b != '\r'.code) buf.write(b)
        }
        return buf.toString(StandardCharsets.UTF_8.name())
    }
}

data class KdePeerDevice(
    val deviceId: String,
    val name: String,
    val deviceType: String = "desktop",
    val ipAddress: String = "",
    val lanIp: String = "",
    val tailscaleIp: String = "",
    val tcpPort: Int = KdePacket.DEFAULT_PORT,
    val online: Boolean = false,
    val paired: Boolean = false,
    val outgoingPairPending: Boolean = false,
    val incomingPairPending: Boolean = false,
    val verificationCode: String = "",
    val batteryPercent: Int? = null,
    val batteryCharging: Boolean = false,
    val players: List<String> = emptyList(),
    val activePlayer: String = "",
    val mprisTitle: String = "",
    val mprisArtist: String = "",
    val mprisAlbum: String = "",
    val mprisPlaying: Boolean = false,
    val mprisVolume: Int = 50,
    val commands: List<RunCommandItem> = emptyList(),
    val lastPingMessage: String? = null,
)

data class RunCommandItem(
    val key: String,
    val name: String,
    val command: String,
)

data class KdeConnectUiState(
    val running: Boolean = false,
    val deviceId: String = "",
    val deviceName: String = "",
    val localIps: List<String> = emptyList(),
    val devices: List<KdePeerDevice> = emptyList(),
    val manualIps: List<String> = emptyList(),
    val ringing: Boolean = false,
    val ringingFrom: String = "",
    val notifSync: Boolean = true,
    val clipboardSync: Boolean = true,
    val autoStart: Boolean = true,
    val silenced: Boolean = false,
    val remoteInputNeedsAccessibility: Boolean = false,
    val statusError: String? = null,
) {
    val connectedCount: Int get() = devices.count { it.online && it.paired }
    val onlineCount: Int get() = devices.count { it.online }
}
