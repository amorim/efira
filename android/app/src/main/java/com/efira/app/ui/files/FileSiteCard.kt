package com.efira.app.ui.files

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.efira.app.R
import com.efira.app.core.CellDetails
import com.efira.app.core.CellFiles
import com.efira.app.core.CellKey
import com.efira.app.core.CellTech
import com.efira.app.core.CollectedCell
import com.efira.app.core.FileCell
import com.efira.app.core.FileSite
import com.efira.app.core.MastJoin
import com.efira.app.core.SiteLook
import com.efira.app.core.SiteNetwork
import com.efira.app.map.SiteLabels
import com.efira.app.modem.CollectedOnSite
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.AppTextField
import com.efira.app.ui.components.pressable
import com.efira.app.ui.settings.BtnSize
import com.efira.app.ui.settings.SetButton
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import kotlinx.coroutines.delay
import java.util.Locale

/** An opened file site: the file, the site's index in it, the site, and the cells a search [found] (to highlight). */
class OpenFileSite(val entry: CellFiles.Entry, val index: Int, val site: FileSite, found: List<FileCell> = emptyList()) {
    /** The sites on its mast, which the map has as one mark: the card shows them together. */
    val mast: List<FileSite> = site.onMast

    /** Empty when the search found all of the card's cells. */
    val marked: Set<FileCell> = if (found.size < mast.sumOf { it.cells.size }) found.toSet() else emptySet()
}

/**
 * [collected]: what the phone has found of the mast's cells, [details]: what it knows of any cell besides. [onPlace] puts the site in its place by hand, null for a file's.
 * [near]: the masts that it may be one with, which [onJoin] makes them; [onApart] undoes that, null where there is nothing to.
 * [onSplit] puts some of its collected cells on a mast of their own, null where there are no two of one eNB or gNB, and
 * [onWhole] takes those back to where the rest of their eNB or gNB is, null for one that is not a part.
 * [onName] calls the mast something, null for a file's, and [onAim] is for saying where its cells look, null where the files do.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FileSiteCard(
    open: OpenFileSite, collected: List<CollectedOnSite>, details: Map<CellKey, CellDetails>, near: List<MastJoin.Near>, onLook: (SiteNetwork, SiteLook?) -> Unit, onPlace: (() -> Unit)?,
    onJoin: (MastJoin.Near) -> Unit, onApart: (() -> Unit)?, onSplit: ((Set<CellKey>) -> Unit)?, onWhole: (() -> Unit)?, onName: ((String) -> Unit)?, onAim: (() -> Unit)?,
    onClose: () -> Unit,
) {
    val colors = appColors
    val mast = open.mast
    val first = mast.first()
    val density = LocalDensity.current
    var choosing by remember { mutableStateOf(false) }
    // The same site is opened anew each time its place is worked out.
    var joining by remember(open.entry.id, first.name) { mutableStateOf(false) }
    var splitting by remember(open.entry.id, first.name) { mutableStateOf(false) }
    // By a cell of it: with a new name the site is another one.
    var naming by remember(open.entry.id, first.cells.first().id) { mutableStateOf(false) }
    // Scroll to the first highlighted cell if the card overflows.
    val cellsOf = remember(open, collected, details) {
        mast.associateWith { site ->
            val here = collected.filter { it.site == site }
            val own = site.cells.map { cell -> here.firstOrNull { it.was == cell || it.now == cell }.let { CardCell.of(it?.now ?: cell, it, details) } }
            (own + here.filter { it.was == null && it.now !in site.cells }.map { CardCell.of(it.now, it, details) }).sortedWith(compareBy({ it.cell.tech }, { it.cell.node }, { it.cell.cell }))
        }
    }
    val firstMarked = mast.firstNotNullOfOrNull { site -> cellsOf.getValue(site).firstOrNull { it.cell in open.marked } }?.cell
    val intoView = remember(open) { BringIntoViewRequester() }
    LaunchedEffect(open) {
        if (firstMarked == null) return@LaunchedEffect
        delay(MARKED_SETTLE_MS)
        val margin = with(density) { MARKED_MARGIN.toPx() }
        intoView.bringIntoView(Rect(0f, -margin, 1f, margin))
    }
    Column(Modifier.fillMaxWidth()) {
        // The header stays fixed above the scrolling cells.
        Row(Modifier.padding(start = 10.dp, end = 8.dp, top = 14.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Box(Modifier.size(36.dp).pressable({ choosing = !choosing }, shape = CircleShape, pressedScale = 0.9f), contentAlignment = Alignment.Center) {
                TurningMark(lookOf(first.network), size = 24.dp, hollow = first.hollow, pale = first.pale)
            }
            AnimatedContent(
                naming && onName != null, Modifier.weight(1f), contentAlignment = Alignment.CenterStart,
                transitionSpec = { fadeIn(tween(OPEN_MS)) togetherWith fadeOut(tween(SWAP_MS)) using SizeTransform(clip = false) { _, _ -> tween(OPEN_MS) } }, label = "mast naming",
            ) { asked ->
                if (asked) NameField(collected.firstNotNullOfOrNull { it.cell.named }.orEmpty(), collected.map { CollectedCell.nameOf(it.cell.nodeKey) }.distinct(), { naming = false }) {
                    naming = false
                    onName?.invoke(it)
                }
                else Row {
                    Column(Modifier.weight(1f, fill = false)) {
                        MastNames(mastNames(mast), AppType.lg, TITLE_LINES, lineHeight = 23.sp)
                        Text(listOfNotNull(first.network.title, open.entry.name).joinToString(" · "), style = AppType.xs, color = colors.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (onName != null) RowButton(R.drawable.ic_edit, stringResource(R.string.file_site_rename)) { naming = true }
                }
            }
            Box(Modifier.size(36.dp).pressable(onClose, shape = CircleShape, pressedScale = 0.9f), contentAlignment = Alignment.Center) {
                AppIcon(R.drawable.ic_close, tint = colors.mutedForeground, size = 18.dp, description = stringResource(R.string.file_site_close))
            }
        }
        Column(Modifier.weight(1f, fill = false).fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 16.dp)) {
            LookPicker(first.network.takeIf { choosing }, onLook, Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 4.dp))
            // The buttons go on a line of their own where there is no room beside the technologies.
            FlowRow(
                Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 4.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                // As high as the buttons, with or without them.
                Row(Modifier.height(BtnSize.SM.height), verticalAlignment = Alignment.CenterVertically) {
                    for (tech in CellTech.entries) {
                        val cells = mast.sumOf { site -> cellsOf.getValue(site).count { it.cell.tech == tech } }
                        Swept(cells.takeIf { it > 0 }) { count ->
                            Box(Modifier.padding(end = 6.dp).height(24.dp).background(colors.muted, RoundedCornerShape(6.dp)).padding(horizontal = 8.dp), contentAlignment = Alignment.Center) {
                                Text("${tech.generation} · $count", style = AppType.xsSemibold, color = colors.foreground, maxLines = 1, softWrap = false)
                            }
                        }
                    }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Swept(onApart) { apart -> SetButton(stringResource(R.string.file_site_apart), apart, size = BtnSize.SM, icon = R.drawable.ic_split) }
                    Swept(near.ifEmpty { null }) {
                        SetButton(
                            stringResource(R.string.file_site_merge),
                            {
                                joining = !joining
                                splitting = false
                            },
                            size = BtnSize.SM, icon = R.drawable.ic_merge, selected = joining,
                        )
                    }
                    Swept(onWhole) { whole -> SetButton(stringResource(R.string.file_site_whole), whole, size = BtnSize.SM, icon = R.drawable.ic_undo) }
                    Swept(onSplit) {
                        SetButton(
                            stringResource(R.string.file_site_split),
                            {
                                splitting = !splitting
                                joining = false
                            },
                            size = BtnSize.SM, icon = R.drawable.ic_scissors, selected = splitting,
                        )
                    }
                    Swept(onAim) { aim -> SetButton(stringResource(R.string.file_site_azimuth), aim, size = BtnSize.SM, icon = R.drawable.ic_compass) }
                }
            }
            Unfolded(near.take(NEAR_MOST).takeIf { joining && it.isNotEmpty() }) { masts ->
                NearList(masts, first.approximate) {
                    if (!joining) return@NearList
                    joining = false
                    onJoin(it)
                }
            }
            Unfolded(onSplit?.takeIf { splitting }) { split -> SplitCells(remember(collected) { collected.filter { it.was == null } }, split) }
            Column(Modifier.padding(top = 10.dp)) {
                Unfolded(mast.firstNotNullOfOrNull { it.address }) { CopyRow(R.drawable.ic_building, it, stringResource(R.string.file_site_copy_address)) }
                Unfolded(mast.mapNotNull { it.description }.distinct().joinToString("\n").ifEmpty { null }) {
                    CopyRow(R.drawable.ic_note, it, stringResource(R.string.file_site_copy_description), lines = DESCRIPTION_LINES)
                }
                CopyRow(R.drawable.ic_location, String.format(Locale.ROOT, "%.5f, %.5f", first.lat, first.lon), stringResource(R.string.file_site_copy), onEdit = onPlace) {
                    Unfolded(first.accuracyM.takeIf { first.approximate }) {
                        Text(stringResource(R.string.file_site_accuracy, distanceText(it.toDouble())), style = AppType.xs.copy(fontFeatureSettings = "tnum"), color = colors.mutedForeground)
                    }
                }
            }
            Column(Modifier.fillMaxWidth().animateContentSize(tween(OPEN_MS))) {
                SiteCellTable(
                    remember(cellsOf) { CellGroup.of(mast, cellsOf) }, open.marked, firstMarked, intoView,
                    Modifier.padding(start = 16.dp, end = 16.dp, top = 14.dp),
                )
            }
            Text(stringResource(if (onPlace != null) R.string.file_site_note_collected else R.string.file_site_note), style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp))
        }
    }
}

/** The mast's name to write over, at first [name]; [numbers] is what it is called without one. */
@Composable
private fun NameField(name: String, numbers: List<String>, onCancel: () -> Unit, onDone: (String) -> Unit) {
    var text by remember { mutableStateOf(name) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    BackHandler(onBack = onCancel)
    AppTextField(
        text, { text = it.take(NAME_MOST) }, numbers.joinToString(" · "), Modifier.fillMaxWidth().focusRequester(focus),
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Done), keyboardActions = KeyboardActions(onDone = { onDone(text) }),
        trailing = { RowButton(R.drawable.ic_check, stringResource(R.string.file_site_rename_done)) { onDone(text) } },
    )
}

/** The names of a mast's sites, the operator's only once: «Operator 1000», «NR 2000». */
private fun mastNames(mast: List<FileSite>): List<String> {
    val names = mast.map { it.name }.distinct()
    return names.take(1) + names.drop(1).map { SiteLabels.plain(it, mast.first().network.title) }
}

/** [names] over up to [most] lines, as many on each as [fits] there whole; the last one counts those left out. */
internal fun nameLines(names: List<String>, most: Int, fits: (String) -> Boolean): List<String> {
    val lines = ArrayList<String>()
    var at = 0
    while (at < names.size && lines.size < most) {
        val left = names.size - at
        fun line(count: Int): String {
            val over = if (lines.size == most - 1) left - count else 0
            return (names.subList(at, at + count) + listOfNotNull("+$over".takeIf { over > 0 })).joinToString(" · ")
        }
        // A name too long for a line still gets one.
        val count = (2..left).takeWhile { fits(line(it)) }.lastOrNull() ?: 1
        lines += line(count)
        at += count
    }
    return lines
}

/** A mast's [names] in up to [most] lines, [lineHeight] apart where there are several. */
@Composable
private fun MastNames(names: List<String>, style: TextStyle, most: Int, modifier: Modifier = Modifier, lineHeight: TextUnit = style.lineHeight) = BoxWithConstraints(modifier) {
    val measurer = rememberTextMeasurer()
    val room = constraints.maxWidth
    val density = LocalDensity.current
    // A name longer than a line goes on in the next.
    val (title, height) = remember(names, style, most, room, density) {
        fun fits(text: String) = measurer.measure(text, style, maxLines = 1, softWrap = false).size.width <= room
        val lines = nameLines(names, most, ::fits)
        lines.joinToString("\n") to lines.size + lines.count { !fits(it) }
    }
    AnimatedContent(title to height, transitionSpec = { fadeIn(tween(SWAP_MS)) togetherWith fadeOut(tween(SWAP_MS)) }, label = "mast name") { (text, lines) ->
        Text(text, style = if ('\n' in text) style.copy(lineHeight = lineHeight) else style, color = appColors.foreground, maxLines = lines, overflow = TextOverflow.Ellipsis)
    }
}

/**
 * The site's address, description or coordinates, with a button that copies them, and one before it for [onEdit]; [below]
 * goes close under the text.
 */
@Composable
private fun CopyRow(icon: Int, text: String, description: String, lines: Int = 3, onEdit: (() -> Unit)? = null, below: (@Composable ColumnScope.() -> Unit)? = null) {
    val colors = appColors
    val clipboard = LocalClipboardManager.current
    // The button is higher than a line of text: with something [below], the icon and the text's first line are centred on it
    // by hand, so that its height does not come between the two.
    val line = with(LocalDensity.current) { AppType.sm.lineHeight.toDp() }
    val top = if (below != null) ((COPY_SIZE - line) / 2).coerceAtLeast(0.dp) else 0.dp
    Row(
        Modifier.padding(start = 16.dp, end = 8.dp).fillMaxWidth(),
        verticalAlignment = if (below != null) Alignment.Top else Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        AppIcon(icon, if (below != null) Modifier.padding(top = top + ((line - 14.dp) / 2).coerceAtLeast(0.dp)) else Modifier, tint = colors.mutedForeground, size = 14.dp)
        Column(Modifier.weight(1f).padding(top = top)) {
            Text(text, style = AppType.sm.copy(fontFeatureSettings = "tnum"), color = colors.foreground, maxLines = lines, overflow = TextOverflow.Ellipsis)
            below?.invoke(this)
        }
        Row {
            Swept(onEdit) { edit -> RowButton(R.drawable.ic_edit, stringResource(R.string.file_site_place), edit) }
            RowButton(R.drawable.ic_copy, description) { clipboard.setText(AnnotatedString(text)) }
        }
    }
}

@Composable
private fun RowButton(icon: Int, description: String, onClick: () -> Unit) =
    Box(Modifier.size(COPY_SIZE).pressable(onClick, shape = CircleShape, pressedScale = 0.9f), contentAlignment = Alignment.Center) {
        AppIcon(icon, tint = appColors.mutedForeground, size = 15.dp, description = description)
    }

private val COPY_SIZE = 32.dp

/** The masts [near] this one, to take one for the same. [approximate]: this one's own place is. */
@Composable
private fun NearList(near: List<MastJoin.Near>, approximate: Boolean, onJoin: (MastJoin.Near) -> Unit) {
    val colors = appColors
    Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp).fillMaxWidth().background(colors.muted.copy(alpha = 0.5f), RoundedCornerShape(10.dp)).padding(vertical = 6.dp)) {
        Text(stringResource(R.string.file_site_merge_with), style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 2.dp, bottom = 4.dp))
        for (each in near) Row(
            Modifier.fillMaxWidth().pressable({ onJoin(each) }, shape = RoundedCornerShape(8.dp), pressedScale = 0.99f).padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FileMark(each.site, 15.dp)
            MastNames(mastNames(each.mast), AppType.sm, NEAR_LINES, Modifier.weight(1f))
            Text(
                stringResource(R.string.file_site_merge_away, (if (approximate || each.site.approximate) "~" else "") + distanceText(each.distanceM)),
                style = AppType.xs.copy(fontFeatureSettings = "tnum"), color = colors.mutedForeground, maxLines = 1,
            )
        }
    }
}

/** What was shown last, for the way out. */
private class Kept<T>(var value: T)

/** [content] of [value], folding open and shut as there is one or not. */
@Composable
private fun <T : Any> ColumnScope.Unfolded(value: T?, content: @Composable (T) -> Unit) {
    val last = remember { Kept(value) }
    if (value != null) last.value = value
    val shown = last.value
    AnimatedVisibility(value != null, enter = fadeIn(tween(OPEN_MS)) + expandVertically(tween(OPEN_MS)), exit = fadeOut(tween(SWAP_MS)) + shrinkVertically(tween(OPEN_MS))) {
        if (shown != null) content(shown)
    }
}

/** The same, sideways. */
@Composable
private fun <T : Any> RowScope.Swept(value: T?, content: @Composable (T) -> Unit) {
    val last = remember { Kept(value) }
    if (value != null) last.value = value
    val shown = last.value
    AnimatedVisibility(value != null, enter = fadeIn(tween(OPEN_MS)) + expandHorizontally(tween(OPEN_MS)), exit = fadeOut(tween(SWAP_MS)) + shrinkHorizontally(tween(OPEN_MS))) {
        if (shown != null) content(shown)
    }
}

/** A cell as its technology names it: CI; RNC / C-Id; eNB / cell; gNB / cell. */
internal fun cellText(cell: FileCell): String = when {
    cell.cell < 0 -> "—"
    cell.tech == CellTech.GSM || cell.node < 0 -> cell.cell.toString()
    else -> "${cell.node} / ${cell.cell}"
}

internal fun codeTitle(tech: CellTech): String = when (tech) {
    CellTech.GSM -> "BSIC"
    CellTech.UMTS -> "PSC"
    else -> "PCI"
}

/** Delay before scrolling to a highlighted cell, so the card has settled. */
private const val MARKED_SETTLE_MS = 260L

/** Margin kept from the card's edges when scrolling to a cell. */
private val MARKED_MARGIN = 120.dp

/** A part of the card opening or closing, and one text giving way to another, ms. */
private const val OPEN_MS = 220
private const val SWAP_MS = 140

/** Lines of a mast's names in the card's title, and in the list of those near. */
private const val TITLE_LINES = 4
private const val NEAR_LINES = 2

/** Letters of a name given by the person. */
private const val NAME_MOST = 60

/** Masts offered to be one with the card's. */
private const val NEAR_MOST = 5

/** Lines of a site's description in the card. */
private const val DESCRIPTION_LINES = 6
