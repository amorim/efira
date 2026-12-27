package com.efira.app.ui.files

import android.graphics.PointF
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.efira.app.R
import com.efira.app.core.CellDetails
import com.efira.app.core.CellFileParser
import com.efira.app.core.CellKey
import com.efira.app.core.CellTech
import com.efira.app.core.FileSite
import com.efira.app.core.NodeKey
import com.efira.app.map.MapEngine
import com.efira.app.modem.CollectedOnSite
import com.efira.app.modem.Geo
import com.efira.app.modem.LatLon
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
import kotlin.math.hypot
import kotlin.math.roundToInt

/** Whether the person may say where the antenna of a collected cell looks: not where a file has it. */
internal val CollectedOnSite.aimable: Boolean get() = (was?.azimuth ?: -1) < 0

/**
 * The mast [mast], called [name], while the person says where its antennas look: the direction, and which of its [cells] it
 * is of.
 */
@Stable
internal class AimingSite(val mast: FileSite, val name: String, collected: List<CollectedOnSite>, details: Map<CellKey, CellDetails>) {
    class Cell(val key: CellKey, val node: NodeKey, val label: String, val code: Int, val estimate: Int)

    val cells: List<Cell> = collected.filter { it.aimable }.sortedWith(compareBy({ it.cell.tech }, { it.cell.node }, { it.cell.cell })).let { all ->
        val several = all.groupBy { it.cell.tech }.filterValues { of -> of.distinctBy { it.cell.node }.size > 1 }.keys
        all.map { on ->
            val cell = on.cell
            val number = if (cell.tech in several) "${cell.node}/${cell.cell}" else cell.cell.toString()
            Cell(cell.key, cell.nodeKey, "${CellFileParser.bandOf(cell.tech, cell.channel) ?: cell.tech.title} · $number", cell.code, details[cell.key]?.azimuth ?: -1)
        }
    }

    /** What the person has said, degrees. */
    val set = mutableStateMapOf<CellKey, Int>().apply { for (on in collected) if (on.aimable && on.cell.turned) put(on.cell.key, on.cell.azimuth) }

    var picked by mutableStateOf(emptySet<CellKey>())
        private set

    /** Something has been set since it was opened. */
    var changed by mutableStateOf(false)
        private set

    // Not brought into 0–360, so that a turn over the north goes the short way.
    private var target by mutableFloatStateOf(0f)
    private val spring = FrameSpring(TURN_STIFFNESS, 1f)

    /** Where the ray is drawn, degrees from the north. */
    var shown by mutableFloatStateOf(0f)
        private set

    val degrees: Int get() = Math.floorMod(target.roundToInt(), 360)

    init {
        pickSector(cells.firstOrNull { it.key !in set } ?: cells.first())
        spring.value = target
        shown = target
    }

    /** Runs the ray after [turnTo], for as long as it is on the map. */
    suspend fun run() = follow(spring, { target }) { shown = it }

    fun turnTo(azimuth: Float) {
        target += shortest(target, azimuth)
    }

    /** Turns to a place on the map. */
    fun turnTo(lat: Double, lon: Double) = turnTo(bearing(LatLon(lat, lon)))

    fun bearing(to: LatLon): Float = Geo.bearing(LatLon(mast.lat, mast.lon), to).toFloat()

    /** One degree more or less, from a whole one. */
    fun step(by: Int) {
        target = (target.roundToInt() + by).toFloat()
    }

    /** Moved by the finger: at once. */
    fun drag(by: Float) {
        target += by
        spring.value = target
        spring.speed = 0f
        shown = target
    }

    fun toggle(cell: Cell) {
        // The first one picked brings the direction it has.
        if (picked.isEmpty()) known(cell)?.let(::turnTo)
        picked = if (cell.key in picked) picked - cell.key else picked + cell.key
    }

    /** Picks [cell] and those with its PCI, which are likely the same antenna's. */
    private fun pickSector(cell: Cell) {
        picked = cells.filter { it.key.tech == cell.key.tech && (it.key in set) == (cell.key in set) && (it == cell || it.code >= 0 && it.code == cell.code) }.mapTo(LinkedHashSet()) { it.key }
        known(cell)?.let(::turnTo)
    }

    private fun known(cell: Cell): Float? = (set[cell.key] ?: cell.estimate.takeIf { it >= 0 })?.toFloat()

    /** Keeps the direction for the picked cells and goes on to the next sector; false if there is none left without one. */
    fun keep(): Boolean {
        for (key in picked) set[key] = degrees
        changed = true
        return next()
    }

    /** The picked cells have no direction from the person any more. */
    fun clear() {
        for (key in picked) set.remove(key)
        changed = true
        cells.firstOrNull { it.key in picked }?.let(::known)?.let(::turnTo)
    }

    private fun next(): Boolean {
        pickSector(cells.firstOrNull { it.key !in set } ?: return false)
        return true
    }

    internal companion object {
        /** From [from] to [to], degrees, the short way around. */
        fun shortest(from: Float, to: Float): Float = ((to - from) % 360 + 540) % 360 - 180

        private const val TURN_STIFFNESS = 260f
    }
}

/**
 * The ray over the map from the mast to where [aiming] points, with a handle at its end to turn it by; [origin] is where
 * this layer stands in the map's view, [length] how long the ray is, px.
 */
@Composable
internal fun AzimuthRay(engine: MapEngine, aiming: AimingSite, origin: () -> Offset, length: Dp, modifier: Modifier = Modifier) {
    val mast = aiming.mast
    // The camera of the last frame, by which the mast and the ray are placed.
    var camera by remember(aiming) { mutableStateOf(engine.cameraSnapshot()) }
    DisposableEffect(engine, aiming) {
        var last = engine.cameraPosition()
        val frame = {
            val now = engine.cameraPosition()
            if (now != last || camera == null) camera = engine.cameraSnapshot()
            last = now
        }
        engine.addFrameListener(frame)
        onDispose { engine.removeFrameListener(frame) }
    }
    LaunchedEffect(aiming) { aiming.run() }
    val far = with(LocalDensity.current) { length.toPx() }
    fun foot(): Offset? = camera?.toScreen(mast.lat, mast.lon)?.minus(origin())

    // By a place on the map that way, so that it is right on a turned or tilted map too.
    fun way(azimuth: Float): Offset {
        val from = camera?.toScreen(mast.lat, mast.lon) ?: return Offset(0f, -1f)
        val to = Geo.towards(mast.lat, mast.lon, azimuth.toDouble(), AIM_M).let { camera!!.toScreen(it.lat, it.lon) }
        val apart = hypot(to.x - from.x, to.y - from.y)
        return if (apart > 0f) (to - from) / apart else Offset(0f, -1f)
    }
    val color = Color(0xFF000000.toInt() or lookOf(mast.network).rgb)
    Box(modifier.fillMaxSize()) {
        Canvas(Modifier.fillMaxSize()) {
            val from = foot() ?: return@Canvas
            val wedge = Path().apply {
                moveTo(from.x, from.y)
                for (step in -WEDGE_STEPS..WEDGE_STEPS) (from + way(aiming.shown + HALF_WEDGE * step / WEDGE_STEPS) * (far * 0.86f)).let { lineTo(it.x, it.y) }
                close()
            }
            drawPath(wedge, color.copy(alpha = 0.16f))
            drawPath(wedge, color.copy(alpha = 0.5f), style = Stroke(1.dp.toPx()))
            val end = from + way(aiming.shown) * far
            drawLine(Color.White, from, end, 5.dp.toPx(), StrokeCap.Round)
            drawLine(color, from, end, 2.5.dp.toPx(), StrokeCap.Round)
            drawCircle(Color.White, 5.dp.toPx(), from)
            drawCircle(color, 3.5.dp.toPx(), from)
        }
        // Larger than it looks, for the finger.
        val at = remember { arrayOfNulls<LayoutCoordinates>(1) }
        Box(
            Modifier.offset {
                val end = foot()?.plus(way(aiming.shown) * far) ?: return@offset IntOffset(-10_000, 0)
                IntOffset((end.x - TOUCH.toPx() / 2).roundToInt(), (end.y - TOUCH.toPx() / 2).roundToInt())
            }.size(TOUCH).onPlaced { at[0] = it }.pointerInput(engine, aiming) {
                // In the map's view: the handle itself moves under the finger.
                fun azimuthAt(place: Offset): Float? {
                    val there = at[0]?.takeIf { it.isAttached }?.positionInRoot()?.plus(place) ?: return null
                    return engine.placeAt(PointF(there.x, there.y))?.let(aiming::bearing)
                }
                // From the first touch, without waiting for a slop: it would be lost, and the handle has no other gesture.
                awaitEachGesture {
                    val down = awaitFirstDown()
                    down.consume()
                    var last = azimuthAt(down.position)
                    drag(down.id) { change ->
                        change.consume()
                        val now = azimuthAt(change.position) ?: return@drag
                        last?.let { aiming.drag(AimingSite.shortest(it, now)) }
                        last = now
                    }
                }
            },
            contentAlignment = Alignment.Center,
        ) {
            Box(Modifier.width(52.dp).height(28.dp).background(color, RoundedCornerShape(14.dp)).border(2.dp, Color.White, RoundedCornerShape(14.dp)), contentAlignment = Alignment.Center) {
                Text("${aiming.degrees}°", style = AppType.smSemibold.copy(fontFeatureSettings = "tnum"), color = over(color), maxLines = 1)
            }
        }
    }
}

/** What the ray is for, the cells it is of, and the ways out. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SiteAimingBar(aiming: AimingSite, onSet: (Set<CellKey>, Int) -> Unit, onClose: () -> Unit, modifier: Modifier = Modifier) {
    val colors = appColors
    GlassBox(colors.glassPanel, RoundedCornerShape(16.dp), modifier, shadow = 8.dp, cached = true) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.weight(1f)) {
                    Text(aiming.name, style = AppType.lg, color = colors.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(stringResource(R.string.file_aim_hint), style = AppType.sm, color = colors.mutedForeground)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    SetButton(null, { aiming.step(-1) }, size = BtnSize.ICON_SM, icon = R.drawable.ic_minus, description = stringResource(R.string.file_aim_less))
                    Text(
                        "${aiming.degrees}°", style = AppType.smSemibold.copy(fontFeatureSettings = "tnum"), color = colors.foreground, textAlign = TextAlign.Center, maxLines = 1,
                        modifier = Modifier.width(46.dp),
                    )
                    SetButton(null, { aiming.step(1) }, size = BtnSize.ICON_SM, icon = R.drawable.ic_plus, description = stringResource(R.string.file_aim_more))
                }
            }
            FlowRow(
                Modifier.fillMaxWidth().heightIn(max = CHIPS_MOST).verticalScroll(rememberScrollState()).animateContentSize(tween(TURN_MS)),
                horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                for (cell in aiming.cells) CellChip(cell, aiming.set[cell.key], cell.key in aiming.picked) { aiming.toggle(cell) }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                AnimatedContent(aiming.changed, Modifier.weight(1f), transitionSpec = { fadeIn(tween(TURN_MS)) togetherWith fadeOut(tween(TURN_MS)) }, label = "aim close") { changed ->
                    SetButton(stringResource(if (changed) R.string.file_aim_done else R.string.file_cancel), onClose, Modifier.fillMaxWidth())
                }
                AnimatedVisibility(
                    aiming.picked.any { it in aiming.set },
                    enter = fadeIn(tween(TURN_MS)) + expandHorizontally(tween(TURN_MS)), exit = fadeOut(tween(TURN_MS)) + shrinkHorizontally(tween(TURN_MS)),
                ) {
                    SetButton(
                        stringResource(R.string.file_aim_clear),
                        {
                            val cleared = aiming.picked.filterTo(HashSet()) { it in aiming.set }
                            aiming.clear()
                            onSet(cleared, -1)
                        },
                        Modifier.padding(start = 8.dp), kind = BtnKind.DESTRUCTIVE_GHOST,
                    )
                }
                SetButton(
                    stringResource(R.string.file_aim_set),
                    {
                        val degrees = aiming.degrees
                        val cells = aiming.picked
                        val more = aiming.keep()
                        onSet(cells, degrees)
                        if (!more) onClose()
                    },
                    Modifier.padding(start = 8.dp).weight(1f), kind = BtnKind.PRIMARY, enabled = aiming.picked.isNotEmpty(),
                )
            }
        }
    }
}

/** A cell to say it of: «B3 · 1», with the azimuth it has, one the phone has worked out with «~». */
@Composable
private fun CellChip(cell: AimingSite.Cell, set: Int?, picked: Boolean, onClick: () -> Unit) {
    val colors = appColors
    val fill by animateColorAsState(if (picked) colors.primary.copy(alpha = 0.14f) else colors.muted.copy(alpha = if (colors.isDark) 0.6f else 0.8f), tween(TURN_MS), label = "aim chip")
    val edge by animateColorAsState(colors.primary.copy(alpha = if (picked) 0.6f else 0f), tween(TURN_MS), label = "aim chip edge")
    val ink by animateColorAsState(if (picked) colors.primary else colors.foreground, tween(TURN_MS), label = "aim chip ink")
    val shape = RoundedCornerShape(8.dp)
    Row(
        Modifier.semantics { toggleableState = ToggleableState(picked) }.pressable(onClick, shape = shape, role = Role.Checkbox, pressedScale = 0.96f)
            .height(30.dp).background(fill, shape).border(1.dp, edge, shape).padding(horizontal = 9.dp).animateContentSize(tween(TURN_MS)),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Text(cell.label, style = AppType.xsMedium.copy(fontFeatureSettings = "tnum"), color = ink, maxLines = 1)
        val azimuth = if (set != null) "$set°" else if (cell.estimate >= 0) "~${cell.estimate}°" else null
        if (azimuth != null) Text(azimuth, style = AppType.xs.copy(fontFeatureSettings = "tnum"), color = colors.mutedForeground, maxLines = 1)
    }
}

private const val TURN_MS = 180

/** The handle's touch area. */
private val TOUCH = 64.dp

/** Three and a half lines of chips: there are more below. */
private val CHIPS_MOST = 122.dp

/** The place that tells which way an azimuth is on the screen, metres from the mast. */
private const val AIM_M = 200.0
private const val HALF_WEDGE = 30f
private const val WEDGE_STEPS = 10
