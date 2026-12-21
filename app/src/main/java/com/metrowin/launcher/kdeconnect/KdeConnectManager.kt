package com.metrowin.launcher.kdeconnect

import android.app.Notification
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.media.AudioManager
import android.os.BatteryManager
import android.service.notification.StatusBarNotification
import android.util.Log
import com.metrowin.launcher.notifications.MediaSessions
import com.metrowin.launcher.notifications.NotificationHub
import com.metrowin.launcher.ui.actioncenter.MetroToast
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLSocket

internal fun isTailscaleIp(ip: String): Boolean {
    val trimmed = ip.trim()
    if (trimmed.startsWith("fd7a:115c:a1e0:", ignoreCase = true)) return true
    if (!trimmed.startsWith("100.")) return false
    val second = trimmed.removePrefix("100.").substringBefore('.').toIntOrNull() ?: return false
    return second in 64..127
}

/**
 * Core KDE Connect Protocol v7 engine running inside the launcher process.
 * Handles UDP broadcast + manual/Tailscale discovery, TCP + TLS role-reversal handshakes,
 * pairing, touchpad/keyboard, MPRIS, run commands, clipboard sync, battery, ping/ring, and notification sync.
 */
object KdeConnectManager {
    private const val TAG = "KdeConnect"
    private const val CONNECT_TIMEOUT_MS = 5_000
    private const val HANDSHAKE_TIMEOUT_MS = 10_000
    private const val SOCKET_READ_TIMEOUT_MS = 90_000
    private const val HEARTBEAT_INTERVAL_SEC = 35L
    private const val TRUSTED_MAX_LINE_CHARS = 64 * 1024 * 1024
    private const val UNTRUSTED_MAX_LINE_CHARS = 65_536
    private const val OUTBOUND_DEBOUNCE_MS = 3_000L

    interface ServiceCallbacks {
        fun onIncomingPairRequest(deviceId: String, deviceName: String, code: String)
        fun onClearPairRequest(deviceId: String)
        fun onRingRequested(deviceName: String)
        fun onStopRingRequested()
        fun onStatusChanged(running: Boolean, connectedCount: Int)
        fun onPingReceived(deviceName: String, message: String?)
    }

    private val running = AtomicBoolean(false)
    private var appContext: Context? = null
    @Volatile private var callbacks: ServiceCallbacks? = null
    private var identityCert: KdeCerts.IdentityCert? = null

    private val _state = MutableStateFlow(KdeConnectUiState())
    val state: StateFlow<KdeConnectUiState> = _state.asStateFlow()

    private val peers = ConcurrentHashMap<String, KdePeerDevice>()
    private val links = ConcurrentHashMap<String, PeerLink>()
    private val sessionLock = Any()
    private val syncLock = Any()
    private val lastDialAt = ConcurrentHashMap<String, Long>()
    private val discoveredCerts = ConcurrentHashMap<String, String>()
    private val notificationKeyById = ConcurrentHashMap<String, String>()
    private val certMismatchNotified = ConcurrentHashMap.newKeySet<String>()

    @Volatile private var tcpPort = KdePacket.DEFAULT_PORT
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var udpSocket: DatagramSocket? = null
    @Volatile private var acceptThread: Thread? = null
    @Volatile private var udpThread: Thread? = null
    @Volatile private var lastRemoteClipboard: String? = null
    @Volatile private var lastRemoteClipTime = 0L

    private val ioExecutor = Executors.newCachedThreadPool()
    private val heartbeatExecutor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "kde-heartbeat").apply { isDaemon = true }
    }
    @Volatile private var heartbeatTask: ScheduledFuture<*>? = null

    fun isRunning(): Boolean = running.get()

    fun isServiceAttached(): Boolean = callbacks != null

    fun init(context: Context) {
        val ctx = context.applicationContext
        if (appContext == null) {
            appContext = ctx
            syncFromPrefs(ctx)
        }
    }

    fun startService(context: Context) {
        init(context)
        KdeConnectService.start(context.applicationContext)
    }

    fun stopService(context: Context) {
        KdeConnectService.stop(context.applicationContext)
    }

    fun toggleService(context: Context) {
        if (isRunning()) stopService(context) else startService(context)
    }

    internal fun attachAndStart(context: Context, serviceCallbacks: ServiceCallbacks) {
        val ctx = context.applicationContext
        appContext = ctx
        callbacks = serviceCallbacks
        if (running.getAndSet(true)) {
            refreshUiState()
            return
        }
        ioExecutor.execute {
            if (!running.get()) return@execute
            val prefs = KdeConnectPrefs.read(ctx)
            identityCert = KdeCerts.loadOrCreate(ctx.filesDir, prefs.deviceId)
            if (!running.get()) return@execute
            seedSavedPeers(prefs)
            startServers()
            if (!running.get()) return@execute
            startHeartbeat()
            refreshUiState()
            scanNow()
        }
    }

    internal fun detachCallbacks(serviceCallbacks: ServiceCallbacks) {
        if (callbacks === serviceCallbacks) callbacks = null
    }

    private fun startHeartbeat() {
        heartbeatTask?.cancel(false)
        heartbeatTask = heartbeatExecutor.scheduleWithFixedDelay(
            {
                if (!running.get()) return@scheduleWithFixedDelay
                val ctx = appContext ?: return@scheduleWithFixedDelay
                val prefs = KdeConnectPrefs.read(ctx)
                links.forEach { (id, link) ->
                    if (id in prefs.trustedIds && link.isAlive()) {
                        link.send(KdePacket.batteryRequestPacket())
                    }
                }
                val hasOfflineTrusted = prefs.trustedIds.any { id -> links[id]?.isAlive() != true }
                if (hasOfflineTrusted) {
                    scanNow()
                }
            },
            HEARTBEAT_INTERVAL_SEC,
            HEARTBEAT_INTERVAL_SEC,
            TimeUnit.SECONDS,
        )
    }

    internal fun detachAndStop() {
        running.set(false)
        heartbeatTask?.cancel(false)
        heartbeatTask = null
        runCatching { serverSocket?.close() }
        runCatching { udpSocket?.close() }
        serverSocket = null
        udpSocket = null
        links.values.toList().forEach { it.close() }
        links.clear()
        peers.replaceAll { _, d ->
            d.copy(online = false, outgoingPairPending = false, incomingPairPending = false)
        }
        callbacks?.onStopRingRequested()
        callbacks?.onStatusChanged(false, 0)
        callbacks = null
        _state.update { it.copy(running = false, ringing = false, ringingFrom = "", statusError = null) }
        refreshUiState()
    }

    private fun seedSavedPeers(prefs: KdePrefsState) {
        for (id in prefs.trustedIds) {
            val savedName = prefs.peerNames[id]?.takeIf { it.isNotBlank() } ?: id.take(8)
            peers.putIfAbsent(
                id,
                KdePeerDevice(
                    deviceId = id,
                    name = savedName,
                    paired = true,
                    online = false,
                ),
            )
        }
    }

    private fun syncFromPrefs(context: Context) {
        val prefs = KdeConnectPrefs.read(context)
        seedSavedPeers(prefs)
        _state.update {
            it.copy(
                running = running.get(),
                deviceId = prefs.deviceId,
                deviceName = prefs.deviceName,
                localIps = localIpv4Addresses(),
                manualIps = prefs.manualIps,
                notifSync = prefs.notifSync,
                clipboardSync = prefs.clipboardSync,
                autoStart = prefs.autoStart,
                silenced = prefs.silenced,
                devices = sortedDevices(prefs),
            )
        }
    }

    private fun startServers() {
        var boundServer: ServerSocket? = null
        for (port in KdePacket.DEFAULT_PORT..1764) {
            val attempt = runCatching { ServerSocket(port) }.getOrNull()
            if (attempt != null) {
                boundServer = attempt
                tcpPort = port
                break
            }
        }
        if (boundServer == null) {
            Log.e(TAG, "Could not bind KDE Connect TCP port 1716..1764")
            _state.update { it.copy(statusError = "Port 1716 busy") }
            return
        }
        if (!running.get()) {
            runCatching { boundServer.close() }
            return
        }
        serverSocket = boundServer
        _state.update { it.copy(statusError = null) }
        acceptThread = Thread({
            while (running.get()) {
                val sock = runCatching { boundServer.accept() }.getOrNull() ?: break
                ioExecutor.execute { handleInboundTcp(sock) }
            }
        }, "kde-tcp-accept").apply { isDaemon = true; start() }

        val boundUdp = runCatching {
            DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                bind(InetSocketAddress(KdePacket.DEFAULT_PORT))
            }
        }.getOrNull()
        if (!running.get()) {
            runCatching { boundUdp?.close() }
            return
        }
        udpSocket = boundUdp
        if (boundUdp != null) {
            udpThread = Thread({
                val buf = ByteArray(16_384)
                while (running.get()) {
                    val pkt = DatagramPacket(buf, buf.size)
                    val ok = runCatching { boundUdp.receive(pkt) }.isSuccess
                    if (!ok) break
                    val text = String(pkt.data, pkt.offset, pkt.length, StandardCharsets.UTF_8)
                    val addr = pkt.address?.hostAddress.orEmpty()
                    if (addr.isNotEmpty()) ioExecutor.execute { handleUdpIdentity(text, addr) }
                }
            }, "kde-udp-recv").apply { isDaemon = true; start() }
        }
    }

    fun scanNow() {
        val ctx = appContext ?: return
        if (!running.get()) {
            startService(ctx)
            return
        }
        ioExecutor.execute {
            val prefs = KdeConnectPrefs.read(ctx)
            val payload = myIdentityJson(ctx, prefs).toString().toByteArray(StandardCharsets.UTF_8)
            val myTsIp = preferredTailscaleIp()
            val probeIps = (prefs.manualIps + prefs.peerTailscaleIps.values + prefs.discoveredTailscaleIps)
                .map { it.trim() }
                .filter { it.isNotEmpty() && it != myTsIp }
                .distinct()
            val sock = runCatching {
                DatagramSocket().apply { broadcast = true }
            }.getOrNull()
            if (sock != null) {
                sock.use { s ->
                    val targets = LinkedHashSet<InetAddress>()
                    runCatching { targets.add(InetAddress.getByName("255.255.255.255")) }
                    for (bcast in interfaceBroadcastAddresses()) targets.add(bcast)
                    for (ip in probeIps) {
                        runCatching { targets.add(InetAddress.getByName(ip)) }
                    }
                    for (dest in targets) {
                        runCatching {
                            s.send(DatagramPacket(payload, payload.size, dest, KdePacket.DEFAULT_PORT))
                        }
                    }
                }
            }
            // Fallback direct TCP probe for Manual + persisted/BFE Tailscale IPs (UDP broadcast does not cross VPN).
            for (ip in probeIps) {
                if (links.values.none { it.ip == ip && it.isAlive() }) {
                    ioExecutor.execute { connectOutbound(ip, KdePacket.DEFAULT_PORT, expectedIdentity = null) }
                }
            }
            refreshUiState()
        }
    }

    /** Sends a Wake-on-Demand packet over TLS (:1716) to wake a sleeping peer's WinGallery / LocalSend. */
    fun sendEcosystemWake(deviceId: String? = null, target: String = "all"): Boolean {
        val ctx = appContext ?: return false
        val prefs = KdeConnectPrefs.read(ctx)
        val pkt = KdePacket.ecosystemWakePacket(target)
        var sent = 0
        if (!deviceId.isNullOrBlank()) {
            var link = links[deviceId]?.takeIf { it.isAlive() }
            if (link == null) {
                val candidateIps = listOfNotNull(
                    peers[deviceId]?.ipAddress?.takeIf { it.isNotBlank() },
                    prefs.peerLanIps[deviceId]?.takeIf { it.isNotBlank() },
                    prefs.peerTailscaleIps[deviceId]?.takeIf { it.isNotBlank() },
                ).distinct()
                for (ip in candidateIps) {
                    runCatching { connectOutbound(ip, KdePacket.DEFAULT_PORT, null) }
                    link = links[deviceId]?.takeIf { it.isAlive() }
                    if (link != null) break
                }
            }
            if (link != null && link.sendNow(pkt)) sent++
        } else {
            for (id in prefs.trustedIds) {
                val link = links[id]?.takeIf { it.isAlive() } ?: continue
                if (link.sendNow(pkt)) sent++
            }
        }
        if (sent == 0) scanNow()
        return sent > 0
    }

    private fun handleIncomingWake(ctx: Context, target: String) {
        KdeConnectService.boostPower(ctx, 5 * 60_000L)
        if (target == "all" || target == "gallery") {
            runCatching {
                ctx.sendBroadcast(
                    android.content.Intent("com.metrowin.ecosystem.WAKE")
                        .setPackage("com.wingallery.app")
                        .putExtra("target", target),
                )
            }
        }
        if (target == "all" || target == "localsend") {
            runCatching {
                ctx.sendBroadcast(
                    android.content.Intent("com.metrowin.ecosystem.WAKE")
                        .setPackage("com.the412banner.bfe")
                        .putExtra("target", target),
                )
            }
        }
    }

    /** Called when BFE reports Tailscale peer IPs so WinLauncher auto-connects over Tailscale with zero manual IPs. */
    fun onTailscalePeersReported(context: Context, rawIps: List<String>) {
        init(context)
        val myTsIp = preferredTailscaleIp()
        val cleaned = rawIps.map { it.trim() }
            .filter { it.isNotEmpty() && isTailscaleIp(it) && it != myTsIp }
            .distinct()
        if (cleaned.isEmpty()) return
        val cur = KdeConnectPrefs.read(context)
        if (cur.discoveredTailscaleIps != cleaned) {
            KdeConnectPrefs.update(context) { it.copy(discoveredTailscaleIps = cleaned) }
        }
        if (running.get()) {
            ioExecutor.execute {
                for (ip in cleaned) {
                    if (links.values.none { it.ip == ip && it.isAlive() }) {
                        connectOutbound(ip, KdePacket.DEFAULT_PORT, expectedIdentity = null)
                    }
                }
            }
        }
    }

    fun addManualIp(context: Context, rawIp: String): Boolean {
        val ip = rawIp.trim()
        if (ip.isEmpty() || ip.any { it.isWhitespace() }) return false
        init(context)
        KdeConnectPrefs.update(context) { it.copy(manualIps = (it.manualIps + ip).distinct()) }
        refreshUiState()
        if (running.get()) {
            ioExecutor.execute {
                sendUdpIdentityTo(ip)
                connectOutbound(ip, KdePacket.DEFAULT_PORT, expectedIdentity = null)
            }
        }
        return true
    }

    fun removeManualIp(context: Context, ip: String) {
        init(context)
        KdeConnectPrefs.update(context) { it.copy(manualIps = it.manualIps.filterNot { item -> item == ip }) }
        refreshUiState()
    }

    fun setDeviceName(context: Context, newName: String) {
        val cleaned = newName.trim()
        if (cleaned.isEmpty()) return
        init(context)
        KdeConnectPrefs.update(context) { it.copy(deviceName = cleaned) }
        refreshUiState()
        if (running.get()) scanNow()
    }

    fun toggleNotifSync(context: Context): Boolean {
        init(context)
        val next = KdeConnectPrefs.update(context) { it.copy(notifSync = !it.notifSync) }
        refreshUiState()
        return next.notifSync
    }

    fun setNotifSync(context: Context, enabled: Boolean) {
        init(context)
        KdeConnectPrefs.update(context) { it.copy(notifSync = enabled) }
        refreshUiState()
    }

    fun toggleSilence(context: Context): Boolean {
        init(context)
        val next = KdeConnectPrefs.update(context) { it.copy(silenced = !it.silenced) }
        refreshUiState()
        return next.silenced
    }

    fun setClipboardSync(context: Context, enabled: Boolean) {
        init(context)
        KdeConnectPrefs.update(context) { it.copy(clipboardSync = enabled) }
        refreshUiState()
    }

    fun setAutoStart(context: Context, enabled: Boolean) {
        init(context)
        KdeConnectPrefs.update(context) { it.copy(autoStart = enabled) }
        refreshUiState()
    }

    private fun sendUdpIdentityTo(ip: String) {
        val ctx = appContext ?: return
        val prefs = KdeConnectPrefs.read(ctx)
        val payload = myIdentityJson(ctx, prefs).toString().toByteArray(StandardCharsets.UTF_8)
        runCatching {
            DatagramSocket().use { s ->
                s.send(DatagramPacket(payload, payload.size, InetAddress.getByName(ip), KdePacket.DEFAULT_PORT))
            }
        }
    }

    private fun handleUdpIdentity(raw: String, sourceIp: String) {
        val ctx = appContext ?: return
        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return
        val identity = KdePacket.parseIdentity(json) ?: return
        val prefs = KdeConnectPrefs.read(ctx)
        if (identity.deviceId == prefs.deviceId) return

        val existing = peers[identity.deviceId]
        val isTs = isTailscaleIp(sourceIp)
        peers[identity.deviceId] = (existing ?: KdePeerDevice(identity.deviceId, identity.deviceName)).copy(
            name = identity.deviceName,
            deviceType = identity.deviceType,
            ipAddress = sourceIp,
            lanIp = if (!isTs && sourceIp.isNotBlank()) sourceIp else existing?.lanIp.orEmpty(),
            tailscaleIp = if (isTs) sourceIp else existing?.tailscaleIp.orEmpty(),
            tcpPort = identity.tcpPort,
            paired = identity.deviceId in prefs.trustedIds,
        )
        refreshUiState()

        val active = links[identity.deviceId]
        if (active == null || !active.isAlive()) {
            connectOutbound(sourceIp, identity.tcpPort, identity)
        }
    }

    /**
     * Outbound TCP client per KDE Connect v7 spec:
     * 1. Send cleartext kdeconnect.identity\n
     * 2. Upgrade to TLS as TLS Server (useClientMode = false, wantClientAuth = true, needClientAuth = true)
     */
    private fun connectOutbound(ip: String, port: Int, expectedIdentity: KdePacket.Identity?) {
        val ctx = appContext ?: return
        val cert = identityCert ?: return
        val prefs = KdeConnectPrefs.read(ctx)
        if (expectedIdentity != null) {
            if (expectedIdentity.deviceId == prefs.deviceId) return
            val existing = links[expectedIdentity.deviceId]
            if (existing != null && existing.isAlive()) return
            val now = System.currentTimeMillis()
            val last = lastDialAt.put(expectedIdentity.deviceId, now) ?: 0L
            if (now - last < OUTBOUND_DEBOUNCE_MS) return
        }

        val tcp = Socket()
        try {
            tcp.connect(InetSocketAddress(ip, port), CONNECT_TIMEOUT_MS)
            tcp.tcpNoDelay = true
            tcp.keepAlive = true
            tcp.soTimeout = HANDSHAKE_TIMEOUT_MS

            val out = tcp.getOutputStream()
            val myId = (myIdentityJson(ctx, prefs).toString() + "\n").toByteArray(StandardCharsets.UTF_8)
            out.write(myId)
            out.flush()

            val expectedSha = expectedIdentity?.deviceId?.let { id ->
                if (id in prefs.trustedIds) prefs.peerCerts[id] else null
            }
            var capturedCert: X509Certificate? = null
            val sslCtx = KdeCerts.createSslContext(cert, expectedSha256 = expectedSha) { peer ->
                capturedCert = peer
            }
            val ssl = sslCtx.socketFactory.createSocket(tcp, ip, port, true) as SSLSocket
            ssl.useClientMode = false
            ssl.wantClientAuth = true
            ssl.needClientAuth = true
            ssl.startHandshake()
            ssl.soTimeout = SOCKET_READ_TIMEOUT_MS

            val peerCert = capturedCert ?: (ssl.session.peerCertificates.firstOrNull() as? X509Certificate)
            val peerId = expectedIdentity?.deviceId
                ?: peerCert?.let(KdeCerts::commonNameOf)
                ?: ip
            if (peerId == prefs.deviceId) {
                runCatching { ssl.close() }
                return
            }
            if (expectedIdentity == null && peerId in prefs.trustedIds) {
                val pinnedSha = prefs.peerCerts[peerId]
                val actualSha = peerCert?.let(KdeCerts::sha256Hex)
                if (pinnedSha != null && actualSha != null && !pinnedSha.equals(actualSha, ignoreCase = true)) {
                    handleCertMismatch(ctx, peerId, prefs.peerNames[peerId] ?: peerId.take(8))
                    runCatching { ssl.close() }
                    return
                }
            }
            val identity = expectedIdentity ?: KdePacket.Identity(
                deviceId = peerId,
                deviceName = prefs.peerNames[peerId] ?: peerId.take(8),
                deviceType = "desktop",
                protocolVersion = KdePacket.PROTOCOL_VERSION,
                tcpPort = port,
            )
            attachPeerSession(identity, ip, ssl, peerCert)
        } catch (t: Throwable) {
            if (isCertMismatch(t)) {
                handleCertMismatch(ctx, expectedIdentity?.deviceId ?: ip, expectedIdentity?.deviceName ?: ip)
            } else {
                Log.d(TAG, "Outbound connect to $ip:$port failed: ${t.message}")
            }
            runCatching { tcp.close() }
        }
    }

    /**
     * Inbound TCP server per KDE Connect v7 spec:
     * 1. Read cleartext kdeconnect.identity\n via raw unbuffered reader
     * 2. Upgrade to TLS as TLS Client (useClientMode = true)
     */
    private fun handleInboundTcp(tcp: Socket) {
        val ctx = appContext ?: run { runCatching { tcp.close() }; return }
        val cert = identityCert ?: run { runCatching { tcp.close() }; return }
        var matchedIdentity: KdePacket.Identity? = null
        try {
            tcp.tcpNoDelay = true
            tcp.keepAlive = true
            tcp.soTimeout = HANDSHAKE_TIMEOUT_MS
            val line = KdePacket.readLineRaw(tcp.getInputStream())
            if (line.isNullOrBlank()) {
                runCatching { tcp.close() }
                return
            }
            val json = runCatching { JSONObject(line) }.getOrNull()
            val identity = json?.let(KdePacket::parseIdentity)
            matchedIdentity = identity
            val prefs = KdeConnectPrefs.read(ctx)
            if (identity == null || identity.deviceId == prefs.deviceId) {
                runCatching { tcp.close() }
                return
            }

            val remoteIp = tcp.inetAddress?.hostAddress.orEmpty()
            val expectedSha = if (identity.deviceId in prefs.trustedIds) prefs.peerCerts[identity.deviceId] else null
            var capturedCert: X509Certificate? = null
            val sslCtx = KdeCerts.createSslContext(cert, expectedSha256 = expectedSha) { peer ->
                capturedCert = peer
            }
            val ssl = sslCtx.socketFactory.createSocket(tcp, remoteIp, tcp.port, true) as SSLSocket
            ssl.useClientMode = true
            ssl.startHandshake()
            ssl.soTimeout = SOCKET_READ_TIMEOUT_MS

            val peerCert = capturedCert ?: (ssl.session.peerCertificates.firstOrNull() as? X509Certificate)
            attachPeerSession(identity, remoteIp, ssl, peerCert)
        } catch (t: Throwable) {
            val id = matchedIdentity
            if (isCertMismatch(t)) {
                handleCertMismatch(ctx, id?.deviceId ?: tcp.inetAddress?.hostAddress.orEmpty(), id?.deviceName ?: "Peer")
            } else {
                Log.d(TAG, "Inbound connect failed: ${t.message}")
            }
            runCatching { tcp.close() }
        }
    }

    private fun attachPeerSession(
        identity: KdePacket.Identity,
        ip: String,
        ssl: SSLSocket,
        peerCert: X509Certificate?,
    ) {
        val ctx = appContext ?: return
        certMismatchNotified.remove(identity.deviceId)
        val localCert = identityCert?.certificate
        val prefs = KdeConnectPrefs.read(ctx)
        val trusted = identity.deviceId in prefs.trustedIds
        val sha = peerCert?.let(KdeCerts::sha256Hex)
        if (sha != null) discoveredCerts[identity.deviceId] = sha
        val code = if (localCert != null && peerCert != null) KdeCerts.verificationCode(localCert, peerCert) else ""

        if (trusted && sha != null && prefs.peerCerts[identity.deviceId] != sha) {
            KdeConnectPrefs.update(ctx) {
                it.copy(
                    peerCerts = it.peerCerts + (identity.deviceId to sha),
                    peerNames = it.peerNames + (identity.deviceId to identity.deviceName),
                )
            }
        } else if (trusted && prefs.peerNames[identity.deviceId] != identity.deviceName) {
            KdeConnectPrefs.update(ctx) {
                it.copy(peerNames = it.peerNames + (identity.deviceId to identity.deviceName))
            }
        }

        val newLink = PeerLink(identity.deviceId, ip, ssl, if (trusted) TRUSTED_MAX_LINE_CHARS else UNTRUSTED_MAX_LINE_CHARS)
        val isTs = isTailscaleIp(ip)
        if (trusted && ip.isNotBlank()) {
            val needLan = !isTs && prefs.peerLanIps[identity.deviceId] != ip
            val needTs = isTs && prefs.peerTailscaleIps[identity.deviceId] != ip
            if (needLan || needTs) {
                KdeConnectPrefs.update(ctx) {
                    it.copy(
                        peerLanIps = if (needLan) it.peerLanIps + (identity.deviceId to ip) else it.peerLanIps,
                        peerTailscaleIps = if (needTs) it.peerTailscaleIps + (identity.deviceId to ip) else it.peerTailscaleIps,
                    )
                }
            }
        }
        val previous = synchronized(sessionLock) {
            val prev = links.put(identity.deviceId, newLink)
            val current = peers[identity.deviceId]
            peers[identity.deviceId] = (current ?: KdePeerDevice(identity.deviceId, identity.deviceName)).copy(
                name = identity.deviceName,
                deviceType = identity.deviceType,
                ipAddress = ip.ifBlank { current?.ipAddress.orEmpty() },
                lanIp = if (!isTs && ip.isNotBlank()) ip else current?.lanIp.orEmpty(),
                tailscaleIp = if (isTs) ip else current?.tailscaleIp.orEmpty(),
                tcpPort = identity.tcpPort,
                online = true,
                paired = trusted,
                verificationCode = code.ifBlank { current?.verificationCode.orEmpty() },
            )
            prev
        }
        if (previous != null && previous !== newLink) {
            previous.close()
        }
        refreshUiState()

        if (trusted) {
            onPeerReadyForPlugins(identity.deviceId, newLink)
        }

        ioExecutor.execute {
            try {
                newLink.readLoop { line ->
                    val pkt = runCatching { JSONObject(line) }.getOrNull()
                    if (pkt != null) handlePacket(identity.deviceId, pkt)
                }
            } finally {
                val removed = synchronized(sessionLock) {
                    val didRemove = links.remove(identity.deviceId, newLink)
                    if (didRemove) {
                        peers.computeIfPresent(identity.deviceId) { _, d ->
                            d.copy(online = false, incomingPairPending = false)
                        }
                    }
                    didRemove
                }
                if (removed) {
                    newLink.close()
                    callbacks?.onClearPairRequest(identity.deviceId)
                    refreshUiState()
                }
            }
        }
    }

    private fun onPeerReadyForPlugins(deviceId: String, link: PeerLink) {
        val ctx = appContext ?: return
        sendPhoneBattery(link)
        link.send(KdePacket.batteryRequestPacket())
        link.send(KdePacket.mprisRequestPlayers())
        link.send(KdePacket.runCommandListRequest())
        if (KdeConnectPrefs.read(ctx).clipboardSync) {
            readClipboardText(ctx)?.let { clip ->
                if (clip.isNotBlank()) link.send(KdePacket.clipboardConnectPacket(clip))
            }
        }
        if (deviceId in KdeConnectPrefs.read(ctx).pendingSyncPeers) {
            syncPendingPeersAsync(ctx)
        }
    }

    private fun handlePacket(deviceId: String, packet: JSONObject) {
        val ctx = appContext ?: return
        val type = packet.optString("type")
        val body = packet.optJSONObject("body") ?: JSONObject()

        if (type == KdePacket.TYPE_PAIR) {
            handlePairPacket(ctx, deviceId, body)
            return
        }

        val prefs = KdeConnectPrefs.read(ctx)
        if (deviceId !in prefs.trustedIds) {
            Log.d(TAG, "Ignoring $type from unpaired $deviceId")
            return
        }

        when (type) {
            KdePacket.TYPE_ECOSYSTEM_WAKE -> {
                val target = body.optString("target", "all")
                Log.i(TAG, "Received ecosystem wake ($target) from $deviceId")
                handleIncomingWake(ctx, target)
            }

            KdePacket.TYPE_ECOSYSTEM_SYNC -> {
                val b64 = body.optString("payload")
                if (b64.isNotBlank()) {
                    val bytes = runCatching { android.util.Base64.decode(b64, android.util.Base64.NO_WRAP) }.getOrNull()
                    if (bytes != null) {
                        val res = com.metrowin.launcher.ecosystem.EcosystemBackup.restoreEncryptedBundle(ctx, bytes)
                        res.onSuccess { msg ->
                            Log.i(TAG, "Ecosystem sync restored from $deviceId: $msg")
                            MetroToast.show(ctx, msg)
                        }.onFailure { e ->
                            Log.w(TAG, "Ecosystem sync restore failed from $deviceId", e)
                        }
                    }
                }
            }

            KdePacket.TYPE_SHARE_REQUEST -> {
                val peer = peers[deviceId]
                val peerName = peer?.name ?: prefs.peerNames[deviceId] ?: deviceId.take(8)
                val peerIp = links[deviceId]?.ip?.ifBlank { peer?.ipAddress.orEmpty() } ?: peer?.ipAddress.orEmpty()
                com.metrowin.launcher.metrodrop.MetroDropManager.onIncomingSharePacket(ctx, deviceId, peerName, peerIp, packet)
            }

            KdePacket.TYPE_PING -> {
                val msg = body.optString("message").takeIf { it.isNotBlank() }
                val name = peers[deviceId]?.name ?: deviceId.take(8)
                peers.computeIfPresent(deviceId) { _, d -> d.copy(lastPingMessage = msg ?: "Ping!") }
                if (!prefs.silenced) {
                    callbacks?.onPingReceived(name, msg)
                    val shown = if (msg != null) "$name: $msg" else "Ping from $name"
                    MetroToast.show(ctx, shown)
                }
                refreshUiState()
            }

            KdePacket.TYPE_BATTERY -> {
                val charge = body.optInt("currentCharge", -1)
                val charging = body.optBoolean("isCharging", false)
                if (charge in 0..100) {
                    peers.computeIfPresent(deviceId) { _, d ->
                        d.copy(batteryPercent = charge, batteryCharging = charging)
                    }
                    refreshUiState()
                }
            }

            KdePacket.TYPE_BATTERY_REQUEST -> {
                if (body.optBoolean("request", false)) {
                    links[deviceId]?.let(::sendPhoneBattery)
                }
            }

            KdePacket.TYPE_CLIPBOARD, KdePacket.TYPE_CLIPBOARD_CONNECT -> {
                if (prefs.clipboardSync && body.has("content")) {
                    val content = body.optString("content")
                    val ts = body.optLong("timestamp", 0L)
                    if (type == KdePacket.TYPE_CLIPBOARD || ts == 0L || ts >= lastRemoteClipTime) {
                        if (content.isNotEmpty() && content != lastRemoteClipboard) {
                            lastRemoteClipboard = content
                            lastRemoteClipTime = if (ts > 0L) ts else System.currentTimeMillis()
                            writeClipboardText(ctx, content)
                        }
                    }
                }
            }

            KdePacket.TYPE_FINDMYPHONE_REQUEST -> {
                val name = peers[deviceId]?.name ?: "PC"
                if (_state.value.ringing) {
                    stopLocalRing()
                } else {
                    _state.update { it.copy(ringing = true, ringingFrom = name) }
                    callbacks?.onRingRequested(name)
                }
            }

            KdePacket.TYPE_MPRIS -> handleMprisPacket(deviceId, body)

            KdePacket.TYPE_MPRIS_REQUEST -> handleIncomingMprisRequest(ctx, deviceId, body)

            KdePacket.TYPE_MOUSEPAD_REQUEST -> {
                val handled = KdeRemoteCursor.handlePacket(ctx, body)
                if (!handled && !_state.value.remoteInputNeedsAccessibility) {
                    _state.update { it.copy(remoteInputNeedsAccessibility = true) }
                } else if (handled && _state.value.remoteInputNeedsAccessibility) {
                    _state.update { it.copy(remoteInputNeedsAccessibility = false) }
                }
            }

            KdePacket.TYPE_RUNCOMMAND -> {
                val cmds = KdePacket.parseCommandList(body)
                peers.computeIfPresent(deviceId) { _, d -> d.copy(commands = cmds) }
                refreshUiState()
            }

            KdePacket.TYPE_NOTIFICATION_REQUEST -> {
                if (body.optBoolean("request", false) && prefs.notifSync) {
                    pushActiveNotificationsTo(deviceId)
                }
            }

            KdePacket.TYPE_NOTIFICATION -> {
                val cancelId = body.optString("cancel").takeIf { it.isNotBlank() }
                    ?: if (body.optBoolean("isCancel", false)) body.optString("id").takeIf { it.isNotBlank() } else null
                if (cancelId != null) {
                    val sbnKey = notificationKeyById.remove(cancelId) ?: cancelId
                    runCatching { NotificationHub.service?.cancelNotification(sbnKey) }
                }
            }
        }
    }

    private fun handlePairPacket(ctx: Context, deviceId: String, body: JSONObject) {
        val wantsPair = body.optBoolean("pair", false)
        val peer = peers[deviceId] ?: KdePeerDevice(deviceId, deviceId.take(8), online = true)
        if (!wantsPair) {
            KdeConnectPrefs.update(ctx) {
                it.copy(
                    trustedIds = it.trustedIds - deviceId,
                    peerCerts = it.peerCerts - deviceId,
                )
            }
            peers[deviceId] = peer.copy(paired = false, outgoingPairPending = false, incomingPairPending = false)
            links[deviceId]?.maxLineChars = UNTRUSTED_MAX_LINE_CHARS
            callbacks?.onClearPairRequest(deviceId)
            refreshUiState()
            return
        }

        if (peer.outgoingPairPending || deviceId in KdeConnectPrefs.read(ctx).trustedIds) {
            saveTrustedPeer(ctx, deviceId, peer.name)
            peers[deviceId] = peer.copy(paired = true, outgoingPairPending = false, incomingPairPending = false)
            callbacks?.onClearPairRequest(deviceId)
            refreshUiState()
            links[deviceId]?.let {
                it.maxLineChars = TRUSTED_MAX_LINE_CHARS
                onPeerReadyForPlugins(deviceId, it)
            }
        } else {
            peers[deviceId] = peer.copy(incomingPairPending = true)
            refreshUiState()
            callbacks?.onIncomingPairRequest(deviceId, peer.name, peer.verificationCode)
        }
    }

    private fun handleMprisPacket(deviceId: String, body: JSONObject) {
        val current = peers[deviceId] ?: return
        var updated = current
        val playersArr = body.optJSONArray("playerList")
        if (playersArr != null) {
            val list = buildList {
                for (i in 0 until playersArr.length()) {
                    playersArr.optString(i).trim().takeIf { it.isNotEmpty() }?.let(::add)
                }
            }
            val chosen = current.activePlayer.takeIf { it in list } ?: list.firstOrNull().orEmpty()
            updated = updated.copy(players = list, activePlayer = chosen)
            if (chosen.isNotEmpty()) {
                links[deviceId]?.send(KdePacket.mprisRequestStatus(chosen))
            }
        }
        val player = body.optString("player").takeIf { it.isNotBlank() }
        if (player != null) {
            val active = updated.activePlayer.ifBlank { player }
            if (player == active) {
                val title = if (body.has("title")) body.optString("title")
                else body.optString("nowPlaying").takeIf { it.isNotBlank() } ?: updated.mprisTitle
                val artist = if (body.has("artist")) body.optString("artist") else updated.mprisArtist
                val album = if (body.has("album")) body.optString("album") else updated.mprisAlbum
                val playing = if (body.has("isPlaying")) body.optBoolean("isPlaying") else updated.mprisPlaying
                val volume = if (body.has("volume")) body.optInt("volume", updated.mprisVolume).coerceIn(0, 100) else updated.mprisVolume
                updated = updated.copy(
                    activePlayer = active,
                    players = if (player in updated.players) updated.players else (updated.players + player),
                    mprisTitle = title,
                    mprisArtist = artist,
                    mprisAlbum = album,
                    mprisPlaying = playing,
                    mprisVolume = volume,
                )
            }
        }
        peers[deviceId] = updated
        refreshUiState()
    }

    private fun handleIncomingMprisRequest(ctx: Context, deviceId: String, body: JSONObject) {
        val link = links[deviceId] ?: return
        val controllers = MediaSessions.active(ctx)
        val audio = ctx.getSystemService(AudioManager::class.java)
        val volPct = if (audio != null) {
            val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            ((audio.getStreamVolume(AudioManager.STREAM_MUSIC) * 100f) / max).toInt().coerceIn(0, 100)
        } else 50

        if (body.optBoolean("requestPlayerList", false)) {
            val names = controllers.mapNotNull { c ->
                runCatching {
                    val pm = ctx.packageManager
                    pm.getApplicationLabel(pm.getApplicationInfo(c.packageName, 0)).toString()
                }.getOrDefault(c.packageName)
            }.distinct()
            link.send(KdePacket.packet(KdePacket.TYPE_MPRIS, JSONObject().put("playerList", org.json.JSONArray(names))))
        }

        val targetName = body.optString("player").trim()
        val chosen = if (targetName.isEmpty()) {
            MediaSessions.best(controllers)
        } else {
            controllers.firstOrNull { c ->
                val label = runCatching {
                    val pm = ctx.packageManager
                    pm.getApplicationLabel(pm.getApplicationInfo(c.packageName, 0)).toString()
                }.getOrDefault(c.packageName)
                label == targetName || c.packageName == targetName
            } ?: MediaSessions.best(controllers)
        }

        val action = body.optString("action")
        if (chosen != null && action.isNotEmpty()) {
            val info = MediaSessions.info(chosen)
            when (action) {
                "PlayPause" -> info?.playPause() ?: runCatching { chosen.transportControls.play() }
                "Play" -> runCatching { chosen.transportControls.play() }
                "Pause" -> runCatching { chosen.transportControls.pause() }
                "Next" -> runCatching { chosen.transportControls.skipToNext() }
                "Previous" -> runCatching { chosen.transportControls.skipToPrevious() }
                "Stop" -> runCatching { chosen.transportControls.stop() }
            }
        }

        if (body.has("setVolume") && audio != null) {
            val targetPct = body.optInt("setVolume", volPct).coerceIn(0, 100)
            val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val idx = ((targetPct / 100f) * max).toInt().coerceIn(0, max)
            runCatching { audio.setStreamVolume(AudioManager.STREAM_MUSIC, idx, 0) }
        }

        if (chosen != null && (body.optBoolean("requestNowPlaying", false) || body.optBoolean("requestVolume", false) || action.isNotEmpty())) {
            val info = MediaSessions.info(chosen)
            val label = runCatching {
                val pm = ctx.packageManager
                pm.getApplicationLabel(pm.getApplicationInfo(chosen.packageName, 0)).toString()
            }.getOrDefault(chosen.packageName)
            val reply = JSONObject().apply {
                put("player", targetName.ifEmpty { label })
                put("title", info?.title ?: label)
                put("artist", info?.artist.orEmpty())
                put("isPlaying", info?.playing == true)
                put("volume", volPct)
            }
            link.send(KdePacket.packet(KdePacket.TYPE_MPRIS, reply))
        }
    }

    // --- User actions ---

    fun requestPair(context: Context, deviceId: String) {
        init(context)
        val link = links[deviceId]
        if (link == null || !link.isAlive()) {
            peers[deviceId]?.let { peer ->
                if (peer.ipAddress.isNotBlank()) {
                    ioExecutor.execute { connectOutbound(peer.ipAddress, peer.tcpPort, null) }
                }
            }
            MetroToast.show(context, "Device is offline")
            return
        }
        peers.computeIfPresent(deviceId) { _, d -> d.copy(outgoingPairPending = true) }
        link.send(KdePacket.pairPacket(true))
        refreshUiState()
    }

    fun acceptPair(context: Context, deviceId: String) {
        init(context)
        val peer = peers[deviceId]
        saveTrustedPeer(context, deviceId, peer?.name ?: deviceId.take(8))
        peers.computeIfPresent(deviceId) { _, d ->
            d.copy(paired = true, incomingPairPending = false, outgoingPairPending = false)
        }
        callbacks?.onClearPairRequest(deviceId)
        val link = links[deviceId]
        if (link != null) {
            link.maxLineChars = TRUSTED_MAX_LINE_CHARS
            link.send(KdePacket.pairPacket(true))
            onPeerReadyForPlugins(deviceId, link)
        }
        refreshUiState()
    }

    fun declinePair(context: Context, deviceId: String) {
        init(context)
        links[deviceId]?.let {
            it.maxLineChars = UNTRUSTED_MAX_LINE_CHARS
            it.send(KdePacket.pairPacket(false))
        }
        peers.computeIfPresent(deviceId) { _, d ->
            d.copy(incomingPairPending = false, outgoingPairPending = false)
        }
        callbacks?.onClearPairRequest(deviceId)
        refreshUiState()
    }

    fun unpair(context: Context, deviceId: String) {
        init(context)
        links[deviceId]?.let {
            it.maxLineChars = UNTRUSTED_MAX_LINE_CHARS
            it.send(KdePacket.pairPacket(false))
        }
        KdeConnectPrefs.update(context) {
            it.copy(
                trustedIds = it.trustedIds - deviceId,
                peerCerts = it.peerCerts - deviceId,
                peerNames = it.peerNames - deviceId,
            )
        }
        certMismatchNotified.remove(deviceId)
        peers.computeIfPresent(deviceId) { _, d ->
            d.copy(paired = false, outgoingPairPending = false, incomingPairPending = false)
        }
        _state.update { it.copy(statusError = null) }
        refreshUiState()
    }

    private fun isCertMismatch(t: Throwable): Boolean =
        generateSequence(t) { it.cause }.any { it is KdeCerts.PeerCertificateMismatchException }

    private fun handleCertMismatch(ctx: Context, deviceId: String, name: String) {
        Log.w(TAG, "Certificate mismatch for trusted peer $deviceId ($name)")
        val msg = "$name certificate changed — unpair & re-pair in KDE Connect"
        _state.update { it.copy(statusError = msg) }
        if (certMismatchNotified.add(deviceId)) {
            MetroToast.show(ctx, msg)
        }
    }

    fun sendPing(deviceId: String, message: String = "Ping from MetroWin") {
        links[deviceId]?.send(KdePacket.pingPacket(message))
    }

    fun sendRing(deviceId: String) {
        links[deviceId]?.send(KdePacket.findMyPhoneRequestPacket())
    }

    fun stopLocalRing() {
        _state.update { it.copy(ringing = false, ringingFrom = "") }
        callbacks?.onStopRingRequested()
    }

    fun sendClipboard(context: Context, deviceId: String? = null): Boolean {
        val text = readClipboardText(context)?.takeIf { it.isNotBlank() } ?: return false
        lastRemoteClipboard = text
        val pkt = KdePacket.clipboardPacket(text)
        if (deviceId != null) {
            links[deviceId]?.send(pkt)
        } else {
            val prefs = KdeConnectPrefs.read(context)
            links.forEach { (id, link) -> if (id in prefs.trustedIds) link.send(pkt) }
        }
        return true
    }

    /** Copies [text] to the local clipboard, sends it to [deviceId], and triggers Ctrl+V on desktop peers. */
    fun sendTextToClipboard(
        context: Context,
        text: String,
        deviceId: String,
        autoPasteOnDesktop: Boolean = true,
    ): Boolean {
        if (text.isBlank()) return false
        lastRemoteClipboard = text
        writeClipboardText(context, text)
        val link = links[deviceId]?.takeIf { it.isAlive() } ?: return false
        link.send(KdePacket.clipboardPacket(text))
        if (autoPasteOnDesktop && KdePacket.isDesktopDeviceType(peers[deviceId]?.deviceType.orEmpty())) {
            ioExecutor.execute {
                Thread.sleep(100)
                link.send(KdePacket.mousepadPastePacket())
            }
        }
        return true
    }

    fun onLocalClipboardChanged(context: Context) {
        if (!running.get()) return
        val prefs = KdeConnectPrefs.read(context)
        if (!prefs.clipboardSync || prefs.trustedIds.isEmpty()) return
        val text = readClipboardText(context) ?: return
        if (text.isBlank() || text == lastRemoteClipboard) return
        lastRemoteClipboard = text
        val pkt = KdePacket.clipboardPacket(text)
        links.forEach { (id, link) -> if (id in prefs.trustedIds) link.send(pkt) }
    }

    fun sendMousepadMove(deviceId: String, dx: Float, dy: Float) {
        links[deviceId]?.send(KdePacket.mousepadMovePacket(dx, dy))
    }

    fun sendMousepadClick(deviceId: String, kind: String) {
        links[deviceId]?.send(KdePacket.mousepadClickPacket(kind))
    }

    fun sendMousepadScroll(deviceId: String, dy: Float) {
        links[deviceId]?.send(KdePacket.mousepadScrollPacket(dy = dy))
    }

    fun sendMousepadKey(deviceId: String, text: String) {
        if (text.isNotEmpty()) links[deviceId]?.send(KdePacket.mousepadKeyPacket(text))
    }

    fun sendMousepadSpecialKey(deviceId: String, code: Int) {
        links[deviceId]?.send(KdePacket.mousepadSpecialKeyPacket(code))
    }

    fun selectMprisPlayer(deviceId: String, player: String) {
        peers.computeIfPresent(deviceId) { _, d -> d.copy(activePlayer = player) }
        links[deviceId]?.send(KdePacket.mprisRequestStatus(player))
        refreshUiState()
    }

    fun refreshMpris(deviceId: String) {
        val link = links[deviceId] ?: return
        link.send(KdePacket.mprisRequestPlayers())
        peers[deviceId]?.activePlayer?.takeIf { it.isNotBlank() }?.let {
            link.send(KdePacket.mprisRequestStatus(it))
        }
    }

    fun mprisAction(deviceId: String, action: String) {
        val player = peers[deviceId]?.activePlayer?.takeIf { it.isNotBlank() } ?: return
        links[deviceId]?.send(KdePacket.mprisAction(player, action))
        links[deviceId]?.send(KdePacket.mprisRequestStatus(player))
    }

    fun mprisStepVolume(deviceId: String, delta: Int) {
        val peer = peers[deviceId] ?: return
        val player = peer.activePlayer.takeIf { it.isNotBlank() } ?: return
        val next = (peer.mprisVolume + delta).coerceIn(0, 100)
        peers.computeIfPresent(deviceId) { _, d -> d.copy(mprisVolume = next) }
        links[deviceId]?.send(KdePacket.mprisSetVolume(player, next))
        refreshUiState()
    }

    fun refreshCommands(deviceId: String) {
        links[deviceId]?.send(KdePacket.runCommandListRequest())
    }

    fun executeCommand(deviceId: String, key: String) {
        links[deviceId]?.send(KdePacket.runCommandExecute(key))
    }

    fun broadcastEcosystemSync(context: Context): Boolean {
        val pkt = synchronized(syncLock) {
            val encrypted = runCatching { com.metrowin.launcher.ecosystem.EcosystemBackup.buildEncryptedBundle(context) }
                .onFailure { Log.w(TAG, "broadcastEcosystemSync failed to build bundle: ${it.message}") }
                .getOrNull() ?: return false
            val b64 = android.util.Base64.encodeToString(encrypted, android.util.Base64.NO_WRAP)
            KdePacket.ecosystemSyncPacket(b64)
        }
        val prefs = KdeConnectPrefs.read(context)
        val trusted = prefs.trustedIds.toList()
        val delivered = ConcurrentHashMap.newKeySet<String>()
        val latch = java.util.concurrent.CountDownLatch(trusted.size)
        // Fan out per peer in parallel so a slow 4G/Tailscale peer never stalls a Wi-Fi peer.
        trusted.forEach { id ->
            ioExecutor.execute {
                try {
                    val link = links[id]
                    if (link != null && link.isAlive() && link.sendNow(pkt)) {
                        delivered += id
                    }
                } finally {
                    latch.countDown()
                }
            }
        }
        runCatching { latch.await(25L, TimeUnit.SECONDS) }
        val missed = prefs.trustedIds - delivered
        Log.i(TAG, "broadcastEcosystemSync sent=${delivered.size} missed=${missed.size} links=${links.size}")
        if (prefs.pendingSyncPeers != missed) {
            KdeConnectPrefs.update(context) { it.copy(pendingSyncPeers = missed) }
        }
        return delivered.isNotEmpty()
    }

    fun broadcastEcosystemSyncAsync(context: Context) {
        val appCtx = context.applicationContext
        ioExecutor.execute { broadcastEcosystemSync(appCtx) }
    }

    internal fun sendPacketNow(deviceId: String, packet: JSONObject): Boolean =
        links[deviceId]?.sendNow(packet) == true

    internal fun currentIdentityCert(context: Context): KdeCerts.IdentityCert =
        identityCert ?: KdeCerts.loadOrCreate(context.applicationContext.filesDir, KdeConnectPrefs.read(context).deviceId).also {
            identityCert = it
        }

    internal fun activePeerIp(deviceId: String): String =
        links[deviceId]?.ip?.ifBlank { peers[deviceId]?.ipAddress.orEmpty() } ?: peers[deviceId]?.ipAddress.orEmpty()

    internal fun preferredLocalIp(): String {
        val addrs = localIpv4Addresses()
        return addrs.firstOrNull { !isTailscaleIp(it) } ?: addrs.firstOrNull().orEmpty()
    }

    internal fun preferredTailscaleIp(): String =
        localIpv4Addresses().firstOrNull { isTailscaleIp(it) }.orEmpty()

    private fun syncPendingPeersAsync(context: Context) {
        val appCtx = context.applicationContext
        ioExecutor.execute {
            synchronized(syncLock) {
                val prefs = KdeConnectPrefs.read(appCtx)
                val targets = prefs.pendingSyncPeers.intersect(prefs.trustedIds)
                if (targets.isEmpty()) return@execute
                val aliveTargets = targets.filter { links[it]?.isAlive() == true }
                if (aliveTargets.isEmpty()) return@execute

                val encrypted = runCatching { com.metrowin.launcher.ecosystem.EcosystemBackup.buildEncryptedBundle(appCtx) }
                    .onFailure { Log.w(TAG, "syncPendingPeers failed to build bundle: ${it.message}") }
                    .getOrNull() ?: return@execute
                val b64 = android.util.Base64.encodeToString(encrypted, android.util.Base64.NO_WRAP)
                val pkt = KdePacket.ecosystemSyncPacket(b64)
                val delivered = HashSet<String>()
                aliveTargets.forEach { id ->
                    if (links[id]?.sendNow(pkt) == true) delivered += id
                }
                if (delivered.isNotEmpty()) {
                    KdeConnectPrefs.update(appCtx) { cur ->
                        cur.copy(pendingSyncPeers = cur.pendingSyncPeers - delivered)
                    }
                }
            }
        }
    }

    fun broadcastBattery() {
        val ctx = appContext ?: return
        val prefs = KdeConnectPrefs.read(ctx)
        links.forEach { (id, link) ->
            if (id in prefs.trustedIds) sendPhoneBattery(link)
        }
    }

    // --- Phone Notification Forwarding (wired into NotificationService) ---

    fun onPhoneNotificationPosted(context: Context, sbn: StatusBarNotification) {
        if (!running.get()) return
        if (sbn.packageName == context.packageName) return
        if (sbn.isOngoing) return
        val n = sbn.notification
        if ((n.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return
        val prefs = KdeConnectPrefs.read(context)
        if (!prefs.notifSync || prefs.trustedIds.isEmpty()) return

        val pkt = buildNotificationPacket(context, sbn) ?: return
        links.forEach { (id, link) ->
            if (id in prefs.trustedIds) link.send(pkt)
        }
    }

    fun onPhoneNotificationRemoved(context: Context, sbn: StatusBarNotification) {
        if (!running.get()) return
        if (sbn.packageName == context.packageName) return
        val prefs = KdeConnectPrefs.read(context)
        if (!prefs.notifSync || prefs.trustedIds.isEmpty()) return
        val id = notifIdFor(sbn)
        notificationKeyById.remove(id)
        val pkt = KdePacket.notificationCancelPacket(id)
        links.forEach { (peerId, link) ->
            if (peerId in prefs.trustedIds) link.send(pkt)
        }
    }

    private fun pushActiveNotificationsTo(deviceId: String) {
        val ctx = appContext ?: return
        val link = links[deviceId] ?: return
        val active = runCatching { NotificationHub.service?.activeNotifications }.getOrNull() ?: return
        for (sbn in active) {
            if (sbn.packageName == ctx.packageName || sbn.isOngoing) continue
            if ((sbn.notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0) continue
            buildNotificationPacket(ctx, sbn)?.let(link::send)
        }
    }

    private fun buildNotificationPacket(context: Context, sbn: StatusBarNotification): JSONObject? {
        val n = sbn.notification
        val extras = n.extras ?: return null
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val text = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
            ?: extras.getCharSequence(Notification.EXTRA_TEXT))?.toString()?.trim().orEmpty()
        if (title.isEmpty() && text.isEmpty()) return null

        val pm = context.packageManager
        val appName = runCatching {
            val info = pm.getApplicationInfo(sbn.packageName, 0)
            pm.getApplicationLabel(info).toString()
        }.getOrDefault(sbn.packageName)

        val id = notifIdFor(sbn)
        notificationKeyById[id] = sbn.key
        return KdePacket.notificationPostPacket(
            id = id,
            appName = appName,
            title = title,
            text = text,
            isClearable = sbn.isClearable,
            timeMs = sbn.postTime,
        )
    }

    private fun notifIdFor(sbn: StatusBarNotification): String =
        "${sbn.packageName}:${sbn.id}:${sbn.tag.orEmpty()}"

    // --- Internals ---

    private fun saveTrustedPeer(context: Context, deviceId: String, name: String) {
        val sha = discoveredCerts[deviceId]
        KdeConnectPrefs.update(context) { prefs ->
            prefs.copy(
                trustedIds = prefs.trustedIds + deviceId,
                peerCerts = if (sha != null) prefs.peerCerts + (deviceId to sha) else prefs.peerCerts,
                peerNames = prefs.peerNames + (deviceId to name),
            )
        }
    }

    private fun sendPhoneBattery(link: PeerLink) {
        val ctx = appContext ?: return
        val intent = runCatching {
            ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull() ?: return
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        if (level < 0 || scale <= 0) return
        val pct = ((level * 100f) / scale).toInt().coerceIn(0, 100)
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        link.send(KdePacket.batteryPacket(pct, charging, lowThreshold = !charging && pct < 15))
    }

    private fun myIdentityJson(context: Context, prefs: KdePrefsState): JSONObject {
        val isTablet = (context.resources.configuration.screenLayout and Configuration.SCREENLAYOUT_SIZE_MASK) >=
            Configuration.SCREENLAYOUT_SIZE_LARGE
        return KdePacket.identityPacket(
            deviceId = prefs.deviceId,
            deviceName = prefs.deviceName,
            deviceType = if (isTablet) "tablet" else "phone",
            tcpPort = tcpPort,
        )
    }

    private fun refreshUiState() {
        val ctx = appContext ?: return
        val prefs = KdeConnectPrefs.read(ctx)
        val list = sortedDevices(prefs)
        val connected = list.count { it.online && it.paired }
        _state.update {
            it.copy(
                running = running.get(),
                deviceId = prefs.deviceId,
                deviceName = prefs.deviceName,
                localIps = localIpv4Addresses(),
                devices = list,
                manualIps = prefs.manualIps,
                notifSync = prefs.notifSync,
                clipboardSync = prefs.clipboardSync,
                autoStart = prefs.autoStart,
                silenced = prefs.silenced,
                remoteInputNeedsAccessibility = it.remoteInputNeedsAccessibility && !KdeRemoteCursor.isReady(),
                statusError = it.statusError,
            )
        }
        callbacks?.onStatusChanged(running.get(), connected)
    }

    private fun sortedDevices(prefs: KdePrefsState): List<KdePeerDevice> =
        peers.values.map { d ->
            d.copy(
                paired = d.deviceId in prefs.trustedIds,
                online = d.online && links[d.deviceId]?.isAlive() == true,
                lanIp = d.lanIp.ifBlank { prefs.peerLanIps[d.deviceId].orEmpty() },
                tailscaleIp = d.tailscaleIp.ifBlank { prefs.peerTailscaleIps[d.deviceId].orEmpty() },
            )
        }.sortedWith(
            compareByDescending<KdePeerDevice> { it.online && it.paired }
                .thenByDescending { it.incomingPairPending }
                .thenByDescending { it.online }
                .thenByDescending { it.paired }
                .thenBy { it.name.lowercase() },
        )

    private fun readClipboardText(context: Context): String? = runCatching {
        val cm = context.getSystemService(ClipboardManager::class.java) ?: return null
        val clip = cm.primaryClip ?: return null
        if (clip.itemCount <= 0) return null
        clip.getItemAt(0).coerceToText(context)?.toString()
    }.getOrNull()

    private fun writeClipboardText(context: Context, text: String) {
        runCatching {
            val cm = context.getSystemService(ClipboardManager::class.java) ?: return
            cm.setPrimaryClip(ClipData.newPlainText("KDE Connect", text))
        }
    }

    private fun localIpv4Addresses(): List<String> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { runCatching { it.isUp && !it.isLoopback }.getOrDefault(false) }
            .flatMap { iface ->
                iface.inetAddresses.toList()
                    .filterIsInstance<Inet4Address>()
                    .mapNotNull { it.hostAddress }
            }
            .distinct()
    }.getOrDefault(emptyList())

    private fun interfaceBroadcastAddresses(): List<InetAddress> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { runCatching { it.isUp && !it.isLoopback }.getOrDefault(false) }
            .flatMap { it.interfaceAddresses }
            .mapNotNull { it.broadcast }
            .distinct()
    }.getOrDefault(emptyList())

    private class PeerLink(
        val deviceId: String,
        val ip: String,
        private val socket: SSLSocket,
        @Volatile var maxLineChars: Int,
    ) {
        private val writer = BufferedWriter(OutputStreamWriter(socket.outputStream, StandardCharsets.UTF_8))
        private val reader = BufferedReader(InputStreamReader(socket.inputStream, StandardCharsets.UTF_8))
        private val writeLock = Any()
        private val closed = AtomicBoolean(false)

        fun isAlive(): Boolean = !closed.get() && !socket.isClosed && socket.isConnected

        fun send(packet: JSONObject) {
            if (!isAlive()) return
            ioExecutor.execute { sendNow(packet) }
        }

        fun sendNow(packet: JSONObject): Boolean {
            if (!isAlive()) return false
            val line = packet.toString() + "\n"
            synchronized(writeLock) {
                if (!isAlive()) return false
                return runCatching {
                    writer.write(line)
                    writer.flush()
                    true
                }.onFailure { close() }.getOrDefault(false)
            }
        }

        fun readLoop(onLine: (String) -> Unit) {
            while (isAlive()) {
                val line = readBoundedLine() ?: break
                if (line.isNotBlank()) onLine(line)
            }
        }

        private fun readBoundedLine(): String? = runCatching {
            val sb = StringBuilder()
            while (true) {
                val ch = reader.read()
                if (ch == -1) return@runCatching if (sb.isEmpty()) null else sb.toString()
                if (ch == '\n'.code) return@runCatching sb.toString()
                if (ch != '\r'.code) {
                    if (sb.length >= maxLineChars) {
                        Log.w(TAG, "Packet line exceeded $maxLineChars chars from $deviceId; closing")
                        close()
                        return@runCatching null
                    }
                    sb.append(ch.toChar())
                }
            }
            @Suppress("UNREACHABLE_CODE")
            null
        }.getOrNull()

        fun close() {
            if (closed.getAndSet(true)) return
            runCatching { socket.close() }
        }
    }
}
