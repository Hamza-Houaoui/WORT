package com.metrowin.launcher.ui.settings

import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationManagerCompat
import com.metrowin.launcher.R
import com.metrowin.launcher.ecosystem.EcosystemBackup
import com.metrowin.launcher.ecosystem.EcosystemPrefs
import com.metrowin.launcher.kdeconnect.KdeConnectActivity
import com.metrowin.launcher.kdeconnect.KdeConnectManager
import com.metrowin.launcher.ui.actioncenter.MetroToast
import com.metrowin.launcher.ui.components.MetroButton
import com.metrowin.launcher.ui.components.MetroText
import com.metrowin.launcher.ui.components.MetroTextField
import com.metrowin.launcher.ui.components.SettingLabel
import com.metrowin.launcher.ui.theme.LocalMetroColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Dedicated "devices" tab in Win Launcher Settings for native KDE Connect v7 configuration,
 * service toggle, pairing summary, Quick/Home shortcuts, and notification/clipboard sync.
 */
@Composable
fun DevicesPage(env: SettingsEnv) {
    val context = LocalContext.current
    val state by KdeConnectManager.state.collectAsState()
    var deviceName by remember(state.deviceName) { mutableStateOf(state.deviceName) }
    val hasNotifAccess = remember(env.notificationAccess) {
        env.notificationAccess || NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)
    }

    SettingsPage {
        val statusSummary = when {
            !state.running -> stringResource(R.string.devices_status_stopped)
            state.connectedCount > 0 -> stringResource(R.string.devices_status_connected, state.connectedCount)
            else -> stringResource(R.string.devices_status_ready)
        }
        InfoSetting(stringResource(R.string.devices_status_label), statusSummary)

        ToggleSetting(
            label = stringResource(R.string.devices_service_title),
            checked = state.running,
            onChange = { on -> if (on) KdeConnectManager.startService(context) else KdeConnectManager.stopService(context) },
            hint = stringResource(R.string.devices_service_hint),
            tag = "devices:service",
            id = "devices.service",
        )

        WithInfo("devices.name", stringResource(R.string.devices_name_title), Modifier.settingAnchor("devices.name")) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SettingLabel(stringResource(R.string.devices_name_title))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    MetroTextField(
                        value = deviceName,
                        onValueChange = { deviceName = it },
                        placeholder = stringResource(R.string.devices_name_hint),
                        modifier = Modifier.weight(1f),
                    )
                    MetroButton(stringResource(R.string.devices_name_save)) {
                        KdeConnectManager.setDeviceName(context, deviceName)
                        MetroToast.show(context, context.getString(R.string.devices_saved))
                    }
                }
            }
        }

        ToggleSetting(
            label = stringResource(R.string.devices_autostart_title),
            checked = state.autoStart,
            onChange = { KdeConnectManager.setAutoStart(context, it) },
            hint = stringResource(R.string.devices_autostart_hint),
            tag = "devices:autostart",
            id = "devices.autostart",
        )

        ToggleSetting(
            label = stringResource(R.string.devices_notifs_title),
            checked = state.notifSync,
            onChange = { enabled ->
                KdeConnectManager.setNotifSync(context, enabled)
                if (enabled && !hasNotifAccess) {
                    runCatching {
                        context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                }
            },
            hint = stringResource(
                if (hasNotifAccess) R.string.devices_notifs_hint else R.string.devices_notifs_grant_hint,
            ),
            tag = "devices:notifs",
            id = "devices.notifs",
        )

        ToggleSetting(
            label = stringResource(R.string.devices_clipboard_title),
            checked = state.clipboardSync,
            onChange = { KdeConnectManager.setClipboardSync(context, it) },
            hint = stringResource(R.string.devices_clipboard_hint),
            tag = "devices:clipboard",
            id = "devices.clipboard",
        )

        ActionSetting(
            text = stringResource(R.string.devices_open_title),
            onClick = {
                if (!KdeConnectManager.isRunning()) KdeConnectManager.startService(context)
                runCatching {
                    context.startActivity(Intent(context, KdeConnectActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            },
            hint = stringResource(R.string.devices_open_hint),
            tag = "devices:open",
            id = "devices.open",
        )

        ActionSetting(
            text = stringResource(R.string.devices_pin_title),
            onClick = env.onPinKdeConnect,
            hint = stringResource(R.string.devices_pin_hint),
            tag = "devices:pin",
            id = "devices.pin",
        )

        if (state.devices.any { it.paired }) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SettingHeading(stringResource(R.string.devices_paired_heading))
                state.devices.filter { it.paired }.forEach { peer ->
                    val detail = buildString {
                        append(if (peer.online) "online" else "offline")
                        if (peer.ipAddress.isNotBlank()) append(" · ${peer.ipAddress}")
                        peer.batteryPercent?.let { append(" · $it%") }
                    }
                    InfoSetting(peer.name, detail)
                }
            }
        } else {
            MetroText(
                stringResource(R.string.devices_none_paired),
                size = 14.sp,
                color = LocalMetroColors.current.subtle,
            )
        }

        // Ecosystem Hub & Encrypted Telegram Backup
        val eco by EcosystemPrefs.state(context).collectAsState()
        val scope = rememberCoroutineScope()
        var passInput by remember(eco.passphrase) { mutableStateOf(eco.passphrase) }
        var tgTokenInput by remember(eco.telegramBotToken) { mutableStateOf(eco.telegramBotToken) }
        var tgChatInput by remember(eco.telegramBackupChatId) { mutableStateOf(eco.telegramBackupChatId) }
        val restoreLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            uri ?: return@rememberLauncherForActivityResult
            scope.launch {
                val msg = withContext(Dispatchers.IO) {
                    val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: return@withContext "Could not read file"
                    EcosystemBackup.restoreEncryptedBundle(context, bytes, restoreLayoutAndSettings = true).fold(
                        onSuccess = { it },
                        onFailure = { it.message ?: "Restore failed" },
                    )
                }
                MetroToast.show(context, msg)
            }
        }

        SettingHeading("ecosystem hub")
        MetroTextField(passInput, { passInput = it }, "Shared encryption passphrase", password = true)
        MetroTextField(tgTokenInput, { tgTokenInput = it }, "Telegram Backup Bot Token")
        MetroTextField(tgChatInput, { tgChatInput = it }, "Telegram Backup Channel ID")
        MetroButton("save ecosystem keys", Modifier.fillMaxWidth()) {
            EcosystemPrefs.update(context) {
                it.copy(
                    passphrase = passInput,
                    telegramBotToken = tgTokenInput.trim(),
                    telegramBackupChatId = tgChatInput.trim(),
                )
            }
            MetroToast.show(context, "Ecosystem settings saved")
        }

        ToggleSetting(
            label = "Daily encrypted Telegram backup",
            checked = eco.dailyBackupEnabled,
            onChange = { on -> EcosystemPrefs.update(context) { it.copy(dailyBackupEnabled = on) } },
            hint = "Encrypts Launcher, Wallet & app manifests with AES-256 once a day",
            tag = "eco:daily",
            id = "eco.daily",
        )
        ToggleSetting(
            label = "Wi-Fi only backup",
            checked = eco.wifiOnlyBackup,
            onChange = { on -> EcosystemPrefs.update(context) { it.copy(wifiOnlyBackup = on) } },
            hint = "Upload daily Telegram backup only on Wi-Fi",
            tag = "eco:wifi",
            id = "eco.wifi",
        )
        ToggleSetting(
            label = "Syncthing fallback",
            checked = eco.syncthingFallback,
            onChange = { on -> EcosystemPrefs.update(context) { it.copy(syncthingFallback = on) } },
            hint = "Allow Win Gallery, Music P&P & BFE to use Syncthing in addition to LAN/Tailscale",
            tag = "eco:syncthing",
            id = "eco.syncthing",
        )
        ToggleSetting(
            label = "Use Ecosystem apps as default",
            checked = eco.preferEcosystemApps,
            onChange = { on -> EcosystemPrefs.update(context) { it.copy(preferEcosystemApps = on) } },
            hint = "Open Win Gallery, Music P&P & BFE from Launcher Photos/Music/Files tiles",
            tag = "eco:defaults",
            id = "eco.defaults",
        )

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MetroButton("backup now", Modifier.weight(1f)) {
                scope.launch {
                    val msg = withContext(Dispatchers.IO) {
                        EcosystemBackup.uploadToTelegram(context).fold(
                            onSuccess = { it },
                            onFailure = { it.message ?: "Backup failed" },
                        )
                    }
                    MetroToast.show(context, msg)
                }
            }
            MetroButton("restore", Modifier.weight(1f)) {
                restoreLauncher.launch(arrayOf("*/*"))
            }
        }
        MetroButton("sync peers now", Modifier.fillMaxWidth()) {
            scope.launch {
                val ok = withContext(Dispatchers.IO) { KdeConnectManager.broadcastEcosystemSync(context) }
                MetroToast.show(context, if (ok) "Synced to connected peers" else "No paired online peers or missing passphrase")
            }
        }
        MetroButton("open metrodrop (airdrop / quick share)", Modifier.fillMaxWidth()) {
            runCatching { context.startActivity(Intent(context, com.metrowin.launcher.metrodrop.MetroDropActivity::class.java)) }
        }

        val ecoApps = listOf(
            listOf("com.wingallery.app") to "Win Gallery",
            listOf("app.podium", "app.podium.debug") to "Music P&P",
            listOf("com.the412banner.bfe") to "BFE File Manager",
        )
        ecoApps.forEach { (pkgs, title) ->
            val installed = remember(pkgs) {
                pkgs.any { pkg -> runCatching { context.packageManager.getPackageInfo(pkg, 0); true }.getOrDefault(false) }
            }
            val st = pkgs.firstNotNullOfOrNull { eco.appStatuses[it] }
            val summary = when {
                !installed -> "not installed"
                st != null && st.status.isNotBlank() -> st.status
                else -> "installed · ready"
            }
            InfoSetting(title, summary)
        }
    }
}
