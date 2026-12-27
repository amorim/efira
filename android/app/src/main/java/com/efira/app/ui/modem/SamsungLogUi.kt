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

/** What reading Samsung's Silent log files is doing, in words; null while it is off. */
@Composable
internal fun samsungLogWords(state: SamsungSilentLog.State): String? = when (state) {
    SamsungSilentLog.State.Off -> null
    SamsungSilentLog.State.NoShizuku -> stringResource(R.string.samsung_log_no_shizuku)
    SamsungSilentLog.State.Starting -> stringResource(R.string.samsung_log_starting)
    SamsungSilentLog.State.NeedsOtp -> stringResource(R.string.samsung_log_otp)
    SamsungSilentLog.State.Reading -> stringResource(R.string.samsung_log_reading)
    SamsungSilentLog.State.Stopped -> stringResource(R.string.samsung_log_stopped)
    is SamsungSilentLog.State.Failed -> stringResource(R.string.samsung_log_failed, state.why)
}

/** The switch in Settings: Samsung's own logger read without root through Shizuku, with its one-time code. */
@Composable
internal fun SamsungLogRow(modem: ModemMonitor, settings: Settings) {
    val on by settings.modemSamsungLog.state.collectAsStateWithLifecycle()
    val state by modem.samsungLogState.collectAsStateWithLifecycle()
    val turn = rememberLogTurn(modem, settings.modemSamsungLog)
    Column {
        SettingsRow(
            stringResource(R.string.samsung_log_title),
            plain(stringResource(R.string.samsung_log_hint)),
            onClick = { turn(!on) },
            switch = on,
            below = { Folding(on) { Said(state, Modifier.padding(top = 4.dp)) } },
        )
        // Outside the row: a tap here is not the switch's.
        Authorize(modem, on && state == SamsungSilentLog.State.NeedsOtp, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 14.dp))
    }
}

/** The same switch on the page of permissions. */
@Composable
internal fun SamsungLogAccess(modem: ModemMonitor, settings: Settings) {
    val on by settings.modemSamsungLog.state.collectAsStateWithLifecycle()
    val state by modem.samsungLogState.collectAsStateWithLifecycle()
    val turn = rememberLogTurn(modem, settings.modemSamsungLog)
    Column {
        AccessLine(
            R.drawable.ic_wave_square, stringResource(R.string.samsung_log_title), stringResource(R.string.modem_access_samsung_log),
            lit = on && state == SamsungSilentLog.State.Reading, onClick = { turn(!on) },
            // The modem is read under this page: the log starts with the next reading.
            below = { Folding(on) { Said(if (state == SamsungSilentLog.State.Off) SamsungSilentLog.State.Starting else state, Modifier.padding(top = 4.dp)) } },
        ) { AppSwitch(on, onToggle = { turn(!on) }) }
        Authorize(modem, on && state == SamsungSilentLog.State.NeedsOtp, Modifier.padding(start = ACCESS_TEXT, end = ACCESS_EDGE, bottom = 12.dp))
    }
}

/** Under the figures of a Samsung read without root: what its own logger adds, with the switch; then how reading it goes. */
@Composable
internal fun SamsungLogOffer(modem: ModemMonitor, settings: Settings) {
    val on by settings.modemSamsungLog.state.collectAsStateWithLifecycle()
    val state by modem.samsungLogState.collectAsStateWithLifecycle()
    val turn = rememberLogTurn(modem, settings.modemSamsungLog)
    LogOfferCard(stringResource(R.string.samsung_log_hint), on, { turn(true) }) {
        Said(state)
        Authorize(modem, state == SamsungSilentLog.State.NeedsOtp, Modifier.padding(top = 6.dp))
    }
}

@Composable
private fun Said(state: SamsungSilentLog.State, modifier: Modifier = Modifier) {
    Fading(state, modifier) { now ->
        Text(
            samsungLogWords(now) ?: stringResource(R.string.samsung_log_waiting),
            style = AppType.xs,
            color = when (now) {
                SamsungSilentLog.State.Reading -> appColors.emerald
                is SamsungSilentLog.State.Failed -> appColors.amber
                else -> appColors.mutedForeground
            },
        )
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
