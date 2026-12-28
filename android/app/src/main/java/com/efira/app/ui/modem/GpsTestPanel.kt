package com.efira.app.ui.modem

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.efira.app.R
import com.efira.app.core.Lengths
import com.efira.app.modem.GnssReceiver
import com.efira.app.modem.GnssSat
import com.efira.app.modem.GnssState
import com.efira.app.modem.GnssWatch
import com.efira.app.modem.ResolvedSim
import com.efira.app.modem.Spoofing
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.GlassBox
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Everything Android reports about the GNSS receiver, with the [spoofing] verdict. The receiver runs only while this
 * is open and the app is on screen. [modifier] places it and bounds its height; overflow scrolls.
 */
@Composable
internal fun GpsTestPanel(sim: ResolvedSim?, spoofing: Spoofing?, onClose: () -> Unit, modifier: Modifier = Modifier) {
    val colors = appColors
    val context = LocalContext.current
    val watch = remember { GnssWatch(context.applicationContext) }
    val flow = remember { watch.states() }
    val state by flow.collectAsStateWithLifecycle(initialValue = null)
    val receiver = remember { watch.receiver() }
    androidx.activity.compose.BackHandler(onBack = onClose)
    GlassBox(colors.glassPanel, RoundedCornerShape(16.dp), modifier, shadow = 8.dp) {
        Column(Modifier.fillMaxWidth()) {
            val now = state
            val seen = now?.sats.orEmpty().distinctBy { it.system to it.svid }
            val used = seen.count { sat -> now?.sats.orEmpty().any { it.used && it.system == sat.system && it.svid == sat.svid } }
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.gps_test), style = AppType.smSemibold, color = colors.foreground, modifier = Modifier.weight(1f))
                if (now != null) Text(stringResource(R.string.gps_test_in_fix, used, seen.size), style = AppType.xs, color = colors.mutedForeground)
                TitleBarButton(R.drawable.ic_close, stringResource(R.string.action_close), onClose)
            }
            Column(
                Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (now == null) {
                    Text(stringResource(R.string.gps_test_waiting), style = AppType.xs, color = colors.mutedForeground, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp))
                    return@Column
                }
                val signs = listOfNotNull(spoofing?.let { stringResource(R.string.gps_spoofed_since, replayClock(it.since)) }) + signs(now, sim) + listOfNotNull(stringResource(R.string.gps_mock).takeIf { now.fix?.let(::mock) == true })
                if (signs.isNotEmpty()) {
                    Column(
                        Modifier.fillMaxWidth().background(colors.amber.copy(alpha = if (colors.isDark) 0.14f else 0.1f), RoundedCornerShape(10.dp)).padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) { for (sign in signs) Text("· $sign", style = AppType.xs, color = colors.foreground) }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    SkyPlot(now.sats, Modifier.size(156.dp))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        val fix = now.fix
                        GpsFact(stringResource(R.string.gps_accuracy), fix?.takeIf { it.hasAccuracy() }?.let { metres(it.accuracy.toDouble(), 1) })
                        GpsFact("PDOP / HDOP / VDOP", now.nmea?.let { listOf(it.pdop, it.hdop, it.vdop).joinToString(" / ") { v -> v?.let { d -> String.format(Locale.US, "%.1f", d) } ?: "–" } })
                        GpsFact(stringResource(R.string.gps_fix_type), fixType(now))
                        GpsFact(stringResource(R.string.gps_ttff), now.ttffMs?.let { stringResource(R.string.gps_s, String.format(Locale.getDefault(), "%.1f", it / 1000.0)) })
                    }
                }
                SignalBars(now.sats)
                GpsSection(stringResource(R.string.gps_section_fix))
                FixGrid(now)
                if (now.bands.isNotEmpty()) {
                    GpsSection(stringResource(R.string.gps_section_systems))
                    GpsTable(
                        listOf(stringResource(R.string.gnss_system) to 1.2f, stringResource(R.string.gnss_band) to 0.6f, stringResource(R.string.gnss_used) to 1f, "C/N0" to 0.9f),
                        now.bands.map { band -> listOf(band.system, band.band, "${band.used} / ${band.seen}", band.cn0?.let { "${it.roundToInt()}" } ?: "–") },
                    )
                }
                if (now.sats.isNotEmpty()) {
                    GpsSection(stringResource(R.string.gps_section_sats))
                    val baseband = now.sats.any { it.basebandCn0 != null }
                    val head = buildList {
                        add(stringResource(R.string.gps_sat) to 1f)
                        add(stringResource(R.string.gps_mhz) to 1.1f)
                        add("C/N0" to 0.7f)
                        if (baseband) add("BB" to 0.6f)
                        add(stringResource(R.string.gps_elevation) to 0.6f)
                        add(stringResource(R.string.gps_azimuth) to 0.8f)
                        add(stringResource(R.string.gps_in_fix) to 0.5f)
                        add(stringResource(R.string.gps_ae) to 0.6f)
                    }
                    GpsTable(head, now.sats.map { sat ->
                        buildList {
                            add(satName(sat))
                            add(sat.frequencyMhz?.let { String.format(Locale.US, "%.2f", it) } ?: sat.band)
                            add(if (sat.cn0 > 0) sat.cn0.roundToInt().toString() else "–")
                            if (baseband) add(sat.basebandCn0?.takeIf { it > 0 }?.roundToInt()?.toString() ?: "–")
                            add("${sat.elevation.roundToInt()}°")
                            add("${sat.azimuth.roundToInt()}°")
                            add(if (sat.used) TICK else "")
                            add("${if (sat.almanac) "A" else "–"} ${if (sat.ephemeris) "E" else "–"}")
                        }
                    }, inks = now.sats.map { cn0Color(it.cn0) }, inkColumn = 2)
                }
                GpsSection("AGC")
                if (now.gains.isNotEmpty()) {
                    GpsTable(
                        listOf(stringResource(R.string.gnss_system) to 1.2f, stringResource(R.string.gnss_band) to 0.6f, "dB" to 1f, stringResource(R.string.gnss_usual) to 0.9f),
                        now.gains.map { gain -> listOf(gain.system, gain.band, String.format(Locale.US, "%.1f", gain.levelDb), gain.usualDb?.let { String.format(Locale.US, "%.1f", it) } ?: "–") },
                    )
                } else {
                    Text(stringResource(R.string.gnss_no_agc), style = AppType.xs, color = colors.mutedForeground)
                }
                GpsSection(stringResource(R.string.gps_section_receiver))
                ReceiverFacts(receiver)
            }
        }
    }
}

/** Sky plot: horizon at the rim, rings at 30° and 60° elevation, north up; satellites used in the fix are filled. */
@Composable
private fun SkyPlot(sats: List<GnssSat>, modifier: Modifier) {
    val colors = appColors
    val measurer = rememberTextMeasurer()
    val ring = colors.foreground.copy(alpha = 0.16f)
    val fill = colors.foreground.copy(alpha = 0.04f)
    val labelStyle = TextStyle(fontSize = 9.sp, color = colors.mutedForeground, fontWeight = FontWeight(600))
    val satStyle = TextStyle(fontSize = 8.sp, color = colors.foreground.copy(alpha = 0.8f))
    // One dot per satellite: its strongest band, marked used if any of its bands is.
    val dots = sats.groupBy { it.system to it.svid }.map { (_, bands) ->
        val best = bands.maxBy { it.cn0 }
        Triple(best, bands.any { it.used }, cn0Color(best.cn0))
    }
    Canvas(modifier) {
        val radius = size.minDimension / 2 - 10.dp.toPx()
        val centre = Offset(size.width / 2, size.height / 2)
        drawCircle(fill, radius, centre)
        for (elevation in listOf(0f, 30f, 60f)) drawCircle(ring, radius * (90 - elevation) / 90, centre, style = Stroke(1.dp.toPx()))
        drawLine(ring, Offset(centre.x - radius, centre.y), Offset(centre.x + radius, centre.y), 1.dp.toPx())
        drawLine(ring, Offset(centre.x, centre.y - radius), Offset(centre.x, centre.y + radius), 1.dp.toPx())
        for ((text, angle) in listOf("N" to 0.0, "E" to 90.0, "S" to 180.0, "W" to 270.0)) {
            val layout = measurer.measure(text, labelStyle)
            val r = radius + 6.dp.toPx()
            val x = centre.x + r * sin(Math.toRadians(angle)).toFloat() - layout.size.width / 2
            val y = centre.y - r * cos(Math.toRadians(angle)).toFloat() - layout.size.height / 2
            drawText(layout, topLeft = Offset(x, y))
        }
        val dot = 4.5.dp.toPx()
        for ((sat, used, color) in dots) {
            if (sat.elevation < 0) continue
            val r = radius * (90 - sat.elevation.coerceIn(0f, 90f)) / 90
            val at = Offset(
                centre.x + r * sin(Math.toRadians(sat.azimuth.toDouble())).toFloat(),
                centre.y - r * cos(Math.toRadians(sat.azimuth.toDouble())).toFloat(),
            )
            if (used) drawCircle(color, dot, at) else drawCircle(color.copy(alpha = 0.8f), dot - 0.75.dp.toPx(), at, style = Stroke(1.5.dp.toPx()))
            val label = measurer.measure("${systemLetter(sat.system)}${sat.svid}", satStyle)
            drawText(label, topLeft = Offset(at.x + dot + 1.dp.toPx(), at.y - label.size.height / 2))
        }
    }
}

/** One C/N0 bar per signal (scale to 50 dB-Hz), in constellation order; pale when not used in the fix. */
@Composable
private fun SignalBars(sats: List<GnssSat>) {
    val colors = appColors
    val heard = sats.filter { it.cn0 > 0 }
    if (heard.isEmpty()) return
    val small = AppType.xs.copy(fontSize = 9.sp, lineHeight = 11.sp, fontFeatureSettings = "tnum")
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.Bottom) {
        for (sat in heard) {
            val color = cn0Color(sat.cn0)
            Column(Modifier.width(26.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(sat.cn0.roundToInt().toString(), style = small, color = colors.mutedForeground)
                Box(Modifier.height(BAR_HEIGHT).width(12.dp), contentAlignment = Alignment.BottomCenter) {
                    Box(
                        Modifier.fillMaxWidth().height(BAR_HEIGHT * (sat.cn0.coerceIn(0.0, MAX_CN0) / MAX_CN0).toFloat())
                            .background(if (sat.used) color else color.copy(alpha = 0.35f), RoundedCornerShape(topStart = 3.dp, topEnd = 3.dp)),
                    )
                }
                Text(satName(sat), style = small, color = colors.foreground, maxLines = 1)
                Text(if (sat.band == "L1") " " else sat.band, style = small, color = colors.mutedForeground, maxLines = 1)
            }
        }
    }
}

@Composable
private fun FixGrid(state: GnssState) {
    val fix = state.fix
    val nmea = state.nmea
    val facts = buildList<Pair<String, String?>> {
        add(stringResource(R.string.gps_lat) to fix?.let { String.format(Locale.US, "%.6f°", it.latitude) })
        add(stringResource(R.string.gps_lon) to fix?.let { String.format(Locale.US, "%.6f°", it.longitude) })
        add(stringResource(R.string.gps_accuracy) to fix?.takeIf { it.hasAccuracy() }?.let { metres(it.accuracy.toDouble(), 1) })
        add(stringResource(R.string.gps_alt) to fix?.takeIf { it.hasAltitude() }?.let { metres(it.altitude, 1) })
        val msl = when {
            fix == null -> null
            android.os.Build.VERSION.SDK_INT >= 34 && fix.hasMslAltitude() -> fix.mslAltitudeMeters
            fix.hasAltitude() && nmea?.geoidM != null -> fix.altitude - nmea.geoidM
            else -> null
        }
        add(stringResource(R.string.gps_msl) to msl?.let { metres(it, 1) })
        add(stringResource(R.string.gps_vacc) to fix?.takeIf { it.hasVerticalAccuracy() }?.let { metres(it.verticalAccuracyMeters.toDouble(), 1) })
        add(stringResource(R.string.gps_speed) to fix?.takeIf { it.hasSpeed() }?.let { stringResource(Lengths.speedUnit, String.format(Locale.getDefault(), "%.1f", Lengths.speed(it.speed.toDouble()))) })
        add(stringResource(R.string.gps_speed_acc) to fix?.takeIf { it.hasSpeedAccuracy() }?.let { stringResource(Lengths.speedUnit, String.format(Locale.getDefault(), "%.1f", Lengths.speed(it.speedAccuracyMetersPerSecond.toDouble()))) })
        add(stringResource(R.string.gps_bearing) to fix?.takeIf { it.hasBearing() }?.let { "${it.bearing.roundToInt()}°" })
        add(stringResource(R.string.gps_bearing_acc) to fix?.takeIf { it.hasBearingAccuracy() }?.let { "${it.bearingAccuracyDegrees.roundToInt()}°" })
        add("PDOP" to nmea?.pdop?.let { String.format(Locale.US, "%.1f", it) })
        add("HDOP" to nmea?.hdop?.let { String.format(Locale.US, "%.1f", it) })
        add("VDOP" to nmea?.vdop?.let { String.format(Locale.US, "%.1f", it) })
        add(stringResource(R.string.gps_fix_type) to fixType(state))
        add(stringResource(R.string.gps_quality) to nmea?.quality?.let { quality(it) })
        add(stringResource(R.string.gps_geoid) to nmea?.geoidM?.let { metres(it, 1) })
        add(stringResource(R.string.gps_time) to fix?.let { utc(it.time) })
        add(stringResource(R.string.gps_age) to state.fixAt?.let { stringResource(R.string.gps_s, ((System.currentTimeMillis() - it) / 1000).coerceAtLeast(0).toString()) })
        add(stringResource(R.string.gps_clock) to state.clockGapS?.let { stringResource(R.string.gps_s, it.toString()) })
        add(stringResource(R.string.gps_ttff) to state.ttffMs?.let { stringResource(R.string.gps_s, String.format(Locale.getDefault(), "%.1f", it / 1000.0)) })
        add(stringResource(R.string.gps_leap) to state.leapSeconds?.toString())
        add(stringResource(R.string.gps_provider) to fix?.provider)
    }.filter { it.second != null }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (line in facts.chunked(3)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for ((label, value) in line) GpsCell(label, value!!)
                repeat(3 - line.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

@Composable
private fun ReceiverFacts(receiver: GnssReceiver) {
    val colors = appColors
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            GpsCell(stringResource(R.string.gps_model), receiver.model ?: "–", weight = 2f, maxLines = 3)
            GpsCell(stringResource(R.string.gps_year), receiver.year?.toString() ?: "–")
        }
        if (receiver.capabilities.isNotEmpty()) {
            Text(stringResource(R.string.gps_abilities), style = AppType.px11, color = colors.mutedForeground)
            Text(receiver.capabilities.map { stringResource(it) }.joinToString(" · "), style = AppType.xs, color = colors.foreground)
        }
    }
}

@Composable
private fun RowScope.GpsCell(label: String, value: String, weight: Float = 1f, maxLines: Int = 1) {
    Column(Modifier.weight(weight)) {
        Text(label, style = AppType.px11, color = appColors.mutedForeground, maxLines = 1)
        Text(value, style = AppType.sm.copy(fontFeatureSettings = "tnum"), color = appColors.foreground, maxLines = maxLines)
    }
}

@Composable
private fun GpsFact(label: String, value: String?) {
    Column {
        Text(label, style = AppType.px11, color = appColors.mutedForeground, maxLines = 1)
        Text(value ?: "–", style = AppType.smSemibold.copy(fontFeatureSettings = "tnum"), color = appColors.foreground, maxLines = 1)
    }
}

@Composable
private fun GpsSection(title: String) {
    Text(title, style = AppType.xsSemibold, color = appColors.mutedForeground, modifier = Modifier.padding(top = 4.dp))
}

/** A plain table: header names with weights, then rows, [TICK] drawn as one; [inks] colours one column ([inkColumn]) per row. */
@Composable
private fun GpsTable(head: List<Pair<String, Float>>, rows: List<List<String>>, inks: List<Color>? = null, inkColumn: Int = -1) {
    val colors = appColors
    val cell = AppType.xs.copy(fontFeatureSettings = "tnum")
    Column {
        Row(Modifier.fillMaxWidth().padding(bottom = 3.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            for ((title, weight) in head) Text(title, style = AppType.px11, color = colors.mutedForeground, textAlign = TextAlign.Center, maxLines = 1, modifier = Modifier.weight(weight))
        }
        rows.forEachIndexed { index, row ->
            Row(
                Modifier.fillMaxWidth()
                    .then(if (index % 2 == 0) Modifier.background(colors.foreground.copy(alpha = 0.04f), RoundedCornerShape(4.dp)) else Modifier)
                    .padding(vertical = 3.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically,
            ) {
                row.forEachIndexed { column, text ->
                    if (text == TICK) {
                        Box(Modifier.weight(head[column].second), contentAlignment = Alignment.Center) {
                            AppIcon(R.drawable.ic_check, tint = colors.emerald, size = 14.dp, description = head[column].first)
                        }
                        return@forEachIndexed
                    }
                    val ink = if (column == inkColumn) inks?.getOrNull(index) ?: colors.foreground else colors.foreground
                    Text(text, style = cell, color = ink, textAlign = TextAlign.Center, maxLines = 1, modifier = Modifier.weight(head[column].second))
                }
            }
        }
    }
}

/** A table cell that says yes. */
private const val TICK = "✓"

/** C/N0 colour: green from 30 dB-Hz, amber from 20, red below, grey when absent. */
@Composable
private fun cn0Color(cn0: Double): Color = when {
    cn0 >= 30 -> appColors.emerald
    cn0 >= 20 -> appColors.amber
    cn0 > 0 -> appColors.destructive
    else -> appColors.mutedForeground
}

@Composable
private fun metres(value: Double, decimals: Int): String =
    if (Lengths.imperial) stringResource(R.string.length_ft, String.format(Locale.getDefault(), "%.0f", Lengths.feet(value)))
    else stringResource(R.string.gps_m, String.format(Locale.getDefault(), "%.${decimals}f", value))

@Composable
private fun fixType(state: GnssState): String? = when (state.nmea?.fixType) {
    1 -> stringResource(R.string.gps_none)
    2 -> "2D"
    3 -> "3D"
    else -> null
}

@Composable
private fun quality(value: Int): String = when (value) {
    0 -> stringResource(R.string.gps_none)
    1 -> "GNSS"
    2 -> "DGNSS / SBAS"
    3 -> "PPS"
    4 -> "RTK fixed"
    5 -> "RTK float"
    6 -> stringResource(R.string.gps_quality_dr)
    else -> value.toString()
}

private fun utc(time: Long): String =
    SimpleDateFormat("HH:mm:ss", Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(time))

@Suppress("DEPRECATION")
private fun mock(fix: android.location.Location): Boolean =
    if (android.os.Build.VERSION.SDK_INT >= 31) fix.isMock else fix.isFromMockProvider

/** The usual satellite designation: constellation letter and number (G12, E05, R07, C21, J02). */
private fun satName(sat: GnssSat): String = "${systemLetter(sat.system)}${sat.svid}"

private fun systemLetter(system: String): String = when (system) {
    "GPS" -> "G"
    "Galileo" -> "E"
    "GLONASS" -> "R"
    "BeiDou" -> "C"
    "QZSS" -> "J"
    "NavIC" -> "I"
    "SBAS" -> "S"
    else -> "?"
}

private val BAR_HEIGHT = 56.dp
private const val MAX_CN0 = 50.0
