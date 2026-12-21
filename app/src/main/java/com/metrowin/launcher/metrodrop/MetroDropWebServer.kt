package com.metrowin.launcher.metrodrop

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.util.Log
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.BufferedInputStream
import java.io.File
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * On-demand local HTTP server (port 17195) for sharing files with iPhone, Mac, Windows,
 * or any browser over local Wi-Fi or Tailscale using a session-token QR code.
 * Uploads from browsers always require explicit Accept / Decline via [MetroDropManager].
 */
object MetroDropWebServer {
    private const val TAG = "MetroDropWeb"
    const val PORT = 17195
    private const val MAX_UPLOAD_BYTES = 512L * 1024L * 1024L

    private val running = AtomicBoolean(false)
    private val _webRunning = MutableStateFlow(false)
    val webRunning: StateFlow<Boolean> = _webRunning.asStateFlow()
    private val pool = Executors.newFixedThreadPool(4) { r ->
        Thread(r, "metrodrop-web").apply { isDaemon = true }
    }

    @Volatile private var server: ServerSocket? = null
    @Volatile private var appContext: Context? = null
    @Volatile private var sharedUris: List<Uri> = emptyList()
    @Volatile private var sharedText: String = ""
    @Volatile var sessionToken: String = generateToken()
        private set

    fun isRunning(): Boolean = _webRunning.value

    fun updatePayload(uris: List<Uri>, text: String) {
        sharedUris = uris
        sharedText = text
    }

    private fun cleanupStaleTemps(context: Context) {
        pool.execute {
            runCatching {
                val activePaths = MetroDropManager.browserOffers.value.map { it.tempFile.absolutePath }.toSet()
                File(context.cacheDir, "metrodrop_in")
                    .listFiles { f -> f.name.endsWith(".tmp") && f.absolutePath !in activePaths }
                    ?.forEach { it.delete() }
            }
        }
    }

    fun start(context: Context, uris: List<Uri>, text: String): String {
        sharedUris = uris
        sharedText = text
        if (running.getAndSet(true)) return sessionToken
        val app = context.applicationContext
        appContext = app
        cleanupStaleTemps(app)
        sessionToken = generateToken()
        thread(name = "metrodrop-web-accept", isDaemon = true) {
            val ss = runCatching {
                ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(PORT))
                }
            }.getOrNull() ?: run {
                running.set(false)
                _webRunning.value = false
                return@thread
            }
            server = ss
            _webRunning.value = true
            while (running.get() && !ss.isClosed) {
                val client = runCatching { ss.accept() }.getOrNull() ?: break
                pool.execute { handleClient(app, client) }
            }
            running.set(false)
            _webRunning.value = false
            runCatching { ss.close() }
        }
        return sessionToken
    }

    fun stop() {
        running.set(false)
        _webRunning.value = false
        runCatching { server?.close() }
        server = null
        appContext?.let(::cleanupStaleTemps)
    }

    private fun handleClient(context: Context, socket: Socket) {
        runCatching { socket.soTimeout = 20_000 }
        socket.use { s ->
            val rawIn = BufferedInputStream(s.getInputStream())
            val requestLine = readAsciiLine(rawIn) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val fullPath = parts[1]
            val path = fullPath.substringBefore('?')
            val query = parseQuery(fullPath.substringAfter('?', ""))

            val headers = mutableMapOf<String, String>()
            while (true) {
                val line = readAsciiLine(rawIn) ?: break
                if (line.isEmpty()) break
                val idx = line.indexOf(':')
                if (idx > 0) headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
            }

            val out = s.getOutputStream()
            val token = query["t"].orEmpty().toByteArray(Charsets.UTF_8)
            val expected = sessionToken.toByteArray(Charsets.UTF_8)
            if (!MessageDigest.isEqual(token, expected)) {
                writeText(out, 403, "text/plain", "Unauthorized: scan the QR code in MetroDrop.")
                return
            }

            when {
                method == "GET" && (path == "/" || path.isEmpty()) -> {
                    writeText(out, 200, "text/html; charset=utf-8", renderHtml(context))
                }
                method == "GET" && path.startsWith("/dl/") -> {
                    val idx = path.removePrefix("/dl/").toIntOrNull()
                    val uri = idx?.let { sharedUris.getOrNull(it) }
                    if (uri == null) writeText(out, 404, "text/plain", "Not found")
                    else streamUriDownload(context, out, uri)
                }
                method == "POST" && path == "/upload" -> {
                    val len = headers["content-length"]?.toLongOrNull() ?: -1L
                    if (len <= 0L || len > MAX_UPLOAD_BYTES) {
                        writeText(out, 400, "application/json", """{"ok":false,"error":"invalid size"}""")
                        return
                    }
                    val name = query["name"].orEmpty().ifBlank { "upload_${System.currentTimeMillis()}.bin" }
                    val mime = headers["content-type"].orEmpty().ifBlank { MetroDropManager.guessMimeType(name) }
                    val dir = File(context.cacheDir, "metrodrop_in").apply { mkdirs() }
                    val tmp = File(dir, "${UUID.randomUUID()}.tmp")
                    val ok = runCatching {
                        tmp.outputStream().use { fos ->
                            val buf = ByteArray(32 * 1024)
                            var remaining = len
                            while (remaining > 0L) {
                                val toRead = minOf(buf.size.toLong(), remaining).toInt()
                                val n = rawIn.read(buf, 0, toRead)
                                if (n <= 0) break
                                fos.write(buf, 0, n)
                                remaining -= n
                            }
                            remaining == 0L
                        }
                    }.getOrDefault(false)
                    if (!ok) {
                        tmp.delete()
                        writeText(out, 500, "application/json", """{"ok":false,"error":"incomplete upload"}""")
                        return
                    }
                    val remoteIp = s.inetAddress?.hostAddress ?: "Browser"
                    MetroDropManager.enqueueBrowserOffer(context, remoteIp, name, mime, tmp)
                    writeText(out, 200, "application/json", """{"ok":true}""")
                }
                else -> writeText(out, 404, "text/plain", "Not found")
            }
        }
    }

    private fun streamUriDownload(context: Context, out: OutputStream, uri: Uri) {
        val (rawName, size) = MetroDropManager.queryUriMeta(context, uri)
        val safeName = MetroDropManager.sanitizeFilename(rawName)
        val encoded = runCatching { URLEncoder.encode(safeName, "UTF-8").replace("+", "%20") }.getOrDefault(safeName)
        val input = runCatching { context.contentResolver.openInputStream(uri) }.getOrNull()
        if (input == null) {
            writeText(out, 404, "text/plain", "Cannot read file")
            return
        }
        input.use { stream ->
            val lenHeader = if (size > 0L) "Content-Length: $size\r\n" else ""
            val header = buildString {
                append("HTTP/1.1 200 OK\r\n")
                append("Content-Type: application/octet-stream\r\n")
                append("Content-Disposition: attachment; filename=\"$safeName\"; filename*=UTF-8''$encoded\r\n")
                append(lenHeader)
                append("Connection: close\r\n\r\n")
            }
            out.write(header.toByteArray(Charsets.UTF_8))
            stream.copyTo(out, 32 * 1024)
            out.flush()
        }
    }

    private fun renderHtml(context: Context): String {
        val tok = sessionToken
        val filesHtml = if (sharedUris.isEmpty()) {
            "<p class='sub'>No files selected on phone. You can still send files to the phone below.</p>"
        } else {
            sharedUris.mapIndexed { idx, uri ->
                val (name, size) = MetroDropManager.queryUriMeta(context, uri)
                val safe = escHtml(name)
                val sizeText = if (size > 0) formatBytes(size) else ""
                "<a class='btn' href='/dl/$idx?t=$tok'>⬇ $safe <span class='sz'>$sizeText</span></a>"
            }.joinToString("")
        }
        val textHtml = if (sharedText.isNotBlank()) {
            "<div class='card'><div class='lbl'>SHARED TEXT</div><pre id='st'>${escHtml(sharedText)}</pre>" +
                "<button class='btn' onclick='navigator.clipboard&&navigator.clipboard.writeText(document.getElementById(\"st\").innerText)'>Copy text</button></div>"
        } else ""

        return """
<!doctype html>
<html><head><meta charset='utf-8'><meta name='viewport' content='width=device-width,initial-scale=1'>
<title>MetroDrop</title>
<style>
body{background:#000;color:#fff;font-family:-apple-system,Segoe UI,sans-serif;margin:0;padding:20px;max-width:560px}
h1{font-weight:300;font-size:32px;margin:0 0 6px}
.sub{color:#9a9a9a;font-size:14px;margin:0 0 18px}
.card{background:#161616;border-top:4px solid #1BA1E2;padding:16px;margin:14px 0}
.lbl{color:#1BA1E2;font-size:12px;font-weight:600;letter-spacing:1px;margin-bottom:10px}
.btn{display:block;background:#1BA1E2;color:#fff;text-decoration:none;padding:12px 14px;margin:8px 0;font-size:15px;border:0;width:100%;text-align:left;cursor:pointer;box-sizing:border-box}
.sz{opacity:.8;font-size:12px;float:right}
pre{white-space:pre-wrap;word-break:break-word;background:#0a0a0a;padding:10px;font-size:14px}
input[type=file]{width:100%;color:#ccc;margin:8px 0}
#status{color:#1BA1E2;font-size:14px;margin-top:8px}
</style></head><body>
<h1>metrodrop</h1>
<p class='sub'>Local Wi-Fi transfer · no internet required</p>
$textHtml
<div class='card'><div class='lbl'>FILES FROM PHONE</div>$filesHtml</div>
<div class='card'><div class='lbl'>SEND TO PHONE</div>
<input id='f' type='file' multiple>
<button class='btn' onclick='sendFiles()'>⬆ Send to phone</button>
<div id='status'></div></div>
<script>
async function sendFiles(){
  const input=document.getElementById('f');
  const st=document.getElementById('status');
  if(!input.files.length){st.textContent='Pick a file first.';return;}
  for(const file of input.files){
    st.textContent='Sending '+file.name+'...';
    const res=await fetch('/upload?t=$tok&name='+encodeURIComponent(file.name),{method:'POST',headers:{'Content-Type':file.type||'application/octet-stream'},body:file});
    if(!res.ok){st.textContent='Failed: '+file.name;return;}
  }
  st.textContent='Sent! Tap Accept on the phone.';
  input.value='';
}
</script></body></html>
        """.trimIndent()
    }

    fun qrBitmap(content: String, sizePx: Int = 512): Bitmap? = runCatching {
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx)
        val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        for (y in 0 until sizePx) {
            for (x in 0 until sizePx) {
                bmp.setPixel(x, y, if (matrix.get(x, y)) Color.BLACK else Color.WHITE)
            }
        }
        bmp
    }.onFailure { Log.w(TAG, "QR gen failed: ${it.message}") }.getOrNull()

    private fun readAsciiLine(input: BufferedInputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) return sb.toString()
            if (b != '\r'.code && sb.length < 8192) sb.append(b.toChar())
        }
    }

    private fun parseQuery(q: String): Map<String, String> {
        if (q.isBlank()) return emptyMap()
        return q.split('&').mapNotNull { pair ->
            val idx = pair.indexOf('=')
            if (idx <= 0) null
            else {
                val k = runCatching { URLDecoder.decode(pair.substring(0, idx), "UTF-8") }.getOrDefault(pair.substring(0, idx))
                val v = runCatching { URLDecoder.decode(pair.substring(idx + 1), "UTF-8") }.getOrDefault(pair.substring(idx + 1))
                k to v
            }
        }.toMap()
    }

    private fun writeText(out: OutputStream, code: Int, contentType: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val status = when (code) {
            200 -> "OK"
            400 -> "Bad Request"
            403 -> "Forbidden"
            404 -> "Not Found"
            else -> "Error"
        }
        out.write("HTTP/1.1 $code $status\r\nContent-Type: $contentType\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
        out.write(bytes)
        out.flush()
    }

    private fun generateToken(): String {
        val bytes = ByteArray(8)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun escHtml(s: String): String =
        s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    internal fun formatBytes(bytes: Long): String = when {
        bytes >= 1024L * 1024L * 1024L -> "%.1f GB".format(bytes / (1024.0 * 1024.0 * 1024.0))
        bytes >= 1024L * 1024L -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
        bytes >= 1024L -> "${bytes / 1024L} KB"
        else -> "$bytes B"
    }
}
