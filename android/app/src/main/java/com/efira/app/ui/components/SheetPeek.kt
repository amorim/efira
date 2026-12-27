package com.efira.app.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.toRect
import androidx.compose.ui.geometry.translate
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.unit.roundToIntRect
import androidx.compose.ui.unit.toSize
import com.efira.app.ui.glass.GlassStyle
import kotlinx.coroutines.delay

/**
 * A sheet with a control that changes the screen under it ([GlassModalSheet]'s peek). While the control is [hold], only its
 * row ([staysInPeek]) is left, where it was, on a card of the sheet's glass; the rest ([leavesInPeek]), the blur and the
 * shade are gone until a moment after it is let go.
 */
@Stable
class SheetPeek {
    /** The screen under the sheet is to be seen. */
    var on: Boolean by mutableStateOf(false)
        internal set
    internal var held by mutableStateOf(false)
    internal var holds by mutableIntStateOf(0)
    internal val motion = Animatable(0f)

    /** How much of the sheet is gone: 0 none, 1 all but the row. */
    val part: Float get() = motion.value

    /** The row that stays, in the sheet's pixels. */
    internal var row by mutableStateOf(Rect.Zero)
    internal var sheet: LayoutCoordinates? = null

    /** The control is held, or let go. A tap is both at once. */
    fun hold(down: Boolean) {
        held = down
        if (down) {
            holds++
            on = true
        }
    }

    /** Where the glass of a sheet of this [size] is now, [side] px off the row's ends when it is around the row alone. */
    internal fun glass(size: Size, side: Float): Rect = peekGlass(size, row, side, part)
}

/** Between a sheet of [size] ([part] 0) and the card around its [row] ([part] 1), which stays within the sheet. */
internal fun peekGlass(size: Size, row: Rect, side: Float, part: Float): Rect {
    val whole = size.toRect()
    if (part <= 0f || row.isEmpty) return whole
    val card = Rect(row.left + side, row.top, row.right - side, row.bottom).intersect(whole)
    return if (card.isEmpty) whole else androidx.compose.ui.geometry.lerp(whole, card, part)
}

/** The row that stays while the sheet is away. */
fun Modifier.staysInPeek(peek: SheetPeek): Modifier = onGloballyPositioned { at ->
    peek.sheet?.takeIf { it.isAttached }?.let { peek.row = it.localBoundingBoxOf(at) }
}

/** What goes with the sheet: faded out before the shrinking glass reaches it. */
fun Modifier.leavesInPeek(peek: SheetPeek): Modifier = graphicsLayer { alpha = (1f - peek.part * LEAVES_FASTER).coerceAtLeast(0f) }

/** Runs [peek] of a sheet that is [visible]. */
@Composable
internal fun PeekMotion(peek: SheetPeek, visible: Boolean) {
    // A sheet closed from its row fades out as the row alone, and is whole again when opened.
    LaunchedEffect(visible) { if (visible && !peek.held) peek.on = false }
    LaunchedEffect(visible, peek.held, peek.holds) {
        if (!visible || peek.held || !peek.on) return@LaunchedEffect
        delay(PEEK_STAYS_MS)
        peek.on = false
    }
    LaunchedEffect(peek.on) { peek.motion.animateTo(if (peek.on) 1f else 0f, tween(PEEK_MS, easing = FastOutSlowInEasing)) }
}

/**
 * [GlassBox] of a sheet that [peek]s. The glass is laid out on its own, as large as it is drawn: the covers over identities in
 * screenshots go by its bounds. Outside it nothing of the sheet takes a touch; a tap there closes the sheet, as one beside it.
 */
@Composable
internal fun PeekBox(peek: SheetPeek, style: GlassStyle, corner: Dp, onDismiss: () -> Unit, modifier: Modifier, content: @Composable BoxScope.() -> Unit) {
    val dismiss by rememberUpdatedState(onDismiss)
    val corners = remember(peek, corner) {
        val top = PeekCorner(peek, corner)
        val bottom = PeekCorner(peek, 0.dp)
        RoundedCornerShape(top, top, bottom, bottom)
    }
    DisposableEffect(peek) {
        onDispose {
            peek.held = false
            peek.on = false
        }
    }
    Box(
        modifier.onPlaced { peek.sheet = it }.pointerInput(peek) {
            detectTapGestures { at -> if (peek.on && !peek.glass(size.toSize(), PEEK_SIDE.toPx()).contains(at)) dismiss() }
        },
    ) {
        GlassBox(
            style, corners,
            Modifier.matchParentSize().layout { measurable, constraints ->
                val glass = peek.glass(Size(constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat()), PEEK_SIDE.toPx()).roundToIntRect()
                val placeable = measurable.measure(Constraints.fixed(glass.width, glass.height))
                layout(constraints.maxWidth, constraints.maxHeight) { placeable.place(glass.topLeft) }
            },
            shadow = SHEET_SHADOW,
        ) {}
        Box(
            Modifier.graphicsLayer {
                clip = true
                shape = PartShape(peek.glass(size, PEEK_SIDE.toPx()), corners)
            },
            content = content,
        )
    }
}

/** A corner on its way from the sheet's ([whole]) to the card's. */
private class PeekCorner(private val peek: SheetPeek, private val whole: Dp) : CornerSize {
    override fun toPx(shapeSize: Size, density: Density): Float = with(density) { lerp(whole, PEEK_CORNER, peek.part).toPx() }
}

/** [corners] around only a [part] of the element. */
private class PartShape(private val part: Rect, private val corners: CornerBasedShape) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline =
        when (val outline = corners.createOutline(part.size, layoutDirection, density)) {
            is Outline.Rounded -> Outline.Rounded(outline.roundRect.translate(part.topLeft))
            else -> Outline.Rectangle(part)
        }
}

/** The sheet goes or comes back, ms; how long the row stays after it is let go, ms. */
private const val PEEK_MS = 220
private const val PEEK_STAYS_MS = 800L

/** How much earlier than the glass the rest of the content is gone. */
private const val LEAVES_FASTER = 1.8f

/** The card around the row: its corners, and how far it is from the sheet's sides. */
private val PEEK_CORNER = 18.dp
private val PEEK_SIDE = 6.dp
