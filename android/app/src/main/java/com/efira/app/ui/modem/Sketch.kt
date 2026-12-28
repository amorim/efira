package com.efira.app.ui.modem

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import com.efira.app.ui.theme.AppColors
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors

/**
 * A schematic of what a customization changes: words, bars and cards in place of a page's values, and text only where
 * the choice is about how it is written. [draw] works from the canvas's size alone, so one sketch serves a tile and a
 * page and can grow from one into the other. Animated states are read in the draw phase, so a step only redraws.
 * [fade]: the content goes on below the bottom edge.
 */
@Composable
internal fun Sketch(modifier: Modifier = Modifier, fade: Boolean = false, draw: Pen.() -> Unit) {
    val colors = appColors
    val measurer = rememberTextMeasurer(SKETCH_TEXTS)
    Canvas(modifier.clipToBounds()) {
        val pen = Pen(this, colors, measurer)
        pen.draw()
        if (fade) pen.fadeOut()
    }
}

/** Text layouts kept by a sketch: every text it has, in the old and the new format. */
private const val SKETCH_TEXTS = 96

/** Space between a sketch's edge and its cards, and between two cards, dp. */
internal const val SKETCH_EDGE = 6f
internal const val SKETCH_GAP = 5f

/** The size sketches' icons are rendered at, dp. */
private const val ICON_BASE = 10f

/** Height of a word placeholder, dp. */
internal const val SKETCH_WORD = 3.5f

internal enum class Hang { START, CENTER, END }

/**
 * Draws a [Sketch]. Everything is in dp, the text sizes too: the font scale does not push a sketch apart. Words, bars and
 * texts are placed by the middle of their line.
 */
internal class Pen(private val scope: DrawScope, val colors: AppColors, private val measurer: TextMeasurer) {
    private val unit = scope.density
    val width = scope.size.width / unit
    val height = scope.size.height / unit

    /**
     * 0 on a small tile, 1 over a page, between them on the way. By the height, which both have fixed: a tile on a wide window
     * is as wide as a page on a narrow phone.
     */
    val grown: Float get() = between(height, 92f, 130f)

    /** Opacity of what is drawn now ([faded]). */
    private var dim = 1f

    val ink: Color get() = colors.foreground

    /** The page's ink at [part] of its strength. */
    fun ink(part: Float): Color = ink.copy(alpha = part)

    private fun Color.now(): Color = if (dim >= 1f) this else copy(alpha = alpha * dim)

    /** Draws [block] at [part] of its opacity; nothing at 0. */
    inline fun faded(part: Float, block: () -> Unit) {
        if (part <= 0f) return
        val before = dim
        dim = before * part.coerceAtMost(1f)
        block()
        dim = before
    }

    fun box(x: Float, y: Float, width: Float, height: Float, radius: Float, color: Color) {
        if (width <= 0f || height <= 0f) return
        val round = minOf(radius, width / 2, height / 2) * unit
        scope.drawRoundRect(color.now(), Offset(x * unit, y * unit), Size(width * unit, height * unit), CornerRadius(round))
    }

    fun card(y: Float, height: Float, x: Float = SKETCH_EDGE, width: Float = this.width - 2 * SKETCH_EDGE) = box(x, y, width, height, CARD_RADIUS, ink(0.045f))

    /** A text placeholder. */
    fun word(x: Float, middle: Float, width: Float, color: Color = ink(0.22f), height: Float = SKETCH_WORD) =
        box(x, middle - height / 2, width, height, height / 2, color)

    /** A bar filled to [part] with [color]. */
    fun bar(x: Float, middle: Float, width: Float, height: Float, part: Float, color: Color) {
        box(x, middle - height / 2, width, height, BAR_RADIUS, ink(0.07f))
        box(x, middle - height / 2, width * part.coerceIn(0f, 1f), height, BAR_RADIUS, color.copy(alpha = color.alpha * 0.8f))
    }

    /** A hairline from [from] to [to]. */
    fun rule(y: Float, from: Float, to: Float, strength: Float = 0.08f) {
        scope.drawRect(ink(strength).now(), Offset(from * unit, y * unit), Size((to - from) * unit, scope.run { 0.7.dp.toPx() }))
    }

    private fun laid(text: String, size: Float, weight: Int, mono: Boolean): TextLayoutResult {
        val base = if (mono) AppType.monoXs else AppType.xs
        val style = base.copy(fontSize = scope.run { size.dp.toSp() }, lineHeight = scope.run { (size * 1.3f).dp.toSp() }, fontWeight = FontWeight(weight), fontFeatureSettings = "tnum")
        return measurer.measure(text, style, softWrap = false, maxLines = 1)
    }

    fun widthOf(text: String, size: Float, weight: Int = 500, mono: Boolean = false): Float = laid(text, size, weight, mono).size.width / unit

    /** [text] hung by its [hang] at [x]. */
    fun text(text: String, x: Float, middle: Float, size: Float, color: Color, weight: Int = 500, hang: Hang = Hang.CENTER, mono: Boolean = false) {
        val laid = laid(text, size, weight, mono)
        val left = when (hang) {
            Hang.START -> x * unit
            Hang.CENTER -> x * unit - laid.size.width / 2f
            Hang.END -> x * unit - laid.size.width
        }
        scope.drawText(laid, color.now(), Offset(left, middle * unit - laid.size.height / 2f))
    }

    /** [icon] as a square of [size] centred on [x]; rendered once, at [ICON_BASE], as the size moves with the sketch. */
    fun icon(icon: IconPaths, x: Float, middle: Float, size: Float, color: Color) {
        if (dim <= 0f) return
        icon.draw(scope, Offset(x * unit, middle * unit), Size(ICON_BASE * unit, ICON_BASE * unit), color.now(), size / ICON_BASE)
    }

    /** Draws [block] only within a card's rounded shape. */
    fun within(x: Float, y: Float, width: Float, height: Float, block: () -> Unit) {
        if (width <= 0f || height <= 0f) return
        val shape = Path().apply { addRoundRect(RoundRect(Rect(Offset(x * unit, y * unit), Size(width * unit, height * unit)), CornerRadius(CARD_RADIUS * unit))) }
        scope.clipPath(shape) { block() }
    }

    /** A chart line through [points] (dp), and the area under it down to [floor] at [fill] of its strength. */
    fun line(points: List<Offset>, color: Color, thickness: Float, fill: Float = 0f, floor: Float = 0f) {
        if (points.size < 2) return
        val path = Path().apply {
            points.forEachIndexed { index, at -> if (index == 0) moveTo(at.x * unit, at.y * unit) else lineTo(at.x * unit, at.y * unit) }
        }
        if (fill > 0f) {
            val area = Path().apply {
                addPath(path)
                lineTo(points.last().x * unit, floor * unit)
                lineTo(points.first().x * unit, floor * unit)
                close()
            }
            val top = points.minOf { it.y } * unit
            scope.drawPath(area, Brush.verticalGradient(listOf(color.copy(alpha = 0.34f * fill).now(), color.copy(alpha = 0.03f * fill).now()), top, floor * unit))
        }
        scope.drawPath(path, color.now(), style = Stroke(thickness * unit, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }

    /** Fades the bottom into the page. */
    fun fadeOut() {
        val tall = minOf(FADE, height / 4) * unit
        val from = scope.size.height - tall
        scope.drawRect(
            Brush.verticalGradient(listOf(colors.background.copy(alpha = 0f), colors.background), startY = from, endY = scope.size.height),
            Offset(0f, from), Size(scope.size.width, tall),
        )
    }

    private companion object {
        const val CARD_RADIUS = 6f
        const val BAR_RADIUS = 2f
        const val FADE = 28f
    }
}

/** How far [value] has gone from [from] to [to], 0 to 1. */
internal fun between(value: Float, from: Float, to: Float): Float = ((value - from) / (to - from)).coerceIn(0f, 1f)

/**
 * A choice on its way from the last one to the new: [each] draws both while [part] runs from 0 to 1, [mix] gives a
 * measure in between. Interrupted, it goes on from the nearer of the two.
 */
@Stable
internal class Morph<T>(first: T) {
    private class Leg<T>(val from: T, val to: T, start: Float) {
        val along = Animatable(start)
    }

    private var leg by mutableStateOf(Leg(first, first, 1f))

    val from: T get() = leg.from
    val to: T get() = leg.to
    val part: Float get() = leg.along.value

    suspend fun go(next: T) {
        val now = leg
        if (next == now.to) {
            now.along.animateTo(1f, tween(MORPH_MS, easing = FastOutSlowInEasing))
            return
        }
        val fresh = Leg(if (now.along.value < 0.5f) now.from else now.to, next, 0f)
        leg = fresh
        fresh.along.animateTo(1f, tween(MORPH_MS, easing = FastOutSlowInEasing))
    }

    inline fun each(draw: (value: T, part: Float) -> Unit) {
        val part = part
        if (part < 1f) draw(from, 1f - part)
        draw(to, part)
    }

    inline fun mix(of: (T) -> Float): Float = if (part >= 1f) of(to) else lerp(of(from), of(to), part)
}

@Composable
internal fun <T> rememberMorph(target: T): Morph<T> {
    val morph = remember { Morph(target) }
    LaunchedEffect(target) { morph.go(target) }
    return morph
}

/** A switch as its preview draws it: 0 off, 1 on, eased between. */
@Composable
internal fun rememberGlide(on: Boolean): State<Float> = animateFloatAsState(if (on) 1f else 0f, tween(MORPH_MS, easing = FastOutSlowInEasing), label = "sketch")

/**
 * A preview's change, ms. Within a segmented control's slide: its pick is stored right after, and rebuilding a page under
 * the sheet then blocks the main thread.
 */
internal const val MORPH_MS = 200
