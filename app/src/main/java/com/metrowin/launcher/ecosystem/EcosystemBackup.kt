package com.metrowin.launcher.ecosystem

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.metrowin.launcher.data.AppGridPrefs
import com.metrowin.launcher.data.SettingsCodec
import com.metrowin.launcher.data.SettingsStore
import com.metrowin.launcher.data.SyncCrypto
import com.metrowin.launcher.data.TileCodec
import com.metrowin.launcher.data.TileStore
import com.metrowin.launcher.kdeconnect.KdeConnectPrefs
import com.metrowin.launcher.notes.Note
import com.metrowin.launcher.notes.NoteBackup
import com.metrowin.launcher.wallet.Card
import com.metrowin.launcher.wallet.Wallet
import com.metrowin.launcher.wallet.WalletVault
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Builds AES-256-GCM encrypted Ecosystem snapshots (Launcher + Wallet + Gallery/Music/BFE manifests),
 * uploads them to the dedicated Telegram Backup Channel, and restores them on demand.
 */
object EcosystemBackup {
    private const val DAY_MS = 24L * 60 * 60 * 1000
    private val dailyBackupRunning = AtomicBoolean(false)
    val syncVersion = kotlinx.coroutines.flow.MutableStateFlow(0L)

    internal fun mergeWalletCardsForRestore(
        existing: List<Card>,
        incoming: List<Card>,
        tombstones: Map<String, Long>,
    ): List<Card> = Wallet.merge(existing, incoming).filter { c ->
        !SyncTombstones.isDeleted(tombstones, c.id, maxOf(c.updated, c.lastUsed, c.created))
    }

    internal fun mergeNotesForRestore(
        existing: List<Note>,
        incoming: List<Note>,
        tombstones: Map<String, Long>,
    ): List<Note> = NoteBackup.merge(existing, incoming).filter { n ->
        !SyncTombstones.isDeleted(tombstones, n.id, n.updated)
    }

    private fun DataOutputStream.writeUtf8(text: String) {
        write(text.toByteArray(Charsets.UTF_8))
    }

    fun buildEncryptedBundle(context: Context): ByteArray {
        val eco = EcosystemPrefs.read(context)
        require(eco.passphrase.isNotEmpty()) { "Set an Ecosystem encryption passphrase first" }

        val kde = KdeConnectPrefs.read(context)
        val settings = SettingsStore.of(context).load()
        val tiles = TileStore(context).loadPages()
        val grid = AppGridPrefs.read(context)
        val walletCards = WalletVault(context).load()

        val notesList = com.metrowin.launcher.notes.NoteStore(context).load()
        val noteFiles = com.metrowin.launcher.notes.NoteFiles(context)
        val noteFilesJson = JSONObject()
        notesList.flatMap { it.files }.distinct().forEach { name ->
            val f = noteFiles.file(name)
            if (f != null && f.isFile && f.length() in 1..(4 * 1024 * 1024)) {
                runCatching { f.readBytes() }.getOrNull()?.let { bytes ->
                    noteFilesJson.put(name, android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP))
                }
            }
        }
        val walletMediaJson = JSONObject()
        walletCards.forEach { card ->
            listOf("photo" to card.photoPath, "logo" to card.logoPath).forEach { (kind, path) ->
                if (path.isNotBlank()) {
                    val f = java.io.File(path)
                    if (f.isFile && f.length() in 1..(4 * 1024 * 1024)) {
                        runCatching { f.readBytes() }.getOrNull()?.let { bytes ->
                            walletMediaJson.put("${card.id}|$kind", android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP))
                        }
                    }
                }
            }
        }

        val root = JSONObject()
            .put("schemaVersion", 1)
            .put("deviceId", kde.deviceId)
            .put("deviceName", kde.deviceName)
            .put("createdAtMs", System.currentTimeMillis())
            .put("settingsJson", SettingsCodec.encode(settings))
            .put("tilesJson", TileCodec.encode(tiles.orEmpty().flatten()))
            .put("tilePagesJson", TileCodec.encodePages(tiles.orEmpty()))
            .put("appGridPalette", grid.paletteIndex)
            .put("walletJson", Wallet.encode(walletCards))
            .put("walletMedia", walletMediaJson)
            .put("vergiJson", com.metrowin.launcher.wallet.VergiStore(context).exportEcosystemJson())
            .put("notesJson", com.metrowin.launcher.notes.NoteCodec.encode(notesList))
            .put("noteFiles", noteFilesJson)
            .put("tombstones", SyncTombstones.exportJson(context))
            .put("galleryManifest", JSONObject(eco.galleryManifestJson.ifBlank { "{}" }))
            .put("musicLibrary", JSONObject(eco.musicLibraryJson.ifBlank { "{}" }))
            .put("bfeConfig", JSONObject(eco.bfeConfigJson.ifBlank { "{}" }))
            .toString()
            .toByteArray(Charsets.UTF_8)

        val gz = ByteArrayOutputStream().use { baos ->
            GZIPOutputStream(baos).use { it.write(root) }
            baos.toByteArray()
        }
        return SyncCrypto.encrypt(gz, eco.passphrase)
    }

    fun uploadToTelegram(context: Context): Result<String> = runCatching {
        val eco = EcosystemPrefs.read(context)
        require(eco.telegramBotToken.isNotBlank() && eco.telegramBackupChatId.isNotBlank()) {
            "Set Telegram Bot Token and Backup Channel ID first"
        }
        val encrypted = buildEncryptedBundle(context)
        val kde = KdeConnectPrefs.read(context)
        val stamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date())
        val safeDevice = kde.deviceName.replace(Regex("[^A-Za-z0-9._-]"), "_").trim('_').ifBlank { "device" }.take(48)
        val filename = "metro_ecosystem_${safeDevice}_$stamp.mwsync"
        val caption = "MetroWin Ecosystem Backup · ${kde.deviceName} · $stamp"

        val boundary = "----MetroBoundary${System.currentTimeMillis()}"
        val url = URL("https://api.telegram.org/bot${eco.telegramBotToken.trim()}/sendDocument")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 15_000
            readTimeout = 30_000
            setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        }

        DataOutputStream(conn.outputStream).use { out ->
            out.writeUtf8("--$boundary\r\n")
            out.writeUtf8("Content-Disposition: form-data; name=\"chat_id\"\r\n\r\n")
            out.write(eco.telegramBackupChatId.trim().toByteArray(Charsets.UTF_8))
            out.writeUtf8("\r\n--$boundary\r\n")
            out.writeUtf8("Content-Disposition: form-data; name=\"caption\"\r\n\r\n")
            out.write(caption.toByteArray(Charsets.UTF_8))
            out.writeUtf8("\r\n--$boundary\r\n")
            out.writeUtf8("Content-Disposition: form-data; name=\"document\"; filename=\"$filename\"\r\n")
            out.writeUtf8("Content-Type: application/octet-stream\r\n\r\n")
            out.write(encrypted)
            out.writeUtf8("\r\n--$boundary--\r\n")
            out.flush()
        }

        val code = conn.responseCode
        val resp = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText().orEmpty()
        conn.disconnect()
        if (code !in 200..299) error("Telegram HTTP $code: $resp")
        EcosystemPrefs.update(context) { it.copy(lastBackupMs = System.currentTimeMillis()) }
        "Backup uploaded ($filename)"
    }

    fun restoreEncryptedBundle(
        context: Context,
        encrypted: ByteArray,
        passphraseOverride: String? = null,
        restoreLayoutAndSettings: Boolean = false,
    ): Result<String> = runCatching {
        val eco = EcosystemPrefs.read(context)
        val pass = passphraseOverride?.takeIf { it.isNotEmpty() } ?: eco.passphrase
        require(pass.isNotEmpty()) { "Passphrase required" }
        val gz = SyncCrypto.decrypt(encrypted, pass) ?: error("Wrong passphrase or corrupted backup")
        val raw = GZIPInputStream(ByteArrayInputStream(gz)).use { it.readBytes() }.toString(Charsets.UTF_8)
        val root = JSONObject(raw)

        SyncTombstones.mergeJson(context, root.optJSONObject("tombstones"))

        var restoredItems = 0
        val walletJson = root.optString("walletJson")
        val incomingCards = if (walletJson.isNotBlank()) Wallet.decode(walletJson) else emptyList()
        val vault = WalletVault(context)
        val existingCards = vault.load()
        val walletMediaObj = root.optJSONObject("walletMedia")
        val walletTombstones = SyncTombstones.snapshot(context, "wallet")
        val mergedCards = mergeWalletCardsForRestore(existingCards, incomingCards, walletTombstones).map { c ->
            if (walletMediaObj == null) c
            else {
                var nextPhoto = c.photoPath
                if (nextPhoto.isBlank() || !java.io.File(nextPhoto).isFile) {
                    val b64 = walletMediaObj.optString("${c.id}|photo")
                    if (b64.isNotBlank()) {
                        runCatching { android.util.Base64.decode(b64, android.util.Base64.NO_WRAP) }.getOrNull()?.let { bytes ->
                            com.metrowin.launcher.wallet.WalletMedia.saveRawBytes(context, bytes)?.let { nextPhoto = it }
                        }
                    }
                }
                var nextLogo = c.logoPath
                if (nextLogo.isBlank() || !java.io.File(nextLogo).isFile) {
                    val b64 = walletMediaObj.optString("${c.id}|logo")
                    if (b64.isNotBlank()) {
                        runCatching { android.util.Base64.decode(b64, android.util.Base64.NO_WRAP) }.getOrNull()?.let { bytes ->
                            com.metrowin.launcher.wallet.WalletMedia.saveRawBytes(context, bytes)?.let { nextLogo = it }
                        }
                    }
                }
                if (nextPhoto != c.photoPath || nextLogo != c.logoPath) c.copy(photoPath = nextPhoto, logoPath = nextLogo) else c
            }
        }
        val latestCards = vault.load()
        val cardsToSave = if (latestCards == existingCards) mergedCards else mergeWalletCardsForRestore(latestCards, mergedCards, SyncTombstones.snapshot(context, "wallet"))
        if (incomingCards.isNotEmpty() || cardsToSave.size != latestCards.size) {
            vault.save(cardsToSave)
            restoredItems += maxOf(incomingCards.size, latestCards.size - cardsToSave.size)
        }
        restoredItems += com.metrowin.launcher.wallet.VergiStore(context).importEcosystemJson(root.optJSONObject("vergiJson") ?: JSONObject())

        val notesJson = root.optString("notesJson")
        val incomingNotes = if (notesJson.isNotBlank()) com.metrowin.launcher.notes.NoteCodec.decode(notesJson) else emptyList()
        val noteStore = com.metrowin.launcher.notes.NoteStore(context)
        val existingNotes = noteStore.load()
        val noteTombstones = SyncTombstones.snapshot(context, "notes")
        val mergedNotes = mergeNotesForRestore(existingNotes, incomingNotes, noteTombstones)
        val noteFilesObj = root.optJSONObject("noteFiles")
        if (noteFilesObj != null && mergedNotes.isNotEmpty()) {
            val noteFiles = com.metrowin.launcher.notes.NoteFiles(context)
            val needed = mergedNotes.flatMap { it.files }.toSet()
            needed.forEach { name ->
                val existing = noteFiles.file(name)
                if (existing == null || !existing.isFile || existing.length() == 0L) {
                    val b64 = noteFilesObj.optString(name)
                    if (b64.isNotBlank()) {
                        runCatching { android.util.Base64.decode(b64, android.util.Base64.NO_WRAP) }.getOrNull()?.let { bytes ->
                            noteFiles.restore(name, ByteArrayInputStream(bytes))
                        }
                    }
                }
            }
        }
        val latestNotes = noteStore.load()
        val notesToSave = if (latestNotes == existingNotes) mergedNotes else mergeNotesForRestore(latestNotes, mergedNotes, SyncTombstones.snapshot(context, "notes"))
        if (incomingNotes.isNotEmpty() || notesToSave.size != latestNotes.size) {
            noteStore.save(notesToSave)
            restoredItems += maxOf(incomingNotes.size, latestNotes.size - notesToSave.size)
        }
        if (restoreLayoutAndSettings) {
            val settingsJson = root.optString("settingsJson")
            if (settingsJson.isNotBlank()) {
                val settingsStore = SettingsStore.of(context)
                SettingsCodec.decode(settingsJson, settingsStore.load())?.let(settingsStore::save)
            }
            val tilePagesJson = root.optString("tilePagesJson")
            val tilesJson = root.optString("tilesJson")
            val restoredPages = when {
                tilePagesJson.isNotBlank() -> TileCodec.decodePages(tilePagesJson)
                tilesJson.isNotBlank() -> TileCodec.decode(tilesJson)?.let { listOf(it) }
                else -> null
            }
            if (restoredPages != null) {
                TileStore(context).savePages(restoredPages)
            }
        }
        if (root.has("appGridPalette")) {
            val palette = root.optInt("appGridPalette", AppGridPrefs.PALETTE_SINGLE_ACCENT)
            if (palette >= AppGridPrefs.PALETTE_APP_ICON) {
                AppGridPrefs.update(context) { it.copy(paletteIndex = palette) }
            }
        }
        EcosystemPrefs.update(context) { cur ->
            cur.copy(
                galleryManifestJson = mergeGalleryManifestJson(cur.galleryManifestJson, root.optJSONObject("galleryManifest")),
                musicLibraryJson = root.optJSONObject("musicLibrary")?.toString() ?: cur.musicLibraryJson,
                bfeConfigJson = root.optJSONObject("bfeConfig")?.toString() ?: cur.bfeConfigJson,
            )
        }
        if (restoredItems > 0) syncVersion.value = syncVersion.value + 1
        "Restored Ecosystem backup ($restoredItems wallet cards + manifests)"
    }

    /** Union-merges `uploadedMediaIds` (MD5 checksums / IDs) so cross-device TeleDrop dedup never loses uploaded items. */
    fun mergeGalleryManifestJson(existingJson: String, incomingObj: JSONObject?): String {
        val existingObj = runCatching { JSONObject(existingJson) }.getOrNull() ?: JSONObject()
        if (incomingObj == null) return existingJson.ifBlank { "{}" }
        val union = LinkedHashSet<String>()
        fun collect(arr: org.json.JSONArray?) {
            if (arr == null) return
            for (i in 0 until arr.length()) {
                val s = arr.optString(i).trim()
                if (s.isNotEmpty()) union.add(s)
            }
        }
        collect(existingObj.optJSONArray("uploadedMediaIds"))
        collect(incomingObj.optJSONArray("uploadedMediaIds"))
        val kept = if (union.size > 10_000) union.toList().takeLast(10_000) else union.toList()
        val arr = org.json.JSONArray()
        kept.forEach { arr.put(it) }
        return JSONObject().put("uploadedMediaIds", arr).toString()
    }

    fun runDailyBackupIfDue(context: Context) {
        val eco = EcosystemPrefs.read(context)
        if (!eco.dailyBackupEnabled) return
        if (eco.passphrase.isBlank() || eco.telegramBotToken.isBlank() || eco.telegramBackupChatId.isBlank()) return
        if (System.currentTimeMillis() - eco.lastBackupMs < DAY_MS) return
        if (!isNetworkReady(context, eco.wifiOnlyBackup)) return
        if (!dailyBackupRunning.compareAndSet(false, true)) return
        try {
            thread(name = "eco-daily-backup") {
                try {
                    uploadToTelegram(context)
                } finally {
                    dailyBackupRunning.set(false)
                }
            }
        } catch (t: Throwable) {
            dailyBackupRunning.set(false)
            throw t
        }
    }

    private fun isNetworkReady(context: Context, wifiOnly: Boolean): Boolean = runCatching {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return@runCatching false
        val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return@runCatching false) ?: return@runCatching false
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return@runCatching false
        !wifiOnly || caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }.getOrDefault(false)
}
