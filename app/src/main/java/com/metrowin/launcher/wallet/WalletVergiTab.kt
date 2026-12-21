package com.metrowin.launcher.wallet

import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import com.metrowin.launcher.ui.actioncenter.MetroToast
import com.metrowin.launcher.ui.anim.metroPress
import com.metrowin.launcher.ui.components.AppBar
import com.metrowin.launcher.ui.components.AppBarItem
import com.metrowin.launcher.ui.components.DialogFrame
import com.metrowin.launcher.ui.components.Mark
import com.metrowin.launcher.ui.components.MetroButton
import com.metrowin.launcher.ui.components.MetroText
import com.metrowin.launcher.ui.components.MetroTextField
import com.metrowin.launcher.ui.components.MetroType
import com.metrowin.launcher.ui.components.Spacing
import com.metrowin.launcher.ui.pages.PageNote
import com.metrowin.launcher.ui.theme.LocalAccent
import com.metrowin.launcher.ui.theme.LocalMetroColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

private val VERGI_CURRENCIES = listOf("TRY", "USD", "EUR", "DZD", "TND")

@Composable
internal fun VergiRecordsTab(
    store: VergiStore,
    records: List<VergiRecord>,
    contacts: List<VergiContact>,
    onUpdate: (List<VergiRecord>, List<VergiContact>) -> Unit,
    editingPrefill: VergiContact? = null,
    onClearPrefill: () -> Unit = {},
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = LocalMetroColors.current
    val accent = LocalAccent.current

    var query by remember { mutableStateOf("") }
    var viewing by remember { mutableStateOf<VergiRecord?>(null) }
    var editing by remember { mutableStateOf<VergiRecord?>(null) }
    var previewImageFile by remember { mutableStateOf<File?>(null) }
    var showTgSettings by remember { mutableStateOf(false) }

    androidx.compose.runtime.LaunchedEffect(Unit) {
        VergiTelegram.flushAsync(context)
    }

    if (editingPrefill != null && editing == null) {
        editing = VergiRecord(name = editingPrefill.name, nif = editingPrefill.nif)
        onClearPrefill()
    }

    val importBackupLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    val raw = context.contentResolver.openInputStream(uri)?.bufferedReader()?.readText()
                        ?: error("Cannot read file")
                    val counts = store.importVergiBackupJson(raw)
                    val reloaded = store.load()
                    counts to reloaded
                }
            }
            res.onSuccess { (counts, reloaded) ->
                onUpdate(reloaded.first, reloaded.second)
                MetroToast.show(context, "Imported ${counts.first} records, ${counts.second} contacts")
            }.onFailure { err ->
                MetroToast.show(context, err.message ?: "Import failed")
            }
        }
    }

    val exportBackupLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    val json = store.exportVergiBackupJson()
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(json.toByteArray(Charsets.UTF_8))
                    } ?: error("Cannot write file")
                }
            }
            res.onSuccess {
                MetroToast.show(context, "Backup saved to disk")
            }.onFailure { err ->
                MetroToast.show(context, err.message ?: "Backup export failed")
            }
        }
    }

    val filtered = remember(records, query) {
        val q = query.trim().lowercase()
        if (q.isEmpty()) records else records.filter {
            it.name.lowercase().contains(q) || it.nif.lowercase().contains(q) || it.notes.lowercase().contains(q)
        }
    }

    val totalsByCurrency = remember(filtered) {
        filtered.groupBy { it.currency }.mapValues { (_, list) -> list.sumOf { it.price } }
    }

    fun openFile(file: File, mime: String) {
        runCatching {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(intent, file.name))
        }.onFailure {
            MetroToast.show(context, "No app found to open ${file.name}")
        }
    }

    fun shareExcel() {
        if (filtered.isEmpty()) {
            MetroToast.show(context, "No records to export")
            return
        }
        scope.launch {
            val res = withContext(Dispatchers.IO) { runCatching { store.exportExcelXlsx(filtered) } }
            res.onSuccess { file ->
                val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                context.startActivity(Intent.createChooser(intent, "Export Vergi Excel"))
            }.onFailure {
                MetroToast.show(context, "Excel export failed")
            }
        }
    }

    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            Column(Modifier.weight(1f).padding(horizontal = Spacing.Page)) {
                MetroTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = "search name or NIF...",
                modifier = Modifier.padding(top = 6.dp),
            )
            if (totalsByCurrency.isNotEmpty()) {
                LazyRow(
                    modifier = Modifier.padding(vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    items(totalsByCurrency.entries.toList()) { (curr, sum) ->
                        MetroText(
                            text = "${"%.2f".format(Locale.US, sum)} $curr",
                            size = MetroType.Note,
                            weight = FontWeight.SemiBold,
                            color = accent,
                        )
                    }
                }
            }
            if (filtered.isEmpty()) {
                PageNote("No tax records yet. Tap + add or import a Vergi JSON backup.")
            } else {
                LazyColumn(
                    Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(filtered, key = { it.id }) { rec ->
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .background(colors.surface)
                                .border(1.dp, colors.subtle.copy(alpha = 0.25f))
                                .metroPress(onClick = { viewing = rec })
                                .padding(12.dp),
                        ) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                MetroText(
                                    rec.name.ifBlank { "Unnamed" },
                                    size = MetroType.Lead,
                                    weight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    modifier = Modifier.weight(1f).padding(end = 8.dp),
                                )
                                MetroText(
                                    "${"%.2f".format(Locale.US, rec.price)} ${rec.currency}",
                                    size = MetroType.Lead,
                                    weight = FontWeight.SemiBold,
                                    color = accent,
                                )
                            }
                            Row(
                                Modifier.fillMaxWidth().padding(top = 4.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                MetroText(
                                    "NIF: ${rec.nif.ifBlank { "—" }} · ${rec.date}",
                                    size = MetroType.Caption,
                                    color = colors.subtle,
                                )
                                val badges = buildList {
                                    if (rec.hasNotice) add("notice")
                                    if (rec.hasPayment) add("payment")
                                    if (rec.hasInvoice) add("img")
                                }.joinToString(" · ")
                                if (badges.isNotEmpty()) {
                                    MetroText(badges, size = MetroType.Caption, color = accent)
                                }
                            }
                        }
                    }
                    item { Spacer(Modifier.height(12.dp)) }
                }
            }
        }

        AppBar(
            items = listOf(
                AppBarItem(Mark.Add, "add") { editing = VergiRecord() },
                AppBarItem(Mark.Upload, "backup") {
                    val stamp = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
                    exportBackupLauncher.launch("Vergi_Backup_$stamp.json")
                },
                AppBarItem(Mark.Download, "import") {
                    importBackupLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
                },
                AppBarItem(Mark.Gear, "telegram") { showTgSettings = true },
            ),
            menu = listOf(
                AppBarItem(Mark.Share, "export excel") { shareExcel() },
            ),
        )
    }

    viewing?.let { rec ->
        DialogFrame(onCancel = { viewing = null }, title = rec.name.ifBlank { "Vergi Record" }) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                MetroText("NIF: ${rec.nif.ifBlank { "—" }}", size = MetroType.Body)
                MetroText(
                    "Amount: ${"%.2f".format(Locale.US, rec.price)} ${rec.currency}",
                    size = MetroType.Lead,
                    weight = FontWeight.SemiBold,
                    color = accent,
                )
                MetroText("Date: ${rec.date} ${rec.time}", size = MetroType.Note, color = colors.subtle)
                if (rec.notes.isNotBlank()) {
                    MetroText(rec.notes, size = MetroType.Body, maxLines = Int.MAX_VALUE)
                }
                val noticeFile = remember(rec.id, rec.hasNotice) { store.attachmentFile(rec.id, "notice") }
                val paymentFile = remember(rec.id, rec.hasPayment) { store.attachmentFile(rec.id, "payment") }
                val invoiceFile = remember(rec.id, rec.hasInvoice) { store.attachmentFile(rec.id, "invoice") }

                if (noticeFile != null) {
                    MetroButton("open notice pdf", Modifier.fillMaxWidth()) {
                        openFile(noticeFile, "application/pdf")
                    }
                }
                if (paymentFile != null) {
                    MetroButton("open payment pdf", Modifier.fillMaxWidth()) {
                        openFile(paymentFile, "application/pdf")
                    }
                }
                if (invoiceFile != null) {
                    MetroButton("view invoice image", Modifier.fillMaxWidth()) {
                        previewImageFile = invoiceFile
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    MetroButton("edit", Modifier.weight(1f)) {
                        viewing = null
                        editing = rec
                    }
                    MetroButton("delete", Modifier.weight(1f)) {
                        store.deleteAllAttachments(rec.id)
                        val next = records.filter { it.id != rec.id }
                        store.save(next, contacts)
                        onUpdate(next, contacts)
                        VergiTelegram.enqueueAction(context, "🗑️ <b>Deleted Record</b>", rec)
                        viewing = null
                        MetroToast.show(context, "Deleted")
                    }
                }
            }
        }
    }

    previewImageFile?.let { file ->
        val bmp = remember(file) { BitmapFactory.decodeFile(file.absolutePath)?.asImageBitmap() }
        DialogFrame(onCancel = { previewImageFile = null }, title = "Invoice Image") {
            if (bmp != null) {
                Image(
                    bitmap = bmp,
                    contentDescription = "Invoice",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp),
                )
            } else {
                PageNote("Cannot decode image")
            }
        }
    }

    editing?.let { initial ->
        VergiEditDialog(
            store = store,
            initial = initial,
            contacts = contacts,
            onSave = { saved ->
                val isEdit = records.any { it.id == saved.id }
                val next = if (isEdit) {
                    records.map { if (it.id == saved.id) saved else it }
                } else {
                    listOf(saved) + records
                }
                store.save(next, contacts)
                onUpdate(next, contacts)
                VergiTelegram.enqueueAction(
                    context,
                    if (isEdit) "✏️ <b>Updated Record</b>" else "🆕 <b>New Record</b>",
                    saved,
                )
                editing = null
            },
            onCancel = { editing = null },
        )
    }

    if (showTgSettings) {
        val cfg = remember { VergiTelegram.readConfig(context) }
        var token by remember { mutableStateOf(cfg.token) }
        var chatId by remember { mutableStateOf(cfg.chatId) }
        val pending = VergiTelegram.pendingCount(context)
        DialogFrame(onCancel = { showTgSettings = false }, title = "Vergi Telegram") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                MetroText("Queue: $pending pending", size = MetroType.Note, color = colors.subtle)
                MetroTextField(token, { token = it }, "Telegram Bot Token")
                MetroTextField(chatId, { chatId = it }, "Channel / Chat ID")
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    MetroButton("save", Modifier.weight(1f)) {
                        VergiTelegram.saveConfig(context, token, chatId)
                        MetroToast.show(context, "Telegram settings saved")
                        showTgSettings = false
                    }
                    MetroButton("send report", Modifier.weight(1f)) {
                        VergiTelegram.saveConfig(context, token, chatId)
                        VergiTelegram.enqueueSummaryReport(context, records)
                        MetroToast.show(context, "Report queued for Telegram")
                    }
                }
                if (pending > 0) {
                    MetroButton("clear queue ($pending)", Modifier.fillMaxWidth()) {
                        VergiTelegram.clearQueue(context)
                        MetroToast.show(context, "Queue cleared")
                        showTgSettings = false
                    }
                }
            }
        }
    }
    }
}

@Composable
private fun VergiEditDialog(
    store: VergiStore,
    initial: VergiRecord,
    contacts: List<VergiContact>,
    onSave: (VergiRecord) -> Unit,
    onCancel: () -> Unit,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val accent = LocalAccent.current
    val colors = LocalMetroColors.current

    var name by remember { mutableStateOf(initial.name) }
    var nif by remember { mutableStateOf(initial.nif) }
    var priceText by remember { mutableStateOf(if (initial.price > 0) initial.price.toString() else "") }
    var currency by remember { mutableStateOf(initial.currency) }
    var date by remember { mutableStateOf(initial.date) }
    var time by remember { mutableStateOf(initial.time) }
    var notes by remember { mutableStateOf(initial.notes) }

    var hasNotice by remember { mutableStateOf(initial.hasNotice || store.attachmentFile(initial.id, "notice") != null) }
    var hasPayment by remember { mutableStateOf(initial.hasPayment || store.attachmentFile(initial.id, "payment") != null) }
    var hasInvoice by remember { mutableStateOf(initial.hasInvoice || store.attachmentFile(initial.id, "invoice") != null) }

    val pickNotice = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && store.saveAttachmentFromUri(initial.id, "notice", uri, "application/pdf")) {
            hasNotice = true
            MetroToast.show(context, "Notice PDF attached")
        }
    }
    val pickPayment = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && store.saveAttachmentFromUri(initial.id, "payment", uri, "application/pdf")) {
            hasPayment = true
            MetroToast.show(context, "Payment PDF attached")
        }
    }
    val pickInvoice = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && store.saveAttachmentFromUri(initial.id, "invoice", uri)) {
            hasInvoice = true
            MetroToast.show(context, "Invoice image attached")
        }
    }

    DialogFrame(onCancel = onCancel, title = if (initial.name.isBlank()) "New Vergi Record" else "Edit Vergi Record") {
        Column(
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (contacts.isNotEmpty()) {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(contacts, key = { it.id }) { c ->
                        Box(
                            Modifier
                                .border(1.dp, accent)
                                .clickable { name = c.name; nif = c.nif }
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                        ) {
                            MetroText(c.name, size = MetroType.Caption, color = accent)
                        }
                    }
                }
            }
            MetroTextField(name, { name = it }, "Name / Company")
            MetroTextField(nif, { nif = it }, "NIF")
            MetroTextField(priceText, { priceText = it }, "Amount", keyboardType = KeyboardType.Decimal)
            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                items(VERGI_CURRENCIES) { c ->
                    val sel = currency == c
                    Box(
                        Modifier
                            .background(if (sel) accent else colors.surface)
                            .clickable { currency = c }
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                    ) {
                        MetroText(c, size = MetroType.Caption, color = if (sel) colors.tileContent else colors.foreground)
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MetroTextField(date, { date = it }, "Date (YYYY-MM-DD)", Modifier.weight(1f))
                MetroTextField(time, { time = it }, "Time", Modifier.weight(0.6f))
            }
            MetroTextField(notes, { notes = it }, "Notes")

            MetroButton(if (hasNotice) "notice pdf: attached ✓" else "attach notice pdf", Modifier.fillMaxWidth()) {
                pickNotice.launch(arrayOf("application/pdf"))
            }
            MetroButton(if (hasPayment) "payment pdf: attached ✓" else "attach payment pdf", Modifier.fillMaxWidth()) {
                pickPayment.launch(arrayOf("application/pdf"))
            }
            MetroButton(if (hasInvoice) "invoice image: attached ✓" else "attach invoice image", Modifier.fillMaxWidth()) {
                pickInvoice.launch(arrayOf("image/*"))
            }

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MetroButton("save", Modifier.weight(1f)) {
                    val amount = priceText.replace(',', '.').toDoubleOrNull() ?: 0.0
                    if (name.isBlank()) {
                        MetroToast.show(context, "Enter a name")
                        return@MetroButton
                    }
                    onSave(
                        initial.copy(
                            name = name.trim(),
                            nif = nif.trim(),
                            price = amount,
                            currency = currency,
                            date = date.trim(),
                            time = time.trim(),
                            notes = notes.trim(),
                            hasNotice = hasNotice,
                            hasPayment = hasPayment,
                            hasInvoice = hasInvoice,
                            updatedAtMs = System.currentTimeMillis(),
                        ),
                    )
                }
                MetroButton("cancel", Modifier.weight(1f), onClick = onCancel)
            }
        }
    }
}

@Composable
internal fun VergiContactsTab(
    store: VergiStore,
    records: List<VergiRecord>,
    contacts: List<VergiContact>,
    onUpdate: (List<VergiRecord>, List<VergiContact>) -> Unit,
    onCreateRecordFor: (VergiContact) -> Unit,
) {
    val colors = LocalMetroColors.current
    val accent = LocalAccent.current
    var adding by remember { mutableStateOf(false) }

    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            Column(Modifier.weight(1f).padding(horizontal = Spacing.Page)) {
            if (contacts.isEmpty()) {
                PageNote("No registered NIF contacts yet. Tap + add.")
            } else {
                LazyColumn(
                    Modifier.fillMaxSize().padding(top = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(contacts, key = { it.id }) { c ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .background(colors.surface)
                                .border(1.dp, colors.subtle.copy(alpha = 0.25f))
                                .clickable { onCreateRecordFor(c) }
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(Modifier.weight(1f)) {
                                MetroText(c.name, size = MetroType.Lead, weight = FontWeight.SemiBold, maxLines = 1)
                                MetroText("NIF: ${c.nif.ifBlank { "—" }}", size = MetroType.Caption, color = colors.subtle)
                            }
                            MetroText(
                                "delete",
                                size = MetroType.Caption,
                                color = accent,
                                modifier = Modifier.clickable {
                                    val next = contacts.filter { it.id != c.id }
                                    store.save(records, next)
                                    onUpdate(records, next)
                                }.padding(8.dp),
                            )
                        }
                    }
                }
            }
        }
        AppBar(
            items = listOf(AppBarItem(Mark.Add, "add contact") { adding = true }),
        )
    }

    if (adding) {
        var name by remember { mutableStateOf("") }
        var nif by remember { mutableStateOf("") }
        DialogFrame(onCancel = { adding = false }, title = "New Contact") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                MetroTextField(name, { name = it }, "Name / Company")
                MetroTextField(nif, { nif = it }, "NIF")
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    MetroButton("save", Modifier.weight(1f)) {
                        if (name.isNotBlank()) {
                            val next = contacts + VergiContact(name = name.trim(), nif = nif.trim())
                            store.save(records, next)
                            onUpdate(records, next)
                            adding = false
                        }
                    }
                    MetroButton("cancel", Modifier.weight(1f)) { adding = false }
                }
            }
        }
    }
    }
}

@Composable
internal fun SharedVergiDialog(
    store: VergiStore,
    sharedUri: Uri,
    sharedMime: String,
    records: List<VergiRecord>,
    contacts: List<VergiContact>,
    onSaved: (List<VergiRecord>) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val accent = LocalAccent.current
    val colors = LocalMetroColors.current
    val isPdf = sharedMime.contains("pdf", ignoreCase = true)

    var attachKind by remember { mutableStateOf(if (isPdf) "notice" else "invoice") }
    var name by remember { mutableStateOf("") }
    var nif by remember { mutableStateOf("") }
    var priceText by remember { mutableStateOf("") }
    var currency by remember { mutableStateOf("TRY") }

    DialogFrame(onCancel = onDismiss, title = "Attach Shared File") {
        Column(
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            MetroText("Attach as:", size = MetroType.Note, color = colors.subtle)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("notice" to "Notice PDF", "payment" to "Payment PDF", "invoice" to "Invoice Img").forEach { (k, label) ->
                    val sel = attachKind == k
                    Box(
                        Modifier
                            .weight(1f)
                            .background(if (sel) accent else colors.surface)
                            .clickable { attachKind = k }
                            .padding(vertical = 8.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        MetroText(label, size = MetroType.Caption, color = if (sel) colors.tileContent else colors.foreground)
                    }
                }
            }
            if (contacts.isNotEmpty()) {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(contacts, key = { it.id }) { c ->
                        Box(
                            Modifier
                                .border(1.dp, accent)
                                .clickable { name = c.name; nif = c.nif }
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                        ) {
                            MetroText(c.name, size = MetroType.Caption, color = accent)
                        }
                    }
                }
            }
            MetroTextField(name, { name = it }, "Name / Company")
            MetroTextField(nif, { nif = it }, "NIF")
            MetroTextField(priceText, { priceText = it }, "Amount", keyboardType = KeyboardType.Decimal)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MetroButton("save", Modifier.weight(1f)) {
                    if (name.isBlank()) {
                        MetroToast.show(context, "Enter a name")
                        return@MetroButton
                    }
                    val id = UUID.randomUUID().toString()
                    val ok = store.saveAttachmentFromUri(id, attachKind, sharedUri, sharedMime)
                    val rec = VergiRecord(
                        id = id,
                        name = name.trim(),
                        nif = nif.trim(),
                        price = priceText.replace(',', '.').toDoubleOrNull() ?: 0.0,
                        currency = currency,
                        date = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date()),
                        time = SimpleDateFormat("HH:mm", Locale.US).format(Date()),
                        hasNotice = ok && attachKind == "notice",
                        hasPayment = ok && attachKind == "payment",
                        hasInvoice = ok && attachKind == "invoice",
                    )
                    val next = listOf(rec) + records
                    store.save(next, contacts)
                    onSaved(next)
                    VergiTelegram.enqueueAction(context, "🆕 <b>New Record</b>", rec)
                    MetroToast.show(context, "Saved to Vergi")
                    onDismiss()
                }
                MetroButton("cancel", Modifier.weight(1f), onClick = onDismiss)
            }
        }
    }
}
