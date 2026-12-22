package com.efira.app.anatel.ui

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.efira.app.R
import com.efira.app.anatel.AnatelStore
import com.efira.app.anatel.BrazilianStates
import com.efira.app.modem.LatLon
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.GlassModalSheet
import com.efira.app.ui.components.pressable
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import kotlinx.coroutines.launch

/**
 * Modal sheet for selecting Brazilian states (UFs) to download/process from Anatel Licenciamento,
 * asking for explicit user confirmation before launching [AnatelSyncService], monitoring live progress,
 * and importing updated `equipments.json` files.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AnatelSyncSheet(
    visible: Boolean,
    store: AnatelStore,
    phoneLocation: LatLon?,
    onDismiss: () -> Unit,
) {
    val colors = appColors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val options by store.filterOptions.collectAsStateWithLifecycle()
    val sync by store.syncProgress.collectAsStateWithLifecycle()
    val equipmentCount by store.equipmentCount.collectAsStateWithLifecycle()

    val guessedUf = remember(phoneLocation) {
        phoneLocation?.let { BrazilianStates.guessUf(it.lat, it.lon) }
    }
    var selectedUfs by remember(visible) {
        mutableStateOf(
            if (options.syncedUfs.isEmpty() && guessedUf != null) setOf(guessedUf.code) else emptySet(),
        )
    }
    var confirming by remember(visible) { mutableStateOf(false) }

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

    val syncedMap = remember(options.syncedUfs) { options.syncedUfs.associateBy { it.uf } }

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
                        "${options.syncedUfs.size} states synced · ${options.totalSites} sites",
                        style = AppType.xs,
                        color = colors.mutedForeground,
                    )
                }
                if (options.totalSites > 0 && !sync.running) {
                    Text(
                        "Clear all",
                        style = AppType.xsSemibold,
                        color = colors.destructive,
                        modifier = Modifier
                            .pressable({ store.clearAll() }, shape = RoundedCornerShape(8.dp))
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
            }

            // Live sync progress panel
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
                            sync.currentUf?.let { "Syncing $it (${sync.ufsDone + 1}/${sync.ufsTotal})" } ?: "Syncing…",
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
                    Text(sync.phase, style = AppType.xs, color = colors.mutedForeground)
                    if (sync.totalBytes > 0L) {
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
            } else if (sync.error != null) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .background(colors.destructive.copy(alpha = 0.14f), RoundedCornerShape(10.dp))
                        .padding(10.dp),
                ) {
                    Text("Last sync error: ${sync.error}", style = AppType.xs, color = colors.destructive)
                }
            }

            // GPS auto-suggest banner
            if (guessedUf != null && !sync.running) {
                val alreadySelected = guessedUf.code in selectedUfs
                Row(
                    Modifier
                        .fillMaxWidth()
                        .background(colors.primary.copy(alpha = 0.12f), RoundedCornerShape(10.dp))
                        .pressable({
                            selectedUfs = if (alreadySelected) selectedUfs - guessedUf.code else selectedUfs + guessedUf.code
                        }, shape = RoundedCornerShape(10.dp))
                        .padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    AppIcon(R.drawable.ic_gps, tint = colors.primary, size = 16.dp)
                    Text(
                        "Current location: ${guessedUf.name} (${guessedUf.code})",
                        style = AppType.sm,
                        color = colors.foreground,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        if (alreadySelected) "Selected" else "Select",
                        style = AppType.xsSemibold,
                        color = colors.primary,
                    )
                }
            }

            // State selector header + Select All / Clear
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Select states (UFs)", style = AppType.xsSemibold, color = colors.mutedForeground, modifier = Modifier.weight(1f))
                Text(
                    "Select all (27)",
                    style = AppType.xsSemibold,
                    color = colors.primary,
                    modifier = Modifier
                        .pressable({ selectedUfs = BrazilianStates.CODES.toSet() }, shape = RoundedCornerShape(6.dp))
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                )
                if (selectedUfs.isNotEmpty()) {
                    Text(
                        "Clear",
                        style = AppType.xsSemibold,
                        color = colors.mutedForeground,
                        modifier = Modifier
                            .pressable({ selectedUfs = emptySet() }, shape = RoundedCornerShape(6.dp))
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                for (uf in BrazilianStates.ALL) {
                    val isSelected = uf.code in selectedUfs
                    val synced = syncedMap[uf.code]
                    val bg = when {
                        isSelected -> colors.primary.copy(alpha = 0.24f)
                        synced != null -> colors.muted.copy(alpha = 0.85f)
                        else -> colors.muted.copy(alpha = 0.4f)
                    }
                    val border = when {
                        isSelected -> colors.primary
                        synced != null -> colors.primary.copy(alpha = 0.45f)
                        else -> colors.border
                    }
                    Row(
                        Modifier
                            .background(bg, RoundedCornerShape(8.dp))
                            .border(1.dp, border, RoundedCornerShape(8.dp))
                            .pressable({
                                if (!sync.running) {
                                    selectedUfs = if (isSelected) selectedUfs - uf.code else selectedUfs + uf.code
                                    confirming = false
                                }
                            }, shape = RoundedCornerShape(8.dp))
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            uf.code,
                            style = AppType.xsSemibold,
                            color = if (isSelected) colors.primary else colors.foreground,
                        )
                        if (synced != null) {
                            Text(
                                "${synced.siteCount}",
                                style = AppType.xs,
                                color = colors.mutedForeground,
                            )
                        }
                    }
                }
            }

            // Confirmation or Download trigger
            if (!sync.running && selectedUfs.isNotEmpty()) {
                if (!confirming) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .background(colors.primary, RoundedCornerShape(10.dp))
                            .pressable({ confirming = true }, shape = RoundedCornerShape(10.dp))
                            .padding(vertical = 11.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            "Download & process ${selectedUfs.size} state${if (selectedUfs.size == 1) "" else "s"}",
                            style = AppType.smSemibold,
                            color = colors.onPrimary,
                        )
                    }
                } else {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .background(colors.muted.copy(alpha = 0.65f), RoundedCornerShape(12.dp))
                            .border(1.dp, colors.primary.copy(alpha = 0.5f), RoundedCornerShape(12.dp))
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("Confirm Anatel download", style = AppType.smSemibold, color = colors.foreground)
                        Text(
                            "Efira will download and process Anatel Licenciamento ZIP files for ${selectedUfs.sorted().joinToString(", ")}. " +
                                "Large states (like SP) can be several hundred MB uncompressed. Processing runs in a foreground service so it won't be interrupted.",
                            style = AppType.xs,
                            color = colors.mutedForeground,
                        )
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Box(
                                Modifier
                                    .weight(1f)
                                    .background(colors.muted, RoundedCornerShape(8.dp))
                                    .pressable({ confirming = false }, shape = RoundedCornerShape(8.dp))
                                    .padding(vertical = 9.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text("Cancel", style = AppType.sm, color = colors.foreground)
                            }
                            Box(
                                Modifier
                                    .weight(1f)
                                    .background(colors.primary, RoundedCornerShape(8.dp))
                                    .pressable({
                                        confirming = false
                                        store.startSync(selectedUfs.sorted())
                                    }, shape = RoundedCornerShape(8.dp))
                                    .padding(vertical = 9.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text("Start service", style = AppType.smSemibold, color = colors.onPrimary)
                            }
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
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Equipment catalog (RRU / Antennas)", style = AppType.smSemibold, color = colors.foreground)
                        Text(
                            "$equipmentCount homologation codes loaded · enables Vendor & Massive MIMO filters",
                            style = AppType.xs,
                            color = colors.mutedForeground,
                        )
                    }
                }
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
