package com.efira.app.ui.modem

import android.os.Build
import android.telephony.TelephonyManager
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedContentScope
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.BoundsTransform
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.efira.app.EfiraApp
import com.efira.app.R
import com.efira.app.core.CA_COLUMNS
import com.efira.app.core.CaLayout
import com.efira.app.core.CellsHead
import com.efira.app.core.ChartLine
import com.efira.app.core.HighlightPlace
import com.efira.app.core.ListOrder
import com.efira.app.core.MessagePane
import com.efira.app.core.NamesSide
import com.efira.app.core.Settings
import com.efira.app.core.SimScoped
import com.efira.app.modem.Rat
import com.efira.app.modem.ResolvedSim
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.GlassModalSheet
import com.efira.app.ui.components.pressable
import com.efira.app.ui.components.screenChange
import com.efira.app.ui.settings.Segment
import com.efira.app.ui.settings.Segmented
import com.efira.app.ui.settings.SetButton
import com.efira.app.ui.statistics.Hairline
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf

/**
 * The modem pages' looks, a section to a tile. A section opens with a preview of all it changes, drawn from the choices of
 * the SIM being set. On a dual-SIM phone each choice is for all SIMs or one ([SimScoped]); a SIM's own choice wins over
 * the one for all.
 */
@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
internal fun CustomizeSheet(visible: Boolean, onDismiss: () -> Unit, services: EfiraApp.Services, sim: ResolvedSim?, sims: List<ResolvedSim>) {
    val context = LocalContext.current
    val settings = services.settings
    // Null: all SIMs, else a slot. Per-SIM scopes stay offered while a SIM has own choices left, even with one SIM.
    var picked by rememberSaveable { mutableStateOf<Int?>(null) }
    val ownFirst = rememberHasOwn(settings, 0)
    val ownSecond = rememberHasOwn(settings, 1)
    val slots = remember { modemSlots(context) }
    val dual = sims.size > 1 || slots > 1 || ownFirst || ownSecond
    val scope = picked.takeIf { dual }
    val shown = if (scope == null) sim else sims.firstOrNull { it.sim.slot == scope }

    // Saved by name: an update may bring other sections than the ones a saved state knows.
    var opened by rememberSaveable { mutableStateOf<String?>(null) }
    val section = CustomizeSection.entries.firstOrNull { it.name == opened }
    var editing by remember { mutableStateOf<LegendKey?>(null) }
    // The technology whose legends are shown; the SIM's own until one is picked.
    var group by remember { mutableStateOf<LegendTab?>(null) }
    val tab = group ?: LegendTab(legendGroup(shown?.primary?.cell?.rat))

    GlassModalSheet(visible, {
        editing = null
        opened = null
        onDismiss()
    }, cornerRadius = 14.dp) {
        BackHandler(visible && (editing != null || section != null)) { if (editing != null) editing = null else opened = null }
        val colors = appColors
        val stored = settings.modemLegends.inScope(scope)
        val base = remember(stored.all) { Legends.parse(stored.all) }
        val own = remember(stored.value, stored.own) { if (stored.own) Legends.parse(stored.value) else Legends.DEFAULT }
        val legends = if (scope == null) base else base.under(own)
        fun save(key: LegendKey, legend: Legend?) {
            if (scope == null) stored.set(base.with(key, legend).toJson())
            else own.with(key, legend, base).toJson().let { if (it.isEmpty()) stored.toAll() else stored.set(it) }
        }

        // What the previews draw: the scope's choices, and a pick before its setting is written.
        val look = rememberModemCustom(services, scope)
        var draft by remember(look) { mutableStateOf(look) }
        val sketch: @Composable (CustomizeSection, Modifier) -> Unit = { which, modifier ->
            when (which) {
                CustomizeSection.CELLS -> CellsSketch(draft, modifier)
                CustomizeSection.CA -> CaSketch(draft, modifier)
                CustomizeSection.PAGES -> PagesSketch(draft, modifier)
                CustomizeSection.COLOURS -> ColoursSketch(draft, tab.rat, modifier)
                CustomizeSection.LISTS -> SignallingSketch(draft, modifier)
            }
        }

        Column(Modifier.fillMaxWidth().wrapContentWidth(Alignment.CenterHorizontally).widthIn(max = SHEET_MOST)) {
            val open = editing
            Row(Modifier.fillMaxWidth().padding(start = 6.dp, end = 16.dp, bottom = 8.dp).height(40.dp), verticalAlignment = Alignment.CenterVertically) {
                AnimatedVisibility(
                    section != null, enter = fadeIn(tween(HEAD_MS)) + expandHorizontally(tween(HEAD_MS)), exit = fadeOut(tween(HEAD_MS)) + shrinkHorizontally(tween(HEAD_MS)),
                ) {
                    SheetIcon(R.drawable.ic_arrow_left, stringResource(R.string.action_back)) { if (editing != null) editing = null else opened = null }
                }
                val title = when {
                    open != null -> "${open.rat?.label ?: stringResource(R.string.customize_legend_rates)} · ${open.title}"
                    else -> stringResource(section?.title ?: R.string.modem_customize)
                }
                // The arrow brings its own room beside it.
                val gap by animateDpAsState(if (section != null) 2.dp else 10.dp, tween(HEAD_MS), label = "customize-gap")
                val unit = open?.let { it.unit + scope?.let { slot -> " · " + stringResource(R.string.customize_scope_sim, slot + 1) }.orEmpty() }
                AnimatedContent(
                    title to unit, Modifier.weight(1f).padding(start = gap, end = 8.dp),
                    transitionSpec = { fadeIn(tween(HEAD_MS, delayMillis = HEAD_MS / 3)) togetherWith fadeOut(tween(HEAD_MS / 2)) using null },
                    contentAlignment = Alignment.CenterStart, label = "customize-title",
                ) { (name, note) ->
                    Column(Modifier.fillMaxWidth()) {
                        Text(name, style = AppType.base.copy(fontWeight = FontWeight(500)), color = colors.foreground, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                        if (note != null) Text(note, style = AppType.xs, color = colors.mutedForeground, maxLines = 1)
                    }
                }
                AnimatedVisibility(open != null && (if (scope == null) base else own).changed(open), enter = fadeIn(tween(HEAD_MS)), exit = fadeOut(tween(HEAD_MS))) {
                    SheetIcon(R.drawable.ic_undo, stringResource(if (scope == null) R.string.customize_reset else R.string.customize_to_all)) { editing?.let { save(it, null) } }
                }
                AnimatedVisibility(open == null && dual, enter = fadeIn(tween(HEAD_MS)), exit = fadeOut(tween(HEAD_MS / 2))) {
                    Segmented(
                        listOf(
                            Segment<Int?>(null, stringResource(R.string.customize_scope_all)),
                            Segment<Int?>(0, stringResource(R.string.customize_scope_sim, 1)),
                            Segment<Int?>(1, stringResource(R.string.customize_scope_sim, 2)),
                        ),
                        scope, { picked = it }, Modifier.width(SCOPE_WIDTH),
                    )
                }
            }
            AnimatedVisibility(scope != null && open == null, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
                // Keeps the SIM's number while the note folds away.
                var last by remember { mutableStateOf(scope ?: 0) }
                if (scope != null) last = scope
                RowNote(stringResource(R.string.customize_scope_note, last + 1), Modifier.padding(start = 16.dp, end = 16.dp, bottom = 10.dp))
            }
            SharedTransitionLayout(Modifier.weight(1f, fill = false)) {
                AnimatedContent(
                    CustomizePage(section, open),
                    transitionSpec = {
                        if (initialState.legend == null && targetState.legend == null) sectionChange() else screenChange(forward = targetState.depth > initialState.depth)
                    },
                    label = "customize-page",
                ) { page ->
                    when {
                        page.legend != null -> Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                            LegendEditor(page.legend, legends.of(page.legend)) { save(page.legend, it) }
                        }
                        page.section == null -> SectionTiles(
                            marked = { scope != null && rememberHasOwn(it.settings(settings), scope) },
                            reset = scope?.takeIf { if (it == 0) ownFirst else ownSecond }?.let { slot ->
                                stringResource(R.string.customize_scope_reset, slot + 1) to { settings.simScoped.forEach { it.clear(slot) } }
                            },
                            sketch = { which, modifier -> sketch(which, sketchBounds(which, this@AnimatedContent).then(modifier)) },
                            onOpen = { opened = it.name },
                        )
                        else -> SectionPage(
                            preview = { SectionPreview(page.section, sketchBounds(page.section, this@AnimatedContent), sketch) },
                        ) {
                            when (page.section) {
                                CustomizeSection.CELLS -> CellsSection(services, scope, shown, draft) { draft = it }
                                CustomizeSection.CA -> CaSection(settings, scope, draft) { draft = it }
                                CustomizeSection.PAGES -> PagesSection(settings, scope, draft) { draft = it }
                                CustomizeSection.LISTS -> ListsSection(settings, scope, draft) { draft = it }
                                CustomizeSection.COLOURS -> {
                                    // The shown SIM's bands and channels now, cells in use first, to add with a tap.
                                    val seen = shown?.let { sim -> (listOfNotNull(sim.primary) + sim.secondary + sim.neighbours).map { it.cell } }.orEmpty()
                                        .flatMap { listOfNotNull(bandKey(it), channelKey(it)) }.distinct()
                                    key(scope) {
                                        HighlightsOption(settings.modemHighlights.inScope(scope), seen, HighlightPlace.entries.associateWith { settings.highlightPlace(it).inScope(scope) })
                                    }
                                    RowLine()
                                    LegendsOption(
                                        tab.rat, { group = LegendTab(it) }, legends,
                                        mark = { item ->
                                            when {
                                                scope != null && own.changed(item) -> stringResource(R.string.customize_own, scope + 1) to colors.primary
                                                base.changed(item) -> stringResource(R.string.customize_changed) to if (scope == null) colors.primary else colors.mutedForeground
                                                else -> null
                                            }
                                        },
                                        reset = when {
                                            scope == null && base.custom.isNotEmpty() -> stringResource(R.string.customize_reset_all) to { stored.set("") }
                                            scope != null && own.custom.isNotEmpty() -> stringResource(R.string.customize_legends_to_all) to { stored.toAll() }
                                            else -> null
                                        },
                                        onEdit = { editing = it },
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

/** The legends' tab; a class, as the rates' technology is null. */
private data class LegendTab(val rat: Rat?)

/** The sheet's contents on a wide window. */
private val SHEET_MOST = 600.dp
private val SCOPE_WIDTH = 162.dp

/** The head's title and controls changing, ms. */
private const val HEAD_MS = 180

/** A page of the sheet; [depth] sets the slide direction. */
private data class CustomizePage(val section: CustomizeSection?, val legend: LegendKey?) {
    val depth: Int get() = if (legend != null) 2 else if (section != null) 1 else 0
}

/** [tile], [preview]: the sketch's height on its tile and over its page. */
private enum class CustomizeSection(@StringRes val title: Int, val tile: Dp, val preview: Dp) {
    CELLS(R.string.customize_cells, 118.dp, 184.dp),
    CA(R.string.customize_ca, 88.dp, 168.dp),
    PAGES(R.string.customize_pages, 88.dp, 150.dp),
    COLOURS(R.string.customize_colours, 88.dp, 134.dp),
    LISTS(R.string.customize_lists, 88.dp, 150.dp);

    /** The settings this section changes, to mark a SIM that has its own values there. */
    fun settings(settings: Settings): List<SimScoped<*>> = with(settings) {
        when (this@CustomizeSection) {
            CELLS -> listOf(
                modemCellsHead, modemDenseRows, modemServingShade, modemSameCellBeams, modemRowsNrNsa, modemRowsNrSa, modemRowsLte, modemRowsOlder,
                pciFormat, nrCellIdFormat, gnbLength, tacFormat, lteCellIdFormat, wcdmaLacFormat, wcdmaCellIdFormat, gsmLacFormat, gsmCellIdFormat,
            )
            CA -> listOf(modemCaLayout, modemCaColumns, modemSccInk)
            PAGES -> listOf(modemNamesSide, modemDensePages, modemTitleVoice, modemTitleGps, modemChartLine, modemChartFill)
            COLOURS -> listOf(modemHighlights, modemLegends) + HighlightPlace.entries.map { highlightPlace(it) }
            LISTS -> listOf(modemListOrder, modemMessagePane, modemSignallingHints, modemSignallingHeaders, modemSignallingFollow)
        }
    }
}

// ───────────────────────────── Tiles and pages ─────────────────────────────

/** Between the tiles and a section the sketch travels on its own ([sketchBounds]); the rest fades under it. */
private fun sectionChange(): ContentTransform = ContentTransform(
    fadeIn(tween(SECTION_MS - SECTION_WAIT_MS, delayMillis = SECTION_WAIT_MS)), fadeOut(tween(SECTION_WAIT_MS)),
    sizeTransform = SizeTransform(clip = true) { _, _ -> tween(SECTION_MS, easing = FastOutSlowInEasing) },
)

private const val SECTION_MS = 320
private const val SECTION_WAIT_MS = 110

/** One sketch on the tile and over the page: it grows from one into the other. */
@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
private fun SharedTransitionScope.sketchBounds(section: CustomizeSection, content: AnimatedContentScope): Modifier = Modifier.sharedElement(
    rememberSharedContentState(section), content,
    boundsTransform = BoundsTransform { _, _ -> tween(SECTION_MS, easing = FastOutSlowInEasing) },
    clipInOverlayDuringTransition = OverlayClip(PREVIEW_SHAPE),
)

@Composable
private fun SectionTiles(
    marked: @Composable (CustomizeSection) -> Boolean, reset: Pair<String, () -> Unit>?,
    sketch: @Composable (CustomizeSection, Modifier) -> Unit, onOpen: (CustomizeSection) -> Unit,
) {
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 16.dp)) {
        SectionTile(CustomizeSection.CELLS, marked(CustomizeSection.CELLS), sketch, note = stringResource(R.string.customize_cells_hint)) { onOpen(CustomizeSection.CELLS) }
        for (pair in (CustomizeSection.entries - CustomizeSection.CELLS).chunked(2)) {
            Row(Modifier.padding(top = TILE_GAP), horizontalArrangement = Arrangement.spacedBy(TILE_GAP)) {
                for (each in pair) SectionTile(each, marked(each), sketch, Modifier.weight(1f)) { onOpen(each) }
            }
        }
        AnimatedVisibility(reset != null, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
            // Keeps the button while it folds away.
            var last by remember { mutableStateOf(reset) }
            if (reset != null) last = reset
            last?.let { (text, act) -> SetButton(text, act, Modifier.fillMaxWidth().padding(top = 14.dp), icon = R.drawable.ic_undo) }
        }
    }
}

private val TILE_GAP = 10.dp

@Composable
private fun SectionTile(
    section: CustomizeSection, own: Boolean, sketch: @Composable (CustomizeSection, Modifier) -> Unit, modifier: Modifier = Modifier, note: String? = null, onClick: () -> Unit,
) {
    val colors = appColors
    val shape = RoundedCornerShape(14.dp)
    val ownNote = stringResource(R.string.customize_changed)
    Column(
        modifier
            .semantics(mergeDescendants = true) { if (own) stateDescription = ownNote }
            .pressable(onClick, shape = shape, pressedScale = 0.97f)
            .background(colors.foreground.copy(alpha = if (colors.isDark) 0.025f else 0.012f))
            .border(1.dp, colors.input, shape),
    ) {
        sketch(section, Modifier.fillMaxWidth().height(section.tile).background(colors.background))
        Hairline(colors.border)
        Row(Modifier.fillMaxWidth().heightIn(min = 38.dp).padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(section.title), style = AppType.smMedium, color = colors.foreground, maxLines = 1, modifier = Modifier.weight(1f))
            if (note != null) Text(note, style = AppType.xs, color = colors.mutedForeground, maxLines = 1)
            AnimatedVisibility(own, enter = fadeIn(tween(HEAD_MS)), exit = fadeOut(tween(HEAD_MS))) { Box(Modifier.padding(start = 8.dp).size(6.dp).background(colors.primary, CircleShape)) }
        }
    }
}

@Composable
private fun SectionPreview(section: CustomizeSection, bounds: Modifier, sketch: @Composable (CustomizeSection, Modifier) -> Unit) {
    val colors = appColors
    Box(Modifier.padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 8.dp)) {
        sketch(section, bounds.fillMaxWidth().height(section.preview).clip(PREVIEW_SHAPE).background(colors.background).border(1.dp, colors.input, PREVIEW_SHAPE))
    }
}

private val PREVIEW_SHAPE = RoundedCornerShape(12.dp)

/** A section's rows under its [preview], which stays in place while they scroll, unless the window is too low for that. */
@Composable
private fun SectionPage(preview: @Composable () -> Unit, rows: @Composable ColumnScope.() -> Unit) {
    val scroll = rememberScrollState()
    val pinned = LocalConfiguration.current.screenHeightDp >= PIN_FROM
    Column(Modifier.fillMaxWidth()) {
        if (pinned) preview()
        Column(Modifier.weight(1f, fill = false).fillMaxWidth().then(if (pinned) Modifier.lineOver(scroll) else Modifier).verticalScroll(scroll)) {
            if (!pinned) preview()
            rows()
            Spacer(Modifier.height(16.dp))
        }
    }
}

/** Screen height from which a preview leaves enough room for the rows, dp. */
private const val PIN_FROM = 560

/** A line at the top edge while rows are scrolled under it. */
@Composable
private fun Modifier.lineOver(scroll: ScrollState): Modifier {
    val color = appColors.border
    return drawWithContent {
        drawContent()
        val part = (scroll.value / 12.dp.toPx()).coerceAtMost(1f)
        if (part > 0f) drawRect(color.copy(alpha = color.alpha * part), size = Size(size.width, 1.dp.toPx()))
    }
}

// ───────────────────────────── Sections ─────────────────────────────

// Each takes the look its preview draws and puts a pick into it at the press. The setting is written after the control's
// slide: rebuilding a page under the sheet blocks the main thread (a CA matrix of seven carriers for some 350 ms on a
// Snapdragon 750G).

@Composable
private fun CellsSection(services: EfiraApp.Services, scope: Int?, sim: ResolvedSim?, look: ModemCustom, onDraft: (ModemCustom) -> Unit) {
    val settings = services.settings
    val head = settings.modemCellsHead.inScope(scope)
    ChoiceRow(
        R.string.modem_cells_head, head,
        CellsHead.entries.map {
            Segment(
                it,
                stringResource(
                    when (it) {
                        CellsHead.CENTRED -> R.string.modem_cells_head_centred
                        CellsHead.WIDE -> R.string.modem_cells_head_wide
                        CellsHead.TILES -> R.string.modem_cells_head_tiles
                        CellsHead.COMPACT -> R.string.modem_cells_head_compact
                        CellsHead.OFF -> R.string.modem_cells_head_off
                    },
                ),
            )
        },
        head.value, head::set, onPick = { onDraft(look.copy(cellsHead = it)) },
    )
    RowLine()
    val rows = listOf(settings.modemRowsNrNsa, settings.modemRowsNrSa, settings.modemRowsLte, settings.modemRowsOlder).map { it.inScope(scope) }
    // Turning dense rows on resets the row counts to 0 (all).
    SwitchRow(R.string.modem_dense_rows, settings.modemDenseRows.inScope(scope)) { rows.forEach { it.set(0) } }
    RowLine()
    SwitchRow(R.string.modem_serving_shade, settings.modemServingShade.inScope(scope))
    RowLine()
    SwitchRow(R.string.modem_same_cell_beams, settings.modemSameCellBeams.inScope(scope), R.string.modem_same_cell_beams_hint)
    RowLine()
    TableRowsOption(listOf("NR-NSA", "NR-SA", "LTE", "3G, 2G").zip(rows))
    RowLine()
    // A dozen fields, most of them below the edge: composed once the page is in, as they add some 70 ms to the transition's
    // first frame on a Snapdragon 750G.
    var whole by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        delay(SECTION_MS + 30L)
        whole = true
    }
    if (whole) {
        val part = remember { Animatable(0f) }
        LaunchedEffect(Unit) { part.animateTo(1f, tween(HEAD_MS)) }
        Column(Modifier.graphicsLayer { alpha = part.value }) { IdentityFormats(services, scope, sim) }
    } else {
        Spacer(Modifier.height(IDENTITIES_ROOM))
    }
}

/** About the identities' height, held until they are composed. */
private val IDENTITIES_ROOM = 290.dp

@Composable
private fun CaSection(settings: Settings, scope: Int?, look: ModemCustom, onDraft: (ModemCustom) -> Unit) {
    val layout = settings.modemCaLayout.inScope(scope)
    val columns = settings.modemCaColumns.inScope(scope)
    // A settings file can hold any number.
    val most = columns.value.coerceIn(CA_COLUMNS)
    ChoiceRow(
        R.string.modem_ca_layout, layout,
        CaLayout.entries.map {
            Segment(
                it,
                stringResource(
                    when (it) {
                        CaLayout.ONE_BLOCK -> R.string.modem_ca_layout_block
                        CaLayout.TWO_COLUMNS -> R.string.modem_ca_layout_columns
                        CaLayout.TABLES -> R.string.modem_ca_layout_tables
                        CaLayout.CARDS -> R.string.modem_ca_layout_cards
                    },
                ),
            )
        },
        layout.value, layout::set, onPick = { onDraft(look.copy(caLayout = it, caColumns = most)) },
    )
    RowLine()
    // Only one block has a line's length. The row is dimmed rather than folded: the sheet is bottom-aligned, so losing height
    // would move the layouts' control down.
    ChoiceRow(
        R.string.modem_ca_columns, columns, CA_COLUMNS.map { Segment(it, it.toString()) }, most, columns::set, R.string.modem_ca_columns_hint,
        enabled = look.caLayout == CaLayout.ONE_BLOCK, onPick = { onDraft(look.copy(caColumns = it)) },
    )
    RowLine()
    val scc = settings.modemSccInk.inScope(scope)
    key(scope) { CompositionLocalProvider(LocalSccInk provides scc.value) { SccInkOption(scc) } }
}

@Composable
private fun PagesSection(settings: Settings, scope: Int?, look: ModemCustom, onDraft: (ModemCustom) -> Unit) {
    val side = settings.modemNamesSide.inScope(scope)
    ChoiceRow(
        R.string.modem_names_side, side,
        listOf(Segment(NamesSide.VALUES, stringResource(R.string.modem_names_side_values)), Segment(NamesSide.LEFT, stringResource(R.string.modem_names_side_left))),
        side.value, side::set, onPick = { onDraft(look.copy(namesSide = it)) },
    )
    RowLine()
    SwitchRow(R.string.modem_dense_pages, settings.modemDensePages.inScope(scope))
    RowLine()
    SwitchRow(R.string.modem_title_voice, settings.modemTitleVoice.inScope(scope), R.string.modem_title_voice_hint)
    RowLine()
    SwitchRow(R.string.modem_title_gps, settings.modemTitleGps.inScope(scope), R.string.modem_title_gps_hint)
    RowLine()
    val line = settings.modemChartLine.inScope(scope)
    ChoiceRow(
        R.string.modem_chart_line, line,
        listOf(Segment(ChartLine.STRAIGHT, stringResource(R.string.modem_chart_line_straight)), Segment(ChartLine.STEPS, stringResource(R.string.modem_chart_line_steps))),
        line.value, line::set, onPick = { onDraft(look.copy(chart = look.chart.copy(steps = it == ChartLine.STEPS))) },
    )
    RowLine()
    SwitchRow(R.string.modem_chart_fill, settings.modemChartFill.inScope(scope))
}

@Composable
private fun ListsSection(settings: Settings, scope: Int?, look: ModemCustom, onDraft: (ModemCustom) -> Unit) {
    val order = settings.modemListOrder.inScope(scope)
    ChoiceRow(
        R.string.modem_list_newest, order,
        listOf(Segment(ListOrder.NEWEST_ON_TOP, stringResource(R.string.modem_list_newest_top)), Segment(ListOrder.NEWEST_AT_BOTTOM, stringResource(R.string.modem_list_newest_bottom))),
        order.value, order::set, onPick = { onDraft(look.copy(listOrder = it)) },
    )
    RowLine()
    val pane = settings.modemMessagePane.inScope(scope)
    ChoiceRow(
        R.string.modem_message_pane, pane,
        listOf(Segment(MessagePane.OVERVIEW, stringResource(R.string.modem_message_pane_overview)), Segment(MessagePane.FIELDS, stringResource(R.string.modem_message_pane_fields))),
        pane.value, pane::set, onPick = { onDraft(look.copy(messagePane = it)) },
    )
    RowLine()
    SwitchRow(R.string.modem_signalling_hints, settings.modemSignallingHints.inScope(scope))
    RowLine()
    SwitchRow(R.string.modem_signalling_headers, settings.modemSignallingHeaders.inScope(scope))
    RowLine()
    SwitchRow(R.string.modem_signalling_follow, settings.modemSignallingFollow.inScope(scope))
}

@Composable
internal fun SheetIcon(icon: Int, description: String, onClick: () -> Unit) {
    Box(Modifier.size(36.dp).pressable(onClick, shape = CircleShape, pressedScale = 0.9f), contentAlignment = Alignment.Center) {
        AppIcon(icon, tint = appColors.foreground, size = 18.dp, description = description)
    }
}

/** Active modem count: 2 on a dual-SIM phone, 1 while it is set to a single SIM. */
private fun modemSlots(context: android.content.Context): Int = runCatching {
    val telephony = context.getSystemService(TelephonyManager::class.java) ?: return@runCatching 1
    @Suppress("DEPRECATION")
    if (Build.VERSION.SDK_INT >= 30) telephony.activeModemCount else telephony.phoneCount
}.getOrDefault(1)

/** True if the SIM in [slot] has its own value for any SIM-scoped setting. */
@Composable
private fun rememberHasOwn(settings: Settings, slot: Int): Boolean = rememberHasOwn(settings.simScoped, slot)

/** True if the SIM in [slot] has its own value for any of [scoped]. */
@Composable
private fun rememberHasOwn(scoped: List<SimScoped<*>>, slot: Int): Boolean {
    val flow: Flow<Boolean> = remember(scoped, slot) {
        val owns = scoped.map { it.own(slot).state }
        if (owns.isEmpty()) flowOf(false) else combine(owns) { values -> values.any { it != null } }
    }
    return flow.collectAsStateWithLifecycle(false).value
}
