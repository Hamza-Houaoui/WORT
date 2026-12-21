package com.metrowin.launcher.ui.weather

import com.metrowin.launcher.ui.components.Spacing
import com.metrowin.launcher.ui.components.MetroType
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.metrowin.launcher.R
import com.metrowin.launcher.data.AirQuality
import com.metrowin.launcher.data.HourForecast
import com.metrowin.launcher.data.MoonPhase
import com.metrowin.launcher.data.OpenMeteo
import com.metrowin.launcher.data.RainOutlook
import com.metrowin.launcher.data.WeatherBlock
import com.metrowin.launcher.data.WeatherCondition
import kotlin.math.cos
import kotlin.math.sin
import com.metrowin.launcher.data.WeatherData
import com.metrowin.launcher.ui.components.MetroText
import com.metrowin.launcher.ui.theme.LocalAccent
import com.metrowin.launcher.ui.theme.LocalMetroColors
import java.time.LocalDate
import java.util.Locale

/** One number with a plain decimal point of the language of the phone, one decimal. */
internal fun decimal(value: Double) = String.format(Locale.getDefault(), "%.1f", value)

/** The line that says when it rains or stops raining ("Rain expected in 3 h"). */
@Composable
internal fun rainOutlookText(outlook: RainOutlook): String = when {
    outlook.raining && outlook.hours != null -> stringResource(R.string.weather_rain_stops, outlook.hours)
    outlook.raining -> stringResource(R.string.weather_rain_all_day)
    outlook.hours != null -> stringResource(R.string.weather_rain_in, outlook.hours)
    else -> stringResource(R.string.weather_rain_none)
}

/**
 * The temperature of the next hours as a thin accent line with a dot for each hour, and the chance of rain as bars under it. The hours are
 * written under it every third one, and the first, now, is the one with the big dot and its word in the accent colour.
 */
@Composable
internal fun TemperatureChart(hours: List<HourForecast>, modifier: Modifier = Modifier) {
    if (hours.size < 3) return
    val colors = LocalMetroColors.current
    val accent = LocalAccent.current
    val low = hours.minOf { it.temperature }
    val high = hours.maxOf { it.temperature }
    val description = stringResource(R.string.weather_chart_description, low, high)
    val clock = java.time.format.DateTimeFormatter.ofLocalizedTime(java.time.format.FormatStyle.SHORT)
    Column(modifier.fillMaxWidth().testTag("weather:chart"), verticalArrangement = Arrangement.spacedBy(Spacing.Small)) {
        Canvas(Modifier.fillMaxWidth().height(110.dp).semantics { contentDescription = description }) {
            val padTop = 10.dp.toPx()
            val padBottom = 10.dp.toPx()
            val usable = size.height - padTop - padBottom
            // Each hour has its own slot, and the dot of it is in the middle, over the label under it.
            val slot = size.width / hours.size
            val range = (high - low).coerceAtLeast(1)
            fun point(i: Int) = Offset((i + 0.5f) * slot, padTop + usable * (1f - (hours[i].temperature - low).toFloat() / range))
            hours.forEachIndexed { i, hour ->
                val chance = (hour.rainChance ?: 0) / 100f
                if (chance > 0f) {
                    val barWidth = (slot * 0.6f).coerceAtLeast(2f)
                    drawRect(
                        colors.subtle.copy(alpha = 0.35f),
                        Offset((i + 0.5f) * slot - barWidth / 2, size.height - chance * size.height * 0.5f),
                        Size(barWidth, chance * size.height * 0.5f),
                    )
                }
            }
            val path = Path()
            hours.indices.forEach { i -> point(i).let { if (i == 0) path.moveTo(it.x, it.y) else path.lineTo(it.x, it.y) } }
            drawPath(path, accent, style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round))
            hours.indices.forEach { i -> if (i > 0) drawCircle(accent, 3.dp.toPx(), point(i)) }
            // Now: a ring round a dot, so it reads as the place the line starts from.
            drawCircle(accent, 7.dp.toPx(), point(0), style = Stroke(width = 2.dp.toPx()))
            drawCircle(accent, 3.5.dp.toPx(), point(0))
        }
        Row(Modifier.fillMaxWidth()) {
            hours.forEachIndexed { i, hour ->
                Box(Modifier.weight(1f), contentAlignment = androidx.compose.ui.Alignment.Center) {
                    val label = when {
                        i == 0 -> stringResource(R.string.weather_now)
                        i >= 2 && i % 3 == 0 -> hour.time.format(clock)
                        else -> null
                    }
                    if (label != null) {
                        MetroText(
                            label, size = MetroType.Micro, weight = if (i == 0) FontWeight.Bold else FontWeight.Normal, color = if (i == 0) accent else colors.subtle,
                            maxLines = 1, minScale = 1f, modifier = Modifier.wrapContentWidth(unbounded = true),
                        )
                    }
                }
            }
        }
        MetroText("$low° – $high°", size = MetroType.Caption, weight = FontWeight.Normal, color = colors.subtle, maxLines = 1, modifier = Modifier.align(androidx.compose.ui.Alignment.CenterHorizontally))
    }
}

/** The air: the index with its word, then the particles and gases. */
@Composable
internal fun AirBlock(air: AirQuality, showAir: Boolean, showPollen: Boolean) {
    val colors = LocalMetroColors.current
    val levels = stringArrayResource(R.array.aqi_levels)
    val pollenNames = stringArrayResource(R.array.pollen_names)
    val pollenLevels = stringArrayResource(R.array.pollen_levels)
    if (showAir && air.aqi != null) {
        MetroText(stringResource(R.string.weather_air_title), size = MetroType.Lead, color = colors.subtle, modifier = Modifier.padding(top = 20.dp, bottom = 6.dp))
        Column(Modifier.testTag("weather:air"), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = androidx.compose.ui.Alignment.Bottom) {
                MetroText("${air.aqi}", size = 40.sp)
                MetroText(levels[OpenMeteo.aqiLevel(air.aqi)], size = MetroType.Subtitle, weight = FontWeight.Normal, modifier = Modifier.padding(start = Spacing.Large, bottom = 6.dp))
            }
            val parts = listOfNotNull(
                air.pm25?.let { "PM2.5 $it" }, air.pm10?.let { "PM10 $it" }, air.ozone?.let { "O₃ $it" }, air.no2?.let { "NO₂ $it" },
            )
            if (parts.isNotEmpty()) {
                MetroText(
                    parts.joinToString("   ") + "  µg/m³", size = MetroType.Note, weight = FontWeight.Normal, color = colors.subtle, maxLines = 2,
                )
            }
        }
    }
    if (showPollen && air.pollen.isNotEmpty()) {
        MetroText(stringResource(R.string.weather_pollen_title), size = MetroType.Lead, color = colors.subtle, modifier = Modifier.padding(top = 20.dp, bottom = 6.dp))
        Column(Modifier.testTag("weather:pollen"), verticalArrangement = Arrangement.spacedBy(Spacing.Small)) {
            air.pollen.forEach { (plant, grains) ->
                val name = pollenNames[OpenMeteo.POLLEN.indexOf(plant).coerceAtLeast(0)]
                Row(Modifier.fillMaxWidth()) {
                    MetroText(name, size = MetroType.Lead, modifier = Modifier.weight(1f))
                    MetroText("${pollenLevels[OpenMeteo.pollenLevel(grains)]} · $grains", size = MetroType.Body, weight = FontWeight.Normal, color = colors.subtle, maxLines = 1)
                }
            }
        }
    }
}

/** Crisp Windows Phone Metro outline weather icon matching the classic Nokia Lumia Weather look. */
@Composable
internal fun MetroWeatherIcon(
    condition: WeatherCondition,
    modifier: Modifier = Modifier,
    isDay: Boolean = true,
    tint: Color = LocalMetroColors.current.foreground,
) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val stroke = Stroke(width = (w * 0.085f).coerceAtLeast(2f), cap = StrokeCap.Round, join = StrokeJoin.Round)

        fun drawSun(cx: Float, cy: Float, r: Float) {
            drawCircle(tint, radius = r * 0.48f, center = Offset(cx, cy), style = stroke)
            val inner = r * 0.72f
            val outer = r * 0.98f
            for (i in 0 until 8) {
                val a = (i * Math.PI / 4.0)
                drawLine(
                    tint,
                    start = Offset(cx + (inner * cos(a)).toFloat(), cy + (inner * sin(a)).toFloat()),
                    end = Offset(cx + (outer * cos(a)).toFloat(), cy + (outer * sin(a)).toFloat()),
                    strokeWidth = stroke.width,
                    cap = StrokeCap.Round,
                )
            }
        }

        fun drawCloud(left: Float, top: Float, cw: Float, ch: Float) {
            val path = Path().apply {
                val baseY = top + ch
                moveTo(left + cw * 0.24f, baseY)
                lineTo(left + cw * 0.78f, baseY)
                cubicTo(left + cw * 0.96f, baseY, left + cw, top + ch * 0.68f, left + cw * 0.88f, top + ch * 0.54f)
                cubicTo(left + cw * 0.84f, top + ch * 0.42f, left + cw * 0.72f, top + ch * 0.40f, left + cw * 0.66f, top + ch * 0.42f)
                cubicTo(left + cw * 0.62f, top + ch * 0.14f, left + cw * 0.32f, top + ch * 0.08f, left + cw * 0.24f, top + ch * 0.36f)
                cubicTo(left + cw * 0.04f, top + ch * 0.40f, left + cw * 0.02f, baseY, left + cw * 0.24f, baseY)
                close()
            }
            drawPath(path, tint, style = stroke)
        }

        fun drawDrop(cx: Float, topY: Float, r: Float) {
            val p = Path().apply {
                moveTo(cx, topY)
                lineTo(cx + r * 0.85f, topY + r * 1.4f)
                cubicTo(cx + r, topY + r * 2.1f, cx - r, topY + r * 2.1f, cx - r * 0.85f, topY + r * 1.4f)
                close()
            }
            drawPath(p, tint)
        }

        when (condition) {
            WeatherCondition.Clear -> {
                if (isDay) {
                    drawSun(w * 0.5f, h * 0.5f, w * 0.42f)
                } else {
                    val p = Path().apply {
                        arcTo(
                            androidx.compose.ui.geometry.Rect(w * 0.2f, h * 0.18f, w * 0.82f, h * 0.82f),
                            startAngleDegrees = -60f,
                            sweepAngleDegrees = 240f,
                            forceMoveTo = false,
                        )
                        cubicTo(w * 0.38f, h * 0.65f, w * 0.42f, h * 0.32f, w * 0.66f, h * 0.22f)
                    }
                    drawPath(p, tint, style = stroke)
                }
            }
            WeatherCondition.PartlyCloudy -> {
                if (isDay) drawSun(w * 0.66f, h * 0.34f, w * 0.24f)
                drawCloud(w * 0.10f, h * 0.30f, w * 0.72f, h * 0.48f)
            }
            WeatherCondition.Cloudy -> {
                drawCloud(w * 0.26f, h * 0.20f, w * 0.64f, h * 0.42f)
                drawCloud(w * 0.08f, h * 0.36f, w * 0.70f, h * 0.46f)
            }
            WeatherCondition.Fog -> {
                drawCloud(w * 0.12f, h * 0.18f, w * 0.76f, h * 0.46f)
                drawLine(tint, Offset(w * 0.18f, h * 0.76f), Offset(w * 0.82f, h * 0.76f), stroke.width, StrokeCap.Round)
                drawLine(tint, Offset(w * 0.26f, h * 0.89f), Offset(w * 0.74f, h * 0.89f), stroke.width, StrokeCap.Round)
            }
            WeatherCondition.Drizzle, WeatherCondition.Rain, WeatherCondition.Showers -> {
                drawCloud(w * 0.12f, h * 0.14f, w * 0.76f, h * 0.48f)
                val dropR = w * 0.075f
                drawDrop(w * 0.34f, h * 0.68f, dropR)
                drawDrop(w * 0.56f, h * 0.72f, dropR)
                if (condition != WeatherCondition.Drizzle) drawDrop(w * 0.44f, h * 0.80f, dropR * 0.85f)
            }
            WeatherCondition.Snow -> {
                drawCloud(w * 0.12f, h * 0.14f, w * 0.76f, h * 0.48f)
                val r = w * 0.055f
                drawCircle(tint, r, Offset(w * 0.34f, h * 0.76f))
                drawCircle(tint, r, Offset(w * 0.50f, h * 0.84f))
                drawCircle(tint, r, Offset(w * 0.66f, h * 0.76f))
            }
            WeatherCondition.Thunderstorm -> {
                drawCloud(w * 0.12f, h * 0.12f, w * 0.76f, h * 0.46f)
                val bolt = Path().apply {
                    moveTo(w * 0.54f, h * 0.60f)
                    lineTo(w * 0.40f, h * 0.76f)
                    lineTo(w * 0.52f, h * 0.76f)
                    lineTo(w * 0.42f, h * 0.94f)
                }
                drawPath(bolt, tint, style = stroke)
            }
        }
    }
}
