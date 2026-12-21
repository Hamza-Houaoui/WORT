package com.metrowin.launcher.wallet

import android.content.Context
import android.net.Uri
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

data class VergiRecord(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "",
    val nif: String = "",
    val price: Double = 0.0,
    val currency: String = "TRY",
    val date: String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date()),
    val time: String = SimpleDateFormat("HH:mm", Locale.US).format(Date()),
    val notes: String = "",
    val hasNotice: Boolean = false,
    val hasPayment: Boolean = false,
    val hasInvoice: Boolean = false,
    val updatedAtMs: Long = System.currentTimeMillis(),
)

data class VergiContact(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "",
    val nif: String = "",
    val updatedAtMs: Long = System.currentTimeMillis(),
)

/**
 * Local storage, Vergi JSON backup importer, OOXML (.xlsx) Excel exporter,
 * and Ecosystem sync serializer for tax records, PDF/image attachments, and NIF contacts.
 */
class VergiStore(private val context: Context) {
    private val dataFile = File(context.filesDir, "wallet_vergi.json")
    private val attachDir = File(context.filesDir, "vergi_files").apply { mkdirs() }

    @Synchronized
    fun load(): Pair<List<VergiRecord>, List<VergiContact>> {
        if (!dataFile.isFile) return emptyList<VergiRecord>() to emptyList()
        return runCatching {
            val root = JSONObject(dataFile.readText(Charsets.UTF_8))
            decodeState(root)
        }.getOrDefault(emptyList<VergiRecord>() to emptyList())
    }

    @Synchronized
    fun save(records: List<VergiRecord>, contacts: List<VergiContact>, sync: Boolean = true) {
        if (sync) {
            val (prevRecs, prevCons) = load()
            val nextRecIds = records.map { it.id }.toSet()
            val nextConIds = contacts.map { it.id }.toSet()
            val removedRecs = prevRecs.map { it.id }.filter { it !in nextRecIds }
            val removedCons = prevCons.map { it.id }.filter { it !in nextConIds }
            if (removedRecs.isNotEmpty()) com.metrowin.launcher.ecosystem.SyncTombstones.recordDeleted(context, "vergi_rec", removedRecs)
            if (removedCons.isNotEmpty()) com.metrowin.launcher.ecosystem.SyncTombstones.recordDeleted(context, "vergi_con", removedCons)
        }
        val root = encodeState(records, contacts, includeAttachments = false)
        val tmp = File(context.filesDir, "wallet_vergi.json.tmp")
        tmp.writeText(root.toString(), Charsets.UTF_8)
        tmp.renameTo(dataFile)
        if (sync) runCatching { com.metrowin.launcher.kdeconnect.KdeConnectManager.broadcastEcosystemSyncAsync(context) }
    }

    fun attachmentFile(recordId: String, kind: String): File? {
        val prefix = "${safeId(recordId)}_${kind}."
        return attachDir.listFiles()?.firstOrNull { it.name.startsWith(prefix) && it.length() > 0 }
    }

    fun saveAttachmentFromUri(recordId: String, kind: String, uri: Uri, mimeHint: String? = null): Boolean = runCatching {
        val resolver = context.contentResolver
        val mime = mimeHint ?: resolver.getType(uri).orEmpty()
        val ext = when {
            mime.contains("pdf", ignoreCase = true) || kind == "notice" || kind == "payment" -> "pdf"
            mime.contains("png", ignoreCase = true) -> "png"
            mime.contains("webp", ignoreCase = true) -> "webp"
            else -> "jpg"
        }
        val target = File(attachDir, "${safeId(recordId)}_${kind}.$ext")
        val tmp = File(attachDir, "${safeId(recordId)}_${kind}.$ext.tmp")
        val copied = resolver.openInputStream(uri)?.use { input ->
            FileOutputStream(tmp).use { output -> input.copyTo(output) }
            true
        } ?: false
        if (!copied || tmp.length() <= 0) {
            tmp.delete()
            return false
        }
        deleteAttachment(recordId, kind)
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
        target.length() > 0
    }.getOrDefault(false)

    fun saveAttachmentBytes(recordId: String, kind: String, bytes: ByteArray, mime: String): Boolean = runCatching {
        val ext = when {
            mime.contains("pdf", ignoreCase = true) || kind == "notice" || kind == "payment" -> "pdf"
            mime.contains("png", ignoreCase = true) -> "png"
            else -> "jpg"
        }
        deleteAttachment(recordId, kind)
        val target = File(attachDir, "${safeId(recordId)}_${kind}.$ext")
        target.writeBytes(bytes)
        true
    }.getOrDefault(false)

    fun deleteAttachment(recordId: String, kind: String) {
        val prefix = "${safeId(recordId)}_${kind}."
        attachDir.listFiles()?.filter { it.name.startsWith(prefix) }?.forEach { it.delete() }
    }

    fun deleteAllAttachments(recordId: String) {
        listOf("notice", "payment", "invoice").forEach { deleteAttachment(recordId, it) }
    }

    /**
     * Imports a JSON backup exported by the standalone `vergi` app (either `BackupService` or `SyncService` Telegram format).
     * Returns Pair(recordsImported, contactsImported).
     */
    fun importVergiBackupJson(rawJson: String): Pair<Int, Int> {
        val root = JSONObject(rawJson)
        val lf = root.optJSONObject("backup")?.optJSONObject("localforage")
            ?: root.optJSONObject("localforage")
            ?: error("Not a valid Vergi backup JSON")

        val (curRecords, curContacts) = load()
        val recMap = curRecords.associateByTo(LinkedHashMap()) { it.id }
        val conMap = curContacts.associateByTo(LinkedHashMap()) { it.id }

        var importedRecs = 0
        var importedCons = 0

        val recArr = lf.optJSONObject("records_list")?.optJSONArray("data")
            ?: lf.optJSONObject("vergi_records")?.optJSONArray("data")
        if (recArr != null) {
            for (i in 0 until recArr.length()) {
                val o = recArr.optJSONObject(i) ?: continue
                val id = o.optString("id").ifBlank { UUID.randomUUID().toString() }
                val hasNoticeBlob = lf.optJSONObject("blob_${id}_notice")?.optString("data")?.isNotBlank() == true
                val hasPaymentBlob = lf.optJSONObject("blob_${id}_payment")?.optString("data")?.isNotBlank() == true
                val hasImageBlob = lf.optJSONObject("blob_${id}_image")?.optString("data")?.isNotBlank() == true

                if (hasNoticeBlob) decodeBlob(lf.optJSONObject("blob_${id}_notice"))?.let { (bytes, mime) -> saveAttachmentBytes(id, "notice", bytes, mime) }
                if (hasPaymentBlob) decodeBlob(lf.optJSONObject("blob_${id}_payment"))?.let { (bytes, mime) -> saveAttachmentBytes(id, "payment", bytes, mime) }
                if (hasImageBlob) decodeBlob(lf.optJSONObject("blob_${id}_image"))?.let { (bytes, mime) -> saveAttachmentBytes(id, "invoice", bytes, mime) }

                val rec = VergiRecord(
                    id = id,
                    name = o.optString("name"),
                    nif = o.optString("nif"),
                    price = o.optDouble("price", o.optString("price").toDoubleOrNull() ?: 0.0),
                    currency = o.optString("currency").ifBlank { "TRY" },
                    date = o.optString("date"),
                    time = o.optString("time"),
                    notes = o.optString("notes"),
                    hasNotice = attachmentFile(id, "notice") != null || o.optBoolean("hasNotice", false),
                    hasPayment = attachmentFile(id, "payment") != null || o.optBoolean("hasPayment", false),
                    hasInvoice = attachmentFile(id, "invoice") != null || o.optBoolean("hasInvoice", false),
                    updatedAtMs = System.currentTimeMillis(),
                )
                recMap[id] = rec
                importedRecs++
            }
        }

        val conArr = lf.optJSONObject("contacts_list")?.optJSONArray("data")
            ?: lf.optJSONObject("contacts")?.optJSONArray("data")
        if (conArr != null) {
            for (i in 0 until conArr.length()) {
                val o = conArr.optJSONObject(i) ?: continue
                val id = o.optString("id").ifBlank { UUID.randomUUID().toString() }
                conMap[id] = VergiContact(
                    id = id,
                    name = o.optString("name"),
                    nif = o.optString("nif"),
                    updatedAtMs = System.currentTimeMillis(),
                )
                importedCons++
            }
        }

        save(recMap.values.sortedByDescending { "${it.date} ${it.time}" }, conMap.values.toList())
        return importedRecs to importedCons
    }

    /** Exports a Vergi-compatible v1 JSON backup (records, contacts, and all PDF/image attachments) for saving to local disk. */
    fun exportVergiBackupJson(): String {
        val (records, contacts) = load()
        val lf = JSONObject()

        val recArr = JSONArray()
        records.forEach { r ->
            recArr.put(
                JSONObject()
                    .put("id", r.id)
                    .put("name", r.name)
                    .put("nif", r.nif)
                    .put("price", r.price)
                    .put("currency", r.currency)
                    .put("date", r.date)
                    .put("time", r.time)
                    .put("notes", r.notes)
                    .put("hasNotice", r.hasNotice)
                    .put("hasPayment", r.hasPayment)
                    .put("hasInvoice", r.hasInvoice),
            )
            listOf("notice" to "notice", "payment" to "payment", "invoice" to "image").forEach { (kind, blobKind) ->
                val file = attachmentFile(r.id, kind)
                if (file != null && file.isFile) {
                    val mime = if (file.extension == "pdf") "application/pdf" else "image/${file.extension}"
                    val b64 = Base64.encodeToString(file.readBytes(), Base64.NO_WRAP)
                    lf.put("blob_${r.id}_$blobKind", JSONObject().put("t", "blob").put("mime", mime).put("data", b64))
                }
            }
        }
        lf.put("records_list", JSONObject().put("t", "v").put("data", recArr))

        val conArr = JSONArray()
        contacts.forEach { c ->
            conArr.put(JSONObject().put("id", c.id).put("name", c.name).put("nif", c.nif))
        }
        lf.put("contacts_list", JSONObject().put("t", "v").put("data", conArr))

        return JSONObject()
            .put("version", 1)
            .put("exportedAt", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).format(Date()))
            .put("localforage", lf)
            .toString()
    }

    fun exportEcosystemJson(): JSONObject {
        val (records, contacts) = load()
        return encodeState(records, contacts, includeAttachments = true)
    }

    fun importEcosystemJson(obj: JSONObject): Int {
        val (inRecs, inCons) = decodeState(obj)
        val (curRecs, curCons) = load()
        val recMap = curRecs.associateByTo(LinkedHashMap()) { it.id }
        val conMap = curCons.associateByTo(LinkedHashMap()) { it.id }
        var merged = 0
        val winnerIds = HashSet<String>()
        for (r in inRecs) {
            if (com.metrowin.launcher.ecosystem.SyncTombstones.isDeleted(context, "vergi_rec", r.id, r.updatedAtMs)) continue
            val prev = recMap[r.id]
            if (prev == null || r.updatedAtMs > prev.updatedAtMs) {
                recMap[r.id] = r
                winnerIds += r.id
                merged++
            }
        }
        val blobs = obj.optJSONObject("blobs")
        if (blobs != null && winnerIds.isNotEmpty()) {
            blobs.keys().forEach { key ->
                val parts = key.split("|")
                if (parts.size == 2 && parts[0] in winnerIds) {
                    val b = blobs.optJSONObject(key)
                    val data = b?.optString("data").orEmpty()
                    val mime = b?.optString("mime").orEmpty()
                    if (data.isNotBlank()) {
                        runCatching { Base64.decode(data, Base64.DEFAULT) }.getOrNull()?.let { bytes ->
                            saveAttachmentBytes(parts[0], parts[1], bytes, mime)
                        }
                    }
                }
            }
        }
        for (id in winnerIds) {
            recMap[id]?.let { r ->
                recMap[id] = r.copy(
                    hasNotice = attachmentFile(r.id, "notice") != null || r.hasNotice,
                    hasPayment = attachmentFile(r.id, "payment") != null || r.hasPayment,
                    hasInvoice = attachmentFile(r.id, "invoice") != null || r.hasInvoice,
                )
            }
        }
        for (c in inCons) {
            if (com.metrowin.launcher.ecosystem.SyncTombstones.isDeleted(context, "vergi_con", c.id, c.updatedAtMs)) continue
            val prev = conMap[c.id]
            if (prev == null || c.updatedAtMs > prev.updatedAtMs) {
                conMap[c.id] = c
                merged++
            }
        }
        val prunedRecs = recMap.values.filter { !com.metrowin.launcher.ecosystem.SyncTombstones.isDeleted(context, "vergi_rec", it.id, it.updatedAtMs) }
        val prunedCons = conMap.values.filter { !com.metrowin.launcher.ecosystem.SyncTombstones.isDeleted(context, "vergi_con", it.id, it.updatedAtMs) }
        val removedLocal = (recMap.size - prunedRecs.size) + (conMap.size - prunedCons.size)
        if (merged > 0 || removedLocal > 0) {
            save(prunedRecs.sortedByDescending { "${it.date} ${it.time}" }, prunedCons, sync = false)
        }
        return merged + removedLocal
    }

    /** Writes a valid minimal OOXML (.xlsx) workbook to `cacheDir/shared/` for sharing/opening in Excel. */
    fun exportExcelXlsx(records: List<VergiRecord>): File {
        val dir = File(context.cacheDir, "shared").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val outFile = File(dir, "Vergi_Report_$stamp.xlsx")

        val rows = buildList {
            add(listOf("Date", "Time", "Name", "NIF", "Amount", "Currency", "Notes", "Notice PDF", "Payment PDF", "Invoice Image"))
            records.forEach { r ->
                add(
                    listOf(
                        r.date,
                        r.time,
                        r.name,
                        r.nif,
                        r.price.toString(),
                        r.currency,
                        r.notes,
                        if (r.hasNotice) "Yes" else "No",
                        if (r.hasPayment) "Yes" else "No",
                        if (r.hasInvoice) "Yes" else "No",
                    ),
                )
            }
        }

        val sheetXml = buildString {
            append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
            append("""<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData>""")
            rows.forEachIndexed { rIdx, cols ->
                val rowNum = rIdx + 1
                append("""<row r="$rowNum">""")
                cols.forEachIndexed { cIdx, value ->
                    val colLetter = ('A' + cIdx)
                    val cellRef = "$colLetter$rowNum"
                    if (rIdx > 0 && cIdx == 4) {
                        val num = value.toDoubleOrNull() ?: 0.0
                        append("""<c r="$cellRef"><v>$num</v></c>""")
                    } else {
                        append("""<c r="$cellRef" t="inlineStr"><is><t>${xmlEsc(value)}</t></is></c>""")
                    }
                }
                append("</row>")
            }
            append("</sheetData></worksheet>")
        }

        ZipOutputStream(FileOutputStream(outFile)).use { zip ->
            fun put(name: String, content: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(content.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            put(
                "[Content_Types].xml",
                """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
                  <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
                  <Default Extension="xml" ContentType="application/xml"/>
                  <Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>
                  <Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>
                </Types>""".trimIndent(),
            )
            put(
                "_rels/.rels",
                """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/>
                </Relationships>""".trimIndent(),
            )
            put(
                "xl/_rels/workbook.xml.rels",
                """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/>
                </Relationships>""".trimIndent(),
            )
            put(
                "xl/workbook.xml",
                """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
                  <sheets><sheet name="Vergi" sheetId="1" r:id="rId1"/></sheets>
                </workbook>""".trimIndent(),
            )
            put("xl/worksheets/sheet1.xml", sheetXml)
        }
        return outFile
    }

    private fun decodeBlob(obj: JSONObject?): Pair<ByteArray, String>? {
        val b64 = obj?.optString("data")?.takeIf { it.isNotBlank() } ?: return null
        val bytes = runCatching { Base64.decode(b64, Base64.DEFAULT) }.getOrNull() ?: return null
        return bytes to obj.optString("mime")
    }

    private fun encodeState(records: List<VergiRecord>, contacts: List<VergiContact>, includeAttachments: Boolean): JSONObject {
        val recArr = JSONArray()
        val blobs = JSONObject()
        records.forEach { r ->
            recArr.put(
                JSONObject()
                    .put("id", r.id)
                    .put("name", r.name)
                    .put("nif", r.nif)
                    .put("price", r.price)
                    .put("currency", r.currency)
                    .put("date", r.date)
                    .put("time", r.time)
                    .put("notes", r.notes)
                    .put("hasNotice", r.hasNotice)
                    .put("hasPayment", r.hasPayment)
                    .put("hasInvoice", r.hasInvoice)
                    .put("updatedAtMs", r.updatedAtMs),
            )
            if (includeAttachments) {
                listOf("notice", "payment", "invoice").forEach { kind ->
                    val file = attachmentFile(r.id, kind)
                    if (file != null && file.length() <= 4 * 1024 * 1024) {
                        val mime = if (file.extension == "pdf") "application/pdf" else "image/${file.extension}"
                        val b64 = Base64.encodeToString(file.readBytes(), Base64.NO_WRAP)
                        blobs.put("${r.id}|$kind", JSONObject().put("mime", mime).put("data", b64))
                    }
                }
            }
        }
        val conArr = JSONArray()
        contacts.forEach { c ->
            conArr.put(
                JSONObject()
                    .put("id", c.id)
                    .put("name", c.name)
                    .put("nif", c.nif)
                    .put("updatedAtMs", c.updatedAtMs),
            )
        }
        return JSONObject()
            .put("records", recArr)
            .put("contacts", conArr)
            .apply { if (includeAttachments && blobs.length() > 0) put("blobs", blobs) }
    }

    private fun decodeState(root: JSONObject): Pair<List<VergiRecord>, List<VergiContact>> {
        val recArr = root.optJSONArray("records")
        val records = buildList {
            if (recArr != null) {
                for (i in 0 until recArr.length()) {
                    val o = recArr.optJSONObject(i) ?: continue
                    val id = o.optString("id").ifBlank { continue }
                    add(
                        VergiRecord(
                            id = id,
                            name = o.optString("name"),
                            nif = o.optString("nif"),
                            price = o.optDouble("price", 0.0),
                            currency = o.optString("currency").ifBlank { "TRY" },
                            date = o.optString("date"),
                            time = o.optString("time"),
                            notes = o.optString("notes"),
                            hasNotice = o.optBoolean("hasNotice", false),
                            hasPayment = o.optBoolean("hasPayment", false),
                            hasInvoice = o.optBoolean("hasInvoice", false),
                            updatedAtMs = o.optLong("updatedAtMs", 0L),
                        ),
                    )
                }
            }
        }
        val conArr = root.optJSONArray("contacts")
        val contacts = buildList {
            if (conArr != null) {
                for (i in 0 until conArr.length()) {
                    val o = conArr.optJSONObject(i) ?: continue
                    val id = o.optString("id").ifBlank { continue }
                    add(
                        VergiContact(
                            id = id,
                            name = o.optString("name"),
                            nif = o.optString("nif"),
                            updatedAtMs = o.optLong("updatedAtMs", 0L),
                        ),
                    )
                }
            }
        }
        return records to contacts
    }

    private fun safeId(id: String): String = id.replace(Regex("[^a-zA-Z0-9._-]"), "_")

    private fun xmlEsc(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
}
