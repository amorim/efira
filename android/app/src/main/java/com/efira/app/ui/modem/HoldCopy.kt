package com.efira.app.ui.modem

import android.widget.Toast
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.efira.app.R
import com.efira.app.ui.components.pressTint
import com.efira.app.ui.settings.CoveredIds
import com.efira.app.ui.settings.HiddenIds

/**
 * What a long press on a value copies: [text] under [name], null for the value as written and its own label. [secret]
 * keeps the text out of Android's clipboard preview.
 */
@Immutable
internal data class HoldCopy(val name: String? = null, val text: String? = null, val secret: Boolean = false)

/** The value as written, under its own label. */
internal val AsShown = HoldCopy()

/** [Facts]' values that copy as written. */
internal val CopyFirst: List<HoldCopy?> = listOf(AsShown)
internal val CopySecond: List<HoldCopy?> = listOf(null, AsShown)
internal val CopyThird: List<HoldCopy?> = listOf(null, null, AsShown)
internal val CopyBoth: List<HoldCopy?> = listOf(AsShown, AsShown)

/**
 * [text] as it goes to the clipboard: without the marks around an identity and the zero-width spaces where a long
 * address may wrap. Null when there is nothing to copy: no value, or a dash in place of a hidden one.
 */
internal fun clipText(text: String?): String? =
    text?.filterNot { it == CoveredIds.START || it == CoveredIds.END || it == '\u200B' }?.trim()?.takeIf { it.isNotEmpty() && it != HiddenIds.DASH }

/**
 * Copies [value] on a long press, as [copy] says; null adds nothing. Consumes nothing before the long press, so taps,
 * double taps and drags of other modifiers on the element work as without it. Goes inside (after) a tap detector, which
 * then sees the rest of the press consumed and takes its release for no tap.
 */
@Composable
internal fun Modifier.copiesOnHold(copy: HoldCopy?, label: String, value: String?): Modifier {
    if (copy == null) return this
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val press = remember { MutableInteractionSource() }
    val raw = copy.text ?: value
    val text = remember(raw) { clipText(raw) }
    val name = copy.name ?: label
    val secret = copy.secret || raw != null && CoveredIds.START in raw
    val take: () -> Boolean = {
        val done = text != null && copied(context, name, text, secret)
        if (done) {
            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
            Toast.makeText(context, context.getString(R.string.modem_copied_name, name), Toast.LENGTH_SHORT).show()
        }
        done
    }
    // The values change every second: the running gesture reads the latest instead of starting anew.
    val latest by rememberUpdatedState(take)
    val action = stringResource(R.string.modem_copy)
    return indication(press, pressTint(HoldMark))
        .semantics(mergeDescendants = true) { if (text != null) onLongClick(action) { take() } }
        .pointerInput(Unit) { holds(press) { latest() } }
}

/**
 * Calls [onHold] once a lone finger has rested within touch slop for the long-press time; when it returns true, the rest
 * of the press is consumed. A press within the double-tap time after a tap is left to the double tap, however long.
 */
private suspend fun PointerInputScope.holds(press: MutableInteractionSource, onHold: () -> Boolean) {
    var tappedAt: Long? = null
    awaitEachGesture {
        val down = awaitFirstDown()
        val second = tappedAt?.let { down.uptimeMillis - it < viewConfiguration.doubleTapTimeoutMillis } == true
        tappedAt = null
        val ended = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
            var resting = true
            while (resting) {
                val change = awaitPointerEvent().changes.singleOrNull()
                if (change?.changedToUp() == true) tappedAt = change.uptimeMillis
                resting = change != null && change.id == down.id && change.pressed && !change.isConsumed &&
                    (change.position - down.position).getDistance() <= viewConfiguration.touchSlop
            }
            true
        }
        if (second || ended == true || !onHold()) return@awaitEachGesture
        val held = PressInteraction.Press(down.position)
        press.tryEmit(held)
        try {
            do {
                val event = awaitPointerEvent()
                event.changes.forEach { it.consume() }
            } while (event.changes.any { it.pressed })
        } finally {
            press.tryEmit(PressInteraction.Release(held))
        }
    }
}

/** The held value's tint, a little wider than the value: [Facts]' cells stand 8 dp apart. */
private val HoldMark: DrawScope.(Color) -> Unit = { ink ->
    val side = 4.dp.toPx()
    val end = 2.dp.toPx()
    drawRoundRect(ink, Offset(-side, -end), Size(size.width + side * 2, size.height + end * 2), CornerRadius(8.dp.toPx()))
}
