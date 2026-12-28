package com.efira.app.ui.modem

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.efira.app.R
import com.efira.app.core.Settings
import com.efira.app.modem.ModemMonitor
import com.efira.app.modem.shizuku.SamsungSilentLog
import com.efira.app.ui.settings.AppSwitch
import com.efira.app.ui.settings.BtnKind
import com.efira.app.ui.settings.SetButton
import com.efira.app.ui.settings.SettingsRow
import com.efira.app.ui.settings.plain
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val ANIM_MS = 220

/** What reading Samsung's Silent log files is doing, or ([other]) another maker's logger, in words; null while it is off. */
@Composable
internal fun samsungLogWords(state: SamsungSilentLog.State, other: Boolean = false): String? = when (state) {
    SamsungSilentLog.State.Off -> null
    SamsungSilentLog.State.NoShizuku -> stringResource(R.string.samsung_log_no_shizuku)
    SamsungSilentLog.State.Starting -> stringResource(if (other) R.string.mtk_log_starting else R.string.samsung_log_starting)
    SamsungSilentLog.State.NeedsOtp -> stringResource(R.string.samsung_log_otp)
    SamsungSilentLog.State.ByHand -> stringResource(R.string.moto_recorder_by_hand)
    SamsungSilentLog.State.NeedsDial -> stringResource(R.string.logger_dial_waits)
    SamsungSilentLog.State.Reading -> stringResource(if (other) R.string.mtk_log_reading else R.string.samsung_log_reading)
    SamsungSilentLog.State.Stopped -> stringResource(if (other) R.string.moto_recorder_stopped else R.string.samsung_log_stopped)
    is SamsungSilentLog.State.Failed -> stringResource(R.string.samsung_log_failed, state.why)
}

@Composable
private fun loggerHint(modem: ModemMonitor): String = stringResource(
    when {
        modem.pixelLogHere -> R.string.pixel_log_hint
        modem.dialsLogger -> R.string.logger_dial_hint
        modem.phoneLoggerHere -> R.string.moto_recorder_hint
        else -> R.string.samsung_log_hint
    },
)

/** The switch in Settings: Samsung's own logger read without root through Shizuku, with its one-time code. */
@Composable
internal fun SamsungLogRow(modem: ModemMonitor, settings: Settings) {
    val on by settings.modemSamsungLog.state.collectAsStateWithLifecycle()
    val state by modem.samsungLogState.collectAsStateWithLifecycle()
    val turn = rememberPhoneLogTurn(modem, settings)
    Column {
        SettingsRow(
            stringResource(R.string.samsung_log_title),
            plain(loggerHint(modem)),
            onClick = { turn(!on) },
            switch = on,
            below = { Folding(on) { Said(modem, state, Modifier.padding(top = 4.dp)) } },
        )
        // Outside the row: a tap here is not the switch's.
        Authorize(modem, on && state == SamsungSilentLog.State.NeedsOtp, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 14.dp))
        DeveloperOptions(modem, on && state == SamsungSilentLog.State.ByHand, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 14.dp))
        Dial(modem, state.takeIf { on }, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 14.dp))
    }
}

/** The same switch on the page of permissions. */
@Composable
internal fun SamsungLogAccess(modem: ModemMonitor, settings: Settings) {
    val on by settings.modemSamsungLog.state.collectAsStateWithLifecycle()
    val state by modem.samsungLogState.collectAsStateWithLifecycle()
    val turn = rememberPhoneLogTurn(modem, settings)
    Column {
        AccessLine(
            R.drawable.ic_wave_square, stringResource(R.string.samsung_log_title), stringResource(
                when {
                    modem.pixelLogHere -> R.string.modem_access_pixel_log
                    modem.dialsLogger -> R.string.logger_dial_access
                    modem.phoneLoggerHere -> R.string.modem_access_moto_recorder
                    else -> R.string.modem_access_samsung_log
                },
            ),
            lit = on && state == SamsungSilentLog.State.Reading, onClick = { turn(!on) },
            // The modem is read under this page: the log starts with the next reading.
            below = { Folding(on) { Said(modem, if (state == SamsungSilentLog.State.Off) SamsungSilentLog.State.Starting else state, Modifier.padding(top = 4.dp)) } },
        ) { AppSwitch(on, onToggle = { turn(!on) }) }
        Authorize(modem, on && state == SamsungSilentLog.State.NeedsOtp, Modifier.padding(start = ACCESS_TEXT, end = ACCESS_EDGE, bottom = 12.dp))
        DeveloperOptions(modem, on && state == SamsungSilentLog.State.ByHand, Modifier.padding(start = ACCESS_TEXT, end = ACCESS_EDGE, bottom = 12.dp))
        Dial(modem, state.takeIf { on }, Modifier.padding(start = ACCESS_TEXT, end = ACCESS_EDGE, bottom = 12.dp))
    }
}

/** The same for a line of the checks. */
@Composable
internal fun samsungLogNow(modem: ModemMonitor, settings: Settings): NoRootNow {
    val on by settings.modemSamsungLog.state.collectAsStateWithLifecycle()
    val state by modem.samsungLogState.collectAsStateWithLifecycle()
    val turn = rememberPhoneLogTurn(modem, settings)
    // The log starts with the modem's next reading.
    val now = if (state == SamsungSilentLog.State.Off) SamsungSilentLog.State.Starting else state
    return NoRootNow(on, if (on) samsungLogWords(now, modem.phoneLoggerHere) else null, { turn(true) }) { modifier ->
        Authorize(modem, on && state == SamsungSilentLog.State.NeedsOtp, modifier)
        DeveloperOptions(modem, on && state == SamsungSilentLog.State.ByHand, modifier)
        Dial(modem, state.takeIf { on }, modifier)
    }
}

/** Under the figures of a Samsung (or a Motorola or a Xiaomi with a Qualcomm modem) read without root: what its own logger adds, with the switch; then how reading it goes. */
@Composable
internal fun SamsungLogOffer(modem: ModemMonitor, settings: Settings) {
    val on by settings.modemSamsungLog.state.collectAsStateWithLifecycle()
    val state by modem.samsungLogState.collectAsStateWithLifecycle()
    val turn = rememberPhoneLogTurn(modem, settings)
    LogOfferCard(loggerHint(modem), on, { turn(true) }) {
        Said(modem, state)
        Authorize(modem, state == SamsungSilentLog.State.NeedsOtp, Modifier.padding(top = 6.dp))
        DeveloperOptions(modem, state == SamsungSilentLog.State.ByHand, Modifier.padding(top = 6.dp))
        Dial(modem, state, Modifier.padding(top = 6.dp))
    }
}

/** Has the logger started as the app opens, and anew for another level of the raw log, where only the dialer's code does that. */
@Composable
internal fun DialOnOpening(modem: ModemMonitor) {
    if (!modem.xiaomiLogHere) return
    val state by modem.samsungLogState.collectAsStateWithLifecycle()
    val anew by modem.loggerRedial.collectAsStateWithLifecycle()
    LifecycleResumeEffect(state, anew) {
        modem.dialByItself(state == SamsungSilentLog.State.NeedsDial, anew)
        onPauseOrDispose {}
    }
}

/** Turned off, a logger that only the dialer's code stops is stopped by it. */
@Composable
private fun rememberPhoneLogTurn(modem: ModemMonitor, settings: Settings): (Boolean) -> Unit {
    val turn = rememberLogTurn(modem, settings.modemSamsungLog)
    return { on ->
        if (on) modem.dialWhenReady() else modem.stopDialedLogger()
        turn(on)
    }
}

@Composable
private fun Said(modem: ModemMonitor, state: SamsungSilentLog.State, modifier: Modifier = Modifier) {
    Fading(state, modifier) { now ->
        Text(
            when {
                modem.pixelLogHere && now == SamsungSilentLog.State.Starting -> stringResource(R.string.pixel_log_starting)
                modem.pixelLogHere && now == SamsungSilentLog.State.Reading -> stringResource(R.string.pixel_log_reading)
                else -> samsungLogWords(now, modem.phoneLoggerHere) ?: stringResource(R.string.samsung_log_waiting)
            },
            style = AppType.xs,
            color = when (now) {
                SamsungSilentLog.State.Reading -> appColors.emerald
                is SamsungSilentLog.State.Failed -> appColors.amber
                else -> appColors.mutedForeground
            },
        )
    }
}

/** Opens the page the logger's switch is on, at its line where Android's own page takes that, while it waits for it ([shown]). */
@Composable
private fun DeveloperOptions(modem: ModemMonitor, shown: Boolean, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    if (modem.pixelLogHere) LifecycleResumeEffect(shown) {
        if (shown) modem.startSamsungLog()
        onPauseOrDispose {}
    }
    Folding(shown) {
        SetButton(
            stringResource(R.string.moto_recorder_developer),
            { runCatching { context.startActivity(android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).putExtra(":settings:fragment_args_key", "enable_verbose_vendor_logging").addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) } },
            modifier.fillMaxWidth(),
        )
    }
}

/** Has the logger started by the dialer's code, or anew for another level of the raw log ([ModemMonitor.loggerRedial]). */
@Composable
private fun Dial(modem: ModemMonitor, state: SamsungSilentLog.State?, modifier: Modifier = Modifier) {
    val dialing by modem.loggerDialing.collectAsStateWithLifecycle()
    val anew by modem.loggerRedial.collectAsStateWithLifecycle()
    val again = anew && state == SamsungSilentLog.State.Reading
    // The words stay as they were while the block folds.
    var asked by remember { mutableStateOf(false) }
    val shown = state == SamsungSilentLog.State.NeedsDial || again
    LaunchedEffect(shown, again) { if (shown) asked = again }
    Folding(shown) {
        Column(modifier.fillMaxWidth()) {
            Fading(asked) { restart ->
                Text(stringResource(if (restart) R.string.logger_dial_again_note else R.string.logger_dial_note), style = AppType.xs, color = appColors.mutedForeground, modifier = Modifier.fillMaxWidth())
            }
            SetButton(
                stringResource(if (dialing) R.string.logger_dialing else if (asked) R.string.logger_dial_again else R.string.logger_dial_start),
                modem::startDialedLogger,
                Modifier.fillMaxWidth().padding(top = 10.dp),
                kind = BtnKind.OUTLINE,
                loading = dialing,
                enabled = !dialing,
            )
        }
    }
}

/** Has Samsung's one-time code entered, while the logger asks for it ([shown]). */
@Composable
private fun Authorize(modem: ModemMonitor, shown: Boolean, modifier: Modifier = Modifier) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var busy by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(shown) { if (shown) note = null }
    Folding(shown) {
        Column(modifier.fillMaxWidth()) {
            Text(stringResource(R.string.samsung_log_authorize_note), style = AppType.xs, color = appColors.mutedForeground)
            SetButton(
                stringResource(if (busy) R.string.samsung_log_authorizing else R.string.samsung_log_authorize),
                {
                    if (!busy) scope.launch {
                        busy = true
                        note = null
                        val app = context.applicationContext
                        val result = withContext(Dispatchers.IO) { SamsungSilentLog.authorize(app) }
                        if (result == SamsungSilentLog.Auth.Ok) modem.startSamsungLog()
                        note = when (result) {
                            SamsungSilentLog.Auth.Ok -> app.getString(R.string.samsung_log_authorized)
                            SamsungSilentLog.Auth.Locked -> app.getString(R.string.samsung_log_locked)
                            is SamsungSilentLog.Auth.Refused -> app.getString(R.string.samsung_log_refused)
                            is SamsungSilentLog.Auth.Failed -> app.getString(R.string.samsung_log_auth_failed, result.detail)
                        }
                        busy = false
                    }
                },
                Modifier.fillMaxWidth().padding(top = 10.dp),
                kind = BtnKind.OUTLINE,
                loading = busy,
                enabled = !busy,
            )
            Fading(note) { said ->
                if (said != null) Text(said, style = AppType.xs, color = appColors.amber, modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
            }
        }
    }
}

/** One text in another's place, the height following. */
@Composable
private fun <T> Fading(value: T, modifier: Modifier = Modifier, content: @Composable (T) -> Unit) {
    AnimatedContent(
        value, modifier,
        transitionSpec = { (fadeIn(tween(ANIM_MS)) togetherWith fadeOut(tween(ANIM_MS))).using(SizeTransform { _, _ -> tween(ANIM_MS) }) },
        label = "samsung-log",
    ) { content(it) }
}

@Composable
private fun Folding(shown: Boolean, content: @Composable () -> Unit) {
    AnimatedVisibility(
        shown,
        enter = expandVertically(tween(ANIM_MS)) + fadeIn(tween(ANIM_MS)),
        exit = shrinkVertically(tween(ANIM_MS)) + fadeOut(tween(ANIM_MS)),
    ) { content() }
}
