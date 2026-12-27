package com.efira.app.anatel.ui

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
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.efira.app.R
import com.efira.app.anatel.AnatelSearchHit
import com.efira.app.anatel.AnatelStore
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.GlassModalSheet
import com.efira.app.ui.components.pressable
import com.efira.app.ui.settings.AppSwitch
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import kotlinx.coroutines.delay

/**
 * Dynamic filter & city/station search modal sheet for Anatel Licenciamento sites.
 * All filter choices are populated dynamically from the locally synced SQLite database.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AnatelFilterSheet(
    visible: Boolean,
    store: AnatelStore,
    onSelectSearchHit: (AnatelSearchHit) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = appColors
    val filter by store.prefs.filter.collectAsStateWithLifecycle()
    val options by store.filterOptions.collectAsStateWithLifecycle()

    var query by remember { mutableStateOf("") }
    var searchResults by remember { mutableStateOf<List<AnatelSearchHit>>(emptyList()) }

    LaunchedEffect(query, visible) {
        if (!visible || query.isBlank()) {
            searchResults = emptyList()
            return@LaunchedEffect
        }
        delay(180)
        searchResults = store.search(query)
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
                Text("Anatel Filters & Search", style = AppType.lg, color = colors.foreground, modifier = Modifier.weight(1f))
                if (filter.activeCount > 0) {
                    Text(
                        "Reset",
                        style = AppType.smSemibold,
                        color = colors.primary,
                        modifier = Modifier
                            .pressable({ store.prefs.resetFilter() }, shape = RoundedCornerShape(8.dp))
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
            }

            // City / Station ID search bar
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(42.dp)
                    .background(colors.muted.copy(alpha = 0.65f), RoundedCornerShape(10.dp))
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                AppIcon(R.drawable.ic_search, tint = colors.mutedForeground, size = 16.dp)
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    if (query.isEmpty()) {
                        Text("Search city, station ID, or SEI name…", style = AppType.sm, color = colors.mutedForeground)
                    }
                    BasicTextField(
                        value = query,
                        onValueChange = { query = it },
                        singleLine = true,
                        textStyle = AppType.sm.copy(color = colors.foreground),
                        cursorBrush = SolidColor(colors.primary),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (query.isNotEmpty()) {
                    AppIcon(
                        R.drawable.ic_close,
                        tint = colors.mutedForeground,
                        size = 16.dp,
                        modifier = Modifier.pressable({ query = "" }, shape = RoundedCornerShape(8.dp)),
                    )
                }
            }

            if (searchResults.isNotEmpty()) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .background(colors.muted.copy(alpha = 0.4f), RoundedCornerShape(10.dp))
                        .padding(vertical = 4.dp),
                ) {
                    for (hit in searchResults) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .pressable({
                                    onSelectSearchHit(hit)
                                    onDismiss()
                                }, shape = RoundedCornerShape(8.dp))
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            AppIcon(
                                if (hit.stationId != null) R.drawable.ic_tower else R.drawable.ic_location,
                                tint = colors.primary,
                                size = 15.dp,
                            )
                            Column(Modifier.weight(1f)) {
                                Text(hit.title, style = AppType.smSemibold, color = colors.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(hit.subtitle, style = AppType.xs, color = colors.mutedForeground, maxLines = 1)
                            }
                        }
                    }
                }
            }

            if (options.totalSites == 0) {
                Text(
                    "No Anatel states downloaded yet. Open Anatel database to download one or more states.",
                    style = AppType.sm,
                    color = colors.mutedForeground,
                )
            } else {
                // Operators: main celltowermap carriers as chips + searchable multi-select for extras
                if (options.entities.isNotEmpty()) {
                    SearchableChipGroup(
                        title = "Operators",
                        allItems = options.entities,
                        primaryItems = MAIN_OPERATORS,
                        selected = filter.entities,
                        searchPlaceholder = "Add other operator…",
                        onToggle = { item ->
                            store.prefs.setFilter(filter.copy(entities = filter.entities.toggle(item)))
                        },
                    )
                }

                // Technologies (dynamic)
                if (options.techs.isNotEmpty()) {
                    FilterChipGroup(
                        title = "Technologies",
                        items = options.techs,
                        selected = filter.techs,
                        onToggle = { item ->
                            val next = filter.techs.toggle(item)
                            store.prefs.setFilter(filter.copy(techs = next))
                        },
                    )
                }

                // Bands (dynamic, with accurate B / n / B+n / BC formatting)
                if (options.bands.isNotEmpty()) {
                    FilterChipGroup(
                        title = "Bands",
                        items = options.bands,
                        selected = filter.bands,
                        labelOf = { band -> formatFilterBandLabel(band, options.bandTechs[band].orEmpty()) },
                        onToggle = { item ->
                            val next = filter.bands.toggle(item)
                            store.prefs.setFilter(filter.copy(bands = next))
                        },
                    )
                }

                // 5G Mode (SA / NSA / SA-NSA)
                if (options.nrModes.isNotEmpty()) {
                    FilterChipGroup(
                        title = "5G Mode",
                        items = options.nrModes,
                        selected = filter.nrModes,
                        onToggle = { item ->
                            val next = filter.nrModes.toggle(item)
                            store.prefs.setFilter(filter.copy(nrModes = next))
                        },
                    )
                }

                // Equipment Vendors: main RAN vendors as chips + searchable multi-select for extras
                if (options.vendors.isNotEmpty()) {
                    SearchableChipGroup(
                        title = "RRU Vendor",
                        allItems = options.vendors,
                        primaryItems = MAIN_VENDORS,
                        selected = filter.vendors,
                        searchPlaceholder = "Add other vendor…",
                        onToggle = { item ->
                            store.prefs.setFilter(filter.copy(vendors = filter.vendors.toggle(item)))
                        },
                    )
                }

                // Massive MIMO toggle
                if (options.hasMassiveMimo) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .pressable({ store.prefs.setFilter(filter.copy(massiveMimoOnly = !filter.massiveMimoOnly)) }, shape = RoundedCornerShape(8.dp))
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Massive MIMO only", style = AppType.sm, color = colors.foreground, modifier = Modifier.weight(1f))
                        AppSwitch(
                            checked = filter.massiveMimoOnly,
                            onToggle = { store.prefs.setFilter(filter.copy(massiveMimoOnly = !filter.massiveMimoOnly)) },
                        )
                    }
                }

                // SEI (unlicensed / pending) site toggles
                if (options.hasSei) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .pressable({
                                val nextShow = !filter.showSei
                                store.prefs.setFilter(
                                    filter.copy(
                                        showSei = nextShow,
                                        seiOnly = if (!nextShow) false else filter.seiOnly,
                                    ),
                                )
                            }, shape = RoundedCornerShape(8.dp))
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "Include SEI (pending licensing) sites",
                            style = AppType.sm,
                            color = colors.foreground,
                            modifier = Modifier.weight(1f),
                        )
                        AppSwitch(
                            checked = filter.showSei,
                            onToggle = {
                                val nextShow = !filter.showSei
                                store.prefs.setFilter(
                                    filter.copy(
                                        showSei = nextShow,
                                        seiOnly = if (!nextShow) false else filter.seiOnly,
                                    ),
                                )
                            },
                        )
                    }
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .pressable({
                                val nextOnly = !filter.seiOnly
                                store.prefs.setFilter(
                                    filter.copy(
                                        seiOnly = nextOnly,
                                        showSei = if (nextOnly) true else filter.showSei,
                                    ),
                                )
                            }, shape = RoundedCornerShape(8.dp))
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "SEI (pending licensing) sites only",
                            style = AppType.sm,
                            color = colors.foreground,
                            modifier = Modifier.weight(1f),
                        )
                        AppSwitch(
                            checked = filter.seiOnly,
                            onToggle = {
                                val nextOnly = !filter.seiOnly
                                store.prefs.setFilter(
                                    filter.copy(
                                        seiOnly = nextOnly,
                                        showSei = if (nextOnly) true else filter.showSei,
                                    ),
                                )
                            },
                        )
                    }
                }

                // Show inactive toggle
                if (options.hasInactive) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .pressable({ store.prefs.setFilter(filter.copy(showInactive = !filter.showInactive)) }, shape = RoundedCornerShape(8.dp))
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Show inactive / removed stations", style = AppType.sm, color = colors.foreground, modifier = Modifier.weight(1f))
                        AppSwitch(
                            checked = filter.showInactive,
                            onToggle = { store.prefs.setFilter(filter.copy(showInactive = !filter.showInactive)) },
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FilterChipGroup(
    title: String,
    items: List<String>,
    selected: Set<String>,
    labelOf: (String) -> String = { it },
    onToggle: (String) -> Unit,
) {
    val colors = appColors
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, style = AppType.xsSemibold, color = colors.mutedForeground)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            for (item in items) {
                val active = item in selected
                val bg = if (active) colors.primary.copy(alpha = 0.22f) else colors.muted.copy(alpha = 0.55f)
                val border = if (active) colors.primary else colors.border
                val fg = if (active) colors.primary else colors.foreground
                Box(
                    Modifier
                        .background(bg, RoundedCornerShape(8.dp))
                        .border(1.dp, border, RoundedCornerShape(8.dp))
                        .pressable({ onToggle(item) }, shape = RoundedCornerShape(8.dp))
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                ) {
                    Text(labelOf(item), style = AppType.xsSemibold, color = fg, maxLines = 1)
                }
            }
        }
    }
}

private fun Set<String>.toggle(item: String): Set<String> =
    if (item in this) this - item else this + item

private val MAIN_OPERATORS = listOf(
    "Vivo", "Claro", "TIM", "Algar", "Brisanet", "Unifique", "Sercomtel", "Iez! Telecom", "Globo",
)

private val MAIN_VENDORS = listOf(
    "Ericsson", "Huawei", "Nokia", "ZTE", "Samsung", "NEC",
)

/**
 * Formats a band label for the cross-technology filter sheet:
 * - CDMA bands ("BC0", "BC1", "CDMA1"): shown as-is without a "B" prefix.
 * - NR-only bands (e.g. 78, 258): "n78", "n258".
 * - Shared NR + 4G/3G/2G bands (e.g. 1, 3, 7, 28): "B1/n1".
 * - Non-NR bands (e.g. 5, 8, 31, 38): "B5", "B8".
 */
internal fun formatFilterBandLabel(band: String, techs: Set<String>): String {
    val clean = if (band == "7P") "7" else band
    if (clean.startsWith("BC", ignoreCase = true) || clean.startsWith("CDMA", ignoreCase = true)) {
        return clean
    }
    val hasNr = "NR" in techs
    val hasLegacy = techs.any { it != "NR" && it != "CDMA" }
    return when {
        hasNr && hasLegacy -> "B$clean/n$clean"
        hasNr -> "n$clean"
        else -> "B$clean"
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SearchableChipGroup(
    title: String,
    allItems: List<String>,
    primaryItems: List<String>,
    selected: Set<String>,
    searchPlaceholder: String,
    onToggle: (String) -> Unit,
) {
    val colors = appColors
    var search by remember { mutableStateOf("") }

    val primarySet = remember(primaryItems) { primaryItems.toSet() }
    val visibleChips = remember(allItems, primarySet, selected) {
        val main = primaryItems.filter { it in allItems }
        val extraSelected = selected.filter { it !in primarySet && it in allItems }.sorted()
        main + extraSelected
    }
    val extraAvailable = remember(allItems, primarySet) {
        allItems.filter { it !in primarySet }
    }
    val matches = remember(search, extraAvailable, selected) {
        val q = search.trim()
        if (q.isEmpty()) emptyList()
        else extraAvailable.filter { it.contains(q, ignoreCase = true) }.take(8)
    }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, style = AppType.xsSemibold, color = colors.mutedForeground)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            for (item in visibleChips) {
                val active = item in selected
                val bg = if (active) colors.primary.copy(alpha = 0.22f) else colors.muted.copy(alpha = 0.55f)
                val border = if (active) colors.primary else colors.border
                val fg = if (active) colors.primary else colors.foreground
                Box(
                    Modifier
                        .background(bg, RoundedCornerShape(8.dp))
                        .border(1.dp, border, RoundedCornerShape(8.dp))
                        .pressable({ onToggle(item) }, shape = RoundedCornerShape(8.dp))
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                ) {
                    Text(item, style = AppType.xsSemibold, color = fg, maxLines = 1)
                }
            }
        }
        if (extraAvailable.isNotEmpty()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(36.dp)
                    .background(colors.muted.copy(alpha = 0.5f), RoundedCornerShape(8.dp))
                    .padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                AppIcon(R.drawable.ic_search, tint = colors.mutedForeground, size = 14.dp)
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    if (search.isEmpty()) {
                        Text("$searchPlaceholder (${extraAvailable.size} more)", style = AppType.xs, color = colors.mutedForeground)
                    }
                    BasicTextField(
                        value = search,
                        onValueChange = { search = it },
                        singleLine = true,
                        textStyle = AppType.xs.copy(color = colors.foreground),
                        cursorBrush = SolidColor(colors.primary),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (search.isNotEmpty()) {
                    AppIcon(
                        R.drawable.ic_close,
                        tint = colors.mutedForeground,
                        size = 14.dp,
                        modifier = Modifier.pressable({ search = "" }, shape = RoundedCornerShape(6.dp)),
                    )
                }
            }
            if (matches.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    for (item in matches) {
                        val active = item in selected
                        val bg = if (active) colors.primary.copy(alpha = 0.22f) else colors.muted.copy(alpha = 0.45f)
                        val border = if (active) colors.primary else colors.border
                        val fg = if (active) colors.primary else colors.foreground
                        Box(
                            Modifier
                                .background(bg, RoundedCornerShape(8.dp))
                                .border(1.dp, border, RoundedCornerShape(8.dp))
                                .pressable({
                                    onToggle(item)
                                    search = ""
                                }, shape = RoundedCornerShape(8.dp))
                                .padding(horizontal = 9.dp, vertical = 4.dp),
                        ) {
                            Text(if (active) "✓ $item" else "+ $item", style = AppType.xs, color = fg, maxLines = 1)
                        }
                    }
                }
            }
        }
    }
}
