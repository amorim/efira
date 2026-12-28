package com.efira.app.ui.modem

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.efira.app.R
import com.efira.app.modem.ModemMonitor
import com.efira.app.modem.sec.EngLine
import com.efira.app.modem.sec.EngScreen
import com.efira.app.ui.components.GlassModalSheet
import com.efira.app.ui.components.AppButton
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.AppTextField
import com.efira.app.ui.components.pressable
import com.efira.app.ui.settings.Spinner
import com.efira.app.ui.statistics.Hairline
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Shannon's modem service menu (root), with the parts and screens of the vendor's engineering menu (*#*#4412#*#*),
 * reached through the root helper (modemd/eng). On Android 17 the vendor menu itself gets nothing: SELinux keeps it
 * from the vendor RIL HAL. The screen is re-requested every second while the sheet is open.
 */
@Composable
internal fun EngineeringSheet(visible: Boolean, onDismiss: () -> Unit, modem: ModemMonitor) {
    val colors = appColors
    val scope = rememberCoroutineScope()
    var part by remember { mutableStateOf<Int?>(null) }
    var screen by remember { mutableStateOf<EngScreen?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var input by remember { mutableStateOf("") }
    // Over the diagnostic port a line is picked by its key: lines without one are only shown.
    val keysOnly = remember(visible) { modem.engKeysOnly() }
    // Direction of the next transition: forward after a selection or input, back after the back arrow.
    var forward by remember { mutableStateOf(true) }
    fun step(back: Boolean = false, block: suspend () -> EngScreen) {
        if (busy) return
        forward = !back
        busy = true
        error = null
        scope.launch {
            try {
                screen = block()
            } catch (failure: Exception) {
                error = failure.message ?: failure.javaClass.simpleName
            }
            busy = false
        }
    }
    fun leave() {
        forward = false
        modem.engClose()
        part = null
        screen = null
        input = ""
    }
    LaunchedEffect(visible) { if (!visible && part != null) leave() }
    // The modem redraws some screens itself (Monitoring): fetch the newest once a second.
    LaunchedEffect(visible, part) {
        if (!visible || part == null) return@LaunchedEffect
        while (true) {
            delay(REFRESH_MS)
            if (!busy) runCatching { modem.engScreen() }.getOrNull()?.takeIf { it.lines.isNotEmpty() }?.let { screen = it }
        }
    }

    GlassModalSheet(visible, { leave(); onDismiss() }, cornerRadius = 14.dp) {
        Row(Modifier.fillMaxWidth().padding(start = 6.dp, end = 16.dp, bottom = 6.dp).height(40.dp), verticalAlignment = Alignment.CenterVertically) {
            if (part != null) {
                // Back from a part's first screen (the SIM prompt) leaves the part.
                Box(Modifier.size(36.dp).pressable({ if (screen?.asksSim != false) leave() else step(back = true) { modem.engBack() } }, shape = CircleShape, pressedScale = 0.9f), contentAlignment = Alignment.Center) {
                    AppIcon(R.drawable.ic_arrow_left, tint = colors.foreground, size = 18.dp, description = stringResource(R.string.modem_forcing_back))
                }
            } else {
                Spacer(Modifier.width(10.dp))
            }
            Text(
                screen?.title?.takeIf { part != null && it.isNotBlank() } ?: stringResource(R.string.eng_title),
                style = AppType.base.copy(fontWeight = FontWeight(500)), color = colors.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
            )
            if (busy) Spinner(colors.mutedForeground)
        }
        Hairline(colors.border)
        error?.let { Problem(stringResource(R.string.modem_forcing_failed, it)) }
        // Screens transition like Android's and the height follows. A modem redraw (Monitoring, every second) is the
        // same screen, so no transition.
        androidx.compose.animation.AnimatedContent(
            EngView(part, screen),
            Modifier.weight(1f, fill = false),
            transitionSpec = { com.efira.app.ui.components.screenChange(forward) },
            contentKey = { it.part to it.screen?.title },
            label = "eng-screen",
        ) { view ->
            val shown = view.screen
            if (view.part == null || shown == null) {
                Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                    val open = remember(visible) { modem.engParts() }
                    for ((number, title, note) in PARTS.filter { it.first in open }) {
                        Column(
                            Modifier.fillMaxWidth().pressable({ part = number; step { modem.engOpen(number) } }, shape = RectangleShape, pressedScale = 1f)
                                .padding(horizontal = 16.dp, vertical = 10.dp),
                        ) {
                            Text(title, style = AppType.smMedium, color = colors.foreground)
                            Text(stringResource(note), style = AppType.xs, color = colors.mutedForeground)
                        }
                    }
                    Text(stringResource(R.string.eng_note), style = AppType.xs, color = colors.amber, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 12.dp))
                }
            } else {
                Column(Modifier.fillMaxWidth()) {
                    LazyColumn(Modifier.weight(1f, fill = false)) {
                        // The first line is the title, shown in the header.
                        items(shown.lines.drop(1), key = { it.number }) { line -> MenuLine(line, enabled = !busy, keysOnly) { step { modem.engSelect(line.number) } } }
                        item { Spacer(Modifier.height(8.dp)) }
                    }
                    Hairline(colors.border.copy(alpha = colors.border.alpha * 0.6f))
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        AppTextField(
                            input, { input = it.take(32) }, stringResource(R.string.eng_input), Modifier.weight(1f),
                            textStyle = AppType.monoSm, keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, autoCorrectEnabled = false),
                        )
                        AppButton(stringResource(R.string.eng_send), {
                            val text = input.trim()
                            if (text.isNotEmpty()) step { modem.engText(text).also { input = "" } }
                        }, height = 40.dp, enabled = !busy && input.isNotBlank())
                    }
                }
            }
        }
    }
}

/** Sheet state: the part list, or a part's screen. */
private data class EngView(val part: Int?, val screen: EngScreen?)

/** A menu line: a key or a checkbox makes it selectable ([keysOnly]: only a key); a rule of "=" is drawn faint. */
@Composable
private fun MenuLine(line: EngLine, enabled: Boolean, keysOnly: Boolean, onPick: () -> Unit) {
    val colors = appColors
    val rule = line.text.isNotEmpty() && line.text.all { it == '=' || it == '-' || it == ' ' }
    val pickable = line.checked != null && !rule && (!keysOnly || line.keyed)
    Text(
        line.text.trimEnd(),
        style = AppType.monoSm,
        color = when {
            rule -> colors.border
            line.checked == true -> colors.primary
            pickable -> colors.foreground
            else -> colors.mutedForeground
        },
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.fillMaxWidth()
            .then(if (pickable && enabled) Modifier.pressable(onPick, shape = RectangleShape, pressedScale = 1f) else Modifier)
            .padding(horizontal = 16.dp, vertical = if (pickable) 9.dp else 4.dp),
    )
}

/** The menu's parts as the vendor menu lists them: number, name, contents. */
private val PARTS = listOf(
    Triple(0, "Menu", R.string.eng_part_menu),
    Triple(1, "Network Setting", R.string.eng_part_network),
    Triple(2, "Monitoring", R.string.eng_part_monitoring),
)

private const val REFRESH_MS = 1_000L
