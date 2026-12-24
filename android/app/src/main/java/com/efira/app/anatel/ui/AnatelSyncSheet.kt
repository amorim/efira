package com.efira.app.anatel.ui

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.efira.app.R
import com.efira.app.anatel.AnatelAutoUpdateInterval
import com.efira.app.anatel.AnatelStore
import com.efira.app.modem.LatLon
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.GlassModalSheet
import com.efira.app.ui.components.pressable
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Modal sheet for downloading the preloaded all-Brazil Anatel compressed binary database,
 * configuring automatic update frequency (Daily / Weekly / Never), and importing updated
 * `equipments.json` files.
 */
@Composable
fun AnatelSyncSheet(
    visible: Boolean,
    store: AnatelStore,
    @Suppress("UNUSED_PARAMETER") phoneLocation: LatLon?,
    onDismiss: () -> Unit,
) {
    val colors = appColors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val options by store.filterOptions.collectAsStateWithLifecycle()
    val sync by store.syncProgress.collectAsStateWithLifecycle()
    val equipmentCount by store.equipmentCount.collectAsStateWithLifecycle()
    val autoUpdate by store.prefs.autoUpdateInterval.collectAsStateWithLifecycle()

    val lastUpdatedLabel = remember(options.totalSites, store.prefs.lastCacheUpdatedMs, store.prefs.lastCacheGeneratedAtSec) {
        val ts = when {
            store.prefs.lastCacheGeneratedAtSec > 0L -> store.prefs.lastCacheGeneratedAtSec * 1000L
            store.prefs.lastCacheUpdatedMs > 0L -> store.prefs.lastCacheUpdatedMs
            else -> options.syncedUfs.maxOfOrNull { it.syncedAtMs } ?: 0L
        }
        if (ts <= 0L) "Not downloaded yet"
        else SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(ts))
    }

    val importEquipment = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            runCatching {
                context.contentResolver.openInputStream(uri)?.use { store.importEquipmentJson(it) }
                    ?: error("Could not read file")
            }.onSuccess { count ->
                Toast.makeText(context, "Imported $count equipment records", Toast.LENGTH_SHORT).show()
            }.onFailure { err ->
                Toast.makeText(context, "Import failed: ${err.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    GlassModalSheet(visible = visible, onDismiss = onDismiss) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Anatel Licenciamento Database", style = AppType.lg, color = colors.foreground)
                    Text(
                        if (options.totalSites > 0) {
                            "${options.syncedUfs.size} states · ${options.totalSites} sites · Updated $lastUpdatedLabel"
                        } else {
                            "Preprocessed all-Brazil cache (~118k sites, updated daily)"
                        },
                        style = AppType.xs,
                        color = colors.mutedForeground,
                    )
                }
                if (options.totalSites > 0 && !sync.running) {
                    Text(
                        "Clear",
                        style = AppType.xsSemibold,
                        color = colors.destructive,
                        modifier = Modifier
                            .pressable({ store.clearAll() }, shape = RoundedCornerShape(8.dp))
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
            }

            // Live download / import progress panel
            if (sync.running) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .background(colors.muted.copy(alpha = 0.55f), RoundedCornerShape(12.dp))
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            sync.phase.ifEmpty { "Updating database…" },
                            style = AppType.smSemibold,
                            color = colors.foreground,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            "Cancel",
                            style = AppType.xsSemibold,
                            color = colors.destructive,
                            modifier = Modifier
                                .pressable({ store.cancelSync() }, shape = RoundedCornerShape(8.dp))
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }
                    if (sync.totalBytes > 0L) {
                        if (sync.processedSites == 0) {
                            val mb = sync.downloadedBytes / (1024.0 * 1024.0)
                            val tot = sync.totalBytes / (1024.0 * 1024.0)
                            Text(
                                String.format(Locale.ROOT, "%.1f / %.1f MB", mb, tot),
                                style = AppType.xs,
                                color = colors.mutedForeground,
                            )
                        }
                        val frac = (sync.downloadedBytes.toFloat() / sync.totalBytes.toFloat()).coerceIn(0f, 1f)
                        LinearProgressIndicator(
                            progress = { frac },
                            modifier = Modifier.fillMaxWidth().height(5.dp),
                            color = colors.primary,
                            trackColor = colors.border,
                        )
                    } else {
                        LinearProgressIndicator(
                            modifier = Modifier.fillMaxWidth().height(5.dp),
                            color = colors.primary,
                            trackColor = colors.border,
                        )
                    }
                }
            } else {
                if (sync.error != null) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .background(colors.destructive.copy(alpha = 0.14f), RoundedCornerShape(10.dp))
                            .padding(10.dp),
                    ) {
                        Text("Update failed: ${sync.error}", style = AppType.xs, color = colors.destructive)
                    }
                }

                // Primary action: download preloaded cache from GitHub
                Box(
                    Modifier
                        .fillMaxWidth()
                        .background(colors.primary, RoundedCornerShape(10.dp))
                        .pressable({ store.downloadPreloadedCache(force = true) }, shape = RoundedCornerShape(10.dp))
                        .padding(vertical = 11.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        if (options.totalSites > 0) "Update preloaded database (all 27 UFs)"
                        else "Download preloaded database (all 27 UFs)",
                        style = AppType.smSemibold,
                        color = colors.onPrimary,
                    )
                }
            }

            // Auto-download schedule: Daily / Weekly / Never
            Column(
                Modifier
                    .fillMaxWidth()
                    .background(colors.muted.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("Auto-download cache updates", style = AppType.smSemibold, color = colors.foreground)
                Text(
                    "Automatically downloads the latest preprocessed Anatel database from GitHub when a newer daily build is available.",
                    style = AppType.xs,
                    color = colors.mutedForeground,
                )
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    for (mode in AnatelAutoUpdateInterval.entries) {
                        val selected = autoUpdate == mode
                        Box(
                            Modifier
                                .weight(1f)
                                .background(
                                    if (selected) colors.primary.copy(alpha = 0.22f) else colors.muted.copy(alpha = 0.7f),
                                    RoundedCornerShape(8.dp),
                                )
                                .border(
                                    1.dp,
                                    if (selected) colors.primary else colors.border,
                                    RoundedCornerShape(8.dp),
                                )
                                .pressable({ store.prefs.setAutoUpdateInterval(mode) }, shape = RoundedCornerShape(8.dp))
                                .padding(vertical = 8.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                mode.label,
                                style = AppType.xsSemibold,
                                color = if (selected) colors.primary else colors.foreground,
                            )
                        }
                    }
                }
            }

            // Equipment catalog (equipments.json) import section
            Column(
                Modifier
                    .fillMaxWidth()
                    .background(colors.muted.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text("Equipment catalog (RRU / Antennas)", style = AppType.smSemibold, color = colors.foreground)
                Text(
                    "$equipmentCount homologation codes loaded · enables Vendor & Massive MIMO filters",
                    style = AppType.xs,
                    color = colors.mutedForeground,
                )
                Row(
                    Modifier
                        .background(colors.muted, RoundedCornerShape(8.dp))
                        .pressable({ importEquipment.launch(arrayOf("application/json", "*/*")) }, shape = RoundedCornerShape(8.dp))
                        .padding(horizontal = 10.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    AppIcon(R.drawable.ic_upload, tint = colors.primary, size = 15.dp)
                    Text("Import updated equipments.json", style = AppType.xsSemibold, color = colors.primary)
                }
            }
        }
    }
}
