package com.metrowin.launcher.metrodrop

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log
import android.webkit.MimeTypeMap
import com.metrowin.launcher.kdeconnect.KdeCerts
import com.metrowin.launcher.kdeconnect.KdeConnectManager
import com.metrowin.launcher.kdeconnect.KdeConnectPrefs
import com.metrowin.launcher.kdeconnect.KdePacket
import com.metrowin.launcher.kdeconnect.isTailscaleIp
import com.metrowin.launcher.ui.actioncenter.MetroToast
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.Executors
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

data class DropTransferState(
    val id: String,
    val peerName: String,
    val fileName: String,
    val bytesDone: Long,
    val totalBytes: Long,
    val sending: Boolean,
    val route: String,
    val done: Boolean = false,
    val error: String? = null,
    val savedUri: Uri? = null,
) {
    val progress: Float
        get() = when {
            done -> 1f
            totalBytes > 0L -> (bytesDone.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
            else -> 0f
        }
}

data class PendingBrowserOffer(
    val id: String,
    val senderIp: String,
    val fileName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val tempFile: File,
)

/**
 * Core MetroDrop transfer engine:
 * - Paired WinLauncher / KDE Connect peers: encrypted TLS streaming over LAN (or Tailscale when away) with Auto-Accept.
 * - Unpaired iPhone / Browser peers: local HTTP drop with explicit Accept / Decline prompt.
 */
object MetroDropManager {
    private const val TAG = "MetroDrop"
    private const val PAYLOAD_PORT_MIN = 1739
    private const val PAYLOAD_PORT_MAX = 1764
    private const val TRANSFER_TIMEOUT_MS = 20_000
    private const val BUFFER_SIZE = 32 * 1024

    private val executor = Executors.newFixedThreadPool(4) { r ->
        Thread(r, "metrodrop-io").apply { isDaemon = true }
    }

    private val _transfer = MutableStateFlow<DropTransferState?>(null)
    val transfer: StateFlow<DropTransferState?> = _transfer.asStateFlow()

    private val _browserOffers = MutableStateFlow<List<PendingBrowserOffer>>(emptyList())
    val browserOffers: StateFlow<List<PendingBrowserOffer>> = _browserOffers.asStateFlow()

    private var overlay: MetroDropOverlayWindow? = null

    private fun ensureOverlay(context: Context): MetroDropOverlayWindow =
        overlay ?: synchronized(this) {
            overlay ?: MetroDropOverlayWindow(context.applicationContext).also { overlay = it }
        }

    fun sendTextToPeer(context: Context, deviceId: String, text: String, onDone: (Boolean) -> Unit = {}) {
        val app = context.applicationContext
        val trimmed = text.trim()
        if (trimmed.isEmpty()) {
            onDone(false)
            return
        }
        executor.execute {
            val isUrl = trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)
            val pkt = if (isUrl && !trimmed.contains('\n') && !trimmed.contains(' ')) {
                KdePacket.shareUrlPacket(trimmed)
            } else {
                KdePacket.shareTextPacket(trimmed)
            }
            val ok = KdeConnectManager.sendPacketNow(deviceId, pkt)
            if (ok) {
                val ip = KdeConnectManager.activePeerIp(deviceId)
                val route = if (isTailscaleIp(ip)) "Tailscale" else "LAN"
                val name = KdeConnectManager.state.value.devices.firstOrNull { it.deviceId == deviceId }?.name ?: "Device"
                publishProgress(
                    app,
                    DropTransferState(
                        id = UUID.randomUUID().toString(),
                        peerName = name,
                        fileName = if (isUrl) "Link shared" else "Text shared",
                        bytesDone = trimmed.length.toLong(),
                        totalBytes = trimmed.length.toLong(),
                        sending = true,
                        route = route,
                        done = true,
                    ),
                )
            }
            onDone(ok)
        }
    }

    fun sendFilesToPeer(
        context: Context,
        deviceId: String,
        uris: List<Uri>,
        onFinished: (sentCount: Int, totalCount: Int) -> Unit = { _, _ -> },
    ) {
        val app = context.applicationContext
        if (uris.isEmpty()) {
            onFinished(0, 0)
            return
        }
        executor.execute {
            val peerName = KdeConnectManager.state.value.devices.firstOrNull { it.deviceId == deviceId }?.name
                ?: KdeConnectPrefs.read(app).peerNames[deviceId]
                ?: "Device"
            val peerIp = KdeConnectManager.activePeerIp(deviceId)
            val route = if (isTailscaleIp(peerIp)) "Tailscale" else "LAN"
            val totalSizeAll = uris.sumOf { queryUriMeta(app, it).second.coerceAtLeast(0L) }
            var sent = 0

            uris.forEachIndexed { idx, uri ->
                val ok = sendSingleFile(app, deviceId, peerName, route, uri, uris.size, totalSizeAll)
                if (ok) sent++
                Log.i(TAG, "Sent file ${idx + 1}/${uris.size} to $peerName ($route): ok=$ok")
            }
            onFinished(sent, uris.size)
        }
    }

    private fun sendSingleFile(
        app: Context,
        deviceId: String,
        peerName: String,
        route: String,
        uri: Uri,
        totalFiles: Int,
        totalSizeAll: Long,
    ): Boolean {
        val (displayName, rawSize) = queryUriMeta(app, uri)
        val safeName = sanitizeFilename(displayName)
        val size = rawSize.coerceAtLeast(0L)
        val transferId = UUID.randomUUID().toString()

        val prefs = KdeConnectPrefs.read(app)
        val expectedSha = prefs.peerCerts[deviceId]
        val cert = KdeConnectManager.currentIdentityCert(app)
        val sslCtx = KdeCerts.createSslContext(cert, expectedSha256 = expectedSha)

        val server = openPayloadServer(sslCtx) ?: run {
            publishProgress(app, DropTransferState(transferId, peerName, safeName, 0, size, true, route, error = "Could not open transfer port"))
            return false
        }

        return try {
            val port = server.localPort
            val pkt = KdePacket.shareFilePacket(
                filename = safeName,
                size = size,
                port = port,
                numberOfFiles = totalFiles,
                totalPayloadSize = totalSizeAll.coerceAtLeast(size),
            )
            publishProgress(app, DropTransferState(transferId, peerName, safeName, 0, size, true, route))
            if (!KdeConnectManager.sendPacketNow(deviceId, pkt)) {
                publishProgress(app, DropTransferState(transferId, peerName, safeName, 0, size, true, route, error = "Peer disconnected"))
                return false
            }

            server.soTimeout = TRANSFER_TIMEOUT_MS
            val client = server.accept() as SSLSocket
            client.use { sock ->
                sock.soTimeout = TRANSFER_TIMEOUT_MS
                sock.startHandshake()
                val input = app.contentResolver.openInputStream(uri) ?: error("Cannot read file")
                input.use { stream ->
                    val out = sock.outputStream
                    val buf = ByteArray(BUFFER_SIZE)
                    var sentBytes = 0L
                    var lastEmit = 0L
                    while (true) {
                        val n = stream.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        sentBytes += n
                        val now = System.currentTimeMillis()
                        if (now - lastEmit >= 120L) {
                            lastEmit = now
                            publishProgress(app, DropTransferState(transferId, peerName, safeName, sentBytes, size.coerceAtLeast(sentBytes), true, route))
                        }
                    }
                    out.flush()
                    publishProgress(app, DropTransferState(transferId, peerName, safeName, sentBytes, size.coerceAtLeast(sentBytes), true, route, done = true))
                }
            }
            true
        } catch (t: Throwable) {
            Log.w(TAG, "sendSingleFile failed for $safeName: ${t.message}")
            publishProgress(app, DropTransferState(transferId, peerName, safeName, 0, size, true, route, error = t.message ?: "Send failed"))
            false
        } finally {
            runCatching { server.close() }
        }
    }

    /**
     * Handles incoming `kdeconnect.share.request` from a trusted paired peer (Auto-Accept).
     */
    fun onIncomingSharePacket(
        context: Context,
        deviceId: String,
        peerName: String,
        peerIp: String,
        packet: JSONObject,
    ) {
        val app = context.applicationContext
        val body = packet.optJSONObject("body") ?: JSONObject()
        val route = if (isTailscaleIp(peerIp)) "Tailscale" else "LAN"

        val url = body.optString("url").trim()
        if (url.isNotEmpty()) {
            copyToClipboard(app, url)
            publishProgress(
                app,
                DropTransferState(
                    id = UUID.randomUUID().toString(),
                    peerName = peerName,
                    fileName = url,
                    bytesDone = url.length.toLong(),
                    totalBytes = url.length.toLong(),
                    sending = false,
                    route = route,
                    done = true,
                ),
            )
            MetroToast.show(app, "Link from $peerName copied to clipboard")
            return
        }

        val text = body.optString("text").trim()
        if (text.isNotEmpty() && !packet.has("payloadTransferInfo")) {
            copyToClipboard(app, text)
            publishProgress(
                app,
                DropTransferState(
                    id = UUID.randomUUID().toString(),
                    peerName = peerName,
                    fileName = text.take(80),
                    bytesDone = text.length.toLong(),
                    totalBytes = text.length.toLong(),
                    sending = false,
                    route = route,
                    done = true,
                ),
            )
            MetroToast.show(app, "Text from $peerName copied to clipboard")
            return
        }

        val transferInfo = packet.optJSONObject("payloadTransferInfo") ?: return
        val port = transferInfo.optInt("port", -1)
        if (port !in 1..65535 || peerIp.isBlank()) return

        val rawName = body.optString("filename").ifBlank { "shared_${System.currentTimeMillis()}" }
        val fileName = sanitizeFilename(rawName)
        val payloadSize = packet.optLong("payloadSize", -1L).coerceAtLeast(0L)
        val transferId = UUID.randomUUID().toString()

        executor.execute {
            receiveFilePayload(app, deviceId, peerName, peerIp, port, route, transferId, fileName, payloadSize)
        }
    }

    private fun receiveFilePayload(
        app: Context,
        deviceId: String,
        peerName: String,
        peerIp: String,
        port: Int,
        route: String,
        transferId: String,
        fileName: String,
        expectedSize: Long,
    ) {
        publishProgress(app, DropTransferState(transferId, peerName, fileName, 0L, expectedSize, false, route))
        val prefs = KdeConnectPrefs.read(app)
        val expectedSha = prefs.peerCerts[deviceId]
        val cert = KdeConnectManager.currentIdentityCert(app)
        val sslCtx = KdeCerts.createSslContext(cert, expectedSha256 = expectedSha)

        val tcp = Socket()
        try {
            tcp.connect(InetSocketAddress(peerIp, port), 10_000)
            tcp.soTimeout = TRANSFER_TIMEOUT_MS
            val ssl = sslCtx.socketFactory.createSocket(tcp, peerIp, port, true) as SSLSocket
            ssl.use { sock ->
                sock.useClientMode = true
                sock.soTimeout = TRANSFER_TIMEOUT_MS
                sock.startHandshake()

                val mime = guessMimeType(fileName)
                val savedUri = saveStreamToMediaStore(app, fileName, mime, sock.inputStream) { doneBytes ->
                    publishProgress(
                        app,
                        DropTransferState(
                            id = transferId,
                            peerName = peerName,
                            fileName = fileName,
                            bytesDone = doneBytes,
                            totalBytes = expectedSize.coerceAtLeast(doneBytes),
                            sending = false,
                            route = route,
                        ),
                    )
                }
                if (savedUri != null) {
                    publishProgress(
                        app,
                        DropTransferState(
                            id = transferId,
                            peerName = peerName,
                            fileName = fileName,
                            bytesDone = expectedSize.coerceAtLeast(1L),
                            totalBytes = expectedSize.coerceAtLeast(1L),
                            sending = false,
                            route = route,
                            done = true,
                            savedUri = savedUri,
                        ),
                    )
                } else {
                    publishProgress(app, DropTransferState(transferId, peerName, fileName, 0, expectedSize, false, route, error = "Could not save file"))
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "receiveFilePayload failed for $fileName from $peerIp:$port: ${t.message}")
            publishProgress(app, DropTransferState(transferId, peerName, fileName, 0, expectedSize, false, route, error = t.message ?: "Receive failed"))
            runCatching { tcp.close() }
        }
    }

    /** Queues an incoming browser/iPhone upload for explicit user Accept / Decline. */
    fun enqueueBrowserOffer(context: Context, senderIp: String, fileName: String, mimeType: String, tempFile: File) {
        val offer = PendingBrowserOffer(
            id = UUID.randomUUID().toString(),
            senderIp = senderIp,
            fileName = sanitizeFilename(fileName),
            mimeType = mimeType.ifBlank { guessMimeType(fileName) },
            sizeBytes = tempFile.length(),
            tempFile = tempFile,
        )
        _browserOffers.update { it + offer }
        MetroToast.show(context.applicationContext, "Incoming file: ${offer.fileName} (tap Accept in MetroDrop)")
    }

    fun acceptBrowserOffer(context: Context, offerId: String, onDone: (Boolean) -> Unit = {}) {
        val app = context.applicationContext
        val offer = _browserOffers.value.firstOrNull { it.id == offerId } ?: run { onDone(false); return }
        _browserOffers.update { list -> list.filterNot { it.id == offerId } }
        executor.execute {
            val saved = runCatching {
                offer.tempFile.inputStream().use { input ->
                    saveStreamToMediaStore(app, offer.fileName, offer.mimeType, input) { }
                }
            }.getOrNull()
            runCatching { offer.tempFile.delete() }
            if (saved != null) {
                publishProgress(
                    app,
                    DropTransferState(
                        id = offer.id,
                        peerName = offer.senderIp,
                        fileName = offer.fileName,
                        bytesDone = offer.sizeBytes,
                        totalBytes = offer.sizeBytes,
                        sending = false,
                        route = "Browser",
                        done = true,
                        savedUri = saved,
                    ),
                )
            }
            onDone(saved != null)
        }
    }

    fun declineBrowserOffer(offerId: String) {
        val offer = _browserOffers.value.firstOrNull { it.id == offerId } ?: return
        _browserOffers.update { list -> list.filterNot { it.id == offerId } }
        runCatching { offer.tempFile.delete() }
    }

    private fun publishProgress(app: Context, state: DropTransferState) {
        _transfer.value = state
        ensureOverlay(app).showOrUpdate(state)
    }

    private fun openPayloadServer(sslCtx: javax.net.ssl.SSLContext): SSLServerSocket? {
        val factory = sslCtx.serverSocketFactory
        for (port in PAYLOAD_PORT_MIN..PAYLOAD_PORT_MAX) {
            val s = runCatching {
                (factory.createServerSocket(port) as SSLServerSocket).apply {
                    needClientAuth = true
                    wantClientAuth = true
                }
            }.getOrNull()
            if (s != null) return s
        }
        return runCatching {
            (factory.createServerSocket(0) as SSLServerSocket).apply {
                needClientAuth = true
                wantClientAuth = true
            }
        }.getOrNull()
    }

    internal fun saveStreamToMediaStore(
        context: Context,
        fileName: String,
        mimeType: String,
        input: InputStream,
        onBytes: (Long) -> Unit,
    ): Uri? {
        val isImage = mimeType.startsWith("image/")
        val isVideo = mimeType.startsWith("video/")
        val collection = when {
            isImage -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            isVideo -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> MediaStore.Downloads.EXTERNAL_CONTENT_URI
            else -> null
        }

        if (collection != null) {
            val relPath = when {
                isImage -> "${Environment.DIRECTORY_PICTURES}/MetroDrop"
                isVideo -> "${Environment.DIRECTORY_MOVIES}/MetroDrop"
                else -> "${Environment.DIRECTORY_DOWNLOADS}/MetroDrop"
            }
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
            }
            val uri = context.contentResolver.insert(collection, values) ?: return null
            val ok = runCatching {
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    val buf = ByteArray(BUFFER_SIZE)
                    var total = 0L
                    var lastEmit = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        total += n
                        val now = System.currentTimeMillis()
                        if (now - lastEmit >= 120L) {
                            lastEmit = now
                            onBytes(total)
                        }
                    }
                    out.flush()
                    onBytes(total)
                    true
                } ?: false
            }.getOrDefault(false)
            if (!ok) {
                runCatching { context.contentResolver.delete(uri, null, null) }
                return null
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                runCatching { context.contentResolver.update(uri, done, null, null) }
            }
            return uri
        }

        val dir = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "MetroDrop").apply { mkdirs() }
        val dst = File(dir, fileName)
        dst.outputStream().use { out ->
            val buf = ByteArray(BUFFER_SIZE)
            var total = 0L
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                out.write(buf, 0, n)
                total += n
                onBytes(total)
            }
        }
        return Uri.fromFile(dst)
    }

    internal fun queryUriMeta(context: Context, uri: Uri): Pair<String, Long> {
        var name = ""
        var size = -1L
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val nIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sIdx = c.getColumnIndex(OpenableColumns.SIZE)
                    if (nIdx >= 0) name = c.getString(nIdx).orEmpty()
                    if (sIdx >= 0 && !c.isNull(sIdx)) size = c.getLong(sIdx)
                }
            }
        }
        if (name.isBlank()) {
            val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(context.contentResolver.getType(uri)) ?: "bin"
            name = "file_${System.currentTimeMillis()}.$ext"
        }
        if (size < 0L) {
            size = runCatching {
                context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
            }.getOrDefault(-1L)
        }
        return name to size
    }

    internal fun sanitizeFilename(raw: String): String {
        val base = raw.substringAfterLast('/').substringAfterLast('\\').trim()
        val cleaned = base.replace(Regex("[\\r\\n\\t\\u0000:*?\"<>|]"), "_").take(120)
        return cleaned.ifBlank { "file_${System.currentTimeMillis()}.bin" }
    }

    internal fun guessMimeType(filename: String): String {
        val ext = filename.substringAfterLast('.', "").lowercase()
        if (ext.isBlank()) return "application/octet-stream"
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }

    private fun copyToClipboard(context: Context, text: String) {
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        handler.post {
            runCatching {
                context.getSystemService(ClipboardManager::class.java)
                    ?.setPrimaryClip(ClipData.newPlainText("MetroDrop", text))
            }
        }
    }
}
