package com.metrowin.launcher.metrodrop

import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.WindowInsets
import android.view.WindowManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.metrowin.launcher.data.IconLoader
import com.metrowin.launcher.data.SettingsStore
import com.metrowin.launcher.notifications.OverlayTheme
import com.metrowin.launcher.notifications.OverlayWindowOwner
import com.metrowin.launcher.notifications.overBars
import com.metrowin.launcher.ui.components.MetroText
import com.metrowin.launcher.ui.theme.LocalAccent
import com.metrowin.launcher.ui.theme.LocalMetroColors
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * AirDrop-style Metro bottom overlay card showing live file transfer progress & completion
 * over any open app when `SYSTEM_ALERT_WINDOW` is granted.
 */
internal class MetroDropOverlayWindow(private val app: Context) {
    private val handler = Handler(Looper.getMainLooper())
    private val icons by lazy { IconLoader(app) }
    private val stateFlow = MutableStateFlow<DropTransferState?>(null)
    private val visibleFlow = MutableStateFlow(false)

    private var shown: Shown? = null
    private val hideLater = Runnable { dismiss() }
    private val removeWindowLater = Runnable { removeWindow() }

    private class Shown(val view: ComposeView, val owner: OverlayWindowOwner, val windows: WindowManager)

    fun showOrUpdate(state: DropTransferState) {
        if (!Settings.canDrawOverlays(app)) return
        handler.post {
            handler.removeCallbacks(hideLater)
            handler.removeCallbacks(removeWindowLater)
            stateFlow.value = state
            if (shown == null) attachWindow()
            visibleFlow.value = true
            if (state.done || state.error != null) {
                handler.postDelayed(hideLater, DONE_SHOW_MS)
            }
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
                    val st by stateFlow.collectAsState()
                    val vis by visibleFlow.collectAsState()
                    MetroDropOverlayCard(
                        state = st,
                        visible = vis,
                        bottomPaddingDp = bottomInset,
                        onOpen = { uri ->
                            dismiss()
                            runCatching {
                                val intent = Intent(Intent.ACTION_VIEW).apply {
                                    setDataAndType(uri, app.contentResolver.getType(uri) ?: "*/*")
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                app.startActivity(intent)
                            }
                        },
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
        private const val DONE_SHOW_MS = 4_500L
        private const val EXIT_MS = 300L
    }
}

@Composable
private fun MetroDropOverlayCard(
    state: DropTransferState?,
    visible: Boolean,
    bottomPaddingDp: Int,
    onOpen: (android.net.Uri) -> Unit,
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
        val barColor = if (state.error != null) Color(0xFFE53935) else accent
        val header = when {
            state.error != null -> "metrodrop · failed"
            state.done && state.sending -> "metrodrop · sent (${state.route})"
            state.done -> "metrodrop · saved (${state.route})"
            state.sending -> "metrodrop · sending (${state.route})"
            else -> "metrodrop · auto-accept (${state.route})"
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp)
                .padding(bottom = bottomPaddingDp.dp)
                .background(cardBg)
                .pointerInput(state.savedUri) {
                    detectTapGestures {
                        val uri = state.savedUri
                        if (state.done && uri != null) onOpen(uri) else onDismiss()
                    }
                }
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
                Modifier.padding(horizontal = 20.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    MetroText(header, size = 13.sp, weight = FontWeight.SemiBold, color = barColor)
                    if (!state.done && state.error == null && state.totalBytes > 0L) {
                        MetroText("${(state.progress * 100).toInt()}%", size = 13.sp, weight = FontWeight.SemiBold, color = colors.foreground)
                    }
                }
                MetroText(state.peerName, size = 24.sp, weight = FontWeight.Light, color = colors.foreground, maxLines = 1)
                MetroText(
                    state.error ?: state.fileName,
                    size = 14.sp,
                    color = if (state.error != null) Color(0xFFE53935) else colors.subtle,
                    maxLines = 1,
                )
                Box(Modifier.fillMaxWidth().height(4.dp).background(colors.subtle.copy(alpha = 0.2f))) {
                    Box(Modifier.fillMaxWidth(state.progress).height(4.dp).background(barColor))
                }
                if (state.done && state.savedUri != null) {
                    MetroText("Tap to open", size = 12.sp, color = accent)
                }
            }
        }
    }
}
