package com.efira.app.anatel.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.efira.app.R
import com.efira.app.anatel.AnatelStore
import com.efira.app.anatel.EstimationMode
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.pressable
import com.efira.app.ui.settings.AppSwitch
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors

/**
 * Menu section inside Efira's Map Layers dropdown (`MoreMenu`) for Anatel Licenciamento towers.
 */
@Composable
fun AnatelMenuSection(
    store: AnatelStore,
    onOpenFilters: () -> Unit,
    onOpenSync: () -> Unit,
) {
    val colors = appColors
    val enabled by store.prefs.enabled.collectAsStateWithLifecycle()
    val estMode by store.prefs.estimationMode.collectAsStateWithLifecycle()
    val showTaRing by store.prefs.showTaRing.collectAsStateWithLifecycle()
    val showLowAccuracy by store.prefs.showLowAccuracyMatches.collectAsStateWithLifecycle()
    val filter by store.prefs.filter.collectAsStateWithLifecycle()
    val options by store.filterOptions.collectAsStateWithLifecycle()
    val sync by store.syncProgress.collectAsStateWithLifecycle()

    Column(Modifier.fillMaxWidth()) {
        // Master toggle: Anatel towers on/off
        Row(
            Modifier
                .fillMaxWidth()
                .height(38.dp)
                .pressable({
                    if (!enabled && options.totalSites == 0 && !sync.running) {
                        store.prefs.setEnabled(true)
                        onOpenSync()
                    } else {
                        store.prefs.setEnabled(!enabled)
                    }
                }, shape = RectangleShape)
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            AppIcon(R.drawable.ic_tower, tint = if (enabled) colors.primary else colors.mutedForeground, size = 16.dp)
            Text(
                "Anatel towers",
                style = AppType.sm,
                color = colors.foreground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            AppSwitch(checked = enabled, onToggle = {
                val next = !enabled
                store.prefs.setEnabled(next)
                if (next && options.totalSites == 0 && !sync.running) onOpenSync()
            })
        }

        AnimatedVisibility(
            visible = enabled,
            enter = expandVertically(tween(180)) + fadeIn(tween(160)),
            exit = shrinkVertically(tween(160)) + fadeOut(tween(120)),
        ) {
            Column(Modifier.fillMaxWidth()) {
                // Dynamic Filters & Search
                MenuActionRow(
                    icon = R.drawable.ic_filter,
                    title = "Filters & search",
                    badge = if (filter.activeCount > 0) "${filter.activeCount}" else null,
                    onClick = onOpenFilters,
                )

                // Serving tower estimation mode cycle
                MenuActionRow(
                    icon = R.drawable.ic_signal_full,
                    title = "Estimate tower",
                    value = when (estMode) {
                        EstimationMode.AUTO -> "Auto"
                        EstimationMode.ALWAYS -> "Always"
                        EstimationMode.OFF -> "Off"
                    },
                    onClick = {
                        val all = EstimationMode.entries
                        val next = all[(all.indexOf(estMode) + 1) % all.size]
                        store.prefs.setEstimationMode(next)
                    },
                )

                if (estMode != EstimationMode.OFF) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .height(34.dp)
                            .pressable({ store.prefs.setShowTaRing(!showTaRing) }, shape = RectangleShape)
                            .padding(start = 26.dp, end = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        AppIcon(R.drawable.ic_dashed_circle, tint = colors.mutedForeground, size = 14.dp)
                        Text("TA distance ring", style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.weight(1f))
                        AppSwitch(checked = showTaRing, onToggle = { store.prefs.setShowTaRing(!showTaRing) })
                    }
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .height(34.dp)
                            .pressable({ store.prefs.setShowLowAccuracyMatches(!showLowAccuracy) }, shape = RectangleShape)
                            .padding(start = 26.dp, end = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        AppIcon(R.drawable.ic_tower, tint = colors.mutedForeground, size = 14.dp)
                        Text("Low-accuracy matches", style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.weight(1f))
                        AppSwitch(checked = showLowAccuracy, onToggle = { store.prefs.setShowLowAccuracyMatches(!showLowAccuracy) })
                    }
                }

                // Database / Sync manager
                val dbStatus = when {
                    sync.running -> sync.currentUf?.let { "Syncing $it…" } ?: "Syncing…"
                    options.syncedUfs.isEmpty() -> "Download"
                    else -> "${options.syncedUfs.size} UF · ${formatCount(options.totalSites)}"
                }
                MenuActionRow(
                    icon = R.drawable.ic_download,
                    title = "Anatel database",
                    value = dbStatus,
                    onClick = onOpenSync,
                )
            }
        }
    }
}

@Composable
private fun MenuActionRow(
    icon: Int,
    title: String,
    value: String? = null,
    badge: String? = null,
    onClick: () -> Unit,
) {
    val colors = appColors
    Row(
        Modifier
            .fillMaxWidth()
            .height(36.dp)
            .pressable(onClick, shape = RectangleShape)
            .padding(start = 18.dp, end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        AppIcon(icon, tint = colors.mutedForeground, size = 15.dp)
        Text(
            title,
            style = AppType.sm,
            color = colors.foreground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (badge != null) {
            Box(
                Modifier
                    .background(colors.primary.copy(alpha = 0.2f), RoundedCornerShape(6.dp))
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            ) {
                Text(badge, style = AppType.xsSemibold, color = colors.primary)
            }
        }
        if (value != null) {
            Text(value, style = AppType.xs, color = colors.mutedForeground, maxLines = 1)
        }
    }
}

private fun formatCount(n: Int): String = when {
    n >= 1000 -> String.format("%.1fk", n / 1000.0)
    else -> n.toString()
}
