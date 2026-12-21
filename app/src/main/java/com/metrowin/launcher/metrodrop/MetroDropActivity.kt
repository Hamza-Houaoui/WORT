package com.metrowin.launcher.metrodrop

import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.metrowin.launcher.kdeconnect.KdeConnectActivity
import com.metrowin.launcher.kdeconnect.KdeConnectManager
import com.metrowin.launcher.kdeconnect.isTailscaleIp
import com.metrowin.launcher.ui.actioncenter.MetroToast
import com.metrowin.launcher.ui.components.MetroButton
import com.metrowin.launcher.ui.components.MetroText
import com.metrowin.launcher.ui.mini.MiniActivity
import com.metrowin.launcher.ui.mini.MiniFrame
import com.metrowin.launcher.ui.mini.miniPageSide
import com.metrowin.launcher.ui.theme.LocalAccent
import com.metrowin.launcher.ui.theme.LocalMetroColors

/**
 * Native Metro AirDrop / Quick Share activity:
 * - Appears in Android's Share Sheet for any file/photo/video/text.
 * - Sends directly to WinLauncher / KDE Connect devices over LAN or Tailscale (Auto-Accept).
 * - Opens a local QR Browser Drop server (port 17195) for iPhone / Mac / Windows / any browser,
 *   with Accept / Decline confirmation for incoming browser uploads.
 */
class MetroDropActivity : MiniActivity() {
    private val initialPayload by lazy { extractSharePayload(intent) }

    @Composable
    override fun Content() {
        MetroDropScreen(
            initialUris = initialPayload.first,
            initialText = initialPayload.second,
        )
    }

    companion object {
        @Suppress("DEPRECATION")
        fun extractSharePayload(intent: Intent?): Pair<List<Uri>, String> {
            if (intent == null) return emptyList<Uri>() to ""
            val single = if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                intent.getParcelableExtra(Intent.EXTRA_STREAM)
            }
            val multiple = if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
            } else {
                intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty()
            }
            val uris = (listOfNotNull(single) + multiple).distinct()
            val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString().orEmpty()
            return uris to text
        }
    }
}

@Composable
fun MetroDropScreen(
    initialUris: List<Uri> = emptyList(),
    initialText: String = "",
) {
    val context = LocalContext.current
    val colors = LocalMetroColors.current
    val accent = LocalAccent.current

    var selectedUris by remember { mutableStateOf(initialUris) }
    var sharedText by remember { mutableStateOf(initialText) }
    val webRunning by MetroDropWebServer.webRunning.collectAsState()
    var webToken by remember { mutableStateOf(MetroDropWebServer.sessionToken) }

    val kdeState by KdeConnectManager.state.collectAsState()
    val transfer by MetroDropManager.transfer.collectAsState()
    val offers by MetroDropManager.browserOffers.collectAsState()

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            selectedUris = (selectedUris + uris).distinct()
            if (webRunning) MetroDropWebServer.updatePayload(selectedUris, sharedText)
        }
    }

    LaunchedEffect(Unit) {
        if (!KdeConnectManager.isRunning()) KdeConnectManager.startService(context)
        KdeConnectManager.scanNow()
    }

    DisposableEffect(Unit) {
        onDispose {
            if (MetroDropWebServer.isRunning()) MetroDropWebServer.stop()
        }
    }

    val pairedPeers = remember(kdeState.devices) { kdeState.devices.filter { it.paired } }
    val lanIp = remember(webRunning) { KdeConnectManager.preferredLocalIp() }
    val tsIp = remember(webRunning) { KdeConnectManager.preferredTailscaleIp() }
    val dropUrl = remember(webRunning, webToken, lanIp, tsIp) {
        val host = lanIp.ifBlank { tsIp }
        if (webRunning && host.isNotBlank()) "http://$host:${MetroDropWebServer.PORT}/?t=$webToken" else ""
    }
    val qrBmp = remember(dropUrl) {
        if (dropUrl.isNotBlank()) MetroDropWebServer.qrBitmap(dropUrl, 480) else null
    }

    MiniFrame {
        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .miniPageSide()
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            MetroText("metrodrop", size = 34.sp, modifier = Modifier.padding(top = 12.dp))
            MetroText("local wi-fi & tailscale drop · auto-accept for winlauncher", size = 13.sp, color = colors.subtle)

            // 1. Incoming untrusted Browser / iPhone upload offers (Accept / Decline)
            offers.forEach { offer ->
                Column(
                    Modifier
                        .fillMaxWidth()
                        .background(colors.surface)
                        .border(2.dp, accent)
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    MetroText("incoming from ${offer.senderIp}", size = 13.sp, weight = FontWeight.SemiBold, color = accent)
                    MetroText(offer.fileName, size = 18.sp, color = colors.foreground, maxLines = 2)
                    MetroText(MetroDropWebServer.formatBytes(offer.sizeBytes), size = 13.sp, color = colors.subtle)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        MetroButton("accept", Modifier.weight(1f)) {
                            MetroDropManager.acceptBrowserOffer(context, offer.id) { ok ->
                                MetroToast.show(context, if (ok) "Saved ${offer.fileName}" else "Failed to save")
                            }
                        }
                        MetroButton("decline", Modifier.weight(1f)) {
                            MetroDropManager.declineBrowserOffer(offer.id)
                        }
                    }
                }
            }

            // 2. Live transfer progress
            transfer?.let { st ->
                val barColor = if (st.error != null) Color(0xFFE53935) else accent
                Column(
                    Modifier
                        .fillMaxWidth()
                        .background(colors.surface)
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    val label = when {
                        st.error != null -> "failed · ${st.peerName}"
                        st.done && st.sending -> "sent to ${st.peerName} (${st.route})"
                        st.done -> "saved from ${st.peerName} (${st.route})"
                        st.sending -> "sending to ${st.peerName} (${st.route}) · ${(st.progress * 100).toInt()}%"
                        else -> "receiving from ${st.peerName} (${st.route}) · ${(st.progress * 100).toInt()}%"
                    }
                    MetroText(label, size = 13.sp, weight = FontWeight.SemiBold, color = barColor)
                    MetroText(st.error ?: st.fileName, size = 15.sp, color = colors.foreground, maxLines = 1)
                    Box(Modifier.fillMaxWidth().height(4.dp).background(colors.subtle.copy(alpha = 0.2f))) {
                        Box(Modifier.fillMaxWidth(st.progress).height(4.dp).background(barColor))
                    }
                }
            }

            // 3. Selected files / text payload
            Column(
                Modifier
                    .fillMaxWidth()
                    .background(colors.surface)
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                MetroText("ready to send", size = 14.sp, weight = FontWeight.SemiBold, color = accent)
                if (selectedUris.isEmpty() && sharedText.isBlank()) {
                    MetroText("No files selected yet. Pick files below or share from any app.", size = 14.sp, color = colors.subtle)
                } else {
                    if (selectedUris.isNotEmpty()) {
                        MetroText("${selectedUris.size} file(s) selected", size = 16.sp, color = colors.foreground)
                        selectedUris.take(4).forEach { uri ->
                            val (name, size) = remember(uri) { MetroDropManager.queryUriMeta(context, uri) }
                            val sz = if (size > 0) " · ${MetroDropWebServer.formatBytes(size)}" else ""
                            MetroText("• $name$sz", size = 13.sp, color = colors.subtle, maxLines = 1)
                        }
                        if (selectedUris.size > 4) {
                            MetroText("+ ${selectedUris.size - 4} more...", size = 13.sp, color = colors.subtle)
                        }
                    }
                    if (sharedText.isNotBlank()) {
                        MetroText(sharedText.trim(), size = 14.sp, color = colors.subtle, maxLines = 3)
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    MetroButton("pick files", Modifier.weight(1f)) { picker.launch(arrayOf("*/*")) }
                    if (selectedUris.isNotEmpty() || sharedText.isNotBlank()) {
                        MetroButton("clear", Modifier.weight(1f)) {
                            selectedUris = emptyList()
                            sharedText = ""
                            if (webRunning) MetroDropWebServer.updatePayload(emptyList(), "")
                        }
                    }
                }
            }

            // 4. WinLauncher / KDE Connect Devices (Auto-Accept)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                MetroText("winlauncher & pc devices", size = 16.sp, weight = FontWeight.SemiBold, color = accent)
                MetroButton("scan") { KdeConnectManager.scanNow() }
            }
            if (pairedPeers.isEmpty()) {
                Column(Modifier.fillMaxWidth().background(colors.surface).padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    MetroText("No paired devices yet. Pair your tablet, phone, or PC in KDE Connect.", size = 14.sp, color = colors.subtle)
                    MetroButton("open kde connect") {
                        runCatching { context.startActivity(Intent(context, KdeConnectActivity::class.java)) }
                    }
                }
            } else {
                pairedPeers.forEach { peer ->
                    val route = when {
                        !peer.online -> "offline"
                        isTailscaleIp(peer.ipAddress) -> "Tailscale · internet"
                        else -> "LAN · local"
                    }
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .background(colors.surface)
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Box(
                            Modifier
                                .size(10.dp)
                                .background(if (peer.online) accent else colors.subtle.copy(alpha = 0.4f)),
                        )
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            MetroText(peer.name, size = 18.sp, color = colors.foreground, maxLines = 1)
                            MetroText(
                                if (peer.online) "$route · auto-accept" else "offline (${peer.ipAddress.ifBlank { "no ip" }})",
                                size = 12.sp,
                                color = if (peer.online) accent else colors.subtle,
                                maxLines = 1,
                            )
                        }
                        if (peer.online && (selectedUris.isNotEmpty() || sharedText.isNotBlank())) {
                            MetroButton("send") {
                                if (selectedUris.isNotEmpty()) {
                                    MetroDropManager.sendFilesToPeer(context, peer.deviceId, selectedUris) { sent, total ->
                                        MetroToast.show(context, "Sent $sent/$total to ${peer.name}")
                                    }
                                } else {
                                    MetroDropManager.sendTextToPeer(context, peer.deviceId, sharedText) { ok ->
                                        MetroToast.show(context, if (ok) "Sent to ${peer.name}" else "Send failed")
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 5. iPhone / Mac / Any Browser Drop (Local QR + PairDrop Internet fallback)
            MetroText("iphone & any browser", size = 16.sp, weight = FontWeight.SemiBold, color = accent)
            Column(
                Modifier
                    .fillMaxWidth()
                    .background(colors.surface)
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                MetroText(
                    "Scan the QR code from iPhone Camera or any browser to download selected files or send files to this phone (with Accept/Decline).",
                    size = 13.sp,
                    color = colors.subtle,
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    MetroButton(if (webRunning) "stop browser drop" else "start browser drop", Modifier.weight(1f)) {
                        if (webRunning) {
                            MetroDropWebServer.stop()
                        } else {
                            webToken = MetroDropWebServer.start(context, selectedUris, sharedText)
                        }
                    }
                    MetroButton("pairdrop web", Modifier.weight(1f)) {
                        runCatching {
                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://pairdrop.net/")))
                        }
                    }
                }
                if (webRunning && dropUrl.isNotBlank()) {
                    qrBmp?.let { bmp ->
                        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                            Image(
                                bitmap = bmp.asImageBitmap(),
                                contentDescription = "MetroDrop QR",
                                modifier = Modifier
                                    .size(200.dp)
                                    .background(Color.White)
                                    .padding(8.dp),
                            )
                        }
                    }
                    MetroText("LAN: $dropUrl", size = 12.sp, color = accent)
                    if (tsIp.isNotBlank() && tsIp != lanIp) {
                        MetroText("Tailscale: http://$tsIp:${MetroDropWebServer.PORT}/?t=$webToken", size = 12.sp, color = colors.subtle)
                    }
                } else if (webRunning) {
                    MetroText("Connect to Wi-Fi or Tailscale to generate a drop link.", size = 13.sp, color = Color(0xFFE53935))
                }
            }
        }
    }
}
