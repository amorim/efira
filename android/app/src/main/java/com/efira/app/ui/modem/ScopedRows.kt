package com.efira.app.ui.modem

import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.efira.app.R
import com.efira.app.core.SimScoped
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.pressable
import com.efira.app.ui.settings.AppSwitch
import com.efira.app.ui.settings.Segment
import com.efira.app.ui.settings.Segmented
import com.efira.app.ui.statistics.Hairline
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors

/** A SIM-scoped setting read and written in one scope: all SIMs ([scope] null) or one SIM. */
@Immutable
internal class InScope<T>(
    val scope: Int?,
    /** The effective value: the SIM's own, else the one for all. */
    val value: T,
    /** The choice for all SIMs. */
    val all: T,
    /** In a SIM's scope: the SIM has its own value. */
    val own: Boolean,
    /** In the all-SIMs scope: slots with their own value, which a change for all doesn't reach. */
    val ownElsewhere: List<Int>,
    private val write: (T) -> Unit,
    private val clear: () -> Unit,
) {
    fun set(value: T) = write(value)

    /** Drops the SIM's own value, so it follows the choice for all SIMs again. */
    fun toAll() = clear()
}

/** Settings marked and reset as one, for a title over several of them. */
internal fun together(states: List<InScope<*>>): InScope<Unit> = InScope(
    scope = states.first().scope,
    value = Unit,
    all = Unit,
    own = states.any { it.own },
    ownElsewhere = states.flatMap { it.ownElsewhere }.distinct().sorted(),
    write = {},
    clear = { for (state in states) if (state.own) state.toAll() },
)

@Composable
internal fun <T> SimScoped<T>.inScope(scope: Int?): InScope<T> {
    val setting = this
    val all by all.state.collectAsStateWithLifecycle()
    val first by own(0).state.collectAsStateWithLifecycle()
    val second by own(1).state.collectAsStateWithLifecycle()
    val owns = listOf(first, second)
    val mine = scope?.let { owns.getOrNull(it) }
    return InScope(
        scope = scope,
        value = mine ?: all,
        all = all,
        own = mine != null,
        ownElsewhere = if (scope == null) owns.indices.filter { owns[it] != null } else emptyList(),
        write = { setting.set(scope, it) },
        clear = { if (scope != null) setting.clear(scope) },
    )
}

/** A setting's title; under it whose value this is where a SIM has its own, with an undo beside it. */
@Composable
internal fun ScopedTitle(title: String, state: InScope<*>, modifier: Modifier = Modifier, style: TextStyle = AppType.smMedium) {
    val colors = appColors
    val scope = state.scope
    val note = when {
        scope != null && state.own -> stringResource(R.string.customize_own, scope + 1)
        state.ownElsewhere.isNotEmpty() -> stringResource(R.string.customize_own_elsewhere, state.ownElsewhere.joinToString(", ") { (it + 1).toString() })
        else -> null
    }
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = style, color = colors.foreground)
            AnimatedVisibility(note != null, enter = expandVertically(tween(NOTE_MS)) + fadeIn(tween(NOTE_MS)), exit = shrinkVertically(tween(NOTE_MS)) + fadeOut(tween(NOTE_MS))) {
                // Keeps its words while it folds away.
                var last by remember { mutableStateOf(note) }
                if (note != null) last = note
                Text(last.orEmpty(), style = AppType.xs, color = if (scope != null) colors.primary else colors.mutedForeground)
            }
        }
        AnimatedVisibility(state.own, enter = fadeIn(tween(NOTE_MS)), exit = fadeOut(tween(NOTE_MS))) {
            Box(Modifier.size(32.dp).pressable(state::toAll, shape = CircleShape, pressedScale = 0.9f), contentAlignment = Alignment.Center) {
                AppIcon(R.drawable.ic_undo, tint = colors.mutedForeground, size = 16.dp, description = stringResource(R.string.customize_to_all))
            }
        }
    }
}

/** A title's note and its undo coming and going, ms. */
private const val NOTE_MS = 200

@Composable
internal fun ScopedStackedRow(title: String, state: InScope<*>, control: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        ScopedTitle(title, state)
        control()
    }
}

/**
 * A choice among a few short names: on the title's line where both fit, else under it. [onPick] comes at the press, the
 * setting after the control's slide ([Segmented]). Not [enabled], it is dimmed.
 */
@Composable
internal fun <T> ChoiceRow(
    @StringRes title: Int, state: InScope<*>, options: List<Segment<T>>, value: T, onChange: (T) -> Unit, @StringRes hint: Int? = null,
    enabled: Boolean = true, onPick: (T) -> Unit = {},
) {
    val label = stringResource(title)
    val names = options.map { it.label }
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val (name, control) = remember(label, names, density) {
        fun width(text: String, style: TextStyle) = with(density) { measurer.measure(text, style, softWrap = false, maxLines = 1).size.width.toDp() }
        width(label, AppType.smMedium) to names.fold(0.dp) { sum, each -> sum + maxOf(width(each, SEGMENT_NAME) + SEGMENT_AIR, SEGMENT_LEAST) }
    }
    val lit = animateFloatAsState(if (enabled) 1f else 0.5f, tween(NOTE_MS), label = "choice-enabled")
    val dimmed = Modifier.graphicsLayer { alpha = lit.value }
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        // A SIM's own choice has an undo beside its title.
        val beside = name + (if (state.scope != null) 36.dp else 0.dp) + 12.dp + control <= maxWidth
        Column {
            if (beside) {
                Row(Modifier.heightIn(min = 36.dp), verticalAlignment = Alignment.CenterVertically) {
                    ScopedTitle(label, state, Modifier.weight(1f).padding(end = 12.dp).then(dimmed))
                    Segmented(options, value, onChange, Modifier.width(control), enabled, onPick)
                }
            } else {
                ScopedTitle(label, state, Modifier.padding(top = 4.dp, bottom = 8.dp).then(dimmed))
                Segmented(options, value, onChange, Modifier.padding(bottom = 4.dp), enabled, onPick)
            }
            if (hint != null) RowNote(stringResource(hint), Modifier.padding(top = 2.dp, bottom = 2.dp).then(dimmed))
        }
    }
}

/** A segment's name as the control writes it, the room beside it, and the narrowest segment. */
private val SEGMENT_NAME = AppType.smMedium.copy(fontSize = 13.sp)
private val SEGMENT_AIR = 27.dp
private val SEGMENT_LEAST = 48.dp

/** [onOn] runs when the switch is turned on. */
@Composable
internal fun SwitchRow(@StringRes title: Int, state: InScope<Boolean>, @StringRes hint: Int? = null, onOn: () -> Unit = {}) {
    val toggle = { val on = !state.value; state.set(on); if (on) onOn() }
    Row(
        Modifier.fillMaxWidth().pressable(toggle, shape = RectangleShape, pressedScale = 1f).heightIn(min = 52.dp).padding(horizontal = 16.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            ScopedTitle(stringResource(title), state)
            if (hint != null) RowNote(stringResource(hint))
        }
        AppSwitch(state.value, onToggle = toggle)
    }
}

/** Quiet text under a row's title or control. */
@Composable
internal fun RowNote(text: String, modifier: Modifier = Modifier) = Text(text, style = AppType.xs, color = appColors.mutedForeground, modifier = modifier)

/** The line between two rows of a section. */
@Composable
internal fun RowLine() = Hairline(appColors.border.let { it.copy(alpha = it.alpha * 0.6f) })
