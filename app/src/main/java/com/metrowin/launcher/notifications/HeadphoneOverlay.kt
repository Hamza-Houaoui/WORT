package com.metrowin.launcher.notifications

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.WindowInsets
import android.view.WindowManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.metrowin.launcher.data.IconLoader
import com.metrowin.launcher.data.LivePermissions
import com.metrowin.launcher.data.SettingsStore
import com.metrowin.launcher.ui.components.MetroText
import com.metrowin.launcher.ui.theme.LocalAccent
import com.metrowin.launcher.ui.theme.LocalMetroColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.ConcurrentHashMap

internal data class HeadphonePopupState(
    val address: String,
    val name: String,
    val battery: Int = -1,
    val leftBattery: Int = -1,
    val rightBattery: Int = -1,
    val caseBattery: Int = -1,
    val serviceKind: String = "",
    val serviceConnected: Boolean = true,
    val serviceDetail: String = "",
)

/**
 * Tracks Tailscale & Syncthing connect/disconnect transitions reported by BFE
 * and shows the same Metro bottom-sliding popup over any open app.
 */
object ServiceConnectionMonitor {
    @Volatile private var lastTsConnected: Boolean? = null
    @Volatile private var lastStConnected: Boolean? = null
    @Volatile private var overlay: HeadphoneOverlayWindow? = null

    fun onBfeManifest(context: Context, manifestJson: String) {
        val app = context.applicationContext
        if (!Settings.canDrawOverlays(app)) return
        val obj = runCatching { org.json.JSONObject(manifestJson) }.getOrNull() ?: return
        val win = overlay ?: synchronized(this) { overlay ?: HeadphoneOverlayWindow(app).also { overlay = it } }

        if (obj.has("tailscaleConnected")) {
            val tsNow = obj.optBoolean("tailscaleConnected", false)
            val prev = lastTsConnected
            if ((prev == null && tsNow) || (prev != null && prev != tsNow)) {
                lastTsConnected = tsNow
                val ip = obj.optString("tailscaleIp").trim()
                val detail = if (tsNow) ip.ifBlank { obj.optString("tailscale").ifBlank { "VPN active" } } else "Disconnected"
                win.show(
                    HeadphonePopupState(
                        address = "svc:tailscale",
                        name = "Tailscale",
                        serviceKind = "tailscale",
                        serviceConnected = tsNow,
                        serviceDetail = detail,
                    ),
                )
            } else if (prev == null) {
                lastTsConnected = tsNow
            }
        }

        if (obj.has("syncthingConnected")) {
            val stNow = obj.optBoolean("syncthingConnected", false)
            val prev = lastStConnected
            if ((prev == null && stNow) || (prev != null && prev != stNow)) {
                lastStConnected = stNow
                val detail = obj.optString("syncthingDetail").ifBlank { if (stNow) "Sync active" else "Stopped" }
                win.show(
                    HeadphonePopupState(
                        address = "svc:syncthing",
                        name = "Syncthing",
                        serviceKind = "syncthing",
                        serviceConnected = stNow,
                        serviceDetail = detail,
                    ),
                )
            } else if (prev == null) {
                lastStConnected = stNow
            }
        }
    }
}

/**
 * Listens for Bluetooth audio/headphone connections across the system and shows
 * an AirPods-style Metro overlay card over any open app when `SYSTEM_ALERT_WINDOW` is granted.
 */
object BluetoothHeadphoneMonitor {
    private const val TAG = "BtHeadphoneMonitor"
    private const val ACTION_BATTERY_LEVEL_CHANGED = "android.bluetooth.device.action.BATTERY_LEVEL_CHANGED"
    private const val EXTRA_BATTERY_LEVEL = "android.bluetooth.device.extra.BATTERY_LEVEL"
    private const val METADATA_UNTETHERED_LEFT_BATTERY = 10
    private const val METADATA_UNTETHERED_RIGHT_BATTERY = 11
    private const val METADATA_UNTETHERED_CASE_BATTERY = 12
    private const val COOLDOWN_MS = 15_000L

    private var installed = false
    private val lastShownMs = ConcurrentHashMap<String, Long>()
    private var overlay: HeadphoneOverlayWindow? = null

    fun init(context: Context) {
        if (installed) return
        installed = true
        val app = context.applicationContext
        overlay = HeadphoneOverlayWindow(app)

        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            addAction(ACTION_BATTERY_LEVEL_CHANGED)
            addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
            addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                handleIntent(app, intent)
            }
        }
        if (Build.VERSION.SDK_INT >= 33) {
            app.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            app.registerReceiver(receiver, filter)
        }
    }

    @SuppressLint("MissingPermission")
    private fun handleIntent(app: Context, intent: Intent) {
        if (Build.VERSION.SDK_INT >= 31 && !LivePermissions.isGranted(app, Manifest.permission.BLUETOOTH_CONNECT)) {
            return
        }
        val device = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        } ?: return

        val address = device.address ?: return
        when (intent.action) {
            BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                lastShownMs.remove(address)
                overlay?.dismissIfAddress(address)
            }

            ACTION_BATTERY_LEVEL_CHANGED -> {
                val level = intent.getIntExtra(EXTRA_BATTERY_LEVEL, -1)
                if (level in 0..100) {
                    overlay?.updateBattery(buildState(device, level))
                }
            }

            BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED,
            BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED -> {
                val state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)
                if (state == BluetoothProfile.STATE_CONNECTED) {
                    maybeShow(app, device)
                }
            }

            BluetoothDevice.ACTION_ACL_CONNECTED -> {
                if (isAudioDevice(device)) {
                    maybeShow(app, device)
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun isAudioDevice(device: BluetoothDevice): Boolean =
        runCatching { device.bluetoothClass?.majorDeviceClass == BluetoothClass.Device.Major.AUDIO_VIDEO }.getOrDefault(false)

    @SuppressLint("MissingPermission")
    private fun maybeShow(app: Context, device: BluetoothDevice) {
        if (!Settings.canDrawOverlays(app)) return
        val address = device.address ?: return
        val now = System.currentTimeMillis()
        val prev = lastShownMs[address]
        if (prev != null && now - prev < COOLDOWN_MS) {
            overlay?.updateBattery(buildState(device, -1))
            return
        }
        lastShownMs[address] = now
        val state = buildState(device, -1)
        Log.i(TAG, "Showing headphone popup for ${state.name} ($address) bat=${state.battery}")
        overlay?.show(state)
    }

    @SuppressLint("MissingPermission")
    private fun buildState(device: BluetoothDevice, batteryHint: Int): HeadphonePopupState {
        val name = runCatching { device.name }.getOrNull()?.takeIf { it.isNotBlank() } ?: "Bluetooth Audio"
        val overall = if (batteryHint in 0..100) batteryHint else readBatteryLevel(device)
        val left = readMetadataInt(device, METADATA_UNTETHERED_LEFT_BATTERY)
        val right = readMetadataInt(device, METADATA_UNTETHERED_RIGHT_BATTERY)
        val case = readMetadataInt(device, METADATA_UNTETHERED_CASE_BATTERY)
        return HeadphonePopupState(
            address = device.address.orEmpty(),
            name = name,
            battery = overall,
            leftBattery = left,
            rightBattery = right,
            caseBattery = case,
        )
    }

    private fun readBatteryLevel(device: BluetoothDevice): Int =
        runCatching {
            val m = device.javaClass.getMethod("getBatteryLevel")
            (m.invoke(device) as? Int)?.takeIf { it in 0..100 } ?: -1
        }.getOrDefault(-1)

    @SuppressLint("MissingPermission")
    private fun readMetadataInt(device: BluetoothDevice, key: Int): Int {
        if (Build.VERSION.SDK_INT < 29) return -1
        return runCatching {
            val m = device.javaClass.getMethod("getMetadata", Int::class.javaPrimitiveType)
            val bytes = m.invoke(device, key) as? ByteArray ?: return -1
            bytes.toString(Charsets.UTF_8).trim().toIntOrNull()?.takeIf { it in 0..100 } ?: -1
        }.getOrDefault(-1)
    }
}

private class HeadphoneOverlayWindow(private val app: Context) {
    private val handler = Handler(Looper.getMainLooper())
    private val icons by lazy { IconLoader(app) }
    private val stateFlow = MutableStateFlow<HeadphonePopupState?>(null)
    private val visibleFlow = MutableStateFlow(false)

    private var shown: Shown? = null
    private val hideLater = Runnable { dismiss() }
    private val removeWindowLater = Runnable { removeWindow() }

    private class Shown(val view: ComposeView, val owner: OverlayWindowOwner, val windows: WindowManager)

    fun show(state: HeadphonePopupState) {
        handler.post {
            handler.removeCallbacks(hideLater)
            handler.removeCallbacks(removeWindowLater)
            stateFlow.value = state
            if (shown == null) {
                attachWindow()
            }
            visibleFlow.value = true
            handler.postDelayed(hideLater, SHOW_MS)
        }
    }

    fun updateBattery(state: HeadphonePopupState) {
        handler.post {
            val cur = stateFlow.value ?: return@post
            if (cur.address == state.address && visibleFlow.value) {
                stateFlow.value = cur.copy(
                    battery = if (state.battery in 0..100) state.battery else cur.battery,
                    leftBattery = if (state.leftBattery in 0..100) state.leftBattery else cur.leftBattery,
                    rightBattery = if (state.rightBattery in 0..100) state.rightBattery else cur.rightBattery,
                    caseBattery = if (state.caseBattery in 0..100) state.caseBattery else cur.caseBattery,
                )
            }
        }
    }

    fun dismissIfAddress(address: String) {
        handler.post {
            if (stateFlow.value?.address == address) dismiss()
        }
    }

    fun dismiss() {
        handler.post {
            handler.removeCallbacks(hideLater)
            visibleFlow.value = false
            handler.postDelayed(removeWindowLater, EXIT_MS)
        }
    }

    private fun attachWindow() {
        val owner = OverlayWindowOwner()
        val windows = app.getSystemService(WindowManager::class.java)
        val settings = SettingsStore.of(app).load()
        val bottomInset = navBottomInset(windows)
        val view = ComposeView(app).apply {
            setViewTreeLifecycleOwner(owner)
            setViewTreeSavedStateRegistryOwner(owner)
            setContent {
                OverlayTheme(settings, icons) {
                    val state by stateFlow.collectAsState()
                    val visible by visibleFlow.collectAsState()
                    HeadphonePopupCard(
                        state = state,
                        visible = visible,
                        bottomPaddingDp = bottomInset,
                        onDismiss = { dismiss() },
                    )
                }
            }
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.BOTTOM
            overBars()
        }
        owner.resume()
        if (runCatching { windows.addView(view, params) }.isFailure) {
            owner.destroy()
            return
        }
        shown = Shown(view, owner, windows)
    }

    private fun removeWindow() {
        val cur = shown ?: return
        shown = null
        cur.owner.destroy()
        runCatching { cur.windows.removeViewImmediate(cur.view) }
    }

    private fun navBottomInset(windows: WindowManager): Int {
        val density = app.resources.displayMetrics.density.coerceAtLeast(1f)
        val px = if (Build.VERSION.SDK_INT >= 30) {
            windows.currentWindowMetrics.windowInsets.getInsets(WindowInsets.Type.navigationBars()).bottom
        } else 0
        return (px / density).toInt() + 12
    }

    companion object {
        private const val SHOW_MS = 5_500L
        private const val EXIT_MS = 320L
    }
}

@Composable
private fun HeadphonePopupCard(
    state: HeadphonePopupState?,
    visible: Boolean,
    bottomPaddingDp: Int,
    onDismiss: () -> Unit,
) {
    val colors = LocalMetroColors.current
    val accent = LocalAccent.current
    val cardBg = if (colors.dark) Color(0xFF1B1E26) else Color.White

    AnimatedVisibility(
        visible = visible && state != null,
        enter = slideInVertically(spring(dampingRatio = 0.72f, stiffness = 260f)) { it } + fadeIn(tween(220)),
        exit = slideOutVertically(tween(260)) { it } + fadeOut(tween(220)),
    ) {
        if (state == null) return@AnimatedVisibility
        val statusLabel = when {
            state.serviceKind.isNotEmpty() && state.serviceConnected -> "connected"
            state.serviceKind.isNotEmpty() -> "disconnected"
            else -> "connected"
        }
        val barColor = if (state.serviceKind.isNotEmpty() && !state.serviceConnected) Color(0xFFE53935) else accent
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp)
                .padding(bottom = bottomPaddingDp.dp)
                .background(cardBg)
                .pointerInput(Unit) { detectTapGestures { onDismiss() } }
                .pointerInput(Unit) {
                    var dy = 0f
                    detectVerticalDragGestures(
                        onDragStart = { dy = 0f },
                        onVerticalDrag = { _, d -> dy += d; if (dy > 50f) onDismiss() },
                    )
                },
        ) {
            Box(Modifier.fillMaxWidth().height(4.dp).background(barColor))
            Column(
                Modifier.padding(horizontal = 22.dp, vertical = 18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                MetroText(statusLabel, size = 14.sp, weight = FontWeight.SemiBold, color = barColor)
                MetroText(state.name, size = 28.sp, weight = FontWeight.Light, color = colors.foreground, maxLines = 1)

                if (state.serviceKind.isNotEmpty()) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        ServiceArt(
                            kind = state.serviceKind,
                            connected = state.serviceConnected,
                            ink = colors.foreground,
                            accent = barColor,
                            modifier = Modifier.size(56.dp),
                        )
                        MetroText(state.serviceDetail, size = 16.sp, color = colors.subtle, maxLines = 2)
                    }
                } else {
                val hasParts = state.leftBattery >= 0 || state.rightBattery >= 0 || state.caseBattery >= 0
                if (hasParts) {
                    val parts = buildList {
                        if (state.leftBattery >= 0) add("left" to state.leftBattery)
                        if (state.rightBattery >= 0) add("right" to state.rightBattery)
                        if (state.caseBattery >= 0) add("case" to state.caseBattery)
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        parts.forEachIndexed { index, (label, pct) ->
                            HeadphoneBatteryPart(
                                address = state.address,
                                index = index,
                                label = label,
                                percent = pct,
                                isCase = label == "case",
                                isEarbud = label != "case",
                                accent = accent,
                                ink = colors.foreground,
                                subtle = colors.subtle,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                } else if (state.battery in 0..100) {
                    HeadphoneBatteryPart(
                        address = state.address,
                        index = 0,
                        label = "battery",
                        percent = state.battery,
                        isCase = false,
                        isEarbud = false,
                        accent = accent,
                        ink = colors.foreground,
                        subtle = colors.subtle,
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        HeadphoneArt(isCase = false, isEarbud = false, ink = colors.foreground, accent = accent, modifier = Modifier.size(56.dp))
                        MetroText("reading battery...", size = 15.sp, color = colors.subtle)
                    }
                }
                }
                Spacer(Modifier.height(2.dp))
            }
        }
    }
}

@Composable
private fun HeadphoneBatteryPart(
    address: String,
    index: Int,
    label: String,
    percent: Int,
    isCase: Boolean,
    isEarbud: Boolean,
    accent: Color,
    ink: Color,
    subtle: Color,
    modifier: Modifier = Modifier,
) {
    var shown by remember(address, index) { mutableStateOf(false) }
    LaunchedEffect(address, index) {
        delay(140L * index + 100L)
        shown = true
    }
    val pop by animateFloatAsState(
        if (shown) 1f else 0.4f,
        spring(dampingRatio = 0.55f, stiffness = 380f),
        label = "hp_pop",
    )
    Column(
        modifier = modifier
            .scale(pop)
            .alpha(if (shown) 1f else 0f),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        HeadphoneArt(isCase = isCase, isEarbud = isEarbud, ink = ink, accent = accent, modifier = Modifier.size(64.dp))
        MetroText("$percent%", size = 26.sp, weight = FontWeight.Light, color = ink)
        Box(Modifier.width(56.dp).height(4.dp).background(subtle.copy(alpha = 0.25f))) {
            val fillColor = if (percent <= 15) Color(0xFFE53935) else accent
            Box(Modifier.fillMaxWidth(percent / 100f).height(4.dp).background(fillColor))
        }
        MetroText(label, size = 12.sp, color = subtle)
    }
}

@Composable
private fun ServiceArt(
    kind: String,
    connected: Boolean,
    ink: Color,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val r = w * 0.09f
        if (kind == "tailscale") {
            val cols = listOf(0.24f, 0.50f, 0.76f)
            val rows = listOf(0.24f, 0.50f, 0.76f)
            rows.forEachIndexed { ri, ry ->
                cols.forEachIndexed { ci, rx ->
                    val active = ri == 1 || (ri == 0 && ci == 1) || (ri == 2 && ci == 1)
                    val c = when {
                        connected && active -> accent
                        active -> ink.copy(alpha = 0.7f)
                        else -> ink.copy(alpha = 0.25f)
                    }
                    drawCircle(c, radius = r, center = Offset(w * rx, h * ry))
                }
            }
        } else {
            val stroke = Stroke(width = w * 0.06f, cap = StrokeCap.Round)
            drawCircle(if (connected) accent else ink.copy(alpha = 0.5f), radius = w * 0.34f, center = Offset(w * 0.5f, h * 0.5f), style = stroke)
            val nodes = listOf(Offset(w * 0.5f, h * 0.24f), Offset(w * 0.73f, h * 0.64f), Offset(w * 0.27f, h * 0.64f))
            drawLine(ink, nodes[0], nodes[1], strokeWidth = w * 0.05f)
            drawLine(ink, nodes[1], nodes[2], strokeWidth = w * 0.05f)
            drawLine(ink, nodes[2], nodes[0], strokeWidth = w * 0.05f)
            nodes.forEach { pt -> drawCircle(if (connected) accent else ink, radius = w * 0.075f, center = pt) }
        }
    }
}

@Composable
private fun HeadphoneArt(
    isCase: Boolean,
    isEarbud: Boolean,
    ink: Color,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val stroke = Stroke(width = w * 0.06f, cap = StrokeCap.Round)
        when {
            isCase -> {
                drawRoundRect(ink, Offset(w * 0.22f, h * 0.18f), Size(w * 0.56f, h * 0.64f), CornerRadius(w * 0.14f), style = stroke)
                drawLine(ink.copy(alpha = 0.6f), Offset(w * 0.22f, h * 0.42f), Offset(w * 0.78f, h * 0.42f), strokeWidth = w * 0.045f)
                drawCircle(accent, radius = w * 0.045f, center = Offset(w * 0.5f, h * 0.60f))
            }
            isEarbud -> {
                drawCircle(ink, radius = w * 0.19f, center = Offset(w * 0.5f, h * 0.34f), style = stroke)
                drawLine(ink, Offset(w * 0.5f, h * 0.53f), Offset(w * 0.5f, h * 0.84f), strokeWidth = w * 0.11f, cap = StrokeCap.Round)
                drawCircle(accent, radius = w * 0.06f, center = Offset(w * 0.5f, h * 0.34f))
            }
            else -> {
                drawArc(
                    color = ink,
                    startAngle = 180f,
                    sweepAngle = 180f,
                    useCenter = false,
                    topLeft = Offset(w * 0.18f, h * 0.16f),
                    size = Size(w * 0.64f, h * 0.60f),
                    style = stroke,
                )
                drawRoundRect(accent, Offset(w * 0.12f, h * 0.48f), Size(w * 0.16f, h * 0.30f), CornerRadius(w * 0.06f))
                drawRoundRect(accent, Offset(w * 0.72f, h * 0.48f), Size(w * 0.16f, h * 0.30f), CornerRadius(w * 0.06f))
            }
        }
    }
}
