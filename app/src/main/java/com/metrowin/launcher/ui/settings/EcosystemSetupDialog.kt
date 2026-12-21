package com.metrowin.launcher.ui.settings

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.metrowin.launcher.ecosystem.EcosystemPrefs
import com.metrowin.launcher.kdeconnect.KdeConnectActivity
import com.metrowin.launcher.kdeconnect.KdeConnectManager
import com.metrowin.launcher.kdeconnect.KdeConnectPrefs
import com.metrowin.launcher.ui.components.MetroButton
import com.metrowin.launcher.ui.components.MetroText
import com.metrowin.launcher.ui.theme.LocalAccent
import com.metrowin.launcher.ui.theme.LocalMetroColors
import org.json.JSONObject

internal data class EcosystemSetupStatus(
    val kdeNeedsSetup: Boolean,
    val kdeReason: String,
    val bfeInstalled: Boolean,
    val tailscaleNeedsSetup: Boolean,
    val tailscaleReason: String,
    val syncthingNeedsSetup: Boolean,
    val syncthingReason: String,
) {
    val anyMissing: Boolean
        get() = kdeNeedsSetup || (bfeInstalled && (tailscaleNeedsSetup || syncthingNeedsSetup))
}

internal object EcosystemSetupPrompt {
    private const val PREF_NAME = "ecosystem_setup_prompt"
    private const val KEY_NEVER = "never_ask"
    private const val KEY_LAST_SNOOZE_MS = "last_snooze_ms"
    private const val SNOOZE_MS = 10L * 60L * 1000L

    fun isSuppressed(context: Context): Boolean {
        val sp = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        if (sp.getBoolean(KEY_NEVER, false)) return true
        val last = sp.getLong(KEY_LAST_SNOOZE_MS, 0L)
        return System.currentTimeMillis() - last < SNOOZE_MS
    }

    fun snooze(context: Context) {
        context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putLong(KEY_LAST_SNOOZE_MS, System.currentTimeMillis()).apply()
    }

    fun neverAsk(context: Context) {
        context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_NEVER, true).apply()
    }

    fun inspect(context: Context): EcosystemSetupStatus {
        val kdePrefs = KdeConnectPrefs.read(context)
        val kdeRunning = KdeConnectManager.isRunning()
        val kdeNeeds = kdePrefs.trustedIds.isEmpty() || !kdeRunning
        val kdeReason = when {
            kdePrefs.trustedIds.isEmpty() -> "No paired devices"
            !kdeRunning -> "Service stopped"
            else -> "Ready (${kdePrefs.trustedIds.size} paired)"
        }

        val bfeInstalled = runCatching {
            context.packageManager.getPackageInfo("com.the412banner.bfe", 0)
            true
        }.getOrDefault(false)

        val eco = EcosystemPrefs.read(context)
        val bfeJson = runCatching { JSONObject(eco.bfeConfigJson) }.getOrNull()
        val tsConnected = bfeJson?.optBoolean("tailscaleConnected", false) == true
        val tsRaw = bfeJson?.optString("tailscale").orEmpty()
        val tsReason = when {
            tsConnected -> "Connected"
            tsRaw.isNotBlank() -> tsRaw
            else -> "Not configured / Disconnected"
        }

        val stConnected = bfeJson?.optBoolean("syncthingConnected", false) == true ||
            bfeJson?.optBoolean("syncthing", false) == true
        val stDetail = bfeJson?.optString("syncthingDetail").orEmpty()
        val stReason = when {
            stConnected -> "Active"
            stDetail.isNotBlank() -> stDetail
            else -> "Off / Not running"
        }

        return EcosystemSetupStatus(
            kdeNeedsSetup = kdeNeeds,
            kdeReason = kdeReason,
            bfeInstalled = bfeInstalled,
            tailscaleNeedsSetup = !tsConnected,
            tailscaleReason = tsReason,
            syncthingNeedsSetup = !stConnected,
            syncthingReason = stReason,
        )
    }
}

/**
 * Watches initial launch + screen unlock (`ACTION_USER_PRESENT`) and shows a neat Metro
 * setup popup when KDE Connect has no paired devices or Tailscale / Syncthing are unconfigured/off.
 */
@Composable
internal fun EcosystemSetupPromptHost(blockedByOtherDialog: Boolean) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var checkTick by remember { mutableIntStateOf(1) }
    var visible by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<EcosystemSetupStatus?>(null) }

    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                if (intent.action == Intent.ACTION_USER_PRESENT) {
                    checkTick++
                }
            }
        }
        val filter = IntentFilter(Intent.ACTION_USER_PRESENT)
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            context.registerReceiver(receiver, filter)
        }
        onDispose { runCatching { context.unregisterReceiver(receiver) } }
    }

    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME && visible) {
                val fresh = EcosystemSetupPrompt.inspect(context)
                status = fresh
                if (!fresh.anyMissing) visible = false
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    androidx.compose.runtime.LaunchedEffect(checkTick, blockedByOtherDialog) {
        if (blockedByOtherDialog || EcosystemSetupPrompt.isSuppressed(context)) return@LaunchedEffect
        val inspected = EcosystemSetupPrompt.inspect(context)
        if (inspected.anyMissing) {
            status = inspected
            visible = true
        }
    }

    val current = status
    if (visible && current != null && !blockedByOtherDialog) {
        EcosystemSetupDialog(
            status = current,
            onOpenKde = {
                if (!KdeConnectManager.isRunning()) KdeConnectManager.startService(context)
                runCatching { context.startActivity(Intent(context, KdeConnectActivity::class.java)) }
            },
            onOpenBfe = {
                context.packageManager.getLaunchIntentForPackage("com.the412banner.bfe")?.let { intent ->
                    runCatching { context.startActivity(intent) }
                }
            },
            onLater = {
                EcosystemSetupPrompt.snooze(context)
                visible = false
            },
            onNever = {
                EcosystemSetupPrompt.neverAsk(context)
                visible = false
            },
        )
    }
}

@Composable
private fun EcosystemSetupDialog(
    status: EcosystemSetupStatus,
    onOpenKde: () -> Unit,
    onOpenBfe: () -> Unit,
    onLater: () -> Unit,
    onNever: () -> Unit,
) {
    val colors = LocalMetroColors.current
    val accent = LocalAccent.current

    Dialog(onDismissRequest = onLater) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(colors.background)
                .border(2.dp, accent),
        ) {
            Box(Modifier.fillMaxWidth().background(accent).padding(horizontal = 18.dp, vertical = 12.dp)) {
                MetroText("ecosystem setup", size = 18.sp, weight = FontWeight.SemiBold, color = Color.White)
            }
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                MetroText(
                    "Turn on & pair your sync services so your devices stay connected:",
                    size = 14.sp,
                    color = colors.subtle,
                )

                SetupServiceRow(
                    title = "KDE Connect",
                    detail = status.kdeReason,
                    needsAction = status.kdeNeedsSetup,
                    buttonLabel = "open",
                    onClick = onOpenKde,
                )

                if (status.bfeInstalled) {
                    SetupServiceRow(
                        title = "Tailscale",
                        detail = status.tailscaleReason,
                        needsAction = status.tailscaleNeedsSetup,
                        buttonLabel = "open bfe",
                        onClick = onOpenBfe,
                    )
                    SetupServiceRow(
                        title = "Syncthing",
                        detail = status.syncthingReason,
                        needsAction = status.syncthingNeedsSetup,
                        buttonLabel = "open bfe",
                        onClick = onOpenBfe,
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    MetroButton("later", Modifier.weight(1f), onClick = onLater)
                    MetroButton("don't ask", Modifier.weight(1f), onClick = onNever)
                }
            }
        }
    }
}

@Composable
private fun SetupServiceRow(
    title: String,
    detail: String,
    needsAction: Boolean,
    buttonLabel: String,
    onClick: () -> Unit,
) {
    val colors = LocalMetroColors.current
    val accent = LocalAccent.current
    val indicatorColor = if (needsAction) Color(0xFFE53935) else accent

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.surface)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier
                .background(indicatorColor)
                .padding(horizontal = 5.dp, vertical = 12.dp),
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            MetroText(title, size = 16.sp, weight = FontWeight.SemiBold, color = colors.foreground)
            MetroText(detail, size = 13.sp, color = if (needsAction) indicatorColor else colors.subtle, maxLines = 2)
        }
        if (needsAction) {
            MetroButton(buttonLabel, onClick = onClick)
        } else {
            MetroText("✓", size = 18.sp, weight = FontWeight.Bold, color = accent)
        }
    }
}
