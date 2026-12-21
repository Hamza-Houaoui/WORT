package com.metrowin.launcher.wallet

import android.graphics.Bitmap
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.metrowin.launcher.ui.anim.metroPress
import com.metrowin.launcher.ui.components.MetroButton
import com.metrowin.launcher.ui.components.MetroText
import com.metrowin.launcher.ui.theme.ColorMath
import com.metrowin.launcher.ui.theme.LocalAccent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Interactive 2-sided card simulation (Front / Back flip) for Bank, ID, Document, and Loyalty cards.
 */
@Composable
internal fun WalletSimulatedCard(
    card: Card,
    flipped: Boolean,
    revealed: Boolean,
    onFlip: () -> Unit,
    onToggleReveal: () -> Unit,
    onFullscreenBarcode: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val accent = LocalAccent.current
    val base = cardColor(card.color) ?: accent
    val density = LocalDensity.current.density
    val rotation by animateFloatAsState(
        targetValue = if (flipped) 180f else 0f,
        animationSpec = tween(durationMillis = 360),
        label = "card_flip",
    )

    val logoBmp by produceState<Bitmap?>(null, card.logoPath) {
        value = withContext(Dispatchers.IO) { WalletMedia.loadBitmap(card.logoPath) }
    }
    val photoBmp by produceState<Bitmap?>(null, card.photoPath) {
        value = withContext(Dispatchers.IO) { WalletMedia.loadBitmap(card.photoPath) }
    }

    Column(
        modifier.widthIn(max = 420.dp).fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(1.586f)
                .graphicsLayer {
                    rotationY = rotation
                    cameraDistance = 12f * density
                }
                .metroPress(onClick = onFlip),
        ) {
            if (rotation <= 90f) {
                CardFrontFace(card, base, revealed, logoBmp, photoBmp)
            } else {
                Box(Modifier.fillMaxSize().graphicsLayer { rotationY = 180f }) {
                    CardBackFace(card, base, revealed, photoBmp, onFullscreenBarcode)
                }
            }
        }

        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            MetroButton(if (flipped) "show front" else "flip card", Modifier.weight(1f), onClick = onFlip)
            if (card.kind == CardKind.Bank || card.kind == CardKind.Id || card.kind == CardKind.DriverLicense) {
                MetroButton(if (revealed) "hide digits" else "reveal", Modifier.weight(1f), onClick = onToggleReveal)
            }
        }
    }
}

@Composable
private fun CardFrontFace(
    card: Card,
    base: Color,
    revealed: Boolean,
    logoBmp: Bitmap?,
    photoBmp: Bitmap?,
) {
    val ink = ColorMath.inkOn(base)
    val bgBrush = Brush.linearGradient(
        listOf(base, base.copy(alpha = 0.82f)),
    )
    Box(
        Modifier
            .fillMaxSize()
            .background(bgBrush, RectangleShape)
            .border(1.5.dp, ink.copy(alpha = 0.25f), RectangleShape)
            .padding(18.dp),
    ) {
        when (card.kind) {
            CardKind.Bank -> {
                val brand = card.subType.ifBlank { Wallet.detectBankBrand(card.code) }.ifBlank { "BANK" }
                Row(
                    Modifier.fillMaxWidth().align(Alignment.TopStart),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    MetroText(card.name, size = 18.sp, weight = FontWeight.SemiBold, color = ink, maxLines = 1)
                    if (logoBmp != null) {
                        Image(logoBmp.asImageBitmap(), contentDescription = null, modifier = Modifier.size(44.dp, 28.dp), contentScale = ContentScale.Fit)
                    } else {
                        MetroText(brand.uppercase(), size = 15.sp, weight = FontWeight.Bold, color = ink)
                    }
                }
                // EMV Chip
                EmvChip(ink, Modifier.align(Alignment.CenterStart).padding(bottom = 18.dp))
                Column(Modifier.align(Alignment.BottomStart).fillMaxWidth()) {
                    MetroText(
                        formatCardNumber(card.code, revealed),
                        size = 20.sp,
                        weight = FontWeight.SemiBold,
                        color = ink,
                        maxLines = 1,
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        MetroText(card.holder.ifBlank { "CARDHOLDER" }.uppercase(), size = 13.sp, color = ink.copy(alpha = 0.9f), maxLines = 1)
                        if (card.dateText.isNotBlank()) {
                            MetroText("EXP ${card.dateText}", size = 13.sp, color = ink.copy(alpha = 0.9f), maxLines = 1)
                        }
                    }
                }
            }

            CardKind.Id -> {
                val title = card.issuer.ifBlank { card.subType.ifBlank { "IDENTITY CARD" } }.uppercase()
                Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.SpaceBetween) {
                    MetroText(
                        title,
                        size = 9.sp,
                        weight = FontWeight.Bold,
                        color = ink,
                        maxLines = 1,
                        modifier = Modifier.fillMaxWidth(),
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    )
                    Row(
                        Modifier.fillMaxWidth().weight(1f).padding(top = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            MetroText("ID No", size = 7.sp, color = ink.copy(alpha = 0.7f), maxLines = 1)
                            MetroText(
                                if (revealed) card.code else maskMiddle(card.code),
                                size = 9.sp,
                                weight = FontWeight.Bold,
                                color = ink,
                                maxLines = 1,
                            )
                            if (photoBmp != null) {
                                Image(
                                    photoBmp.asImageBitmap(),
                                    contentDescription = null,
                                    modifier = Modifier.size(width = 50.dp, height = 64.dp).border(1.dp, ink.copy(alpha = 0.45f)),
                                    contentScale = ContentScale.Crop,
                                )
                            } else {
                                Box(
                                    Modifier.size(width = 50.dp, height = 64.dp).border(1.dp, ink.copy(alpha = 0.45f)),
                                    contentAlignment = Alignment.Center,
                                ) { MetroText("PHOTO", size = 8.sp, color = ink.copy(alpha = 0.7f)) }
                            }
                        }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            IdCompactField("Surname", card.surname.ifBlank { "—" }, ink)
                            IdCompactField("Given Name(s)", card.holder.ifBlank { card.name }, ink)
                            IdCompactField("Date of Birth", card.birthDate.ifBlank { "—" }, ink)
                            IdCompactField("Document No", if (revealed || card.secondaryNumber.isBlank()) card.secondaryNumber.ifBlank { "—" } else maskMiddle(card.secondaryNumber), ink)
                            IdCompactField("Valid Until", card.dateText.ifBlank { "—" }, ink)
                        }
                        Column(
                            Modifier.weight(0.75f),
                            horizontalAlignment = Alignment.End,
                            verticalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            if (logoBmp != null) {
                                Image(logoBmp.asImageBitmap(), contentDescription = null, modifier = Modifier.size(34.dp), contentScale = ContentScale.Fit)
                            }
                            IdCompactField("Gender", card.gender.ifBlank { "—" }, ink, alignEnd = true)
                            IdCompactField("Nationality", card.nationality.ifBlank { "—" }, ink, alignEnd = true)
                            if (card.profession.isNotBlank()) IdCompactField("Profession", card.profession, ink, alignEnd = true)
                        }
                    }
                }
            }

            CardKind.DriverLicense -> {
                val activeClasses = card.licenseClasses.ifBlank { "B" }
                Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.SpaceBetween) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.background(Color(0xFF15459A)).padding(horizontal = 6.dp, vertical = 2.dp)) {
                            MetroText(card.nationality.ifBlank { "DL" }.uppercase().take(3), size = 9.sp, weight = FontWeight.Bold, color = Color.White)
                        }
                        Column(Modifier.weight(1f).padding(horizontal = 6.dp)) {
                            MetroText("DRIVING LICENCE", size = 9.sp, weight = FontWeight.Bold, color = ink, maxLines = 1)
                            if (card.issuer.isNotBlank()) MetroText(card.issuer.uppercase(), size = 7.sp, color = ink.copy(alpha = 0.8f), maxLines = 1)
                        }
                        if (logoBmp != null) {
                            Image(logoBmp.asImageBitmap(), contentDescription = null, modifier = Modifier.size(28.dp), contentScale = ContentScale.Fit)
                        }
                    }
                    Row(Modifier.fillMaxWidth().weight(1f).padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            if (photoBmp != null) {
                                Image(photoBmp.asImageBitmap(), contentDescription = null, modifier = Modifier.size(width = 48.dp, height = 60.dp).border(1.dp, ink.copy(alpha = 0.45f)), contentScale = ContentScale.Crop)
                            } else {
                                Box(Modifier.size(width = 48.dp, height = 60.dp).border(1.dp, ink.copy(alpha = 0.45f)), contentAlignment = Alignment.Center) {
                                    MetroText("PHOTO", size = 8.sp, color = ink.copy(alpha = 0.7f))
                                }
                            }
                            MetroText("9. $activeClasses", size = 8.sp, weight = FontWeight.Bold, color = ink, maxLines = 1)
                        }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                            DlLine("1.", card.surname.ifBlank { "—" }, ink)
                            DlLine("2.", card.holder.ifBlank { card.name }, ink)
                            DlLine("3.", card.birthDate.ifBlank { "—" }, ink)
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                DlLine("4a.", card.issueDate.ifBlank { "—" }, ink, Modifier.weight(1f))
                                DlLine("4c.", card.issuer.ifBlank { "—" }, ink, Modifier.weight(1f))
                            }
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                DlLine("4b.", card.dateText.ifBlank { "—" }, ink, Modifier.weight(1f))
                                DlLine("4d.", if (revealed || card.secondaryNumber.isBlank()) card.secondaryNumber.ifBlank { "—" } else maskMiddle(card.secondaryNumber), ink, Modifier.weight(1f))
                            }
                            DlLine("5.", if (revealed) card.code else maskMiddle(card.code), ink)
                        }
                    }
                }
            }

            CardKind.Document -> {
                val badge = card.subType.ifBlank { "DOCUMENT" }.uppercase()
                Row(Modifier.fillMaxWidth().align(Alignment.TopStart), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    MetroText(badge, size = 14.sp, weight = FontWeight.Bold, color = ink)
                    if (logoBmp != null) {
                        Image(logoBmp.asImageBitmap(), contentDescription = null, modifier = Modifier.size(34.dp), contentScale = ContentScale.Fit)
                    }
                }
                Column(Modifier.align(Alignment.CenterStart).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    MetroText(card.name, size = 20.sp, weight = FontWeight.SemiBold, color = ink, maxLines = 1)
                    if (card.holder.isNotBlank()) MetroText(card.holder, size = 14.sp, color = ink.copy(alpha = 0.9f), maxLines = 1)
                    if (card.issuer.isNotBlank()) MetroText(card.issuer, size = 13.sp, color = ink.copy(alpha = 0.8f), maxLines = 1)
                }
                Row(Modifier.align(Alignment.BottomStart).fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    MetroText("No: ${card.code}", size = 13.sp, color = ink.copy(alpha = 0.9f), maxLines = 1)
                    if (card.dateText.isNotBlank()) MetroText(card.dateText, size = 13.sp, color = ink.copy(alpha = 0.9f), maxLines = 1)
                }
            }

            else -> {
                Row(Modifier.fillMaxWidth().align(Alignment.TopStart), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    MetroText(card.kind.name.uppercase(), size = 13.sp, weight = FontWeight.Bold, color = ink.copy(alpha = 0.85f))
                    if (logoBmp != null) Image(logoBmp.asImageBitmap(), contentDescription = null, modifier = Modifier.size(34.dp), contentScale = ContentScale.Fit)
                }
                MetroText(card.name, size = 24.sp, weight = FontWeight.Light, color = ink, modifier = Modifier.align(Alignment.CenterStart), maxLines = 2)
                MetroText("Tap to flip for barcode", size = 12.sp, color = ink.copy(alpha = 0.75f), modifier = Modifier.align(Alignment.BottomStart))
            }
        }
    }
}

@Composable
private fun CardBackFace(
    card: Card,
    base: Color,
    revealed: Boolean,
    photoBmp: Bitmap?,
    onFullscreenBarcode: () -> Unit,
) {
    val ink = ColorMath.inkOn(base)
    when (card.kind) {
        CardKind.Bank -> {
            Column(
                Modifier
                    .fillMaxSize()
                    .background(base.copy(alpha = 0.92f), RectangleShape)
                    .border(1.5.dp, ink.copy(alpha = 0.25f), RectangleShape),
            ) {
                Spacer(Modifier.height(18.dp))
                Box(Modifier.fillMaxWidth().height(36.dp).background(Color(0xFF141414)))
                Spacer(Modifier.height(16.dp))
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 18.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.weight(1f).height(34.dp).background(Color.White.copy(alpha = 0.9f)).padding(horizontal = 10.dp), contentAlignment = Alignment.CenterStart) {
                        MetroText(card.holder.ifBlank { card.name }, size = 12.sp, color = Color.Black, maxLines = 1)
                    }
                    Box(Modifier.background(Color.White).padding(horizontal = 12.dp, vertical = 6.dp)) {
                        val cvv = card.secondaryNumber.ifBlank { "---" }
                        MetroText("CVV ${if (revealed) cvv else "•••"}", size = 14.sp, weight = FontWeight.Bold, color = Color.Black)
                    }
                }
                Spacer(Modifier.weight(1f))
                if (card.note.isNotBlank()) {
                    MetroText(card.note, size = 12.sp, color = ink.copy(alpha = 0.85f), modifier = Modifier.padding(18.dp), maxLines = 2)
                }
            }
        }

        CardKind.Id -> {
            Column(
                Modifier
                    .fillMaxSize()
                    .background(base.copy(alpha = 0.92f), RectangleShape)
                    .border(1.5.dp, ink.copy(alpha = 0.25f), RectangleShape),
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    MetroText(
                        card.issuer.ifBlank { "IDENTITY CARD" }.uppercase(),
                        size = 8.sp,
                        weight = FontWeight.Bold,
                        color = ink,
                        maxLines = 1,
                        modifier = Modifier.weight(1f).padding(end = 6.dp),
                    )
                    if (card.code.isNotBlank()) {
                        Box(Modifier.background(Color.White).padding(horizontal = 4.dp, vertical = 2.dp)) {
                            CodeImage(card.code, CodeFormat.Code128, Modifier.width(86.dp))
                        }
                    }
                }
                Row(
                    Modifier.fillMaxWidth().weight(1f).padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    EmvChip(ink, Modifier.size(34.dp, 26.dp))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        if (card.motherName.isNotBlank()) IdCompactField("Mother's Name", card.motherName, ink)
                        if (card.fatherName.isNotBlank()) IdCompactField("Father's Name", card.fatherName, ink)
                        if (card.address.isNotBlank()) IdCompactField("Address", card.address, ink)
                        if (card.issuer.isNotBlank()) IdCompactField("Issued By", card.issuer, ink)
                    }
                }
                Column(
                    Modifier.fillMaxWidth().background(Color.White.copy(alpha = 0.92f)).padding(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    val nat = card.nationality.ifBlank { "ID" }.uppercase().take(3).padEnd(3, '<')
                    val doc = card.secondaryNumber.ifBlank { card.code }.uppercase().replace(" ", "").take(9).padEnd(9, '<')
                    val nm = "${card.surname.uppercase()}<<${card.holder.uppercase()}".replace(" ", "<").take(30).padEnd(30, '<')
                    MetroText("I<$nat$doc<<<<<<<<<<<<<<<", size = 9.sp, color = Color.Black, maxLines = 1)
                    MetroText("${card.birthDate.filter { it.isDigit() }.take(6).padEnd(6, '0')}${card.gender.take(1).uppercase()}${card.dateText.filter { it.isDigit() }.take(6).padEnd(6, '0')}$nat<<<<<<<<<<<", size = 9.sp, color = Color.Black, maxLines = 1)
                    MetroText(nm, size = 9.sp, color = Color.Black, maxLines = 1)
                }
            }
        }

        CardKind.DriverLicense -> {
            val activeSet = card.licenseClasses.split(",").map { it.trim().uppercase() }.filter { it.isNotEmpty() }.toSet()
            Row(
                Modifier
                    .fillMaxSize()
                    .background(base.copy(alpha = 0.92f), RectangleShape)
                    .border(1.5.dp, ink.copy(alpha = 0.25f), RectangleShape)
                    .padding(10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(Modifier.weight(0.38f).fillMaxSize(), verticalArrangement = Arrangement.SpaceBetween) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        MetroText("13. ${card.bloodType.ifBlank { "—" }}", size = 9.sp, weight = FontWeight.Bold, color = ink)
                        if (card.note.isNotBlank()) MetroText("14. ${card.note}", size = 8.sp, color = ink.copy(alpha = 0.85f), maxLines = 3)
                    }
                    if (card.code.isNotBlank()) {
                        Box(Modifier.background(Color.White).padding(2.dp)) {
                            CodeImage(card.code, CodeFormat.Qr, Modifier.size(44.dp))
                        }
                    }
                }
                Column(Modifier.weight(0.62f).fillMaxSize().border(1.dp, ink.copy(alpha = 0.35f)).padding(4.dp), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Row(Modifier.fillMaxWidth().background(ink.copy(alpha = 0.12f)).padding(horizontal = 3.dp, vertical = 1.dp)) {
                        MetroText("9.", size = 7.sp, weight = FontWeight.Bold, color = ink, modifier = Modifier.weight(0.25f))
                        MetroText("10. Issue", size = 7.sp, weight = FontWeight.Bold, color = ink, modifier = Modifier.weight(0.37f))
                        MetroText("11. Expiry", size = 7.sp, weight = FontWeight.Bold, color = ink, modifier = Modifier.weight(0.38f))
                    }
                    listOf("M", "A1", "A2", "A", "B1", "B", "C1", "C", "D1", "D", "BE", "CE").forEach { cls ->
                        val has = cls in activeSet
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .then(if (has) Modifier.background(ink.copy(alpha = 0.18f)) else Modifier)
                                .padding(horizontal = 3.dp),
                        ) {
                            MetroText(cls, size = 7.sp, weight = if (has) FontWeight.Bold else FontWeight.Normal, color = ink, modifier = Modifier.weight(0.25f))
                            MetroText(if (has) card.issueDate.ifBlank { "✓" } else "—", size = 7.sp, color = ink.copy(alpha = 0.85f), modifier = Modifier.weight(0.37f), maxLines = 1)
                            MetroText(if (has) card.dateText.ifBlank { "✓" } else "—", size = 7.sp, color = ink.copy(alpha = 0.85f), modifier = Modifier.weight(0.38f), maxLines = 1)
                        }
                    }
                }
            }
        }

        CardKind.Document -> {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(base.copy(alpha = 0.92f), RectangleShape)
                    .border(1.5.dp, ink.copy(alpha = 0.25f), RectangleShape)
                    .padding(16.dp),
            ) {
                Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (card.secondaryNumber.isNotBlank()) {
                        MetroText("Serial / Ref: ${if (revealed || card.kind == CardKind.Document) card.secondaryNumber else maskMiddle(card.secondaryNumber)}", size = 14.sp, weight = FontWeight.SemiBold, color = ink)
                    }
                    if (card.issuer.isNotBlank()) MetroText("Authority: ${card.issuer}", size = 13.sp, color = ink.copy(alpha = 0.9f))
                    if (photoBmp != null && card.kind == CardKind.Document) {
                        Image(photoBmp.asImageBitmap(), contentDescription = null, modifier = Modifier.weight(1f).fillMaxWidth(), contentScale = ContentScale.Fit)
                    } else if (card.note.isNotBlank()) {
                        MetroText(card.note, size = 13.sp, color = ink.copy(alpha = 0.85f), maxLines = 4)
                    }
                }
            }
        }

        else -> {
            Column(
                Modifier
                    .fillMaxSize()
                    .background(Color.White, RectangleShape)
                    .metroPress(onClick = onFullscreenBarcode)
                    .padding(14.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                CodeImage(card.code, card.format, Modifier.weight(1f).fillMaxWidth())
                MetroText(card.code, size = 15.sp, color = Color.Black, modifier = Modifier.padding(top = 6.dp), maxLines = 1)
            }
        }
    }
}

@Composable
private fun EmvChip(ink: Color, modifier: Modifier = Modifier) {
    Canvas(modifier.size(40.dp, 30.dp)) {
        val stroke = 1.5.dp.toPx()
        drawRoundRect(ink.copy(alpha = 0.85f), cornerRadius = CornerRadius(4.dp.toPx()), style = Stroke(stroke))
        drawLine(ink.copy(alpha = 0.65f), Offset(0f, size.height * 0.5f), Offset(size.width, size.height * 0.5f), stroke)
        drawLine(ink.copy(alpha = 0.65f), Offset(size.width * 0.5f, 0f), Offset(size.width * 0.5f, size.height), stroke)
    }
}

private fun formatCardNumber(raw: String, revealed: Boolean): String {
    val digits = raw.filter { it.isDigit() }
    if (digits.length < 4) return if (revealed) raw else "•••• ••••"
    val last4 = digits.takeLast(4)
    return if (revealed) digits.chunked(4).joinToString(" ") else "•••• •••• •••• $last4"
}

private fun maskMiddle(raw: String): String {
    if (raw.length <= 4) return "••••"
    return raw.take(2) + "••••" + raw.takeLast(2)
}

@Composable
private fun DlLine(num: String, value: String, ink: Color, modifier: Modifier = Modifier) {
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.CenterVertically) {
        MetroText(num, size = 7.sp, weight = FontWeight.Bold, color = ink.copy(alpha = 0.75f), maxLines = 1)
        MetroText(value, size = 8.5.sp, weight = FontWeight.SemiBold, color = ink, maxLines = 1)
    }
}

@Composable
private fun IdCompactField(label: String, value: String, ink: Color, alignEnd: Boolean = false) {
    Column(horizontalAlignment = if (alignEnd) Alignment.End else Alignment.Start) {
        MetroText(label, size = 7.sp, color = ink.copy(alpha = 0.7f), maxLines = 1)
        MetroText(value, size = 9.sp, weight = FontWeight.SemiBold, color = ink, maxLines = 1)
    }
}
