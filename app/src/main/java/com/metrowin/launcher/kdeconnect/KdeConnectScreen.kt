package com.metrowin.launcher.kdeconnect

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.metrowin.launcher.R
import com.metrowin.launcher.data.BatteryInfo
import com.metrowin.launcher.data.BatteryState
import com.metrowin.launcher.model.Glyph
import com.metrowin.launcher.ui.actioncenter.MetroToast
import com.metrowin.launcher.ui.anim.metroPress
import com.metrowin.launcher.ui.components.AppTitleLine
import com.metrowin.launcher.ui.components.BatteryCell
import com.metrowin.launcher.ui.components.Bolt
import com.metrowin.launcher.ui.components.DialogFrame
import com.metrowin.launcher.ui.components.GlyphIcon
import com.metrowin.launcher.ui.components.Mark
import com.metrowin.launcher.ui.components.MarkIcon
import com.metrowin.launcher.ui.components.MetroText
import com.metrowin.launcher.ui.components.MetroTextField
import com.metrowin.launcher.ui.components.MetroToggle
import com.metrowin.launcher.ui.components.Spacing
import com.metrowin.launcher.ui.mini.MiniFrame
import com.metrowin.launcher.ui.mini.miniPageSide
import com.metrowin.launcher.ui.theme.ColorMath
import com.metrowin.launcher.ui.theme.Danger
import com.metrowin.launcher.ui.theme.LocalAccent
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import com.metrowin.launcher.ui.theme.LocalMetroColors

private enum class ControlTab(val title: String) {
    Touchpad("touchpad"),
    Media("media"),
    Commands("commands"),
    More("more"),
}

@Composable
fun KdeConnectScreen(
    state: KdeConnectUiState,
    initialDeviceId: String? = null,
    onBackClose: () -> Unit = {},
) {
    val context = LocalContext.current
    var selectedId by rememberSaveable { mutableStateOf(initialDeviceId) }
    var showAddIp by rememberSaveable { mutableStateOf(false) }
    var showSettings by rememberSaveable { mutableStateOf(false) }
    var ipInput by rememberSaveable { mutableStateOf("") }

    val selectedPeer = remember(state.devices, selectedId) {
        selectedId?.let { id -> state.devices.firstOrNull { it.deviceId == id } }
    }

    val notifPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    LaunchedEffect(state.running) {
        if (state.running && Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    BackHandler(enabled = showAddIp || showSettings || selectedPeer != null) {
        when {
            showAddIp -> showAddIp = false
            showSettings -> showSettings = false
            selectedPeer != null -> selectedId = null
        }
    }

    MiniFrame(ime = true) {
        if (selectedPeer != null) {
            DeviceControlPanel(
                peer = selectedPeer,
                state = state,
                onBack = { selectedId = null },
                onUnpair = {
                    KdeConnectManager.unpair(context, selectedPeer.deviceId)
                    selectedId = null
                },
            )
        } else {
            MainDevicesView(
                state = state,
                onToggleService = { KdeConnectManager.toggleService(context) },
                onScan = { KdeConnectManager.scanNow() },
                onAddIp = { ipInput = ""; showAddIp = true },
                onToggleSilence = {
                    val silenced = KdeConnectManager.toggleSilence(context)
                    MetroToast.show(context, if (silenced) "Notifications silenced" else "Notifications active")
                },
                onOpenSettings = { showSettings = true },
                onSelectDevice = { peer ->
                    if (peer.paired) {
                        selectedId = peer.deviceId
                    } else if (peer.incomingPairPending) {
                        KdeConnectManager.acceptPair(context, peer.deviceId)
                    } else if (peer.online) {
                        KdeConnectManager.requestPair(context, peer.deviceId)
                    }
                },
                onBack = onBackClose,
            )
        }
    }

    if (showAddIp) {
        MetroSharpDialog(
            title = "add ip",
            onCancel = { showAddIp = false },
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                MetroText(
                    "Tailscale (100.x.x.x) or LAN IP (192.168.x.x):",
                    size = 15.sp,
                    color = LocalMetroColors.current.subtle,
                )
                MetroTextField(
                    value = ipInput,
                    onValueChange = { ipInput = it },
                    placeholder = "100.64.0.12",
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    SharpButton("add", primary = true, modifier = Modifier.weight(1f)) {
                        if (KdeConnectManager.addManualIp(context, ipInput)) {
                            showAddIp = false
                            MetroToast.show(context, "Added ${ipInput.trim()}")
                        } else {
                            MetroToast.show(context, "Enter a valid IP")
                        }
                    }
                    SharpButton("cancel", modifier = Modifier.weight(1f)) {
                        showAddIp = false
                    }
                }
            }
        }
    }

    if (showSettings) {
        KdeSettingsDialog(
            state = state,
            onDismiss = { showSettings = false },
        )
    }
}

@Composable
private fun MainDevicesView(
    state: KdeConnectUiState,
    onToggleService: () -> Unit,
    onScan: () -> Unit,
    onAddIp: () -> Unit,
    onToggleSilence: () -> Unit,
    onOpenSettings: () -> Unit,
    onSelectDevice: (KdePeerDevice) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val colors = LocalMetroColors.current
    val accent = LocalAccent.current

    val statusText = when {
        state.statusError != null -> state.statusError
        !state.running -> "stopped"
        state.connectedCount > 0 -> "${state.connectedCount} connected"
        else -> "ready"
    }

    val incomingPairs = remember(state.devices) { state.devices.filter { it.incomingPairPending } }

    Column(
        Modifier
            .fillMaxSize()
            .miniPageSide(20.dp),
    ) {
        Spacer(Modifier.height(10.dp))
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                AppTitleLine()
                MetroText(
                    text = "kde connect",
                    size = 42.sp,
                    weight = FontWeight.Light,
                    maxLines = 1,
                )
            }
            Box(
                Modifier
                    .border(2.dp, accent, RectangleShape)
                    .background(if (state.running) accent else Color.Transparent, RectangleShape)
                    .padding(horizontal = 10.dp, vertical = 5.dp),
            ) {
                MetroText(
                    text = statusText,
                    size = 13.sp,
                    weight = FontWeight.SemiBold,
                    color = if (state.running) ColorMath.inkOn(accent) else colors.subtle,
                )
            }
        }

        MetroText(
            text = buildString {
                append(state.deviceName)
                if (state.localIps.isNotEmpty()) {
                    append(" · ")
                    append(state.localIps.joinToString(", "))
                }
            },
            size = 13.sp,
            color = colors.subtle,
            maxLines = 1,
            modifier = Modifier.padding(top = 2.dp, bottom = 12.dp),
        )

        // Windows Phone 8.1 Circle Action Row
        Row(
            Modifier
                .fillMaxWidth()
                .padding(bottom = 14.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            CircleActionButton(
                label = if (state.running) "stop" else "start",
                active = state.running,
                onClick = onToggleService,
            ) { ink ->
                MarkIcon(if (state.running) Mark.Stop else Mark.Play, 18.dp, color = ink)
            }
            CircleActionButton(
                label = "scan",
                active = false,
                onClick = onScan,
            ) { ink ->
                MarkIcon(Mark.Refresh, 18.dp, color = ink)
            }
            CircleActionButton(
                label = "add ip",
                active = false,
                onClick = onAddIp,
            ) { ink ->
                MarkIcon(Mark.Add, 18.dp, color = ink)
            }
            CircleActionButton(
                label = if (state.silenced) "silence" else "notifs",
                active = !state.silenced && state.notifSync,
                onClick = onToggleSilence,
            ) { ink ->
                GlyphIcon(if (state.silenced) Glyph.Moon else Glyph.Bell, 18.dp, color = ink)
            }
            CircleActionButton(
                label = "settings",
                active = false,
                onClick = onOpenSettings,
            ) { ink ->
                MarkIcon(Mark.Gear, 18.dp, color = ink)
            }
        }

        LazyColumn(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (state.ringing) {
                item(key = "ringing_banner") {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .background(Danger, RectangleShape)
                            .border(2.dp, Danger, RectangleShape)
                            .padding(14.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            MetroText("RINGING", size = 18.sp, weight = FontWeight.SemiBold, color = Color.White)
                            MetroText("requested by ${state.ringingFrom}", size = 14.sp, color = Color.White.copy(alpha = 0.9f))
                        }
                        Box(
                            Modifier
                                .border(2.dp, Color.White, RectangleShape)
                                .clickable { KdeConnectManager.stopLocalRing() }
                                .padding(horizontal = 16.dp, vertical = 8.dp),
                        ) {
                            MetroText("STOP", size = 14.sp, weight = FontWeight.SemiBold, color = Color.White)
                        }
                    }
                }
            }

            if (state.remoteInputNeedsAccessibility) {
                item(key = "a11y_banner") {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .border(2.dp, accent, RectangleShape)
                            .background(accent.copy(alpha = 0.14f), RectangleShape)
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        MetroText("remote touchpad blocked", size = 17.sp, weight = FontWeight.SemiBold)
                        MetroText(
                            "Enable MetroWin Accessibility Service on this device so remote touchpad & clicks can control it.",
                            size = 13.sp,
                            color = colors.subtle,
                            maxLines = 3,
                        )
                        SharpButton("enable accessibility", primary = true) {
                            runCatching {
                                context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            }
                        }
                    }
                }
            }

            items(incomingPairs, key = { "pair_${it.deviceId}" }) { peer ->
                Column(
                    Modifier
                        .fillMaxWidth()
                        .border(2.dp, accent, RectangleShape)
                        .background(accent.copy(alpha = 0.14f), RectangleShape)
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    MetroText("pair request from ${peer.name}", size = 18.sp, weight = FontWeight.SemiBold)
                    if (peer.verificationCode.isNotBlank()) {
                        MetroText("key: ${peer.verificationCode} · ${peer.ipAddress}", size = 13.sp, color = colors.subtle)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        SharpButton("accept", primary = true, modifier = Modifier.weight(1f)) {
                            KdeConnectManager.acceptPair(context, peer.deviceId)
                        }
                        SharpButton("decline", danger = true, modifier = Modifier.weight(1f)) {
                            KdeConnectManager.declinePair(context, peer.deviceId)
                        }
                    }
                }
            }

            item(key = "hdr_devices") {
                MetroText(
                    "devices",
                    size = 20.sp,
                    weight = FontWeight.Light,
                    color = accent,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }

            if (state.devices.isEmpty()) {
                item(key = "empty_devices") {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .border(1.5.dp, colors.subtle.copy(alpha = 0.45f), RectangleShape)
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        MetroText(
                            if (state.running) "No KDE Connect devices found yet." else "Service is stopped. Tap start above.",
                            size = 16.sp,
                        )
                        MetroText(
                            "Ensure your PC and phone are on the same Wi-Fi or Tailscale network and tap scan or add ip.",
                            size = 13.sp,
                            color = colors.subtle,
                            maxLines = 3,
                        )
                    }
                }
            } else {
                items(state.devices, key = { it.deviceId }) { peer ->
                    DeviceRow(
                        peer = peer,
                        onClick = { onSelectDevice(peer) },
                        onPairTap = { KdeConnectManager.requestPair(context, peer.deviceId) },
                    )
                }
            }

            if (state.manualIps.isNotEmpty()) {
                item(key = "hdr_manual") {
                    MetroText(
                        "manual & tailscale ips",
                        size = 20.sp,
                        weight = FontWeight.Light,
                        color = accent,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
                items(state.manualIps, key = { "ip_$it" }) { ip ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .border(1.5.dp, colors.subtle.copy(alpha = 0.45f), RectangleShape)
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        MetroText(ip, size = 16.sp, modifier = Modifier.weight(1f))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            SharpButton("probe") { KdeConnectManager.addManualIp(context, ip) }
                            SharpButton("remove", danger = true) { KdeConnectManager.removeManualIp(context, ip) }
                        }
                    }
                }
            }

            item(key = "bottom_pad") { Spacer(Modifier.height(16.dp)) }
        }
    }
}

@Composable
private fun DeviceRow(
    peer: KdePeerDevice,
    onClick: () -> Unit,
    onPairTap: () -> Unit,
) {
    val colors = LocalMetroColors.current
    val accent = LocalAccent.current
    val borderColor = if (peer.online && peer.paired) accent else colors.subtle.copy(alpha = 0.5f)
    val glyph = when (peer.deviceType.lowercase()) {
        "phone" -> Glyph.Phone
        "tablet" -> Glyph.Launcher
        else -> Glyph.KdeConnect
    }
    Row(
        Modifier
            .fillMaxWidth()
            .border(2.dp, borderColor, RectangleShape)
            .background(if (peer.online && peer.paired) accent.copy(alpha = 0.14f) else Color.Transparent, RectangleShape)
            .metroPress(onClick = onClick)
            .padding(14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Box(
            Modifier
                .size(48.dp)
                .background(if (peer.online) accent else colors.subtle.copy(alpha = 0.35f), RectangleShape),
            contentAlignment = Alignment.Center,
        ) {
            GlyphIcon(glyph, 26.dp, color = if (peer.online) ColorMath.inkOn(accent) else colors.foreground)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            MetroText(peer.name, size = 20.sp, weight = FontWeight.Normal, maxLines = 1)
            val status = buildString {
                append(if (peer.online) "online" else "offline")
                append(if (peer.paired) " · paired" else " · unpaired")
                if (peer.ipAddress.isNotBlank()) append(" · ${peer.ipAddress}")
            }
            MetroText(status, size = 13.sp, color = colors.subtle, maxLines = 1)
            if (peer.outgoingPairPending) {
                MetroText("waiting for confirmation (${peer.verificationCode})...", size = 12.sp, color = accent)
            }
        }
        Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (peer.batteryPercent != null) {
                KdePeerBattery(peer.batteryPercent, peer.batteryCharging, accent)
            }
            if (!peer.paired && peer.online && !peer.incomingPairPending) {
                SharpButton("pair", primary = true, onClick = onPairTap)
            } else if (peer.paired && peer.online) {
                MarkIcon(Mark.Arrow, 18.dp, color = accent)
            }
        }
    }
}

@Composable
private fun DeviceControlPanel(
    peer: KdePeerDevice,
    state: KdeConnectUiState,
    onBack: () -> Unit,
    onUnpair: () -> Unit,
) {
    val context = LocalContext.current
    val colors = LocalMetroColors.current
    val accent = LocalAccent.current
    var tab by rememberSaveable { mutableStateOf(ControlTab.Touchpad) }

    Column(
        Modifier
            .fillMaxSize()
            .miniPageSide(18.dp),
    ) {
        Spacer(Modifier.height(8.dp))
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                Modifier
                    .size(42.dp)
                    .clip(CircleShape)
                    .border(2.dp, colors.foreground, CircleShape)
                    .metroPress(onClick = onBack),
                contentAlignment = Alignment.Center,
            ) {
                MarkIcon(Mark.Back, 18.dp, color = colors.foreground)
            }
            Column(Modifier.weight(1f)) {
                MetroText(peer.name, size = 26.sp, weight = FontWeight.Light, maxLines = 1)
                val info = buildString {
                    append(if (peer.online) "connected" else "offline")
                    if (peer.ipAddress.isNotBlank()) append(" · ${peer.ipAddress}")
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    MetroText(info, size = 13.sp, color = colors.subtle, maxLines = 1, modifier = Modifier.weight(1f, fill = false))
                    if (peer.batteryPercent != null) {
                        KdePeerBattery(peer.batteryPercent, peer.batteryCharging, colors.foreground.copy(alpha = 0.85f))
                    }
                }
            }
        }

        // Quick Actions Strip: ping | ring | clip | unpair
        Row(
            Modifier
                .fillMaxWidth()
                .padding(vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SharpButton("ping", modifier = Modifier.weight(1f)) {
                KdeConnectManager.sendPing(peer.deviceId)
                MetroToast.show(context, "Ping sent")
            }
            SharpButton("ring", modifier = Modifier.weight(1f)) {
                KdeConnectManager.sendRing(peer.deviceId)
                MetroToast.show(context, "Ring sent")
            }
            SharpButton("clip", modifier = Modifier.weight(1f)) {
                val ok = KdeConnectManager.sendClipboard(context, peer.deviceId)
                MetroToast.show(context, if (ok) "Clipboard sent" else "Clipboard is empty")
            }
            SharpButton("unpair", danger = true, modifier = Modifier.weight(1f), onClick = onUnpair)
        }

        // Metro Pivot Tabs: touchpad | media | commands | more
        Row(
            Modifier
                .fillMaxWidth()
                .padding(bottom = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            ControlTab.entries.forEach { item ->
                val selected = item == tab
                Column(
                    Modifier
                        .clickable {
                            tab = item
                            if (item == ControlTab.Media) KdeConnectManager.refreshMpris(peer.deviceId)
                            if (item == ControlTab.Commands) KdeConnectManager.refreshCommands(peer.deviceId)
                        }
                        .padding(vertical = 4.dp),
                ) {
                    MetroText(
                        item.title,
                        size = 20.sp,
                        weight = if (selected) FontWeight.SemiBold else FontWeight.Light,
                        color = if (selected) accent else colors.subtle,
                    )
                    if (selected) {
                        Box(Modifier.width(36.dp).height(3.dp).background(accent, RectangleShape))
                    }
                }
            }
        }

        Box(Modifier.weight(1f).fillMaxWidth()) {
            when (tab) {
                ControlTab.Touchpad -> TouchpadTab(peer)
                ControlTab.Media -> MediaTab(peer)
                ControlTab.Commands -> CommandsTab(peer)
                ControlTab.More -> MoreTab(peer, state, onUnpair)
            }
        }
    }
}

@Composable
private fun TouchpadTab(peer: KdePeerDevice) {
    val context = LocalContext.current
    val colors = LocalMetroColors.current
    val accent = LocalAccent.current
    var liveKeyText by remember { mutableStateOf("") }
    var showKeyboard by rememberSaveable { mutableStateOf(false) }
    var showMore by rememberSaveable { mutableStateOf(false) }
    var showNavi by rememberSaveable { mutableStateOf(false) }
    var holding by rememberSaveable(peer.deviceId) { mutableStateOf(false) }

    Column(
        Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (!peer.online) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .border(1.5.dp, Danger, RectangleShape)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                MetroText("${peer.name} is offline", size = 13.sp, color = Danger, modifier = Modifier.weight(1f))
                SharpButton("scan") { KdeConnectManager.scanNow() }
            }
        }
        // Touchpad Area + Overlays (navi / more / bottom quick-toggles) + Right Vertical Scroll Strip
        Row(
            Modifier
                .weight(1f)
                .fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .border(2.dp, accent, RectangleShape)
                    .background(colors.foreground.copy(alpha = 0.04f), RectangleShape),
            ) {
                // Dedicated gesture layer behind overlay controls so overlay taps never click the touchpad.
                Box(
                    Modifier
                        .matchParentSize()
                        .pointerInput(peer.deviceId) {
                            detectDragGestures { change, dragAmount ->
                                change.consume()
                                KdeConnectManager.sendMousepadMove(
                                    peer.deviceId,
                                    dragAmount.x * 1.4f,
                                    dragAmount.y * 1.4f,
                                )
                            }
                        }
                        .pointerInput(peer.deviceId) {
                            detectTapGestures(
                                onTap = { KdeConnectManager.sendMousepadClick(peer.deviceId, "singleclick") },
                                onDoubleTap = { KdeConnectManager.sendMousepadClick(peer.deviceId, "doubleclick") },
                                onLongPress = { KdeConnectManager.sendMousepadClick(peer.deviceId, "rightclick") },
                            )
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    TouchRippleHandIcon(
                        color = colors.subtle.copy(alpha = 0.45f),
                        modifier = Modifier.padding(bottom = 48.dp).size(104.dp),
                    )
                }

                if (showNavi) {
                    TouchpadNaviOverlay(
                        deviceId = peer.deviceId,
                        isDesktop = KdePacket.isDesktopDeviceType(peer.deviceType),
                        onClose = { showNavi = false },
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(bottom = 50.dp, start = 8.dp, end = 8.dp),
                    )
                }

                if (showMore) {
                    TouchpadMoreOverlay(
                        deviceId = peer.deviceId,
                        onClearHold = { holding = false },
                        onClose = { showMore = false },
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(start = 8.dp, end = 8.dp, bottom = 60.dp),
                    )
                }

                // Floating Windows Phone circular icon buttons at bottom of touchpad (keys, more, navi)
                Row(
                    Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(18.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TouchpadCircleIconButton(
                        active = showKeyboard,
                        contentDesc = "keys",
                        onClick = { showKeyboard = !showKeyboard },
                    ) { ink -> KeyboardGlyphIcon(ink) }

                    TouchpadCircleIconButton(
                        active = showMore,
                        contentDesc = "more",
                        onClick = {
                            val next = !showMore
                            showMore = next
                            if (next) showNavi = false
                        },
                    ) { ink -> MoreDotsGlyphIcon(ink) }

                    TouchpadCircleIconButton(
                        active = showNavi,
                        contentDesc = "navi",
                        onClick = {
                            val next = !showNavi
                            showNavi = next
                            if (next) showMore = false
                        },
                    ) { ink -> NaviCrossGlyphIcon(ink) }
                }
            }

            // Dedicated Vertical Scroll Strip
            Box(
                Modifier
                    .width(44.dp)
                    .fillMaxHeight()
                    .border(2.dp, colors.subtle.copy(alpha = 0.6f), RectangleShape)
                    .background(colors.foreground.copy(alpha = 0.04f), RectangleShape)
                    .pointerInput(peer.deviceId) {
                        var accumY = 0f
                        detectDragGestures(
                            onDragStart = { accumY = 0f },
                            onDragEnd = {
                                if (kotlin.math.abs(accumY) >= 8f) {
                                    KdeConnectManager.sendMousepadScroll(peer.deviceId, dy = -accumY * 1.6f)
                                }
                                accumY = 0f
                            },
                            onDragCancel = { accumY = 0f },
                        ) { change, dragAmount ->
                            change.consume()
                            accumY += dragAmount.y
                            if (kotlin.math.abs(accumY) >= 28f) {
                                KdeConnectManager.sendMousepadScroll(peer.deviceId, dy = -accumY * 1.6f)
                                accumY = 0f
                            }
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    Modifier.fillMaxHeight().padding(vertical = 8.dp),
                    verticalArrangement = Arrangement.SpaceBetween,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    MetroText("▲", size = 14.sp, color = accent, modifier = Modifier.clickable { KdeConnectManager.sendMousepadScroll(peer.deviceId, 80f) })
                    MetroText("▼", size = 14.sp, color = accent, modifier = Modifier.clickable { KdeConnectManager.sendMousepadScroll(peer.deviceId, -80f) })
                }
            }
        }

        // Primary Bottom Square Action Buttons: esc, drag, right, home
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
        ) {
            SharpButton("esc", modifier = Modifier.size(58.dp), horizontalPadding = 4.dp) {
                KdeConnectManager.sendMousepadSpecialKey(peer.deviceId, KdePacket.KEY_ESCAPE)
            }
            SharpButton(if (holding) "drop" else "drag", primary = holding, modifier = Modifier.size(58.dp), horizontalPadding = 4.dp) {
                if (holding) {
                    holding = false
                    KdeConnectManager.sendMousepadClick(peer.deviceId, "singlerelease")
                } else {
                    holding = true
                    KdeConnectManager.sendMousepadClick(peer.deviceId, "singlehold")
                }
            }
            SharpButton("right", modifier = Modifier.size(58.dp), horizontalPadding = 4.dp) {
                holding = false
                KdeConnectManager.sendMousepadClick(peer.deviceId, "rightclick")
            }
            SharpButton("home", modifier = Modifier.size(58.dp), horizontalPadding = 4.dp) {
                KdeConnectManager.sendMousepadSpecialKey(peer.deviceId, KdePacket.KEY_HOME)
            }
        }

        if (showKeyboard) {
            val sendFieldClipboard: () -> Unit = {
                val text = liveKeyText
                if (text.isBlank()) {
                    MetroToast.show(context, "Type text first")
                } else {
                    val sent = KdeConnectManager.sendTextToClipboard(context, text, peer.deviceId)
                    liveKeyText = ""
                    MetroToast.show(
                        context,
                        if (sent) "Copied & sent to ${peer.name}" else "Copied locally (${peer.name} offline)",
                    )
                }
            }
            Row(
                Modifier.fillMaxWidth().padding(bottom = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                MetroTextField(
                    value = liveKeyText,
                    onValueChange = { liveKeyText = it },
                    placeholder = "type text, enter to clip...",
                    onSearch = sendFieldClipboard,
                    modifier = Modifier.weight(1f),
                )
                SharpButton("send clip", primary = true) { sendFieldClipboard() }
                SharpButton("clear") { liveKeyText = "" }
            }
        }
    }
}

@Composable
private fun TouchpadNaviOverlay(
    deviceId: String,
    isDesktop: Boolean,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalMetroColors.current
    val accent = LocalAccent.current
    val repeatMs = if (isDesktop) 90L else 210L

    Column(
        modifier
            .border(2.dp, accent, RectangleShape)
            .background(colors.background.copy(alpha = 0.96f), RectangleShape)
            // Absorb pointer events on panel frame so underlying touchpad is not clicked.
            .pointerInput(Unit) { detectTapGestures { } }
            .padding(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            Modifier.width(204.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            MetroText("navi", size = 14.sp, weight = FontWeight.SemiBold, color = accent)
            SharpButton("close", onClick = onClose)
        }
        RepeatableNavKey("↑", deviceId, KdePacket.KEY_UP, repeatMs)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            RepeatableNavKey("←", deviceId, KdePacket.KEY_LEFT, repeatMs)
            Box(
                Modifier
                    .size(62.dp, 48.dp)
                    .border(1.5.dp, colors.subtle.copy(alpha = 0.35f), RectangleShape),
                contentAlignment = Alignment.Center,
            ) {
                MetroText("•", size = 18.sp, color = colors.subtle.copy(alpha = 0.6f))
            }
            RepeatableNavKey("→", deviceId, KdePacket.KEY_RIGHT, repeatMs)
        }
        RepeatableNavKey("↓", deviceId, KdePacket.KEY_DOWN, repeatMs)
    }
}

@Composable
private fun RepeatableNavKey(
    label: String,
    deviceId: String,
    specialKey: Int,
    repeatMs: Long,
) {
    val colors = LocalMetroColors.current
    val accent = LocalAccent.current
    val scope = rememberCoroutineScope()
    var pressed by remember { mutableStateOf(false) }

    Box(
        Modifier
            .size(62.dp, 48.dp)
            .border(2.dp, if (pressed) accent else colors.foreground.copy(alpha = 0.75f), RectangleShape)
            .background(if (pressed) accent else colors.background, RectangleShape)
            .pointerInput(deviceId, specialKey, repeatMs) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    pressed = true
                    KdeConnectManager.sendMousepadSpecialKey(deviceId, specialKey)
                    val job = scope.launch {
                        delay(350L)
                        while (isActive) {
                            KdeConnectManager.sendMousepadSpecialKey(deviceId, specialKey)
                            delay(repeatMs)
                        }
                    }
                    try {
                        waitForUpOrCancellation()
                    } finally {
                        job.cancel()
                        pressed = false
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        MetroText(
            label,
            size = 20.sp,
            weight = FontWeight.SemiBold,
            color = if (pressed) ColorMath.inkOn(accent) else colors.foreground,
        )
    }
}

@Composable
private fun TouchpadMoreOverlay(
    deviceId: String,
    onClearHold: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = LocalMetroColors.current
    val accent = LocalAccent.current

    Column(
        modifier
            .widthIn(max = 460.dp)
            .fillMaxWidth()
            .border(2.dp, accent, RectangleShape)
            .background(colors.background.copy(alpha = 0.96f), RectangleShape)
            .pointerInput(Unit) { detectTapGestures { } }
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            MetroText("more keys", size = 14.sp, weight = FontWeight.SemiBold, color = accent)
            SharpButton("close", onClick = onClose)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            SharpButton("left", modifier = Modifier.weight(1f)) {
                onClearHold()
                KdeConnectManager.sendMousepadClick(deviceId, "singleclick")
            }
            SharpButton("mid", modifier = Modifier.weight(1f)) {
                onClearHold()
                KdeConnectManager.sendMousepadClick(deviceId, "middleclick")
            }
            SharpButton("bksp", modifier = Modifier.weight(1f)) {
                KdeConnectManager.sendMousepadSpecialKey(deviceId, KdePacket.KEY_BACKSPACE)
            }
            SharpButton("enter", modifier = Modifier.weight(1f)) {
                KdeConnectManager.sendMousepadSpecialKey(deviceId, KdePacket.KEY_ENTER)
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            SharpButton("tab", modifier = Modifier.weight(1f)) {
                KdeConnectManager.sendMousepadSpecialKey(deviceId, KdePacket.KEY_TAB)
            }
            SharpButton("del", modifier = Modifier.weight(1f)) {
                KdeConnectManager.sendMousepadSpecialKey(deviceId, KdePacket.KEY_DELETE)
            }
            SharpButton("end", modifier = Modifier.weight(1f)) {
                KdeConnectManager.sendMousepadSpecialKey(deviceId, KdePacket.KEY_END)
            }
        }
    }
}

@Composable
private fun MediaTab(peer: KdePeerDevice) {
    val colors = LocalMetroColors.current
    val accent = LocalAccent.current

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            MetroText("mpris players", size = 18.sp, color = accent)
            SharpButton("refresh") { KdeConnectManager.refreshMpris(peer.deviceId) }
        }

        if (peer.players.isEmpty()) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .border(1.5.dp, colors.subtle.copy(alpha = 0.5f), RectangleShape)
                    .padding(16.dp),
            ) {
                MetroText("No active media players reported by ${peer.name}.", size = 15.sp, color = colors.subtle)
            }
        } else {
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                peer.players.forEach { player ->
                    SharpButton(player, primary = player == peer.activePlayer) {
                        KdeConnectManager.selectMprisPlayer(peer.deviceId, player)
                    }
                }
            }

            Column(
                Modifier
                    .fillMaxWidth()
                    .border(2.dp, accent, RectangleShape)
                    .background(accent.copy(alpha = 0.12f), RectangleShape)
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                MetroText(
                    peer.mprisTitle.ifBlank { peer.activePlayer },
                    size = 24.sp,
                    weight = FontWeight.Light,
                    maxLines = 2,
                )
                if (peer.mprisArtist.isNotBlank()) {
                    MetroText(peer.mprisArtist, size = 16.sp, color = colors.subtle, maxLines = 1)
                }
                if (peer.mprisAlbum.isNotBlank()) {
                    MetroText(peer.mprisAlbum, size = 13.sp, color = colors.subtle, maxLines = 1)
                }
            }

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SharpButton("prev", modifier = Modifier.weight(1f)) {
                    KdeConnectManager.mprisAction(peer.deviceId, "Previous")
                }
                SharpButton(if (peer.mprisPlaying) "pause" else "play", primary = true, modifier = Modifier.weight(1.3f)) {
                    KdeConnectManager.mprisAction(peer.deviceId, "PlayPause")
                }
                SharpButton("next", modifier = Modifier.weight(1f)) {
                    KdeConnectManager.mprisAction(peer.deviceId, "Next")
                }
            }

            Row(
                Modifier
                    .fillMaxWidth()
                    .border(1.5.dp, colors.subtle.copy(alpha = 0.5f), RectangleShape)
                    .padding(12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SharpButton("vol -") { KdeConnectManager.mprisStepVolume(peer.deviceId, -5) }
                MetroText("volume ${peer.mprisVolume}%", size = 16.sp, weight = FontWeight.SemiBold)
                SharpButton("vol +") { KdeConnectManager.mprisStepVolume(peer.deviceId, 5) }
            }
        }
    }
}

@Composable
private fun CommandsTab(peer: KdePeerDevice) {
    val context = LocalContext.current
    val colors = LocalMetroColors.current
    val accent = LocalAccent.current

    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            MetroText("run commands", size = 18.sp, color = accent)
            SharpButton("refresh") { KdeConnectManager.refreshCommands(peer.deviceId) }
        }

        if (peer.commands.isEmpty()) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .border(1.5.dp, colors.subtle.copy(alpha = 0.5f), RectangleShape)
                    .padding(16.dp),
            ) {
                MetroText(
                    "No commands configured on ${peer.name}. Add commands in KDE Connect Run Commands plugin on PC.",
                    size = 15.sp,
                    color = colors.subtle,
                    maxLines = 4,
                )
            }
        } else {
            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(peer.commands, key = { it.key }) { cmd ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .border(2.dp, accent, RectangleShape)
                            .metroPress(onClick = {
                                KdeConnectManager.executeCommand(peer.deviceId, cmd.key)
                                MetroToast.show(context, "Ran: ${cmd.name}")
                            })
                            .padding(14.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            MetroText(cmd.name, size = 18.sp, weight = FontWeight.Normal)
                            if (cmd.command.isNotBlank()) {
                                MetroText(cmd.command, size = 12.sp, color = colors.subtle, maxLines = 1)
                            }
                        }
                        MarkIcon(Mark.Play, 18.dp, color = accent)
                    }
                }
            }
        }
    }
}

@Composable
private fun MoreTab(
    peer: KdePeerDevice,
    state: KdeConnectUiState,
    onUnpair: () -> Unit,
) {
    val context = LocalContext.current
    val colors = LocalMetroColors.current
    val notifAccess = remember {
        NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)
    }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        SharpButton("send phone clipboard", primary = true, modifier = Modifier.fillMaxWidth()) {
            val ok = KdeConnectManager.sendClipboard(context, peer.deviceId)
            MetroToast.show(context, if (ok) "Clipboard sent" else "Clipboard is empty")
        }

        Column(
            Modifier
                .fillMaxWidth()
                .border(1.5.dp, colors.subtle.copy(alpha = 0.5f), RectangleShape)
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            MetroText("device info", size = 16.sp, weight = FontWeight.SemiBold)
            MetroText("ID: ${peer.deviceId}", size = 12.sp, color = colors.subtle)
            MetroText("Type: ${peer.deviceType}", size = 13.sp, color = colors.subtle)
            if (peer.verificationCode.isNotBlank()) {
                MetroText("Verification code: ${peer.verificationCode}", size = 13.sp, color = colors.subtle)
            }
            peer.batteryPercent?.let {
                MetroText("Battery: $it% ${if (peer.batteryCharging) "(charging)" else ""}", size = 13.sp, color = colors.subtle)
            }
        }

        Column(
            Modifier
                .fillMaxWidth()
                .border(1.5.dp, colors.subtle.copy(alpha = 0.5f), RectangleShape)
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            MetroText("notification sync", size = 16.sp, weight = FontWeight.SemiBold)
            MetroText(
                if (notifAccess) "Notification Access granted" else "Notification Access is required to forward phone notifications to PC",
                size = 13.sp,
                color = colors.subtle,
                maxLines = 3,
            )
            if (!notifAccess) {
                SharpButton("grant notification access", primary = true) {
                    runCatching {
                        context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                }
            }
        }

        Column(
            Modifier
                .fillMaxWidth()
                .border(1.5.dp, colors.subtle.copy(alpha = 0.5f), RectangleShape)
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val a11yOn = remember { com.metrowin.launcher.gestures.LockAccessibilityService.isEnabled(context) }
            MetroText("remote touchpad input", size = 16.sp, weight = FontWeight.SemiBold)
            MetroText(
                if (a11yOn) "Accessibility Service active (this device can receive remote cursor/clicks)" else "Enable MetroWin Accessibility Service so another device's touchpad can control this screen",
                size = 13.sp,
                color = colors.subtle,
                maxLines = 3,
            )
            if (!a11yOn) {
                SharpButton("enable accessibility", primary = true) {
                    runCatching {
                        context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                }
            }
        }

        SharpButton("unpair ${peer.name}", danger = true, modifier = Modifier.fillMaxWidth(), onClick = onUnpair)
    }
}

@Composable
private fun KdeSettingsDialog(
    state: KdeConnectUiState,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val colors = LocalMetroColors.current
    var nameInput by remember(state.deviceName) { mutableStateOf(state.deviceName) }
    val hasNotifAccess = remember {
        NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)
    }

    MetroSharpDialog(title = "kde connect settings", onCancel = onDismiss) {
        Column(
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            MetroText("device name", size = 14.sp, color = colors.subtle)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                MetroTextField(
                    value = nameInput,
                    onValueChange = { nameInput = it },
                    placeholder = "Device name",
                    modifier = Modifier.weight(1f),
                )
                SharpButton("save", primary = true) {
                    KdeConnectManager.setDeviceName(context, nameInput)
                    MetroToast.show(context, "Saved")
                }
            }

            MetroToggle("auto start service", state.autoStart, { KdeConnectManager.setAutoStart(context, it) })
            MetroToggle("forward notifications", state.notifSync, { KdeConnectManager.setNotifSync(context, it) })
            MetroToggle("sync clipboard", state.clipboardSync, { KdeConnectManager.setClipboardSync(context, it) })

            if (!hasNotifAccess) {
                SharpButton("grant notification access", primary = true, modifier = Modifier.fillMaxWidth()) {
                    runCatching {
                        context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                }
            }

            MetroText("ID: ${state.deviceId}", size = 11.sp, color = colors.subtle)
            SharpButton("close", modifier = Modifier.fillMaxWidth(), onClick = onDismiss)
        }
    }
}

@Composable
private fun CircleActionButton(
    label: String,
    active: Boolean,
    onClick: () -> Unit,
    icon: @Composable (Color) -> Unit,
) {
    val colors = LocalMetroColors.current
    val accent = LocalAccent.current
    val ringColor = if (active) accent else colors.foreground
    val ink = if (active) ColorMath.inkOn(accent) else colors.foreground
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier.metroPress(onClick = onClick),
    ) {
        Box(
            Modifier
                .size(46.dp)
                .clip(CircleShape)
                .background(if (active) accent else Color.Transparent, CircleShape)
                .border(2.dp, ringColor, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            icon(ink)
        }
        MetroText(label, size = 11.sp, color = colors.subtle, maxLines = 1)
    }
}

@Composable
private fun KdePeerBattery(percent: Int, charging: Boolean, color: Color) {
    val info = BatteryInfo(percent = percent, state = if (charging) BatteryState.Charging else BatteryState.Discharging)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (charging) Bolt(color)
        BatteryCell(info, color, showPercent = true)
    }
}

@Composable
private fun TouchpadCircleIconButton(
    active: Boolean,
    contentDesc: String,
    onClick: () -> Unit,
    icon: @Composable (Color) -> Unit,
) {
    val colors = LocalMetroColors.current
    val accent = LocalAccent.current
    val ring = if (active) accent else colors.foreground
    val ink = if (active) ColorMath.inkOn(accent) else colors.foreground
    Box(
        Modifier
            .size(44.dp)
            .clip(CircleShape)
            .background(if (active) accent else colors.background.copy(alpha = 0.85f), CircleShape)
            .border(2.dp, ring, CircleShape)
            .semantics { contentDescription = contentDesc }
            .metroPress(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        icon(ink)
    }
}

@Composable
private fun TouchRippleHandIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val touch = Offset(w * 0.44f, h * 0.30f)
        val stroke = 2.dp.toPx()

        // Concentric touch ripple rings around fingertip
        drawCircle(color.copy(alpha = 0.8f), radius = w * 0.10f, center = touch, style = Stroke(stroke))
        drawCircle(color.copy(alpha = 0.55f), radius = w * 0.19f, center = touch, style = Stroke(stroke))
        drawCircle(color.copy(alpha = 0.3f), radius = w * 0.28f, center = touch, style = Stroke(stroke * 0.9f))

        // Minimalist outlined hand with index finger touching the center ring
        val hand = Path().apply {
            moveTo(w * 0.38f, h * 0.56f)
            lineTo(w * 0.38f, h * 0.30f)
            lineTo(w * 0.50f, h * 0.30f)
            lineTo(w * 0.50f, h * 0.48f)
            lineTo(w * 0.60f, h * 0.48f)
            lineTo(w * 0.60f, h * 0.52f)
            lineTo(w * 0.70f, h * 0.52f)
            lineTo(w * 0.70f, h * 0.57f)
            lineTo(w * 0.78f, h * 0.57f)
            lineTo(w * 0.78f, h * 0.80f)
            lineTo(w * 0.68f, h * 0.92f)
            lineTo(w * 0.38f, h * 0.92f)
            lineTo(w * 0.24f, h * 0.70f)
            lineTo(w * 0.32f, h * 0.62f)
            close()
        }
        drawPath(hand, color, style = Stroke(stroke, cap = StrokeCap.Butt, join = StrokeJoin.Miter))
    }
}

@Composable
private fun KeyboardGlyphIcon(color: Color) {
    Canvas(Modifier.size(22.dp)) {
        val w = size.width
        val h = size.height
        val stroke = 1.8.dp.toPx()
        drawRect(color, topLeft = Offset(0f, h * 0.20f), size = Size(w, h * 0.60f), style = Stroke(stroke))
        // Key dots + spacebar inside
        val y1 = h * 0.36f
        val y2 = h * 0.52f
        val kw = w * 0.12f
        val kh = h * 0.08f
        listOf(0.16f, 0.35f, 0.53f, 0.72f).forEach { rx ->
            drawRect(color, Offset(w * rx, y1), Size(kw, kh))
        }
        listOf(0.22f, 0.44f, 0.66f).forEach { rx ->
            drawRect(color, Offset(w * rx, y2), Size(kw, kh))
        }
        drawRect(color, Offset(w * 0.25f, h * 0.66f), Size(w * 0.50f, h * 0.07f))
    }
}

@Composable
private fun MoreDotsGlyphIcon(color: Color) {
    Canvas(Modifier.size(20.dp)) {
        val r = 2.dp.toPx()
        val cy = size.height / 2f
        drawCircle(color, r, Offset(size.width * 0.20f, cy))
        drawCircle(color, r, Offset(size.width * 0.50f, cy))
        drawCircle(color, r, Offset(size.width * 0.80f, cy))
    }
}

@Composable
private fun NaviCrossGlyphIcon(color: Color) {
    Canvas(Modifier.size(20.dp)) {
        val w = size.width
        val h = size.height
        val stroke = 1.8.dp.toPx()
        val tip = w * 0.16f
        // Cross lines
        drawLine(color, Offset(w / 2f, h * 0.10f), Offset(w / 2f, h * 0.90f), stroke)
        drawLine(color, Offset(w * 0.10f, h / 2f), Offset(w * 0.90f, h / 2f), stroke)
        // Arrow heads
        val heads = Path().apply {
            // Up
            moveTo(w / 2f - tip, h * 0.26f); lineTo(w / 2f, h * 0.10f); lineTo(w / 2f + tip, h * 0.26f)
            // Down
            moveTo(w / 2f - tip, h * 0.74f); lineTo(w / 2f, h * 0.90f); lineTo(w / 2f + tip, h * 0.74f)
            // Left
            moveTo(w * 0.26f, h / 2f - tip); lineTo(w * 0.10f, h / 2f); lineTo(w * 0.26f, h / 2f + tip)
            // Right
            moveTo(w * 0.74f, h / 2f - tip); lineTo(w * 0.90f, h / 2f); lineTo(w * 0.74f, h / 2f + tip)
        }
        drawPath(heads, color, style = Stroke(stroke, cap = StrokeCap.Butt, join = StrokeJoin.Miter))
    }
}

@Composable
private fun SharpButton(
    label: String,
    modifier: Modifier = Modifier,
    primary: Boolean = false,
    danger: Boolean = false,
    horizontalPadding: Dp = 12.dp,
    onClick: () -> Unit,
) {
    val colors = LocalMetroColors.current
    val accent = LocalAccent.current
    val fill = when {
        danger -> Danger
        primary -> accent
        else -> Color.Transparent
    }
    val border = when {
        danger -> Danger
        primary -> accent
        else -> colors.foreground.copy(alpha = 0.7f)
    }
    val ink = when {
        danger -> Color.White
        primary -> ColorMath.inkOn(accent)
        else -> colors.foreground
    }
    Box(
        modifier
            .border(2.dp, border, RectangleShape)
            .background(fill, RectangleShape)
            .metroPress(onClick = onClick)
            .padding(horizontal = horizontalPadding, vertical = 9.dp),
        contentAlignment = Alignment.Center,
    ) {
        MetroText(
            label,
            size = 14.sp,
            weight = FontWeight.SemiBold,
            color = ink,
            maxLines = 1,
        )
    }
}

@Composable
private fun MetroSharpDialog(
    title: String,
    onCancel: () -> Unit,
    content: @Composable () -> Unit,
) {
    val colors = LocalMetroColors.current
    DialogFrame(onCancel = onCancel, title = title) {
        Column(
            Modifier
                .fillMaxWidth()
                .background(colors.background, RectangleShape)
                .border(2.dp, LocalAccent.current, RectangleShape)
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            MetroText(title, size = 24.sp, weight = FontWeight.Light)
            content()
        }
    }
}
