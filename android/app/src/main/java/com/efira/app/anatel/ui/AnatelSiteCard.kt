package com.efira.app.anatel.ui

import android.content.Intent
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.efira.app.R
import com.efira.app.anatel.AnatelMapLayer
import com.efira.app.anatel.AnatelSite
import com.efira.app.anatel.AnatelTech
import com.efira.app.anatel.EquipmentCatalog
import com.efira.app.anatel.SpectrumAggregator
import com.efira.app.anatel.TowerEstimationResult
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.pressable
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Bottom map card (rendered inside Efira's `PanelSlot`) showing detailed Anatel Licenciamento / SEI
 * station info: collapsible compact bar (keeping sector petals visible on map pan), multi-station
 * switcher, serving tower estimation breakdown, merged carriers with contiguous bandwidth aggregation,
 * per-technology sectors, and RRU/Antenna equipment info.
 */
@Composable
fun AnatelSiteCard(
    sites: List<AnatelSite>,
    initialStationId: Long?,
    selectedTech: AnatelTech?,
    collapsed: Boolean,
    catalog: EquipmentCatalog,
    estimation: TowerEstimationResult?,
    onSelectCandidate: (AnatelSite) -> Unit,
    onSelectTech: (AnatelTech) -> Unit,
    onToggleCollapsed: () -> Unit,
    onClose: () -> Unit,
) {
    if (sites.isEmpty()) return
    val colors = appColors
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current

    var stationIdx by remember(sites, initialStationId) {
        mutableIntStateOf(
            sites.indexOfFirst { it.stationId == initialStationId }.coerceAtLeast(0),
        )
    }
    val site = sites[stationIdx.coerceIn(sites.indices)]
    val techIdx = remember(site.stationId, selectedTech) {
        val wanted = selectedTech?.code
        val idx = if (wanted != null) site.techs.indexOfFirst { it.tech == wanted } else -1
        if (idx >= 0) idx else 0
    }
    val activeTech = site.techs.getOrNull(techIdx.coerceIn(0, (site.techs.size - 1).coerceAtLeast(0)))
    val candidateMatch = remember(estimation, site.stationId) {
        estimation?.candidates?.firstOrNull { it.site.stationId == site.stationId }
    }
    val cityUf = remember(site.city, site.uf) {
        listOf(site.city, site.uf).filter { it.isNotBlank() }.joinToString(" / ")
    }
    val subtitleText = remember(site.displayId, cityUf) {
        listOf(site.displayId, cityUf).filter { it.isNotBlank() }.joinToString(" · ")
    }
    val chevronRotation by animateFloatAsState(
        targetValue = if (collapsed) 0f else 180f,
        animationSpec = tween(180),
        label = "anatelCardChevron",
    )

    Column(Modifier.fillMaxWidth()) {
        // Fixed header (tap toggles collapse/expand)
        Row(
            Modifier
                .fillMaxWidth()
                .pressable(onToggleCollapsed, shape = RoundedCornerShape(16.dp), pressedScale = 0.99f)
                .padding(start = 14.dp, end = 8.dp, top = 10.dp, bottom = if (collapsed) 4.dp else 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            val dotColor = remember(site.entity) { Color(AndroidColor.parseColor(AnatelMapLayer.entityColorHex(site.entity))) }
            Box(Modifier.size(14.dp).background(dotColor, CircleShape))
            Column(Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        site.entity + if (!site.active) " (Inactive)" else "",
                        style = AppType.lg,
                        color = colors.foreground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (site.isSei) {
                        val seiAmber = Color(0xFFF59E0B)
                        Box(
                            Modifier
                                .background(seiAmber.copy(alpha = 0.18f), RoundedCornerShape(6.dp))
                                .border(1.dp, seiAmber.copy(alpha = 0.65f), RoundedCornerShape(6.dp))
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        ) {
                            Text(
                                if (site.isSeiUpgrade) "SEI Upgrade" else "SEI",
                                style = AppType.xsSemibold,
                                color = seiAmber,
                            )
                        }
                    }
                }
                Text(
                    subtitleText,
                    style = AppType.xs,
                    color = colors.mutedForeground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Box(
                Modifier
                    .size(32.dp)
                    .pressable(onToggleCollapsed, shape = CircleShape, pressedScale = 0.9f),
                contentAlignment = Alignment.Center,
            ) {
                AppIcon(
                    R.drawable.ic_chevron_up,
                    tint = colors.mutedForeground,
                    size = 17.dp,
                    modifier = Modifier.rotate(chevronRotation),
                )
            }
            if (!collapsed) {
                Box(
                    Modifier
                        .size(32.dp)
                        .pressable({
                            val uri = Uri.parse("geo:${site.lat},${site.lon}?q=${site.lat},${site.lon}(${Uri.encode("${site.entity} ${site.displayId}")})")
                            runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, uri)) }
                        }, shape = CircleShape, pressedScale = 0.9f),
                    contentAlignment = Alignment.Center,
                ) {
                    AppIcon(R.drawable.ic_external, tint = colors.mutedForeground, size = 16.dp)
                }
            }
            Box(
                Modifier
                    .size(32.dp)
                    .pressable(onClose, shape = CircleShape, pressedScale = 0.9f),
                contentAlignment = Alignment.Center,
            ) {
                AppIcon(R.drawable.ic_close, tint = colors.mutedForeground, size = 18.dp)
            }
        }

        // Compact essential bar when collapsed: selected tech switcher + active tech bands summary (keeps sector petals live)
        AnimatedVisibility(
            visible = collapsed,
            enter = expandVertically(tween(180)) + fadeIn(tween(150)),
            exit = shrinkVertically(tween(150)) + fadeOut(tween(120)),
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(start = 14.dp, end = 14.dp, bottom = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (site.techs.isNotEmpty()) {
                    Row(
                        Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        site.techs.forEachIndexed { idx, ti ->
                            val active = idx == techIdx
                            Box(
                                Modifier
                                    .background(if (active) colors.primary.copy(alpha = 0.22f) else colors.muted, RoundedCornerShape(8.dp))
                                    .border(1.dp, if (active) colors.primary else colors.border, RoundedCornerShape(8.dp))
                                    .pressable({
                                        AnatelTech.fromCode(ti.tech)?.let(onSelectTech)
                                    }, shape = RoundedCornerShape(8.dp))
                                    .padding(horizontal = 9.dp, vertical = 4.dp),
                            ) {
                                Text(
                                    ti.tech,
                                    style = AppType.xsSemibold,
                                    color = if (active) colors.primary else colors.foreground,
                                )
                            }
                        }
                        if (candidateMatch != null) {
                            Box(
                                Modifier
                                    .background(colors.primary.copy(alpha = 0.14f), RoundedCornerShape(8.dp))
                                    .padding(horizontal = 8.dp, vertical = 4.dp),
                            ) {
                                Text(
                                    "Serving · ${candidateMatch.distanceM.roundToInt()} m",
                                    style = AppType.xsSemibold,
                                    color = colors.primary,
                                )
                            }
                        }
                    }
                }
                if (activeTech != null && activeTech.bands.isNotEmpty()) {
                    val bandsLine = remember(activeTech) {
                        activeTech.bands.joinToString(" · ") { b ->
                            val clean = if (b.band == "7P") "7" else b.band
                            val tag = when {
                                clean.startsWith("BC", ignoreCase = true) || clean.startsWith("CDMA", ignoreCase = true) -> clean
                                activeTech.tech == "NR" -> "n$clean"
                                else -> "B$clean"
                            }
                            val bw = if (b.totalBwMhz > 0.0) " ${SpectrumAggregator.formatBw(b.totalBwMhz)}" else ""
                            "$tag$bw"
                        }
                    }
                    Text(
                        bandsLine,
                        style = AppType.xs,
                        color = colors.mutedForeground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        // Full expanded scrollable details
        AnimatedVisibility(
            visible = !collapsed,
            modifier = Modifier.weight(1f, fill = false),
            enter = expandVertically(tween(200)) + fadeIn(tween(160)),
            exit = shrinkVertically(tween(160)) + fadeOut(tween(120)),
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 14.dp)
                    .padding(bottom = 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // Multi-station disambiguation switcher (carrier name only, without site IDs)
                if (sites.size > 1) {
                    Row(
                        Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        sites.forEachIndexed { idx, s ->
                            val active = idx == stationIdx
                            val pillDot = remember(s.entity) { Color(AndroidColor.parseColor(AnatelMapLayer.entityColorHex(s.entity))) }
                            Row(
                                Modifier
                                    .background(if (active) colors.primary.copy(alpha = 0.22f) else colors.muted, RoundedCornerShape(8.dp))
                                    .border(1.dp, if (active) colors.primary else colors.border, RoundedCornerShape(8.dp))
                                    .pressable({
                                        stationIdx = idx
                                        onSelectCandidate(s)
                                    }, shape = RoundedCornerShape(8.dp))
                                    .padding(horizontal = 9.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Box(Modifier.size(8.dp).background(pillDot, CircleShape))
                                Text(
                                    if (s.isSei) "${s.entity} (SEI)" else s.entity,
                                    style = AppType.xsSemibold,
                                    color = if (active) colors.primary else colors.foreground,
                                )
                            }
                        }
                    }
                }

                // Serving tower estimation banner (if this site is a ranked candidate)
                if (candidateMatch != null && estimation != null) {
                    val pct = (candidateMatch.confidence * 100.0).roundToInt()
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .background(colors.primary.copy(alpha = 0.14f), RoundedCornerShape(10.dp))
                            .border(1.dp, colors.primary.copy(alpha = 0.4f), RoundedCornerShape(10.dp))
                            .padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            AppIcon(R.drawable.ic_signal_full, tint = colors.primary, size = 14.dp)
                            Text(
                                "  Estimated Serving Tower · $pct% confidence",
                                style = AppType.xsSemibold,
                                color = colors.primary,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                "${candidateMatch.distanceM.roundToInt()} m",
                                style = AppType.xsSemibold,
                                color = colors.foreground,
                            )
                        }
                        if (candidateMatch.reasons.isNotEmpty()) {
                            Text(
                                candidateMatch.reasons.joinToString(" · "),
                                style = AppType.xs,
                                color = colors.foreground,
                            )
                        }
                        if (estimation.candidates.size > 1) {
                            Row(
                                Modifier.horizontalScroll(rememberScrollState()).padding(top = 4.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                estimation.candidates.take(4).forEachIndexed { i, c ->
                                    val cPct = (c.confidence * 100.0).roundToInt()
                                    Box(
                                        Modifier
                                            .background(colors.muted.copy(alpha = 0.7f), RoundedCornerShape(6.dp))
                                            .pressable({ onSelectCandidate(c.site) }, shape = RoundedCornerShape(6.dp))
                                            .padding(horizontal = 7.dp, vertical = 3.dp),
                                    ) {
                                        Text(
                                            "#${i + 1} ${c.site.displayId} ($cPct%)",
                                            style = AppType.xs,
                                            color = if (c.site.stationId == site.stationId) colors.primary else colors.mutedForeground,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // SEI pending-licensing / pending-upgrade notice & protocol copy row
                if (site.isSei) {
                    val seiAmber = Color(0xFFF59E0B)
                    val proto = site.seiProtocol
                    val headerLabel = when {
                        site.isSeiUpgrade && !proto.isNullOrBlank() -> "SEI Upgrade · $proto"
                        site.isSeiUpgrade -> "SEI Pending Upgrade"
                        !proto.isNullOrBlank() -> "SEI File Number · $proto"
                        else -> "Anatel SEI Filing"
                    }
                    val descLabel = if (site.isSeiUpgrade) {
                        val namePart = site.indicativeName?.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
                        "Pending Anatel upgrade on licensed station$namePart — highlighted bands are from SEI."
                    } else {
                        "Pending Anatel licensing approval (may already be active on-air)."
                    }
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .background(seiAmber.copy(alpha = 0.12f), RoundedCornerShape(10.dp))
                            .border(1.dp, seiAmber.copy(alpha = 0.4f), RoundedCornerShape(10.dp))
                            .pressable({
                                if (!proto.isNullOrBlank()) {
                                    clipboard.setText(AnnotatedString(proto))
                                    Toast.makeText(context, "SEI protocol copied", Toast.LENGTH_SHORT).show()
                                }
                            }, shape = RoundedCornerShape(10.dp))
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                headerLabel,
                                style = AppType.xsSemibold,
                                color = seiAmber,
                                modifier = Modifier.weight(1f),
                            )
                            if (!proto.isNullOrBlank()) {
                                AppIcon(R.drawable.ic_copy, tint = seiAmber, size = 13.dp)
                            }
                        }
                        Text(
                            descLabel,
                            style = AppType.xs,
                            color = colors.mutedForeground,
                        )
                    }
                }

                // Address & Coordinates
                if (site.address.isNotBlank()) {
                    InfoCopyRow(R.drawable.ic_building, site.address) {
                        clipboard.setText(AnnotatedString(site.address))
                        Toast.makeText(context, "Address copied", Toast.LENGTH_SHORT).show()
                    }
                }
                val coordsText = String.format(Locale.ROOT, "%.5f, %.5f", site.lat, site.lon)
                InfoCopyRow(R.drawable.ic_location, coordsText) {
                    clipboard.setText(AnnotatedString(coordsText))
                    Toast.makeText(context, "Coordinates copied", Toast.LENGTH_SHORT).show()
                }

                // Technology tabs
                if (site.techs.isNotEmpty()) {
                    Row(
                        Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        site.techs.forEachIndexed { idx, ti ->
                            val active = idx == techIdx
                            Box(
                                Modifier
                                    .background(if (active) colors.primary.copy(alpha = 0.22f) else colors.muted, RoundedCornerShape(8.dp))
                                    .border(1.dp, if (active) colors.primary else colors.border, RoundedCornerShape(8.dp))
                                    .pressable({
                                        AnatelTech.fromCode(ti.tech)?.let(onSelectTech)
                                    }, shape = RoundedCornerShape(8.dp))
                                    .padding(horizontal = 10.dp, vertical = 5.dp),
                            ) {
                                Text(
                                    "${ti.tech} · ${ti.bands.size}",
                                    style = AppType.xsSemibold,
                                    color = if (active) colors.primary else colors.foreground,
                                )
                            }
                        }
                    }
                }

                // Active technology: Merged Bands & Carriers
                if (activeTech != null) {
                    Text("Bands & Aggregated Carriers", style = AppType.xsSemibold, color = colors.mutedForeground)
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (band in activeTech.bands) {
                            val eq = catalog.lookup(band.rruCode)
                            val bwSummary = SpectrumAggregator.formatCarriersSummary(band.carriers)
                            val cleanBand = if (band.band == "7P") "7" else band.band
                            val bandTag = when {
                                cleanBand.startsWith("BC", ignoreCase = true) || cleanBand.startsWith("CDMA", ignoreCase = true) -> cleanBand
                                activeTech.tech == "NR" -> "n$cleanBand"
                                else -> "B$cleanBand"
                            }
                            val isUpgradedBand = site.isSeiUpgrade && "${activeTech.tech}:${band.band}" in site.seiUpgradedBands
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .background(colors.muted.copy(alpha = 0.45f), RoundedCornerShape(8.dp))
                                    .padding(horizontal = 10.dp, vertical = 7.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Row(
                                    Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        bandTag + (band.nrMode?.let { " ($it)" } ?: ""),
                                        style = AppType.smSemibold,
                                        color = colors.foreground,
                                    )
                                    if (isUpgradedBand) {
                                        val seiAmber = Color(0xFFF59E0B)
                                        Box(
                                            Modifier
                                                .background(seiAmber.copy(alpha = 0.18f), RoundedCornerShape(5.dp))
                                                .border(1.dp, seiAmber.copy(alpha = 0.6f), RoundedCornerShape(5.dp))
                                                .padding(horizontal = 5.dp, vertical = 1.dp),
                                        ) {
                                            Text("SEI", style = AppType.xsSemibold, color = seiAmber)
                                        }
                                    }
                                    Box(Modifier.weight(1f))
                                    Text(bwSummary, style = AppType.smSemibold, color = colors.primary)
                                }
                                if (band.carriers.isNotEmpty()) {
                                    val freqs = band.carriers.joinToString(" · ") { c ->
                                        val rxPart = c.rxMhz?.let { "/${formatFreq(it)}" } ?: ""
                                        "${formatFreq(c.centerTxMhz)}$rxPart MHz (${SpectrumAggregator.formatBw(c.bwMhz)})"
                                    }
                                    Text(freqs, style = AppType.xs, color = colors.mutedForeground)
                                }
                                val metaParts = ArrayList<String>()
                                band.powerW?.let { metaParts.add("${it.roundToInt()} W") }
                                if (eq != null) {
                                    val model = eq.names.firstOrNull()?.take(28)
                                    val mimoTag = if (eq.massiveMimo) "mMIMO" else eq.mimo
                                    metaParts.add(listOfNotNull(EquipmentCatalog.normalizeVendorName(eq.vendor), model, mimoTag).joinToString(" "))
                                } else if (band.rruCode != null) {
                                    metaParts.add("RRU ${band.rruCode}")
                                }
                                band.licensingDate?.let { metaParts.add(it) }
                                if (metaParts.isNotEmpty()) {
                                    Text(
                                        metaParts.joinToString(" · "),
                                        style = AppType.xs,
                                        color = colors.mutedForeground,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }

                    // Active technology: Sectors table
                    if (activeTech.sectors.isNotEmpty()) {
                        Text(
                            "Sectors (${activeTech.sectors.size})",
                            style = AppType.xsSemibold,
                            color = colors.mutedForeground,
                        )
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            SectorRow("Azim", "BW", "Height", "Tilt", "Bands", header = true)
                            for (sec in activeTech.sectors) {
                                SectorRow(
                                    az = "${sec.azimuthDeg}°",
                                    bw = sec.beamwidthDeg?.let { "${it.roundToInt()}°" } ?: "—",
                                    h = sec.heightM?.let { "${it.roundToInt()} m" } ?: "—",
                                    tilt = sec.tiltDeg?.let { "${it}°" } ?: "—",
                                    bands = sec.bands.joinToString(","),
                                    header = false,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun InfoCopyRow(icon: Int, text: String, onCopy: () -> Unit) {
    val colors = appColors
    Row(
        Modifier
            .fillMaxWidth()
            .pressable(onCopy, shape = RoundedCornerShape(6.dp))
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        AppIcon(icon, tint = colors.mutedForeground, size = 14.dp)
        Text(text, style = AppType.xs, color = colors.foreground, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        AppIcon(R.drawable.ic_copy, tint = colors.mutedForeground, size = 13.dp)
    }
}

@Composable
private fun SectorRow(az: String, bw: String, h: String, tilt: String, bands: String, header: Boolean) {
    val colors = appColors
    val style = if (header) AppType.xsSemibold else AppType.xs
    val color = if (header) colors.mutedForeground else colors.foreground
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(az, style = style, color = color, modifier = Modifier.weight(1f), maxLines = 1)
        Text(bw, style = style, color = color, modifier = Modifier.weight(0.9f), maxLines = 1)
        Text(h, style = style, color = color, modifier = Modifier.weight(1f), maxLines = 1)
        Text(tilt, style = style, color = color, modifier = Modifier.weight(0.9f), maxLines = 1)
        Text(bands, style = style, color = color, modifier = Modifier.weight(1.8f), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

private fun formatFreq(mhz: Double): String =
    if (mhz % 1.0 == 0.0) mhz.toInt().toString() else String.format(Locale.ROOT, "%.1f", mhz)

