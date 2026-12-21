package com.metrowin.launcher.ui.start

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.metrowin.launcher.data.AppGridPrefs
import com.metrowin.launcher.data.BatteryInfo
import com.metrowin.launcher.data.BatteryState
import com.metrowin.launcher.model.TileSize
import com.metrowin.launcher.ui.anim.metroPress
import com.metrowin.launcher.ui.components.AppIcon
import com.metrowin.launcher.ui.components.BatteryCell
import com.metrowin.launcher.ui.components.Bolt
import com.metrowin.launcher.ui.components.GlyphIcon
import com.metrowin.launcher.ui.components.Mark
import com.metrowin.launcher.ui.components.MarkIcon
import com.metrowin.launcher.ui.components.MetroText
import com.metrowin.launcher.ui.theme.ColorMath
import com.metrowin.launcher.ui.theme.LocalAccent
import com.metrowin.launcher.ui.theme.LocalMetroColors
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Windows 8 PC-inspired tablet Start screen:
 * horizontal scrolling Metro tiles + fixed right Charms-style sidebar (Apps/Start, Search, Settings, Wi-Fi, Battery, Time).
 */
@Composable
fun Win8StartScreen(
    cells: List<StartCell>,
    showingApps: Boolean,
    battery: BatteryInfo?,
    actions: StartActions,
    onToggleApps: () -> Unit,
    onOpenSearch: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenQuickPanel: () -> Unit,
    appListContent: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val colors = LocalMetroColors.current
    val accent = LocalAccent.current

    Row(
        Modifier
            .fillMaxSize()
            .background(colors.background),
    ) {
        // Main Content: either Windows 8 Horizontal Start or Full-Screen App List
        Box(
            Modifier
                .weight(1f)
                .fillMaxHeight(),
        ) {
            if (showingApps) {
                appListContent()
            } else {
                Win8HorizontalStart(
                    cells = cells,
                    actions = actions,
                    onOpenSettings = onOpenSettings,
                )
            }
        }

        // Fixed Right Windows 8 Sidebar (Charms-style)
        Win8RightSidebar(
            context = context,
            showingApps = showingApps,
            battery = battery,
            accent = accent,
            onToggleApps = onToggleApps,
            onOpenSearch = onOpenSearch,
            onOpenSettings = onOpenSettings,
            onOpenQuickPanel = onOpenQuickPanel,
        )
    }
}

@Composable
private fun Win8HorizontalStart(
    cells: List<StartCell>,
    actions: StartActions,
    onOpenSettings: () -> Unit,
) {
    val colors = LocalMetroColors.current
    val accent = LocalAccent.current
    val context = LocalContext.current
    val gridConfig by AppGridPrefs.state(context).collectAsState()
    // Pack cells into 230dp-wide slots (1 Wide OR 2 Medium side-by-side per row), 4 rows per column
    val slots = remember(cells) { buildWin8Columns(cells, rowsPerCol = 4) }

    Column(
        Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        // Windows 8 "Start" Header + User badge
        Row(
            Modifier
                .fillMaxWidth()
                .padding(start = 36.dp, end = 28.dp, top = 24.dp, bottom = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            MetroText("Start", size = 42.sp, weight = FontWeight.Light, color = colors.foreground)
            Row(
                Modifier
                    .metroPress(onClick = onOpenSettings)
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                MetroText(Build.MODEL.take(16), size = 18.sp, weight = FontWeight.Light, color = colors.foreground)
                Box(
                    Modifier
                        .size(34.dp)
                        .background(accent, RectangleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    MetroText(
                        Build.MODEL.firstOrNull()?.uppercase() ?: "U",
                        size = 16.sp,
                        weight = FontWeight.SemiBold,
                        color = ColorMath.inkOn(accent),
                    )
                }
            }
        }

        // Vertically centered 4-row horizontal Windows 8 tile groups
        Box(
            Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentAlignment = Alignment.CenterStart,
        ) {
            LazyRow(
                Modifier.fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 36.dp, vertical = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(28.dp),
            ) {
                items(slots) { colRows ->
                    Column(
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        colRows.forEach { rowCells ->
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                rowCells.forEach { cell ->
                                    Win8TileCard(
                                        cell = cell,
                                        paletteIndex = gridConfig.paletteIndex,
                                        accent = accent,
                                        fullRow = rowCells.size == 1 && ((cell as? AppCell)?.tile?.size == TileSize.Wide || (cell as? AppCell)?.tile?.size == TileSize.Large),
                                        onTap = { actions.onClick(cell) },
                                        onLongPress = { actions.onLongClick(cell) },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun buildWin8Columns(cells: List<StartCell>, rowsPerCol: Int): List<List<List<StartCell>>> {
    val rows = mutableListOf<List<StartCell>>()
    var i = 0
    while (i < cells.size) {
        val c = cells[i]
        val size = (c as? AppCell)?.tile?.size ?: TileSize.Medium
        if (size == TileSize.Wide || size == TileSize.Large) {
            rows.add(listOf(c))
            i++
        } else {
            val next = cells.getOrNull(i + 1)
            val nextSize = (next as? AppCell)?.tile?.size
            if (next != null && nextSize != TileSize.Wide && nextSize != TileSize.Large) {
                rows.add(listOf(c, next))
                i += 2
            } else {
                rows.add(listOf(c))
                i++
            }
        }
    }
    return rows.chunked(rowsPerCol)
}

@Composable
private fun Win8TileCard(
    cell: StartCell,
    paletteIndex: Int,
    accent: Color,
    fullRow: Boolean,
    onTap: () -> Unit,
    onLongPress: () -> Unit,
) {
    val appCell = cell as? AppCell
    val folderCell = cell as? FolderCell
    val tileSize = appCell?.tile?.size ?: TileSize.Medium
    val customColor = appCell?.tile?.color ?: folderCell?.folder?.color ?: 0
    val item = appCell?.item
    val (width, height) = when (tileSize) {
        TileSize.Large -> 230.dp to 230.dp
        TileSize.Wide -> 230.dp to 112.dp
        TileSize.Small -> 82.dp to 82.dp
        else -> 112.dp to 112.dp
    }
    val appIconModeColor = if (customColor == 0 && paletteIndex == AppGridPrefs.PALETTE_APP_ICON && item != null && item.glyph == null) {
        com.metrowin.launcher.ui.components.rememberOriginalIconColor(item)
    } else {
        null
    }
    val tileBg = when {
        customColor != 0 -> Color(customColor)
        appIconModeColor != null -> appIconModeColor
        paletteIndex >= 0 -> AppGridPrefs.paletteColor(paletteIndex, cell.key)?.let(::Color) ?: accent
        else -> accent
    }
    val ink = com.metrowin.launcher.ui.theme.ColorMath.inkOn(tileBg)

    Box(
        Modifier
            .size(width, height)
            .background(tileBg, RectangleShape)
            .combinedClickable(onClick = onTap, onLongClick = onLongPress)
            .padding(10.dp),
    ) {
        if (item != null) {
            val glyph = item.glyph
            if (glyph != null) {
                GlyphIcon(
                    glyph = glyph,
                    size = 40.dp,
                    color = ink,
                    modifier = Modifier.align(Alignment.Center),
                )
            } else {
                AppIcon(
                    item = item,
                    size = 40.dp,
                    modifier = Modifier.align(Alignment.Center),
                    tint = ink,
                )
            }
            MetroText(
                item.label,
                size = 12.sp,
                weight = FontWeight.Normal,
                color = ink,
                maxLines = 1,
                modifier = Modifier.align(Alignment.BottomStart),
            )
        } else {
            MetroText(
                folderCell?.folder?.name ?: "Folder",
                size = 13.sp,
                color = ink,
                modifier = Modifier.align(Alignment.BottomStart),
            )
        }
    }
}

@Composable
private fun Win8RightSidebar(
    context: Context,
    showingApps: Boolean,
    battery: BatteryInfo?,
    accent: Color,
    onToggleApps: () -> Unit,
    onOpenSearch: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenQuickPanel: () -> Unit,
) {
    val colors = LocalMetroColors.current
    var nowText by remember { mutableStateOf(formatTimeNow()) }
    var wifiOn by remember { mutableStateOf(isWifiConnected(context)) }

    LaunchedEffect(Unit) {
        while (true) {
            nowText = formatTimeNow()
            wifiOn = isWifiConnected(context)
            delay(15_000L)
        }
    }

    Box(
        Modifier
            .width(84.dp)
            .fillMaxHeight()
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(vertical = 14.dp),
    ) {
        // Centered action group: Search, Windows Start/Apps, Settings
        Column(
            Modifier.align(Alignment.Center),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            SidebarAction(label = "Search", active = false, accent = accent, onClick = onOpenSearch) {
                MarkIcon(Mark.Search, 24.dp, color = colors.foreground)
            }

            SidebarAction(
                label = if (showingApps) "Start" else "Apps",
                active = true,
                accent = accent,
                onClick = onToggleApps,
            ) {
                Win8StartLogoIcon(accent)
            }

            SidebarAction(label = "Settings", active = false, accent = accent, onClick = onOpenSettings) {
                MarkIcon(Mark.Gear, 24.dp, color = colors.foreground)
            }
        }

        // Bottom System Status Stack: Wi-Fi, Battery, Time
        Column(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .metroPress(onClick = onOpenQuickPanel)
                .padding(vertical = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            WifiGlyphIcon(if (wifiOn) colors.foreground else colors.foreground.copy(alpha = 0.35f))

            if (battery != null) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    if (battery.state == BatteryState.Charging) Bolt(colors.foreground)
                    BatteryCell(battery, colors.foreground, showPercent = true)
                }
            }

            MetroText(nowText, size = 16.sp, weight = FontWeight.Light, color = colors.foreground)
        }
    }
}

@Composable
private fun SidebarAction(
    label: String,
    active: Boolean,
    accent: Color,
    onClick: () -> Unit,
    icon: @Composable () -> Unit,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .metroPress(onClick = onClick)
            .padding(vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        icon()
        MetroText(
            label,
            size = 11.sp,
            color = if (active) accent else LocalMetroColors.current.foreground.copy(alpha = 0.8f),
            maxLines = 1,
        )
    }
}

@Composable
private fun Win8StartLogoIcon(color: Color) {
    Canvas(Modifier.size(24.dp)) {
        val w = size.width
        val h = size.height
        val g = 2.dp.toPx()
        val cw = (w - g) / 2f
        val ch = (h - g) / 2f
        drawRect(color, Offset(0f, 0f), Size(cw, ch))
        drawRect(color, Offset(cw + g, 0f), Size(cw, ch))
        drawRect(color, Offset(0f, ch + g), Size(cw, ch))
        drawRect(color, Offset(cw + g, ch + g), Size(cw, ch))
    }
}

@Composable
private fun WifiGlyphIcon(color: Color) {
    Canvas(Modifier.size(20.dp)) {
        val w = size.width
        val h = size.height
        val stroke = 1.8.dp.toPx()
        listOf(0.85f, 0.58f, 0.32f).forEach { scale ->
            val path = Path().apply {
                moveTo(w * (0.5f - scale * 0.45f), h * (0.78f - scale * 0.45f))
                quadraticTo(w * 0.5f, h * (0.78f - scale * 0.72f), w * (0.5f + scale * 0.45f), h * (0.78f - scale * 0.45f))
            }
            drawPath(path, color, style = Stroke(stroke, cap = StrokeCap.Round))
        }
        drawCircle(color, 1.8.dp.toPx(), Offset(w * 0.5f, h * 0.80f))
    }
}

private fun formatTimeNow(): String = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())

private fun isWifiConnected(context: Context): Boolean = runCatching {
    val cm = context.getSystemService(ConnectivityManager::class.java) ?: return@runCatching false
    val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return@runCatching false) ?: return@runCatching false
    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
}.getOrDefault(false)
