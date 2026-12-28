package com.efira.app.ui.modem

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.efira.app.R
import com.efira.app.core.Settings
import com.efira.app.core.Stored
import com.efira.app.modem.ModemMonitor
import com.efira.app.modem.mtk.LogFilter
import com.efira.app.modem.mtk.MediatekSource
import com.efira.app.modem.mtk.MediatekSource.LogState
import com.efira.app.modem.mtk.MtkLogger
import com.efira.app.modem.shizuku.ShizukuAccess
import com.efira.app.ui.components.AppButton
import com.efira.app.ui.components.ButtonKind
import com.efira.app.ui.settings.AppSwitch
import com.efira.app.ui.settings.BtnKind
import com.efira.app.ui.settings.Card
import com.efira.app.ui.settings.RowHint
import com.efira.app.ui.settings.SetButton
import com.efira.app.ui.settings.SettingsRow
import com.efira.app.ui.settings.plain
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val ANIM_MS = 220

/** What reading the logger's files is doing, in words; null while it is off. */
@Composable
internal fun words(state: LogState): String? = when (state) {
    LogState.Off -> null
    LogState.NoShizuku -> stringResource(R.string.mtk_log_no_shizuku)
    LogState.Starting -> stringResource(R.string.mtk_log_starting)
    LogState.Preparing -> stringResource(R.string.mtk_log_preparing)
    LogState.Reading -> stringResource(R.string.mtk_log_reading)
    LogState.NoFile -> stringResource(if (MediatekSource.loggerScreen(LocalContext.current) == null) R.string.mtk_log_samsung_off else R.string.mtk_log_no_file)
    LogState.Airplane -> stringResource(R.string.mtk_log_airplane)
    LogState.Asks -> stringResource(R.string.mtk_log_asks)
    LogState.Closed -> stringResource(R.string.mtk_log_closed)
    is LogState.NoLogger -> stringResource(if (state.removed) R.string.mtk_log_app_removed else R.string.mtk_log_app_off)
    is LogState.Problem -> stringResource(R.string.mtk_log_problem, state.why)
}

/**
 * Turns the reading of the phone's logger ([wanted]) on or off; Shizuku asks for its permission when it is turned on, and
 * Forcing then connects to it too.
 */
@Composable
internal fun rememberLogTurn(modem: ModemMonitor, wanted: Stored<Boolean>): (Boolean) -> Unit {
    val scope = rememberCoroutineScope()
    return { on ->
        wanted.set(on)
        if (on) scope.launch {
            val before = ShizukuAccess.allowed()
            if (ShizukuAccess.ask() && !before) modem.shizuku.connect()
        }
    }
}

/** The switch in Settings: a MediaTek modem read without root out of the files the phone's own logger writes; under it, the logger's filter. */
@Composable
internal fun MediatekLogRow(modem: ModemMonitor, settings: Settings) {
    val on by settings.modemMtkLog.state.collectAsStateWithLifecycle()
    val state by modem.mediatekLogState.collectAsStateWithLifecycle()
    val filter by modem.mediatekFilter.collectAsStateWithLifecycle()
    val turn = rememberLogTurn(modem, settings.modemMtkLog)
    Column {
        SettingsRow(
            stringResource(R.string.mtk_log_title),
            plain(stringResource(if (modem.motoLogHere) R.string.moto_log_hint else R.string.mtk_log_hint)),
            onClick = { turn(!on) },
            switch = on,
            below = {
                Folding(on) { State(state, Modifier.padding(top = 4.dp)) }
            },
        )
        // Outside the row: a tap here is not the switch's.
        Help(modem, state.takeIf { on }, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 14.dp))
        val goesOn by modem.loggerGoesOn.collectAsStateWithLifecycle()
        Folding(goesOn) { LoggerGoesOn(modem, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 14.dp)) }
        val read = state == LogState.Reading || state == LogState.Starting
        Folding(on && read && (filter.choosable || filter.state == LogFilter.State.ONCE || said(filter) != null)) {
            AnimatedContent(
                filter, Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
                transitionSpec = { (fadeIn(tween(ANIM_MS)) togetherWith fadeOut(tween(ANIM_MS))).using(SizeTransform { _, _ -> tween(ANIM_MS) }) }, label = "mtk-filter",
            ) { now ->
                if (now.choosable) Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    FilterHead(now)
                    FilterSteps()
                } else if (now.state == LogFilter.State.ONCE) Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    FilterHead(now)
                    OrderButton(modem)
                } else {
                    Text(said(now).orEmpty(), style = AppType.xs, color = when (now.state) {
                        LogFilter.State.FULL -> appColors.emerald
                        LogFilter.State.SILENT -> appColors.amber
                        else -> appColors.mutedForeground
                    })
                }
            }
        }
    }
}

/** The same switch on the page of permissions, the log's state and the steps left under it. */
@Composable
internal fun MediatekLogAccess(modem: ModemMonitor, settings: Settings) {
    val on by settings.modemMtkLog.state.collectAsStateWithLifecycle()
    val state by modem.mediatekLogState.collectAsStateWithLifecycle()
    val turn = rememberLogTurn(modem, settings.modemMtkLog)
    Column {
        AccessLine(
            R.drawable.ic_wave_square, stringResource(R.string.mtk_log_title), stringResource(if (modem.motoLogHere) R.string.modem_access_moto_log else R.string.modem_access_mediatek_log),
            lit = on && state == LogState.Reading, onClick = { turn(!on) },
            // The modem is read under this page: the log starts with the next reading.
            below = { Folding(on) { State(if (state == LogState.Off) LogState.Starting else state, Modifier.padding(top = 4.dp)) } },
        ) { AppSwitch(on, onToggle = { turn(!on) }) }
        Help(modem, state.takeIf { on }, Modifier.padding(start = ACCESS_TEXT, end = ACCESS_EDGE, bottom = 12.dp))
    }
}

/** The same for a line of the checks. */
@Composable
internal fun mediatekLogNow(modem: ModemMonitor, settings: Settings): NoRootNow {
    val on by settings.modemMtkLog.state.collectAsStateWithLifecycle()
    val state by modem.mediatekLogState.collectAsStateWithLifecycle()
    val turn = rememberLogTurn(modem, settings.modemMtkLog)
    // The log starts with the modem's next reading.
    return NoRootNow(on, if (on) words(if (state == LogState.Off) LogState.Starting else state) else null, { turn(true) }) { Help(modem, state.takeIf { on }, it) }
}

/** Shizuku is gone, and the phone's logger may go on with a recording of this app's. */
@Composable
internal fun LoggerGoesOn(modem: ModemMonitor, modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        RowHint(plain(stringResource(R.string.mtk_log_goes_on)))
        AppButton(stringResource(R.string.mtk_log_stop), modem::stopLogger, kind = ButtonKind.OUTLINE, height = 36.dp)
    }
}

@Composable
private fun Folding(shown: Boolean, content: @Composable () -> Unit) {
    AnimatedVisibility(shown, enter = expandVertically(tween(ANIM_MS)) + fadeIn(tween(ANIM_MS)), exit = shrinkVertically(tween(ANIM_MS)) + fadeOut(tween(ANIM_MS))) { content() }
}

/** The filter in one line; null where there is nothing to say, or steps to show instead. */
@Composable
internal fun said(filter: LogFilter): String? = when (filter.state) {
    LogFilter.State.SELECTING -> stringResource(R.string.mtk_filter_selecting)
    LogFilter.State.SETTING -> stringResource(R.string.mtk_filter_setting)
    LogFilter.State.FULL -> stringResource(R.string.mtk_filter_full)
    LogFilter.State.SILENT -> stringResource(R.string.mtk_filter_silent)
    else -> null
}

@Composable
private fun FilterHead(filter: LogFilter) {
    Column {
        Text(stringResource(R.string.mtk_filter_title), style = AppType.sm.copy(fontWeight = FontWeight(500)), color = appColors.foreground)
        val why = when {
            filter.state == LogFilter.State.ONCE || filter.state == LogFilter.State.ASKING -> R.string.mtk_filter_why_once
            filter.classic -> R.string.mtk_filter_why_helio
            else -> R.string.mtk_filter_why
        }
        Text(stringResource(why), style = AppType.xs, color = appColors.mutedForeground)
        if (filter.other.isNotEmpty()) Text(stringResource(R.string.mtk_filter_other, filter.other), style = AppType.xs, color = appColors.amber, modifier = Modifier.padding(top = 4.dp))
    }
}

/** Has the logger make the recording a Helio's order takes; what it will ask is told before. */
@Composable
private fun OrderButton(modem: ModemMonitor) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(stringResource(R.string.mtk_filter_once_asks), style = AppType.xs, color = appColors.mutedForeground)
        SetButton(stringResource(R.string.mtk_filter_once), modem::orderMediatekReports, Modifier.fillMaxWidth(), kind = BtnKind.OUTLINE, icon = R.drawable.ic_download)
    }
}

/** What the person can do about a logger that records nothing; empty in every other state. */
@Composable
private fun Help(modem: ModemMonitor, state: LogState?, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    AnimatedContent(
        state.takeIf { it == LogState.NoFile || it is LogState.NoLogger }, Modifier.fillMaxWidth(),
        transitionSpec = { (fadeIn(tween(ANIM_MS)) togetherWith fadeOut(tween(ANIM_MS))).using(SizeTransform { _, _ -> tween(ANIM_MS) }) }, label = "mtk-log-help",
    ) { silent ->
        when {
            silent == null -> {}
            silent is LogState.NoLogger -> LoggerBack(modifier)
            MediatekSource.loggerScreen(context) == null -> SamsungSteps(modifier)
            else -> LoggerSteps(modem, modifier)
        }
    }
}

/** The logger's app was turned off or removed, as cleaning tools advise: the shell user can give it back. */
@Composable
private fun LoggerBack(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var why by remember { mutableStateOf("") }
    Column(modifier.fillMaxWidth()) {
        Text(stringResource(R.string.mtk_log_app_why), style = AppType.xs, color = appColors.mutedForeground)
        SetButton(
            stringResource(R.string.mtk_log_app_back),
            {
                if (!busy) scope.launch {
                    busy = true
                    val wrong = withContext(Dispatchers.IO) { runCatching { MtkLogger.bringBack(context) }.exceptionOrNull() }
                    if (wrong != null) why = wrong.message ?: wrong.toString()
                    failed = wrong != null
                    busy = false
                }
            },
            Modifier.fillMaxWidth().padding(top = 10.dp), kind = BtnKind.OUTLINE, icon = R.drawable.ic_refresh,
        )
        Folding(failed) { Text(stringResource(R.string.mtk_log_app_failed, why), style = AppType.xs, color = appColors.amber, modifier = Modifier.padding(top = 6.dp)) }
    }
}

/** A Samsung without the logger's app: its own menu starts the same log. */
@Composable
private fun SamsungSteps(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var failed by remember { mutableStateOf(false) }
    Column(modifier.fillMaxWidth()) {
        Text(stringResource(R.string.mtk_log_samsung, SAMSUNG_CODE), style = AppType.xs, color = appColors.mutedForeground)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            Text(stringResource(R.string.mtk_log_samsung_locked), style = AppType.xs, color = appColors.amber, modifier = Modifier.padding(top = 6.dp))
        }
        SetButton(
            // Codes run only as they are typed: the last sign is left to the user.
            stringResource(R.string.mtk_filter_dial), { failed = !context.opens(Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", SAMSUNG_CODE.dropLast(1), null))) },
            Modifier.fillMaxWidth().padding(top = 10.dp), kind = BtnKind.OUTLINE, icon = R.drawable.ic_phone,
        )
        Folding(failed) { Text(stringResource(R.string.mtk_filter_not_opened), style = AppType.xs, color = appColors.amber, modifier = Modifier.padding(top = 6.dp)) }
    }
}

/** For a logger that did not answer: an app put to sleep by the phone hears the next broadcast once it was opened. */
@Composable
private fun LoggerSteps(modem: ModemMonitor, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var failed by remember { mutableStateOf(false) }
    var returns by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { returns++ }
    val developer by produceState(true, returns) { value = withContext(Dispatchers.IO) { MtkLogger.developerOptions(context) } }
    val held by produceState(false, returns) { value = withContext(Dispatchers.IO) { MtkLogger.shellHeldBack(context) } }
    Column(modifier.fillMaxWidth()) {
        Folding(!developer) { Text(stringResource(R.string.mtk_log_no_developer), style = AppType.xs, color = appColors.amber, modifier = Modifier.padding(bottom = 6.dp)) }
        Folding(developer && held) { Text(stringResource(R.string.mtk_log_shell_held), style = AppType.xs, color = appColors.amber, modifier = Modifier.padding(bottom = 6.dp)) }
        Text(stringResource(R.string.mtk_log_no_file_open), style = AppType.xs, color = appColors.mutedForeground)
        SetButton(
            stringResource(R.string.mtk_filter_open),
            {
                failed = !context.opens(MediatekSource.loggerScreen(context))
                if (!failed) modem.askMediatekLogger()
            },
            Modifier.fillMaxWidth().padding(top = 10.dp), kind = BtnKind.OUTLINE, icon = R.drawable.ic_external,
        )
        Folding(failed) { Text(stringResource(R.string.mtk_filter_not_opened), style = AppType.xs, color = appColors.amber, modifier = Modifier.padding(top = 6.dp)) }
    }
}

private fun Context.opens(intent: Intent?): Boolean = intent != null && runCatching { startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess

/** How the app's filter is chosen: in the logger's own settings, or on the same page of the engineering menu. */
@Composable
private fun FilterSteps() {
    val context = LocalContext.current
    val current = remember(context) { MtkLogger.app(context)?.first == MtkLogger.CURRENT }
    val code = if (current) LOGGER_CODE else ENGINEERING_CODE
    var failed by remember { mutableStateOf(false) }
    fun open(intent: Intent?) {
        failed = !context.opens(intent)
    }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            for ((number, step) in listOf(R.string.mtk_filter_step_open, R.string.mtk_filter_step_page, R.string.mtk_filter_step_pick, R.string.mtk_filter_step_back).withIndex()) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("${number + 1}", style = AppType.xs, color = appColors.mutedForeground, modifier = Modifier.width(10.dp))
                    Text(stringResource(step), style = AppType.xs, color = appColors.foreground, modifier = Modifier.weight(1f))
                }
            }
        }
        if (current) Text(stringResource(R.string.mtk_filter_browse_hint), style = AppType.xs, color = appColors.mutedForeground)
        SetButton(
            stringResource(R.string.mtk_filter_open), { open(MediatekSource.loggerScreen(context)) },
            Modifier.fillMaxWidth(), kind = BtnKind.OUTLINE, icon = R.drawable.ic_external,
        )
        Text(stringResource(if (current) R.string.mtk_filter_logger_code else R.string.mtk_filter_menu, code), style = AppType.xs, color = appColors.mutedForeground)
        SetButton(
            // Codes run only as they are typed: the last star is left to the user.
            stringResource(R.string.mtk_filter_dial), { open(Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", code.dropLast(1), null))) },
            Modifier.fillMaxWidth(), kind = BtnKind.OUTLINE, icon = R.drawable.ic_phone,
        )
        Folding(failed) { Text(stringResource(R.string.mtk_filter_not_opened), style = AppType.xs, color = appColors.amber) }
    }
}

/** MediaTek's engineering menu, the logger's own code, and Samsung's menu of logs. */
private const val ENGINEERING_CODE = "*#*#3646633#*#*"
private const val LOGGER_CODE = "*#*#365001#*#*"
private const val SAMSUNG_CODE = "*#9900#"

/** Whether an NVRAM record can be asked for: with root always ([modem] null), without it once the logger can be given the app's filter. */
@Composable
internal fun nvramReady(modem: ModemMonitor?): Boolean {
    if (modem == null) return true
    val way by modem.mediatekNvram.collectAsStateWithLifecycle()
    return way != LogFilter.Nvram.NONE
}

/** How NVRAM is read without root: what each read costs the log, or what it waits for ([nvramReady]). */
@Composable
internal fun NvramFilterCard(modem: ModemMonitor?, modifier: Modifier = Modifier) {
    if (modem == null) return
    val filter by modem.mediatekFilter.collectAsStateWithLifecycle()
    val way by modem.mediatekNvram.collectAsStateWithLifecycle()
    NvramFilterCard(filter, way, modifier)
}

@Composable
internal fun NvramFilterCard(filter: LogFilter, way: LogFilter.Nvram, modifier: Modifier = Modifier) {
    val waits = way == LogFilter.Nvram.NONE
    // While it folds away the card keeps what it said.
    val last = remember { arrayOf(filter) }.also { if (waits) it[0] = filter }[0]
    Column(modifier) {
        Folding(way == LogFilter.Nvram.MEMORY) {
            Text(stringResource(R.string.nvram_memory_note), style = AppType.xs, color = appColors.mutedForeground, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
        }
        Folding(waits) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                Text(stringResource(R.string.nvram_filter_title), style = AppType.sm.copy(fontWeight = FontWeight(500)), color = appColors.foreground)
                Text(stringResource(R.string.nvram_filter_why), style = AppType.xs, color = appColors.mutedForeground)
                AnimatedContent(
                    last, Modifier.fillMaxWidth().padding(top = 10.dp),
                    transitionSpec = { (fadeIn(tween(ANIM_MS)) togetherWith fadeOut(tween(ANIM_MS))).using(SizeTransform { _, _ -> tween(ANIM_MS) }) }, label = "nvram-filter",
                ) { now ->
                    if (now.choosable) Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (now.other.isNotEmpty()) Text(stringResource(R.string.mtk_filter_other, now.other), style = AppType.xs, color = appColors.amber)
                        FilterSteps()
                    } else {
                        // In force, and still no way: the log itself comes out of the logger's memory there.
                        val never = now.state == LogFilter.State.UNABLE || now.state == LogFilter.State.FULL
                        val text = when (now.state) {
                            LogFilter.State.FULL -> stringResource(R.string.nvram_filter_flushes)
                            LogFilter.State.UNABLE -> stringResource(R.string.nvram_filter_unable)
                            else -> said(now) ?: stringResource(R.string.nvram_filter_making)
                        }
                        Text(text, style = AppType.xs, color = if (never || now.state == LogFilter.State.SILENT) appColors.amber else appColors.mutedForeground)
                    }
                }
            }
        }
    }
}

/** How often records are read without root before it is left to the person: twice each way. */
internal const val NVRAM_ROUNDS = 4

/** From a failure to the next try: the helper's state, asked every second, tells by then whether that way is left. */
internal const val NVRAM_AGAIN_MS = 2_500L

private enum class OfferStep { HOW, STEPS, ORDER, ANSWER }

/** Under the metrics read without root, while the phone's own filter is in force: that the app's gives more, and how to have it. */
@Composable
internal fun MediatekFilterOffer(modem: ModemMonitor) {
    val filter by modem.mediatekFilter.collectAsStateWithLifecycle()
    var open by rememberSaveable { mutableStateOf(false) }
    // While it folds away the card keeps what it said.
    val card = remember { arrayOf(filter) }.also { if (filter.offered) it[0] = filter }[0]
    Folding(filter.offered) {
        Column(Modifier.padding(top = 10.dp)) {
            Card {
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp)) {
                    FilterHead(card)
                    AnimatedContent(
                        when (card.state) {
                            LogFilter.State.ONCE -> OfferStep.ORDER
                            LogFilter.State.ASKING -> OfferStep.ANSWER
                            else -> if (open) OfferStep.STEPS else OfferStep.HOW
                        },
                        Modifier.padding(top = 10.dp),
                        transitionSpec = { (fadeIn(tween(ANIM_MS)) togetherWith fadeOut(tween(ANIM_MS))).using(SizeTransform { _, _ -> tween(ANIM_MS) }) }, label = "mtk-filter-offer",
                    ) { step ->
                        when (step) {
                            OfferStep.HOW -> SetButton(stringResource(R.string.mtk_filter_how), { open = true }, Modifier.fillMaxWidth(), kind = BtnKind.OUTLINE)
                            OfferStep.STEPS -> FilterSteps()
                            OfferStep.ORDER -> OrderButton(modem)
                            OfferStep.ANSWER -> Text(stringResource(R.string.mtk_log_asks), style = AppType.xs, color = appColors.amber)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun State(state: LogState, modifier: Modifier = Modifier) {
    val said = words(state) ?: stringResource(R.string.mtk_log_waiting)
    AnimatedContent(
        said to (state is LogState.Problem || state is LogState.NoLogger || state in listOf(LogState.NoShizuku, LogState.NoFile, LogState.Asks, LogState.Closed)), modifier.animateContentSize(tween(ANIM_MS)),
        transitionSpec = { fadeIn(tween(ANIM_MS)) togetherWith fadeOut(tween(ANIM_MS)) }, label = "mtk-log",
    ) { (text, wrong) ->
        Text(text, style = AppType.xs, color = if (wrong) appColors.amber else if (state == LogState.Reading) appColors.emerald else appColors.mutedForeground)
    }
}

/** On a MediaTek phone read without root: what its logger's files add, with the switch; then how reading them goes. */
@Composable
internal fun MediatekLogOffer(modem: ModemMonitor, settings: Settings) {
    val on by settings.modemMtkLog.state.collectAsStateWithLifecycle()
    val filter by modem.mediatekFilter.collectAsStateWithLifecycle()
    // The card of an order goes on while its log is waited for: nothing else is read then.
    AnimatedContent(
        on && filter.state == LogFilter.State.ASKING, Modifier.fillMaxWidth(),
        transitionSpec = { (fadeIn(tween(ANIM_MS)) togetherWith fadeOut(tween(ANIM_MS))).using(SizeTransform { _, _ -> tween(ANIM_MS) }) }, label = "mtk-log-order",
    ) { ordering ->
        if (ordering) MediatekFilterOffer(modem) else LogOffer(modem, settings)
    }
}

@Composable
private fun LogOffer(modem: ModemMonitor, settings: Settings) {
    val on by settings.modemMtkLog.state.collectAsStateWithLifecycle()
    val state by modem.mediatekLogState.collectAsStateWithLifecycle()
    val turn = rememberLogTurn(modem, settings.modemMtkLog)
    LogOfferCard(stringResource(if (modem.motoLogHere) R.string.moto_log_hint else R.string.mtk_log_hint), on, { turn(true) }) {
        State(state)
        Help(modem, state, Modifier.padding(top = 6.dp))
    }
}

/** What the phone's own logger adds without root, with the switch; once [on], [started] in the button's place. */
@Composable
internal fun LogOfferCard(hint: String, on: Boolean, onTurnOn: () -> Unit, started: @Composable () -> Unit) {
    Column(Modifier.padding(top = 10.dp)) {
        Card {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Column {
                    Text(stringResource(R.string.mtk_log_offer), style = AppType.sm.copy(fontWeight = FontWeight(500)), color = appColors.foreground)
                    Text(hint, style = AppType.xs, color = appColors.mutedForeground)
                }
                AnimatedContent(on, transitionSpec = { fadeIn(tween(ANIM_MS)) togetherWith fadeOut(tween(ANIM_MS)) }, label = "log-offer") { begun ->
                    if (begun) Column { started() }
                    else SetButton(stringResource(R.string.mtk_log_turn_on), onTurnOn, Modifier.fillMaxWidth(), kind = BtnKind.OUTLINE, icon = R.drawable.ic_play)
                }
            }
        }
    }
}
