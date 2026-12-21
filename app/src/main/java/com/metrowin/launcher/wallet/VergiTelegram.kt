package com.metrowin.launcher.wallet

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import org.json.JSONArray
import org.json.JSONObject
import java.io.DataOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

data class VergiTgConfig(
    val token: String = "",
    val chatId: String = "",
) {
    val isConfigured: Boolean get() = token.isNotBlank() && chatId.isNotBlank()
}

object VergiTelegram {
    private const val PREFS = "vergi_tg_prefs"
    private const val QUEUE_FILE = "vergi_tg_queue.json"
    private val flushing = AtomicBoolean(false)
    private val callbackRegistered = AtomicBoolean(false)

    fun readConfig(context: Context): VergiTgConfig {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return VergiTgConfig(
            token = p.getString("token", "").orEmpty(),
            chatId = p.getString("chat_id", "").orEmpty(),
        )
    }

    fun saveConfig(context: Context, token: String, chatId: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("token", token.trim())
            .putString("chat_id", chatId.trim())
            .apply()
        flushAsync(context)
    }

    fun pendingCount(context: Context): Int = synchronized(this) {
        readQueue(context).length()
    }

    fun enqueueAction(
        context: Context,
        actionLabel: String,
        record: VergiRecord,
        sendBackup: Boolean = true,
    ) {
        val app = context.applicationContext
        val cfg = readConfig(app)
        if (!cfg.isConfigured) return

        val html = formatRecordHtml(actionLabel, record)
        val itemId = UUID.randomUUID().toString()
        val spoolDir = File(app.filesDir, "vergi_tg_spool").apply { mkdirs() }
        val store = VergiStore(app)
        fun spool(kind: String, enabled: Boolean): String {
            if (!enabled) return ""
            val src = store.attachmentFile(record.id, kind) ?: return ""
            val dst = File(spoolDir, "${itemId}_$kind.${src.extension.ifBlank { "bin" }}")
            return runCatching { src.copyTo(dst, overwrite = true); dst.absolutePath }.getOrDefault("")
        }
        val item = JSONObject()
            .put("id", itemId)
            .put("recordId", record.id)
            .put("html", html)
            .put("hasNotice", record.hasNotice)
            .put("hasPayment", record.hasPayment)
            .put("hasInvoice", record.hasInvoice)
            .put("noticePath", spool("notice", record.hasNotice))
            .put("paymentPath", spool("payment", record.hasPayment))
            .put("invoicePath", spool("invoice", record.hasInvoice))
            .put("sendBackup", sendBackup)
            .put("failCount", 0)
            .put("createdAt", System.currentTimeMillis())

        synchronized(this) {
            val arr = readQueue(app)
            arr.put(item)
            writeQueue(app, arr)
        }
        ensureNetworkCallback(app)
        flushAsync(app)
    }

    fun enqueueSummaryReport(context: Context, records: List<VergiRecord>) {
        val app = context.applicationContext
        val cfg = readConfig(app)
        if (!cfg.isConfigured) return

        val totals = records.groupBy { it.currency }.entries.joinToString("\n") { (c, list) ->
            "• <b>${"%.2f".format(Locale.US, list.sumOf { it.price })} $c</b> (${list.size})"
        }
        val html = "📊 <b>Vergi Report</b>\nRecords: <b>${records.size}</b>\n$totals"
        val item = JSONObject()
            .put("id", UUID.randomUUID().toString())
            .put("recordId", "")
            .put("html", html)
            .put("hasNotice", false)
            .put("hasPayment", false)
            .put("hasInvoice", false)
            .put("sendBackup", true)
            .put("createdAt", System.currentTimeMillis())

        synchronized(this) {
            val arr = readQueue(app)
            arr.put(item)
            writeQueue(app, arr)
        }
        ensureNetworkCallback(app)
        flushAsync(app)
    }

    fun flushAsync(context: Context) {
        val app = context.applicationContext
        ensureNetworkCallback(app)
        if (!isOnline(app)) return
        if (flushing.getAndSet(true)) return
        thread(name = "vergi-tg-queue") {
            try {
                while (isOnline(app)) {
                    val cfg = readConfig(app)
                    if (!cfg.isConfigured) break
                    val first: JSONObject = synchronized(this@VergiTelegram) {
                        val arr = readQueue(app)
                        if (arr.length() == 0) null else arr.getJSONObject(0)
                    } ?: break
                    val outcome = processItem(app, cfg, first)
                    if (outcome == ItemOutcome.TransientError) {
                        val fails = first.optInt("failCount", 0) + 1
                        first.put("failCount", fails)
                        synchronized(this@VergiTelegram) {
                            val arr = readQueue(app)
                            if (arr.length() > 0 && arr.optJSONObject(0)?.optString("id") == first.optString("id")) {
                                if (fails >= 5 && arr.length() > 1) {
                                    val next = JSONArray()
                                    for (i in 1 until arr.length()) next.put(arr.get(i))
                                    next.put(first)
                                    writeQueue(app, next)
                                } else {
                                    arr.put(0, first)
                                    writeQueue(app, arr)
                                }
                            }
                        }
                        break
                    }
                    cleanupSpool(first)
                    synchronized(this@VergiTelegram) {
                        val arr = readQueue(app)
                        if (arr.length() > 0 && arr.optJSONObject(0)?.optString("id") == first.optString("id")) {
                            val next = JSONArray()
                            for (i in 1 until arr.length()) next.put(arr.get(i))
                            writeQueue(app, next)
                        }
                    }
                }
            } finally {
                flushing.set(false)
                val shouldRetry = isOnline(app) && readConfig(app).isConfigured && synchronized(this@VergiTelegram) {
                    val arr = readQueue(app)
                    arr.length() > 0 && (arr.optJSONObject(0)?.optInt("failCount", 0) ?: 0) == 0
                }
                if (shouldRetry) flushAsync(app)
            }
        }
    }

    fun clearQueue(context: Context) {
        synchronized(this) {
            writeQueue(context.applicationContext, JSONArray())
        }
    }

    private enum class SendResult { Ok, TransientError, PermanentError }
    private enum class ItemOutcome { Done, TransientError }

    private fun cleanupSpool(item: JSONObject) {
        listOf("noticePath", "paymentPath", "invoicePath").forEach { key ->
            val p = item.optString(key)
            if (p.isNotBlank()) runCatching { File(p).delete() }
        }
    }

    private fun processItem(context: Context, cfg: VergiTgConfig, item: JSONObject): ItemOutcome {
        val html = item.optString("html")
        if (html.isNotBlank() && !item.optBoolean("sentMessage", false)) {
            when (sendMessage(cfg, html)) {
                SendResult.Ok -> item.put("sentMessage", true)
                SendResult.TransientError -> return ItemOutcome.TransientError
                SendResult.PermanentError -> item.put("sentMessage", true)
            }
        }

        val recId = item.optString("recordId")
        val store = VergiStore(context)
        fun resolveFile(pathKey: String, kind: String): File? {
            val sp = item.optString(pathKey)
            if (sp.isNotBlank()) File(sp).takeIf { it.isFile && it.length() > 0 }?.let { return it }
            return if (recId.isNotBlank()) store.attachmentFile(recId, kind) else null
        }

        if (item.optBoolean("hasNotice") && !item.optBoolean("sentNotice", false)) {
            val file = resolveFile("noticePath", "notice")
            if (file != null) {
                when (sendFile(cfg, "sendDocument", "document", file, "Payment Notice (PDF)")) {
                    SendResult.Ok -> item.put("sentNotice", true)
                    SendResult.TransientError -> return ItemOutcome.TransientError
                    SendResult.PermanentError -> item.put("sentNotice", true)
                }
            } else {
                item.put("sentNotice", true)
            }
        }
        if (item.optBoolean("hasPayment") && !item.optBoolean("sentPayment", false)) {
            val file = resolveFile("paymentPath", "payment")
            if (file != null) {
                when (sendFile(cfg, "sendDocument", "document", file, "Payment Proof (PDF)")) {
                    SendResult.Ok -> item.put("sentPayment", true)
                    SendResult.TransientError -> return ItemOutcome.TransientError
                    SendResult.PermanentError -> item.put("sentPayment", true)
                }
            } else {
                item.put("sentPayment", true)
            }
        }
        if (item.optBoolean("hasInvoice") && !item.optBoolean("sentInvoice", false)) {
            val file = resolveFile("invoicePath", "invoice")
            if (file != null) {
                when (sendFile(cfg, "sendPhoto", "photo", file, "Invoice Image")) {
                    SendResult.Ok -> item.put("sentInvoice", true)
                    SendResult.TransientError -> return ItemOutcome.TransientError
                    SendResult.PermanentError -> item.put("sentInvoice", true)
                }
            } else {
                item.put("sentInvoice", true)
            }
        }

        if (item.optBoolean("sendBackup", true) && !item.optBoolean("sentBackup", false)) {
            val stamp = SimpleDateFormat("yyyy-MM-dd'T'HH-mm-ss'Z'", Locale.US).format(Date())
            val bytes = store.exportVergiBackupJson().toByteArray(Charsets.UTF_8)
            // Telegram Bot API caps uploads at 50 MB; if larger, skip backup upload rather than blocking the queue forever.
            if (bytes.size <= 48 * 1024 * 1024) {
                when (sendBytes(cfg, "sendDocument", "document", "vergi_sync_$stamp.json", bytes, "VERGI_SYNC_V1\nvergi_sync_$stamp.json")) {
                    SendResult.Ok -> item.put("sentBackup", true)
                    SendResult.TransientError -> return ItemOutcome.TransientError
                    SendResult.PermanentError -> item.put("sentBackup", true)
                }
            } else {
                item.put("sentBackup", true)
            }
        }
        return ItemOutcome.Done
    }

    private fun formatRecordHtml(actionLabel: String, r: VergiRecord): String = buildString {
        append("$actionLabel\n")
        append("👤 <b>${escHtml(r.name)}</b>\n")
        if (r.nif.isNotBlank()) append("🆔 <code>${escHtml(r.nif)}</code>\n")
        append("💰 <b>${"%.2f".format(Locale.US, r.price)} ${escHtml(r.currency)}</b>\n")
        append("📅 ${escHtml(r.date)} ${escHtml(r.time)}\n")
        val attach = buildList {
            if (r.hasNotice) add("Notice ✅")
            if (r.hasPayment) add("Payment ✅")
            if (r.hasInvoice) add("Image ✅")
        }.joinToString(" · ").ifEmpty { "No attachments ❌" }
        append("📄 $attach")
        if (r.notes.isNotBlank()) append("\n<blockquote>${escHtml(r.notes)}</blockquote>")
    }

    private fun classifyHttp(code: Int): SendResult = when {
        code in 200..299 -> SendResult.Ok
        code == 429 || code >= 500 -> SendResult.TransientError
        code in 400..499 -> SendResult.PermanentError
        else -> SendResult.TransientError
    }

    private fun sendMessage(cfg: VergiTgConfig, html: String): SendResult = runCatching {
        val url = URL("https://api.telegram.org/bot${cfg.token}/sendMessage")
        val body = JSONObject()
            .put("chat_id", cfg.chatId)
            .put("text", html)
            .put("parse_mode", "HTML")
            .toString()
            .toByteArray(Charsets.UTF_8)
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 15_000
            readTimeout = 20_000
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
        }
        conn.outputStream.use { it.write(body) }
        val code = conn.responseCode
        conn.disconnect()
        classifyHttp(code)
    }.getOrDefault(SendResult.TransientError)

    private fun sendFile(cfg: VergiTgConfig, method: String, field: String, file: File, caption: String): SendResult {
        if (!file.isFile || file.length() <= 0L) return SendResult.PermanentError
        if (file.length() > 49L * 1024L * 1024L) return SendResult.PermanentError
        return sendStream(cfg, method, field, file.name, caption) { out ->
            file.inputStream().use { it.copyTo(out, 16 * 1024) }
        }
    }

    private fun sendBytes(
        cfg: VergiTgConfig,
        method: String,
        field: String,
        filename: String,
        bytes: ByteArray,
        caption: String,
    ): SendResult = sendStream(cfg, method, field, filename, caption) { out ->
        out.write(bytes)
    }

    private fun sendStream(
        cfg: VergiTgConfig,
        method: String,
        field: String,
        filename: String,
        caption: String,
        writePayload: (DataOutputStream) -> Unit,
    ): SendResult = runCatching {
        val boundary = "----VergiTg${System.currentTimeMillis()}"
        val url = URL("https://api.telegram.org/bot${cfg.token}/$method")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 20_000
            readTimeout = 120_000
            setChunkedStreamingMode(64 * 1024)
            setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        }
        DataOutputStream(conn.outputStream).use { out ->
            out.writeBytes("--$boundary\r\n")
            out.writeBytes("Content-Disposition: form-data; name=\"chat_id\"\r\n\r\n")
            out.write(cfg.chatId.toByteArray(Charsets.UTF_8))
            out.writeBytes("\r\n--$boundary\r\n")
            out.writeBytes("Content-Disposition: form-data; name=\"caption\"\r\n\r\n")
            out.write(caption.toByteArray(Charsets.UTF_8))
            out.writeBytes("\r\n--$boundary\r\n")
            out.writeBytes("Content-Disposition: form-data; name=\"$field\"; filename=\"$filename\"\r\n")
            out.writeBytes("Content-Type: application/octet-stream\r\n\r\n")
            writePayload(out)
            out.writeBytes("\r\n--$boundary--\r\n")
            out.flush()
        }
        val code = conn.responseCode
        conn.disconnect()
        classifyHttp(code)
    }.getOrDefault(SendResult.TransientError)

    private fun ensureNetworkCallback(context: Context) {
        if (callbackRegistered.getAndSet(true)) return
        runCatching {
            val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    flushAsync(context)
                }
            })
        }
    }

    private fun isOnline(context: Context): Boolean = runCatching {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return false) ?: return false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }.getOrDefault(false)

    private fun readQueue(context: Context): JSONArray {
        val f = File(context.filesDir, QUEUE_FILE)
        if (!f.isFile) return JSONArray()
        return runCatching { JSONArray(f.readText(Charsets.UTF_8)) }.getOrDefault(JSONArray())
    }

    private fun writeQueue(context: Context, arr: JSONArray) {
        val f = File(context.filesDir, QUEUE_FILE)
        val tmp = File(context.filesDir, "$QUEUE_FILE.tmp")
        tmp.writeText(arr.toString(), Charsets.UTF_8)
        tmp.renameTo(f)
    }

    private fun escHtml(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
}
