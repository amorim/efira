package com.efira.app.ui.modem

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.efira.app.R
import com.efira.app.modem.ModemMonitor
import com.efira.app.modem.mtk.MtkComboLists
import com.efira.app.modem.qc.CaComboSet
import com.efira.app.ui.components.AppButton
import com.efira.app.ui.settings.CardNote
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class ComboStage { READING, FAILED, NONE, LISTS }

/**
 * MediaTek band combinations out of the modem's log ([MtkComboLists]). What to look for there is read from the modem's
 * database when this first opens on a firmware; a modem without the logging agent (Helio) has no such lists, and a logger that
 * keeps the database to itself leaves them unread on a modem branch without a format of its own. Beside them the
 * bands alone, from the last UE Capability Information the SIM in [slot] sent in the live session; [onBands] gets its time, 0 without one.
 */
@Composable
internal fun ColumnScope.MediatekCombosPart(
    modem: ModemMonitor, slot: Int?, set: CaComboSet?, waiting: Boolean, error: String?,
    onBands: (Long) -> Unit, onRefresh: () -> Unit, onShown: (ComboShown) -> Unit,
) {
    val state by modem.mediatekCombos.state.collectAsStateWithLifecycle()
    val (sent, looked) = rememberSentCapability(modem, slot)
    val bands = sent?.overview?.bands.orEmpty()
    LaunchedEffect(sent) { onBands(if (bands.isEmpty()) 0 else sent?.message?.at ?: 0) }
    // null: the log has not said yet whether the modem has the agent.
    val agent by produceState<Boolean?>(null) {
        while (true) {
            value = modem.mediatekStatus?.hasAgent
            delay(1_000)
        }
    }
    LaunchedEffect(agent) { if (agent == true) modem.readMediatekCombos() }
    val closed = (state as? MtkComboLists.State.Failed)?.closed == true
    val stage = when {
        set != null && !set.empty || bands.isNotEmpty() -> ComboStage.LISTS
        agent == false && looked || state is MtkComboLists.State.Ready || closed && looked -> ComboStage.NONE
        state is MtkComboLists.State.Failed -> ComboStage.FAILED
        else -> ComboStage.READING
    }
    androidx.compose.animation.AnimatedVisibility(
        waiting || error != null,
        enter = expandVertically(tween(220)) + fadeIn(tween(220)), exit = shrinkVertically(tween(220)) + fadeOut(tween(150)),
    ) {
        if (error != null) Problem(error) else CapsHeading(stringResource(R.string.modem_caps_mtk_waiting))
    }
    AnimatedContent(
        stage, Modifier.weight(1f, fill = false),
        transitionSpec = { fadeIn(tween(220, delayMillis = 40)) togetherWith fadeOut(tween(150)) },
        label = "mediatek-combos",
    ) { shown ->
        if (shown == ComboStage.LISTS) {
            Column(Modifier.fillMaxSize()) {
                val lists = set?.takeIf { !it.empty }
                val fold = rememberComboFold()
                Column(Modifier.fillMaxWidth().folding(fold)) {
                    if (sent != null && lists == null) {
                        CardNote(stringResource(if (agent == false) R.string.modem_caps_mtk_bands_only else if (closed) R.string.modem_caps_mtk_bands_closed else R.string.modem_caps_mtk_bands_first, remember(sent) { SimpleDateFormat("dd.MM HH:mm", Locale.US).format(Date(sent.message.at)) }))
                    }
                    if (!waiting) for (short in lists?.partial.orEmpty()) Problem(stringResource(R.string.modem_caps_partial, short.name, short.got, short.total))
                    // The database names the NR lists, but none has come.
                    if (lists != null && (state as? MtkComboLists.State.Ready)?.nr == true && lists.nrAt == 0L) {
                        CardNote(stringResource(R.string.modem_caps_mtk_no_nr))
                    }
                }
                ComboTabs(lists?.lte, lists?.endc, lists?.nrca, lists?.nrdc, fold, onShown = onShown, bands = bands)
            }
        } else {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = LocalCapsBottom.current)) {
                Spacer(Modifier.height(8.dp))
                when (shown) {
                    ComboStage.READING -> CardNote(stringResource(R.string.modem_caps_mtk_reading))
                    ComboStage.FAILED -> {
                        Problem(stringResource(R.string.modem_caps_read_failed, (state as? MtkComboLists.State.Failed)?.why.orEmpty()))
                        AppButton(stringResource(R.string.modem_caps_reread), { modem.readMediatekCombos() }, Modifier.fillMaxWidth().padding(16.dp))
                    }
                    else -> {
                        CardNote(stringResource(if (agent == false) R.string.modem_caps_mtk_none_helio else if (closed) R.string.modem_caps_mtk_none_closed else R.string.modem_caps_mtk_none))
                        AppButton(stringResource(R.string.modem_caps_refresh), onRefresh, Modifier.fillMaxWidth().padding(16.dp), enabled = !waiting)
                    }
                }
            }
        }
    }
}
