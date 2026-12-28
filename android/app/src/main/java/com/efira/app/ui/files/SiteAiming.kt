package com.efira.app.ui.files

import android.graphics.PointF
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.efira.app.R
import com.efira.app.core.CellDetails
import com.efira.app.core.CellFileParser
import com.efira.app.core.CellKey
import com.efira.app.core.CollectedCell
import com.efira.app.core.FileCell
import com.efira.app.core.FileSite
import com.efira.app.core.NodeKey
import com.efira.app.map.MapEngine
import com.efira.app.modem.AntennaDirection
import com.efira.app.modem.CollectedOnSite
import com.efira.app.modem.Geo
import com.efira.app.modem.LatLon
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.GlassBox
import com.efira.app.ui.components.pressable
import com.efira.app.ui.modem.FrameSpring
import com.efira.app.ui.modem.follow
import com.efira.app.ui.modem.over
import com.efira.app.ui.settings.BtnKind
import com.efira.app.ui.settings.BtnSize
import com.efira.app.ui.settings.SetButton
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

/** Whether the person may say where the antenna of a collected cell looks: not where a file has it. */
internal val CollectedOnSite.aimable: Boolean get() = (was?.azimuth ?: -1) < 0

/**
 * The mast [mast], called [name] if it has a name, while the person says where its antennas look: its sectors, each with a
 * direction and the cells that are its own. Nothing is kept before [changes] are.
 */
@Stable
internal class AimingSite(val mast: FileSite, val name: String?, collected: List<CollectedOnSite>, details: Map<CellKey, CellDetails>) {
    /** [estimate]: where the phone thinks it looks, degrees; −1 for nowhere. */
    class Cell(val key: CellKey, val number: Long, val code: Int, val estimate: Int)

    /** The cells of a node on one [channel], by their numbers. */
    class Carrier(val channel: Int, val label: String, val cells: List<Cell>) {
        /** One of each sector, as far as the numbers tell: enough of them, and none left out. */
        val whole: Boolean get() = channel >= 0 && cells.size >= LEAST_ROW && cells.last().number - cells.first().number == cells.size - 1L
    }

    class Node(val key: NodeKey, val carriers: List<Carrier>)

    /** [added]: by the person just now; [round]: its antenna looks everywhere, so that it is a circle instead of a ray. */
    @Stable
    class Sector(azimuth: Float, cells: Set<CellKey>, val added: Boolean, round: Boolean = false) {
        var round by mutableStateOf(round)

        var cells by mutableStateOf(cells)
            internal set

        /** Taken away, and still on its way off the screen. */
        var removed by mutableStateOf(false)
            internal set

        // Not brought into 0–360, so that a turn over the north goes the short way.
        private var target by mutableFloatStateOf(azimuth)
        private val spring = FrameSpring(TURN_STIFFNESS, 1f).also { it.value = azimuth }

        /** Where a finger holds the ray, up to half a [FINGER_STEP] off [target]; NaN while none does. */
        private var held by mutableFloatStateOf(Float.NaN)

        /** Where the ray is drawn, degrees from the north. */
        var shown by mutableFloatStateOf(azimuth)
            private set

        val degrees: Int get() = Math.floorMod(target.roundToInt(), 360)

        /** What its cells are given: [degrees], or [FileCell.ALL_ROUND]. */
        val azimuth: Int get() = if (round) FileCell.ALL_ROUND else degrees

        /** Runs the ray to where it is turned, for as long as it is on the map. */
        suspend fun run() = follow(spring, { if (held.isNaN()) target else held }) { shown = it }

        /** To the [FINGER_STEP] nearest to [azimuth]. */
        fun turnTo(azimuth: Float) {
            round = false
            target += shortest(target, stepped(azimuth))
        }

        /** One degree more or less, from a whole one. */
        fun step(by: Int) {
            target = (target.roundToInt() + by).toFloat()
        }

        /** A finger is on it, until [release]. */
        fun grab() {
            held = shown
        }

        /** Moved by the finger: the ray at once, the direction by [FINGER_STEP]. */
        fun drag(by: Float) {
            held += by
            // Less than half a step leaves a direction set to the degree.
            if (abs(held - target) > FINGER_STEP / 2) target = stepped(held)
            spring.value = held
            spring.speed = 0f
            shown = held
        }

        fun release() {
            held = Float.NaN
        }
    }

    /** The collected nodes on the mast, those of them too that it says nothing new of. */
    val collectedNodes: Set<NodeKey> = collected.mapTo(LinkedHashSet()) { it.cell.nodeKey }

    /** As the site's card has them. */
    val nodes: List<Node> = collected.filter { it.aimable }.groupBy { it.cell.nodeKey }.toSortedMap(compareBy<NodeKey>({ it.tech }, { it.node }, { it.part }, { it.network }, { it.gnbBits })).map { (node, on) ->
        val channels = on.groupBy { it.cell.channel }
        val bands = channels.keys.map { CellFileParser.bandOf(node.tech, it) }
        Node(
            node,
            channels.map { (channel, cells) ->
                val band = CellFileParser.bandOf(node.tech, channel)
                val label = if (band == null) channel.takeIf { it >= 0 }?.toString() ?: "—" else if (bands.count { it == band } > 1) "$band · $channel" else band
                Carrier(channel, label, cells.sortedBy { it.cell.cell }.map { Cell(it.cell.key, it.cell.cell, it.cell.code, details[it.cell.key]?.azimuth ?: -1) })
            }.sortedBy { it.cells.first().number },
        )
    }
    private val cells: List<Cell> = nodes.flatMap { node -> node.carriers.flatMap { it.cells } }

    /**
     * Cells likely to look one way, a set for each sector. Networks number the cells of a carrier in a row, one a sector,
     * and in the same order on every carrier of the mast, LTE or NR: beside known azimuths of four networks, right for 94
     * to 99 pairs of 100. Of two cells of a carrier there may be a third not met yet, and then it is no better than chance;
     * nor does an equal PCI say anything of the antenna.
     */
    private val alike: List<Set<CellKey>> = nodes.flatMap { it.carriers }.filter { it.whole }.let { rows ->
        val most = rows.maxOfOrNull { it.cells.size } ?: 0
        List(most) { at -> rows.filter { it.cells.size == most }.mapTo(LinkedHashSet()) { it.cells[at].key } }
    }

    /** What the person had said before: degrees, or [FileCell.ALL_ROUND]. */
    private val before: Map<CellKey, Int> = collected.filter { it.aimable && it.cell.turned }.associate { it.cell.key to it.cell.azimuth }

    /** The sectors, and those removed that are still to be seen going. */
    var drawn by mutableStateOf(before.entries.groupBy({ it.value }, { it.key }).toSortedMap().map { (azimuth, of) -> (azimuth == FileCell.ALL_ROUND).let { Sector(if (it) 0f else azimuth.toFloat(), of.toSet(), added = false, round = it) } })
        private set
    val sectors: List<Sector> get() = drawn.filter { !it.removed }

    /** The one that is turned, and that a tapped cell goes to; null while there is none. */
    var picked by mutableStateOf<Sector?>(null)
        private set

    /** Cells the person has taken out of a sector: not offered for it again. */
    private var refused by mutableStateOf(emptySet<CellKey>())

    init {
        if (drawn.isEmpty()) add(added = false) else picked = drawn.first()
    }

    fun bearing(to: LatLon): Float = Geo.bearing(LatLon(mast.lat, mast.lon), to).toFloat()

    fun sectorOf(cell: CellKey): Sector? = sectors.firstOrNull { cell in it.cells }

    fun pick(sector: Sector) {
        if (!sector.removed) picked = sector
    }

    /** One more, with the next cells likely to look one way, towards where they are thought to or where there is room. */
    fun add() = add(added = true)

    private fun add(added: Boolean) {
        val next = alike.firstOrNull { cells -> cells.none { sectorOf(it) != null } } ?: cells.singleOrNull()?.key?.takeIf { sectorOf(it) == null }?.let(::setOf).orEmpty()
        put(Sector(estimateOf(next) ?: room(sectors.filterNot { it.round }.map { it.degrees }), next, added))
    }

    private fun put(sector: Sector) {
        drawn = drawn + sector
        picked = sector
    }

    /** Takes away the picked one. */
    fun remove() {
        val gone = picked ?: return
        val at = sectors.indexOf(gone)
        gone.cells = emptySet()
        gone.removed = true
        picked = sectors.getOrNull(at) ?: sectors.lastOrNull()
    }

    /** [sector], removed, is off the screen. */
    fun gone(sector: Sector) {
        drawn = drawn - sector
    }

    /** Puts [cell] into the picked sector, out of any other, or takes it out of it. */
    fun toggle(cell: Cell) {
        val to = picked ?: Sector(cell.estimate.takeIf { it >= 0 }?.toFloat() ?: 0f, emptySet(), added = true).also(::put)
        val had = cell.key in to.cells
        sectorOf(cell.key)?.let { it.cells -= cell.key }
        if (!had) to.cells += cell.key
        refused = if (had) refused + cell.key else refused - cell.key
    }

    /** The sectors that cells without one likely belong to, by those they have already. */
    val likely: Map<CellKey, Sector>
        get() = buildMap {
            for (cells in alike) {
                val sector = cells.mapNotNull(::sectorOf).distinct().singleOrNull() ?: continue
                for (cell in cells) if (cell !in refused && sectorOf(cell) == null) put(cell, sector)
            }
        }

    fun addLikely() {
        for ((cell, sector) in likely) sector.cells += cell
    }

    /** What is not as it was: degrees or [FileCell.ALL_ROUND], −1 where a direction is taken back. */
    fun changes(): Map<CellKey, Int> = buildMap {
        for (cell in cells) {
            val now = sectorOf(cell.key)?.azimuth ?: -1
            if (now != (before[cell.key] ?: -1)) put(cell.key, now)
        }
    }

    private fun estimateOf(cells: Set<CellKey>): Float? {
        val known = this.cells.filter { it.key in cells && it.estimate >= 0 }.map { Math.toRadians(it.estimate.toDouble()) }
        if (known.isEmpty()) return null
        return AntennaDirection.usual(Math.floorMod(Math.toDegrees(atan2(known.sumOf(::sin), known.sumOf(::cos))).roundToInt(), 360)).toFloat()
    }

    internal companion object {
        /** From [from] to [to], degrees, the short way around. */
        fun shortest(from: Float, to: Float): Float = ((to - from) % 360 + 540) % 360 - 180

        /** Where one more sector is likely, beside those towards [taken]: a third of the circle on, then the middle of the widest gap. */
        fun room(taken: List<Int>): Float {
            val sorted = taken.sorted()
            if (sorted.isEmpty()) return 0f
            val (from, gap) = sorted.mapIndexed { at, azimuth -> azimuth to (sorted.getOrNull(at + 1) ?: (sorted[0] + 360)) - azimuth }.maxBy { it.second }
            return AntennaDirection.usual((from + if (sorted.size == 1) 120 else gap / 2) % 360).toFloat()
        }

        private fun stepped(azimuth: Float): Float = (azimuth / FINGER_STEP).roundToInt() * FINGER_STEP

        /** Degrees a finger turns by: nearly all antennas are set to a multiple of it, and a finger is no finer. */
        private const val FINGER_STEP = 5f

        /** Cells of a carrier with numbers in a row, for them to be taken for one a sector. */
        private const val LEAST_ROW = 3
        private const val TURN_STIFFNESS = 260f
    }
}

/**
 * A ray over the map from the mast for each sector of [aiming], with a handle at its end to turn it by, which also picks
 * it, or a circle around the mast; [origin] is where this layer stands in the map's view, [length] how long the picked one is.
 */
@Composable
internal fun AzimuthRays(engine: MapEngine, aiming: AimingSite, origin: () -> Offset, length: Dp, modifier: Modifier = Modifier) {
    val mast = aiming.mast
    // The camera of the last frame, by which the mast and the rays are placed.
    val camera = remember(aiming) { mutableStateOf(engine.cameraSnapshot()) }
    DisposableEffect(engine, aiming) {
        var last = engine.cameraPosition()
        val frame = {
            val now = engine.cameraPosition()
            if (now != last || camera.value == null) camera.value = engine.cameraSnapshot()
            last = now
        }
        engine.addFrameListener(frame)
        onDispose { engine.removeFrameListener(frame) }
    }
    val color = Color(0xFF000000.toInt() or lookOf(mast.network).rgb)
    val foot = { camera.value?.toScreen(mast.lat, mast.lon)?.minus(origin()) }
    // By a place on the map that way, so that it is right on a turned or tilted map too.
    val way = { azimuth: Float ->
        camera.value?.let { at ->
            val from = at.toScreen(mast.lat, mast.lon)
            val to = Geo.towards(mast.lat, mast.lon, azimuth.toDouble(), AIM_M).let { at.toScreen(it.lat, it.lon) }
            val apart = hypot(to.x - from.x, to.y - from.y)
            if (apart > 0f) (to - from) / apart else null
        } ?: Offset(0f, -1f)
    }
    Box(modifier.fillMaxSize()) {
        for (sector in aiming.drawn) key(sector) {
            Ray(engine, aiming, sector, color, foot, way, length, Modifier.zIndex(if (sector === aiming.picked) 1f else 0f))
        }
        Canvas(Modifier.fillMaxSize().zIndex(2f)) {
            val at = foot() ?: return@Canvas
            drawCircle(Color.White, 6.dp.toPx(), at)
            drawCircle(color, 4.5.dp.toPx(), at)
        }
    }
}

@Composable
private fun Ray(engine: MapEngine, aiming: AimingSite, sector: AimingSite.Sector, color: Color, foot: () -> Offset?, way: (Float) -> Offset, length: Dp, modifier: Modifier) {
    LaunchedEffect(sector) { sector.run() }
    val lit by animateFloatAsState(if (sector === aiming.picked) 1f else 0f, tween(TURN_MS), label = "ray lit")
    val grown = remember { Animatable(if (sector.added) 0f else 1f) }
    LaunchedEffect(sector.removed) { grown.animateTo(if (sector.removed) 0f else 1f, tween(GROW_MS)) }
    // The wedge opens into the circle, and the ray goes meanwhile.
    val open = animateFloatAsState(if (sector.round) 1f else 0f, tween(GROW_MS), label = "ray round")
    val hasRay by remember { derivedStateOf { open.value < 1f } }
    fun between(unlit: Float, lit: Float, at: Float) = unlit + (lit - unlit) * at
    fun Density.reach() = length.toPx() * between(UNLIT_LENGTH, 1f, lit) * grown.value
    Box(modifier.fillMaxSize()) {
        Canvas(Modifier.fillMaxSize()) {
            val from = foot() ?: return@Canvas
            val far = reach()
            val round = open.value
            val half = between(HALF_WEDGE, 180f, round)
            val steps = (WEDGE_STEPS * half / HALF_WEDGE).roundToInt()
            val corners = (-steps..steps).map { from + way(sector.shown + half * it / steps) * (far * between(0.86f, ROUND_LENGTH, round)) }
            fun Path.arc() = corners.forEachIndexed { at, corner -> if (at == 0) moveTo(corner.x, corner.y) else lineTo(corner.x, corner.y) }
            val wedge = Path().apply {
                arc()
                if (round < 1f) lineTo(from.x, from.y)
                close()
            }
            drawPath(wedge, color.copy(alpha = between(0.14f, 0.26f, lit) * grown.value))
            val edge = color.copy(alpha = between(0.5f, 0.85f, lit) * grown.value)
            val width = between(1f, 1.5f, lit).dp.toPx()
            if (round == 0f || round == 1f) drawPath(wedge, edge, style = Stroke(width)) else {
                drawPath(Path().apply { arc() }, edge, style = Stroke(width))
                for (side in listOf(corners.first(), corners.last())) drawLine(edge.copy(alpha = edge.alpha * (1 - round)), from, side, width)
            }
            if (round < 1f) {
                val end = from + way(sector.shown) * far
                drawLine(Color.White.copy(alpha = between(0.7f, 1f, lit) * grown.value * (1 - round)), from, end, between(3.5f, 5f, lit).dp.toPx(), StrokeCap.Round)
                drawLine(color.copy(alpha = 1 - round), from, end, between(1.5f, 2.5f, lit).dp.toPx(), StrokeCap.Round)
            }
        }
        // Larger than it looks, for the finger.
        val at = remember { arrayOfNulls<LayoutCoordinates>(1) }
        if (hasRay) Box(
            Modifier.offset {
                val end = foot()?.plus(way(sector.shown) * reach()) ?: return@offset IntOffset(-10_000, 0)
                IntOffset((end.x - TOUCH.toPx() / 2).roundToInt(), (end.y - TOUCH.toPx() / 2).roundToInt())
            }.size(TOUCH).onPlaced { at[0] = it }.pointerInput(engine, sector) {
                // In the map's view: the handle itself moves under the finger.
                fun azimuthAt(place: Offset): Float? {
                    val there = at[0]?.takeIf { it.isAttached }?.positionInRoot()?.plus(place) ?: return null
                    return engine.placeAt(PointF(there.x, there.y))?.let(aiming::bearing)
                }
                // From the first touch, without waiting for a slop: it would be lost, and the handle has no other gesture.
                awaitEachGesture {
                    val down = awaitFirstDown()
                    down.consume()
                    aiming.pick(sector)
                    sector.round = false
                    var last = azimuthAt(down.position)
                    sector.grab()
                    try {
                        drag(down.id) { change ->
                            change.consume()
                            val now = azimuthAt(change.position) ?: return@drag
                            last?.let { sector.drag(AimingSite.shortest(it, now)) }
                            last = now
                        }
                    } finally {
                        sector.release()
                    }
                }
            },
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier.graphicsLayer {
                    val scale = between(UNLIT_HANDLE, 1f, lit) * between(0.5f, 1f, grown.value)
                    scaleX = scale
                    scaleY = scale
                    alpha = grown.value * (1 - open.value)
                }.width(52.dp).height(28.dp).background(color, RoundedCornerShape(14.dp)).border(2.dp, Color.White, RoundedCornerShape(14.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Text("${sector.degrees}°", style = AppType.smSemibold.copy(fontFeatureSettings = "tnum"), color = over(color), maxLines = 1)
            }
        }
    }
}

/**
 * The sectors, the cells of the picked one among all of the mast's, and the ways out; the cells scroll where they are
 * higher than [cellsMost]. [onSave] is given [AimingSite.changes].
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SiteAimingBar(aiming: AimingSite, cellsMost: Dp, onSave: (Map<CellKey, Int>) -> Unit, onClose: () -> Unit, modifier: Modifier = Modifier) {
    val colors = appColors
    val picked = aiming.picked
    GlassBox(colors.glassPanel, RoundedCornerShape(16.dp), modifier, shadow = 8.dp, cached = true) {
        Column(Modifier.fillMaxWidth().padding(vertical = 14.dp)) {
            Row(Modifier.padding(horizontal = PAD).heightIn(min = BtnSize.ICON_SM.height), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(aiming.name ?: stringResource(R.string.file_aim_title), style = AppType.lg, color = colors.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                AnimatedVisibility(picked != null, enter = fadeIn(tween(TURN_MS)), exit = fadeOut(tween(TURN_MS))) {
                    val last = remember { arrayOf(picked) }
                    if (picked != null) last[0] = picked
                    last[0]?.let { Turning(it, aiming::remove) }
                }
            }
            Text(stringResource(R.string.file_aim_hint), style = AppType.sm, color = colors.mutedForeground, modifier = Modifier.padding(start = PAD, end = PAD, top = 2.dp))
            FlowRow(Modifier.padding(start = PAD, end = PAD, top = 12.dp).fillMaxWidth().animateContentSize(tween(TURN_MS)), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                for (sector in aiming.drawn) key(sector) { SectorChip(aiming, sector) }
                AddChip(aiming::add)
            }
            Box(Modifier.padding(start = PAD, end = PAD, top = 12.dp).fillMaxWidth().height(1.dp).background(colors.border))
            Cells(aiming, Modifier.heightIn(max = cellsMost).verticalScroll(rememberScrollState()).padding(start = PAD, end = PAD, top = 10.dp, bottom = 4.dp))
            val likely = aiming.likely.size
            AnimatedVisibility(likely > 0, enter = fadeIn(tween(TURN_MS)) + expandVertically(tween(TURN_MS)), exit = fadeOut(tween(TURN_MS)) + shrinkVertically(tween(TURN_MS))) {
                val count = remember { intArrayOf(likely) }
                if (likely > 0) count[0] = likely
                SetButton(stringResource(R.string.file_aim_likely, count[0]), aiming::addLikely, Modifier.padding(start = PAD, end = PAD, top = 8.dp), size = BtnSize.SM)
            }
            Row(Modifier.padding(start = PAD, end = PAD, top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SetButton(stringResource(R.string.file_cancel), onClose, Modifier.weight(1f))
                val changed by remember(aiming) { derivedStateOf { aiming.changes().isNotEmpty() } }
                SetButton(stringResource(R.string.file_aim_save), { onSave(aiming.changes()) }, Modifier.weight(1f), kind = BtnKind.PRIMARY, enabled = changed)
            }
        }
    }
}

/** The direction of [sector] by a degree, or all of them, and [onRemove] for the whole of it. */
@Composable
private fun Turning(sector: AimingSite.Sector, onRemove: () -> Unit) {
    val colors = appColors
    Row(verticalAlignment = Alignment.CenterVertically) {
        AnimatedVisibility(!sector.round, enter = fadeIn(tween(TURN_MS)) + expandHorizontally(tween(TURN_MS)), exit = fadeOut(tween(TURN_MS)) + shrinkHorizontally(tween(TURN_MS))) {
            Row(Modifier.padding(end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                SetButton(null, { sector.step(-1) }, size = BtnSize.ICON_SM, icon = R.drawable.ic_minus, description = stringResource(R.string.file_aim_less))
                Text(
                    "${sector.degrees}°", style = AppType.smSemibold.copy(fontFeatureSettings = "tnum"), color = colors.foreground, textAlign = TextAlign.Center, maxLines = 1,
                    modifier = Modifier.width(46.dp),
                )
                SetButton(null, { sector.step(1) }, size = BtnSize.ICON_SM, icon = R.drawable.ic_plus, description = stringResource(R.string.file_aim_more))
            }
        }
        SetButton(stringResource(R.string.file_aim_round), { sector.round = !sector.round }, size = BtnSize.SM, selected = sector.round)
        SetButton(null, onRemove, Modifier.padding(start = 6.dp), kind = BtnKind.DESTRUCTIVE_GHOST, size = BtnSize.ICON_SM, icon = R.drawable.ic_delete, description = stringResource(R.string.file_aim_remove))
    }
}

@Composable
private fun AddChip(onClick: () -> Unit) {
    val colors = appColors
    val shape = RoundedCornerShape(8.dp)
    Row(
        Modifier.pressable(onClick, shape = shape, pressedScale = 0.96f).height(CHIP_HEIGHT).border(1.dp, colors.border, shape).padding(start = 7.dp, end = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        AppIcon(R.drawable.ic_plus, tint = colors.foreground, size = 14.dp)
        Text(stringResource(R.string.file_aim_add), style = AppType.xsMedium, color = colors.foreground, maxLines = 1)
    }
}

/** A sector to pick: which way it looks, its direction and how many cells it has. */
@Composable
private fun SectorChip(aiming: AimingSite, sector: AimingSite.Sector) {
    val colors = appColors
    val seen = remember { MutableTransitionState(!sector.added) }
    seen.targetState = !sector.removed
    LaunchedEffect(sector.removed) {
        if (!sector.removed) return@LaunchedEffect
        delay(GROW_MS.toLong())
        aiming.gone(sector)
    }
    val picked = sector === aiming.picked
    val ink by animateColorAsState(if (picked) colors.primary else colors.foreground, tween(TURN_MS), label = "sector ink")
    val half by animateFloatAsState(if (sector.round) 180f else HALF_WEDGE, tween(GROW_MS), label = "sector half")
    AnimatedVisibility(seen, enter = fadeIn(tween(TURN_MS)) + expandHorizontally(tween(TURN_MS)), exit = fadeOut(tween(TURN_MS)) + shrinkHorizontally(tween(TURN_MS))) {
        Row(
            Modifier.padding(end = 6.dp).semantics { selected = picked }.chip(picked, { aiming.pick(sector) }, Role.Tab).padding(start = 6.dp, end = 9.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            // In a ring, by which its point is told from its edge: a petal of 60° looks the same turned by 120°.
            Canvas(Modifier.size(14.dp)) {
                drawCircle(ink.copy(alpha = 0.35f), size.minDimension / 2 - 0.5.dp.toPx(), style = Stroke(1.dp.toPx()))
                drawArc(ink, sector.shown - 90 - half, half * 2, useCenter = true)
            }
            Text(FileCell.directionText(sector.azimuth), style = AppType.xsSemibold.copy(fontFeatureSettings = "tnum"), color = ink, maxLines = 1)
            Text(sector.cells.size.toString(), style = AppType.xs.copy(fontFeatureSettings = "tnum"), color = colors.mutedForeground, maxLines = 1)
        }
    }
}

/** The mast's cells as its card has them, by node: a carrier a line, its cells under those of the others. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Cells(aiming: AimingSite, modifier: Modifier) {
    val colors = appColors
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val (labels, chips) = remember(aiming, density) {
        val carriers = aiming.nodes.flatMap { it.carriers }
        fun widest(texts: List<String>, style: TextStyle) = texts.maxOf { measurer.measure(it, style, maxLines = 1).size.width }
        with(density) {
            widest(carriers.map { it.label }, LABEL).toDp() to widest(carriers.flatMap { row -> row.cells.map { it.number.toString() } }, NUMBER).toDp() + widest(listOf("~000°"), DEGREES).toDp() + CHIP_GAP + CHIP_PAD * 2
        }
    }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        aiming.nodes.forEachIndexed { index, node ->
            Row(Modifier.padding(top = if (index > 0) 6.dp else 0.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(node.key.tech.title, style = AppType.xsSemibold, color = colors.foreground, maxLines = 1)
                Text(CollectedCell.nameOf(node.key), style = AppType.xs, color = colors.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            for (carrier in node.carriers) Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(Modifier.width(labels).height(CELL_HEIGHT), contentAlignment = Alignment.CenterStart) { Text(carrier.label, style = LABEL, color = colors.mutedForeground, maxLines = 1, softWrap = false) }
                FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (cell in carrier.cells) CellChip(cell, aiming.sectorOf(cell.key), aiming.picked, chips) { aiming.toggle(cell) }
                }
            }
        }
    }
}

/** A cell with its PCI under it and the direction of its [sector], or without one that which the phone has worked out, «~»; lit in the [picked] one. */
@Composable
private fun CellChip(cell: AimingSite.Cell, sector: AimingSite.Sector?, picked: AimingSite.Sector?, width: Dp, onClick: () -> Unit) {
    val colors = appColors
    val here = sector != null && sector === picked
    val ink by animateColorAsState(if (here) colors.primary else if (sector != null) colors.foreground else colors.mutedForeground, tween(TURN_MS), label = "aim chip ink")
    Column(
        Modifier.semantics { toggleableState = ToggleableState(here) }.width(width).chip(here, onClick, Role.Checkbox, CELL_HEIGHT),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(cell.number.toString(), style = NUMBER, color = ink, maxLines = 1)
            AnimatedContent(sector, transitionSpec = { fadeIn(tween(TURN_MS)) togetherWith fadeOut(tween(TURN_MS)) using SizeTransform(clip = false) { _, _ -> tween(TURN_MS) } }, label = "aim chip degrees") { of ->
                val text = if (of != null) FileCell.directionText(of.azimuth) else if (cell.estimate >= 0) "~${cell.estimate}°" else null
                if (text != null) Text(text, style = DEGREES, color = colors.mutedForeground, maxLines = 1, softWrap = false, modifier = Modifier.padding(start = CHIP_GAP))
            }
        }
        if (cell.code >= 0) Text("PCI ${cell.code}", style = CODE, color = colors.mutedForeground, maxLines = 1, softWrap = false)
    }
}

/** What a sector and a cell are tapped on, lit while [on]. */
@Composable
internal fun Modifier.chip(on: Boolean, onClick: () -> Unit, role: Role, height: Dp = CHIP_HEIGHT): Modifier {
    val colors = appColors
    val fill by animateColorAsState(if (on) colors.primary.copy(alpha = 0.16f) else colors.muted.copy(alpha = if (colors.isDark) 0.6f else 0.8f), tween(TURN_MS), label = "aim chip")
    val edge by animateColorAsState(colors.primary.copy(alpha = if (on) 0.6f else 0f), tween(TURN_MS), label = "aim chip edge")
    val shape = RoundedCornerShape(8.dp)
    return pressable(onClick, shape = shape, role = role, pressedScale = 0.96f).height(height).background(fill, shape).border(1.dp, edge, shape)
}

private const val TURN_MS = 180

/** A ray growing out of the mast, or going back into it, ms. */
private const val GROW_MS = 240

private val PAD = 16.dp
private val CHIP_HEIGHT = 30.dp

/** Of a cell's: two lines. */
private val CELL_HEIGHT = 38.dp
private val CHIP_PAD = 8.dp
private val CHIP_GAP = 5.dp
private val LABEL = AppType.xsMedium.copy(fontFeatureSettings = "tnum")
private val NUMBER = AppType.xsMedium.copy(fontFeatureSettings = "tnum")
private val CODE = AppType.px10.copy(fontFeatureSettings = "tnum", lineHeight = 12.sp)
private val DEGREES = AppType.xs.copy(fontFeatureSettings = "tnum")

/** The handle's touch area. */
private val TOUCH = 64.dp

/** The rays that are not picked, beside the one that is: how long, and how large their handles are. */
private const val UNLIT_LENGTH = 0.8f
private const val UNLIT_HANDLE = 0.82f

/** The place that tells which way an azimuth is on the screen, metres from the mast. */
private const val AIM_M = 200.0
private const val HALF_WEDGE = 30f
private const val WEDGE_STEPS = 10

/** A circle's radius beside a ray's length. */
private const val ROUND_LENGTH = 0.6f
