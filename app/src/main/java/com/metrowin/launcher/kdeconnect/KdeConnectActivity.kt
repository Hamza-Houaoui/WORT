package com.metrowin.launcher.kdeconnect

import android.content.Intent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import com.metrowin.launcher.ui.mini.MiniActivity

/**
 * Full-screen Windows Phone 8.1 Metro hub & control panel for KDE Connect v7.
 */
class KdeConnectActivity : MiniActivity() {
    @Composable
    override fun Content() {
        val context = LocalContext.current
        LaunchedEffect(Unit) {
            KdeConnectManager.init(context)
            if (KdeConnectPrefs.read(context).autoStart && !KdeConnectManager.isRunning()) {
                KdeConnectManager.startService(context)
            }
        }
        val state by KdeConnectManager.state.collectAsState()
        val initialDevice = intent.getStringExtra(EXTRA_DEVICE_ID)
        KdeConnectScreen(
            state = state,
            initialDeviceId = initialDevice,
            onBackClose = { finish() },
        )
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
    }

    companion object {
        const val ACTION_KDE_CONNECT = "com.metrowin.launcher.action.KDE_CONNECT"
        const val EXTRA_DEVICE_ID = "kde_device_id"
    }
}
