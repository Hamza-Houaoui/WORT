package com.metrowin.launcher.wallet

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.metrowin.launcher.ui.mini.MiniActivity

/** The wallet of the launcher: loyalty cards, tickets, and Vergi tax records with PDF/image attachments. */
class WalletActivity : MiniActivity() {
    private var sharedUri by mutableStateOf<Uri?>(null)
    private var sharedMime by mutableStateOf("")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        readShareIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        readShareIntent(intent)
    }

    private fun readShareIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        val uri: Uri? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_STREAM)
        }
        if (uri != null) {
            sharedUri = uri
            sharedMime = intent.type.orEmpty()
        }
    }

    @Composable
    override fun Content() = WalletScreen(
        sharedUri = sharedUri,
        sharedMime = sharedMime,
        onClearShared = {
            sharedUri = null
            sharedMime = ""
        },
    )
}
