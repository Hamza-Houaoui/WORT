package com.metrowin.launcher.wallet

import com.metrowin.launcher.ui.mini.miniPageSide
import android.graphics.BitmapFactory
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.zxing.common.BitMatrix
import com.metrowin.launcher.R
import com.metrowin.launcher.ui.actioncenter.MetroToast
import com.metrowin.launcher.ui.anim.metroPress
import com.metrowin.launcher.ui.components.ConfirmBar
import com.metrowin.launcher.ui.components.AppBarItem
import com.metrowin.launcher.ui.components.Mark
import com.metrowin.launcher.ui.components.MetroButton
import com.metrowin.launcher.ui.components.MetroText
import com.metrowin.launcher.ui.components.MetroTextField
import com.metrowin.launcher.ui.mini.DateTimeDialog
import com.metrowin.launcher.ui.mini.MiniFrame
import com.metrowin.launcher.ui.pages.PageNote
import com.metrowin.launcher.ui.theme.LocalAccent
import com.metrowin.launcher.ui.theme.LocalMetroColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

private val FormatSaver = Saver<CodeFormat, String>(save = { it.name }, restore = { CodeFormat.valueOf(it) })
private val KindSaver = Saver<CardKind, String>(save = { it.name }, restore = { CardKind.valueOf(it) })

/** What the editor found when it tried to draw [code] as [format]. */
private class Checked(val code: String, val format: CodeFormat, val matrix: BitMatrix?)

private const val CHECK_DELAY_MS = 150L

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun CardEdit(initial: Card, prefs: WalletPrefs, today: Long, onSave: (Card) -> Unit, onCancel: () -> Unit) {
    val context = LocalContext.current
    val colors = LocalMetroColors.current
    // What was typed survives a turn of the phone and the death of the process.
    var name by rememberSaveable(initial.id) { mutableStateOf(initial.name) }
    var code by rememberSaveable(initial.id) { mutableStateOf(initial.code) }
    var format by rememberSaveable(initial.id, stateSaver = FormatSaver) { mutableStateOf(initial.format) }
    var kind by rememberSaveable(initial.id, stateSaver = KindSaver) { mutableStateOf(initial.kind) }
    var expiry by rememberSaveable(initial.id) { mutableStateOf(initial.expiry) }
    var note by rememberSaveable(initial.id) { mutableStateOf(initial.note) }
    var color by rememberSaveable(initial.id) { mutableStateOf(initial.color) }
    var subType by rememberSaveable(initial.id) { mutableStateOf(initial.subType) }
    var holder by rememberSaveable(initial.id) { mutableStateOf(initial.holder) }
    var secondaryNumber by rememberSaveable(initial.id) { mutableStateOf(initial.secondaryNumber) }
    var dateText by rememberSaveable(initial.id) { mutableStateOf(initial.dateText) }
    var issuer by rememberSaveable(initial.id) { mutableStateOf(initial.issuer) }
    var photoPath by rememberSaveable(initial.id) { mutableStateOf(initial.photoPath) }
    var logoPath by rememberSaveable(initial.id) { mutableStateOf(initial.logoPath) }
    var surname by rememberSaveable(initial.id) { mutableStateOf(initial.surname) }
    var birthDate by rememberSaveable(initial.id) { mutableStateOf(initial.birthDate) }
    var gender by rememberSaveable(initial.id) { mutableStateOf(initial.gender) }
    var nationality by rememberSaveable(initial.id) { mutableStateOf(initial.nationality) }
    var fatherName by rememberSaveable(initial.id) { mutableStateOf(initial.fatherName) }
    var motherName by rememberSaveable(initial.id) { mutableStateOf(initial.motherName) }
    var address by rememberSaveable(initial.id) { mutableStateOf(initial.address) }
    var profession by rememberSaveable(initial.id) { mutableStateOf(initial.profession) }
    var issueDate by rememberSaveable(initial.id) { mutableStateOf(initial.issueDate) }
    var bloodType by rememberSaveable(initial.id) { mutableStateOf(initial.bloodType) }
    var licenseClasses by rememberSaveable(initial.id) { mutableStateOf(initial.licenseClasses) }
    var picking by remember { mutableStateOf(false) }
    var scanning by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val trimmed = code.trim()
    val isBarcodeKind = kind == CardKind.Loyalty || kind == CardKind.Ticket || kind == CardKind.Other
    // The code is drawn off the main thread, a moment after the last key: a long code in PDF417 is not made at every letter.
    val checked by produceState<Checked?>(null, trimmed, format, isBarcodeKind) {
        if (!isBarcodeKind) {
            value = Checked(trimmed, format, null)
        } else {
            delay(CHECK_DELAY_MS)
            value = withContext(Dispatchers.Default) { Checked(trimmed, format, trimmed.takeIf { it.isNotBlank() && it.length <= Wallet.MAX_CODE }?.let { Wallet.matrix(it, format) }) }
        }
    }
    val settled = checked?.let { it.code == trimmed && it.format == format } == true
    val matrix = checked?.matrix
    val valid = name.isNotBlank() && trimmed.isNotBlank() && (!isBarcodeKind || (settled && matrix != null))
    BackHandler { onCancel() }
    val picture = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        scope.launch {
            val found = withContext(Dispatchers.IO) {
                runCatching { context.contentResolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it) }?.let { Wallet.read(it) } }.getOrNull()
            }
            if (found == null) MetroToast.show(context, R.string.wal_picture_failed) else { code = found.first; format = found.second }
        }
    }
    val pickLogo = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        scope.launch {
            val path = withContext(Dispatchers.IO) { WalletMedia.savePickedImage(context, uri, maxDim = 256) }
            if (path != null) logoPath = path else MetroToast.show(context, R.string.wal_picture_failed)
        }
    }
    val pickPhoto = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        scope.launch {
            val path = withContext(Dispatchers.IO) { WalletMedia.savePickedImage(context, uri, maxDim = 1024) }
            if (path != null) photoPath = path else MetroToast.show(context, R.string.wal_picture_failed)
        }
    }
    val sections = prefs.preview.on
    MiniFrame {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).miniPageSide(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            MetroText(stringResource(if (initial.name.isEmpty() && initial.code.isEmpty()) R.string.wal_new else R.string.notes_edit), size = 34.sp, modifier = Modifier.padding(top = 14.dp))
            // The card as it will look in the list, changing while it is typed.
            if (sections) {
                WalletTile(
                    initial.copy(name = name.trim(), code = trimmed, format = format, kind = kind, expiry = expiry, color = color), today, stacked = false, whole = true, index = 0, prefs = prefs,
                    tag = "wal:preview", onClick = {},
                )
            }
            SectionTitle(stringResource(R.string.wal_sec_card), sections)
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) { items(CardKind.entries) { k -> WalletChip(stringResource(kindName(k)), kind == k, "wal:edit:kind:${k.name}") { kind = k } } }
            MetroTextField(
                name,
                { name = it.take(Wallet.MAX_NAME) },
                when (kind) {
                    CardKind.Bank -> "Bank / Card name (e.g. Ziraat)"
                    CardKind.Id -> "Card title (e.g. National ID)"
                    CardKind.DriverLicense -> "Title (e.g. Driving Licence)"
                    CardKind.Document -> "Document title (e.g. Diploma, Tax Card)"
                    else -> stringResource(R.string.wallet_name)
                },
                Modifier.testTag("wal:edit:name"),
            )
            when (kind) {
                CardKind.Bank -> {
                    val detected = Wallet.detectBankBrand(code)
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(listOf("Visa", "Mastercard", "Amex", "Troy", "Other")) { brand ->
                            val selected = subType.equals(brand, true) || (subType.isBlank() && detected.equals(brand, true))
                            WalletChip(brand, selected, "wal:edit:brand:$brand") { subType = brand }
                        }
                    }
                    MetroTextField(holder, { holder = it.take(80) }, "Cardholder name", Modifier.testTag("wal:edit:holder"))
                    MetroTextField(code, { code = it.take(32) }, "Card number", Modifier.testTag("wal:edit:code"))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        MetroTextField(dateText, { dateText = it.take(10) }, "MM/YY", Modifier.weight(1f))
                        MetroTextField(secondaryNumber, { secondaryNumber = it.take(6) }, "CVV / CCV", Modifier.weight(1f))
                    }
                    if (detected.isNotEmpty()) PageNote("Detected brand: $detected")
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        MetroButton(if (logoPath.isEmpty()) "pick logo" else "change logo", Modifier.weight(1f)) { pickLogo.launch("image/*") }
                        if (logoPath.isNotEmpty()) MetroButton("clear logo") { logoPath = "" }
                    }
                }
                CardKind.Id -> {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(listOf("ID", "Passport", "Driver License", "Other")) { st ->
                            WalletChip(st, subType.equals(st, true), "wal:edit:sub:$st") { subType = st }
                        }
                    }
                    MetroTextField(code, { code = it.take(64) }, "ID / TC / Passport number", Modifier.testTag("wal:edit:code"))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        MetroTextField(surname, { surname = it.take(80) }, "Surname", Modifier.weight(1f))
                        MetroTextField(holder, { holder = it.take(80) }, "Given name(s)", Modifier.weight(1f).testTag("wal:edit:holder"))
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        MetroTextField(birthDate, { birthDate = it.take(32) }, "Birth date (DD.MM.YYYY)", Modifier.weight(1f))
                        MetroTextField(gender, { gender = it.take(24) }, "Gender (M / F)", Modifier.weight(0.6f))
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        MetroTextField(secondaryNumber, { secondaryNumber = it.take(64) }, "Serial / Document No", Modifier.weight(1f).testTag("wal:edit:serial"))
                        MetroTextField(nationality, { nationality = it.take(40) }, "Nationality (e.g. TUR / TUN)", Modifier.weight(1f))
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        MetroTextField(dateText, { dateText = it.take(32) }, "Valid until", Modifier.weight(1f))
                        MetroTextField(issuer, { issuer = it.take(80) }, "Issued by / Country", Modifier.weight(1f))
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        MetroTextField(fatherName, { fatherName = it.take(80) }, "Father's name", Modifier.weight(1f))
                        MetroTextField(motherName, { motherName = it.take(80) }, "Mother's name", Modifier.weight(1f))
                    }
                    MetroTextField(address, { address = it.take(160) }, "Address")
                    MetroTextField(profession, { profession = it.take(80) }, "Profession / Job")
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        MetroButton(if (photoPath.isEmpty()) "personal photo" else "change photo", Modifier.weight(1f)) { pickPhoto.launch("image/*") }
                        MetroButton(if (logoPath.isEmpty()) "pick logo" else "change logo", Modifier.weight(1f)) { pickLogo.launch("image/*") }
                    }
                }
                CardKind.DriverLicense -> {
                    MetroTextField(code, { code = it.take(64) }, "5. Licence Number", Modifier.testTag("wal:edit:code"))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        MetroTextField(surname, { surname = it.take(80) }, "1. Surname", Modifier.weight(1f))
                        MetroTextField(holder, { holder = it.take(80) }, "2. Name", Modifier.weight(1f).testTag("wal:edit:holder"))
                    }
                    MetroTextField(birthDate, { birthDate = it.take(48) }, "3. Date & Place of Birth")
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        MetroTextField(issueDate, { issueDate = it.take(32) }, "4a. Date of Issue", Modifier.weight(1f))
                        MetroTextField(dateText, { dateText = it.take(32) }, "4b. Date of Expiry", Modifier.weight(1f))
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        MetroTextField(issuer, { issuer = it.take(80) }, "4c. Issued By", Modifier.weight(1f))
                        MetroTextField(secondaryNumber, { secondaryNumber = it.take(64) }, "4d. TC / ID No", Modifier.weight(1f).testTag("wal:edit:serial"))
                    }
                    MetroTextField(licenseClasses, { licenseClasses = it.take(64) }, "9. Categories (e.g. B, A1, M)")
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(listOf("M", "A1", "A2", "A", "B1", "B", "C1", "C", "D1", "D", "BE", "CE")) { cls ->
                            val cur = licenseClasses.split(",").map { it.trim().uppercase() }.filter { it.isNotEmpty() }
                            val active = cls in cur
                            WalletChip(cls, active, "wal:edit:cls:$cls") {
                                val next = if (active) cur - cls else cur + cls
                                licenseClasses = next.joinToString(", ")
                            }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        MetroTextField(bloodType, { bloodType = it.take(24) }, "13. Blood Type (e.g. A+)", Modifier.weight(1f))
                        MetroTextField(nationality, { nationality = it.take(16) }, "Country Code (e.g. TR / TN)", Modifier.weight(1f))
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        MetroButton(if (photoPath.isEmpty()) "personal photo" else "change photo", Modifier.weight(1f)) { pickPhoto.launch("image/*") }
                        MetroButton(if (logoPath.isEmpty()) "pick flag / logo" else "change logo", Modifier.weight(1f)) { pickLogo.launch("image/*") }
                    }
                }
                CardKind.Document -> {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(listOf("Diploma", "Tax Card", "Shop Permission", "Government", "Other")) { st ->
                            WalletChip(st, subType.equals(st, true), "wal:edit:sub:$st") { subType = st }
                        }
                    }
                    MetroTextField(holder, { holder = it.take(80) }, "Owner / Holder name", Modifier.testTag("wal:edit:holder"))
                    MetroTextField(code, { code = it.take(64) }, "Document / Tax number", Modifier.testTag("wal:edit:code"))
                    MetroTextField(secondaryNumber, { secondaryNumber = it.take(64) }, "Serial / Reference", Modifier.testTag("wal:edit:serial"))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        MetroTextField(dateText, { dateText = it.take(32) }, "Issue / Expiry date", Modifier.weight(1f))
                        MetroTextField(issuer, { issuer = it.take(80) }, "Authority / School", Modifier.weight(1f))
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        MetroButton(if (photoPath.isEmpty()) "document photo" else "change photo", Modifier.weight(1f)) { pickPhoto.launch("image/*") }
                        MetroButton(if (logoPath.isEmpty()) "pick logo" else "change logo", Modifier.weight(1f)) { pickLogo.launch("image/*") }
                    }
                }
                else -> {
                    MetroTextField(code, { code = it.take(Wallet.MAX_CODE) }, stringResource(R.string.wal_code), Modifier.testTag("wal:edit:code"))
                    MetroButton(stringResource(R.string.wal_from_picture), Modifier.fillMaxWidth().testTag("wal:edit:picture")) { picture.launch("image/*") }
                    MetroButton(stringResource(R.string.wal_scan), Modifier.fillMaxWidth().testTag("wal:edit:scan")) { scanning = true }
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) { items(CodeFormat.entries) { f -> WalletChip(formatName(f), format == f, "wal:edit:format:${f.name}") { format = f } } }
                    if (trimmed.isNotBlank() && settled && matrix == null && name.isNotBlank()) PageNote(stringResource(R.string.wal_format_invalid), Modifier.testTag("wal:edit:invalid"))
                    if (trimmed.isNotBlank() && matrix != null) CodeBars(matrix, trimmed, format, Modifier.fillMaxWidth(0.8f))
                }
            }
            SectionTitle(stringResource(R.string.wal_sec_details), sections)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                WalletChip(
                    if (expiry == 0L) stringResource(R.string.wal_no_expiry) else LocalDate.ofEpochDay(expiry).format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)),
                    expiry != 0L, "wal:edit:expiry",
                ) { picking = true }
                if (expiry != 0L) WalletChip("✕", false, "wal:edit:noexpiry", description = stringResource(R.string.wal_expiry_clear)) { expiry = 0L }
            }
            MetroTextField(note, { note = it.take(Wallet.MAX_NOTE) }, stringResource(R.string.cal_notes_hint), Modifier.testTag("wal:edit:note"), singleLine = false)
            SectionTitle(stringResource(R.string.wal_sec_colour), sections)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                (0..7).forEach { index ->
                    val label = if (index == 0) stringResource(R.string.wal_color_phone) else stringResource(R.string.wal_color_n, index)
                    val base = cardColor(index) ?: LocalAccent.current
                    val ring = inkFor(base)
                    Box(
                        Modifier.size(SWATCH).testTag("wal:edit:color:$index")
                            .semantics { role = Role.RadioButton; selected = color == index; contentDescription = label }
                            .metroPress(onClick = { color = index }).background(base)
                            .border(if (color == index) 3.dp else 0.dp, colors.foreground),
                        contentAlignment = Alignment.Center,
                    ) {
                        // The colour of the phone follows the accent the user picks: a ring says it is not one fixed colour.
                        if (index == 0) Canvas(Modifier.size(16.dp)) { drawCircle(ring, style = Stroke(2.dp.toPx()), center = Offset(size.width / 2, size.height / 2), radius = size.minDimension / 2) }
                    }
                }
            }
            var hexInput by rememberSaveable(initial.id) {
                mutableStateOf(if ((color ushr 24) != 0) String.format("#%06X", color and 0xFFFFFF) else "")
            }
            MetroTextField(
                hexInput,
                { raw ->
                    val clean = raw.take(7)
                    hexInput = clean
                    val hex = clean.removePrefix("#")
                    if (hex.length == 6) {
                        hex.toLongOrNull(16)?.let { rgb -> color = (0xFF000000L or rgb).toInt() }
                    }
                },
                "Hex color (e.g. #1BA1E2)",
                Modifier.testTag("wal:edit:hex"),
            )
            val hueStops = remember {
                listOf(
                    Color(0xFFE51400), Color(0xFFFA6800), Color(0xFFF0A30A),
                    Color(0xFF60A917), Color(0xFF00ABA9), Color(0xFF1BA1E2),
                    Color(0xFF6A00FF), Color(0xFFD80073),
                )
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                hueStops.forEach { stop ->
                    val argb = stop.value.toInt().let { ((stop.alpha * 255).toInt() shl 24) or ((stop.red * 255).toInt() shl 16) or ((stop.green * 255).toInt() shl 8) or (stop.blue * 255).toInt() }
                    Box(
                        Modifier
                            .weight(1f)
                            .size(28.dp)
                            .background(stop)
                            .border(if (color == argb) 2.5.dp else 0.dp, colors.foreground)
                            .metroPress(onClick = {
                                color = argb
                                hexInput = String.format("#%06X", argb and 0xFFFFFF)
                            }),
                    )
                }
            }
        }
        ConfirmBar(
            onOk = {
                val fixed = if (isBarcodeKind) Wallet.completed(trimmed, format) else trimmed
                if (name.isNotBlank() && trimmed.isNotBlank() && (!isBarcodeKind || Wallet.valid(fixed, format))) {
                    val resolvedSub = if (kind == CardKind.Bank && subType.isBlank()) Wallet.detectBankBrand(fixed) else subType.trim()
                    onSave(
                        initial.copy(
                            name = name.trim(),
                            code = fixed,
                            format = format,
                            kind = kind,
                            expiry = expiry,
                            note = note.trim(),
                            color = color,
                            subType = resolvedSub,
                            holder = holder.trim(),
                            secondaryNumber = secondaryNumber.trim(),
                            dateText = dateText.trim(),
                            issuer = issuer.trim(),
                            photoPath = photoPath,
                            logoPath = logoPath,
                            surname = surname.trim(),
                            birthDate = birthDate.trim(),
                            gender = gender.trim(),
                            nationality = nationality.trim(),
                            fatherName = fatherName.trim(),
                            motherName = motherName.trim(),
                            address = address.trim(),
                            profession = profession.trim(),
                            issueDate = issueDate.trim(),
                            bloodType = bloodType.trim(),
                            licenseClasses = licenseClasses.trim(),
                        ),
                    )
                }
            },
            onCancel = onCancel,
        )
    }
    if (scanning) CodeScanDialog(
        onUse = { text, f -> code = text.take(Wallet.MAX_CODE); format = f; scanning = false }, onCancel = { scanning = false },
        secure = prefs.secure.on, extras = prefs.scanExtras.on, motion = prefs.motion.on,
    )
    if (picking) DateTimeDialog(
        (if (expiry == 0L) LocalDate.now().plusMonths(6) else LocalDate.ofEpochDay(expiry)).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli(), dateOnly = true,
        onChoose = { ms -> expiry = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).toLocalDate().toEpochDay(); picking = false },
        onCancel = { picking = false },
    )
}
