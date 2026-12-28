package com.efira.app.ui.modem

import android.os.Build
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.efira.app.R
import com.efira.app.modem.ModemMonitor
import com.efira.app.modem.mtk.LogFilter
import com.efira.app.modem.mtk.MediatekStatus
import kotlinx.coroutines.delay

/**
 * MediaTek modem info. Log counters come from the helper (modemd/efira-mtkd.c), polled every second. [withoutRoot]: the
 * log is the phone's logger's files, so there is no AT channel and there are no logger commands, but the logger's state
 * and filter.
 */
@Composable
internal fun ColumnScope.MediatekModemPart(modem: ModemMonitor, slot: Int?, withoutRoot: Boolean = false) {
    var status by remember { mutableStateOf<MediatekStatus?>(null) }
    LaunchedEffect(Unit) {
        while (true) {
            status = modem.mediatekStatus
            delay(1_000)
        }
    }
    Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(bottom = LocalCapsBottom.current)) {
        CapsHeading(stringResource(R.string.modem_caps_modem))
        CapsLine("Chip", listOfNotNull(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL.takeIf { it.isNotEmpty() && it != Build.UNKNOWN } else null,
            Build.HARDWARE,
        ).distinct().joinToString(" · "))
        CapsLine("Baseband", Build.getRadioVersion()?.takeIf { it.isNotEmpty() } ?: "–", AsShown)
        // The logging agent's self-description (its reply to the first request).
        status?.hardware?.takeIf { it.isNotEmpty() }?.let { CapsLine("Hardware", it) }
        status?.software?.takeIf { it.isNotEmpty() }?.let { CapsLine("Software", it) }

        // Transmitter temperature, reported with the TX data (Dimensity logs).
        val state by modem.state.collectAsStateWithLifecycle()
        state.sims.firstNotNullOfOrNull { it.sim.diag?.debug?.rfTemperature }?.let {
            CapsHeading(stringResource(R.string.shannon_temperatures))
            CapsLine("RF", "$it °C")
        }
        CarrierConfigPart(modem, slot)

        val read = status
        CapsHeading(stringResource(R.string.mtk_log))
        if (withoutRoot) LoggerLines(modem)
        if (read == null) {
            // No helper answer yet (or no root).
            CapsLine(stringResource(R.string.mtk_log_way), "–")
        } else {
            CapsLine(stringResource(R.string.mtk_log_way), when (read.mode) {
                "monitor" -> "md_monitor"
                "pty" -> "emdlogger → /dev/ttyGS3"
                "wwan" -> "/dev/wwanD0MDLog"
                "file" -> read.folder.ifEmpty { "–" }
                else -> "–"
            })
            // Without root the state above says it.
            if (read.error.isNotEmpty() && !withoutRoot) Problem(read.error)
            CapsLine(stringResource(R.string.mtk_log_bytes), bytes(read.bytes) + if (read.rate > 0 && (!withoutRoot || modem.readsWithoutRoot)) " · ${bytes(read.rate)}/s" else "")
            if (read.classic) {
                // No agent (Helio): md_monitor's traps or the classic trace, decoded with the modem's md1_mdmlayout; in
                // the logger's files, with a layout made of the database beside them.
                CapsLine("Trace", when (read.mode) {
                    "monitor" -> "md_monitor · md1_mdmlayout"
                    "file" -> "classic · MDDB"
                    else -> "classic · md1_mdmlayout"
                })
                CapsLine("Signalling", "${read.signalling}")
                CapsLine("EM", "${read.engineering}")
            } else {
                CapsLine("Frames", "${read.frames}")
                CapsLine("Records", "${read.records} · ICD ${read.codes}")
            }
            if (!read.started) CapsLine(stringResource(R.string.mtk_log_start), "…")
            read.start.takeIf { it.isNotEmpty() }?.let { start ->
                // Notes under one name ("logger: start; logger: recording") share a line.
                for ((name, said) in start.split("; ").groupBy({ it.substringBefore(':') }, { it.substringAfter(": ", "") })) CapsLine(name, said.joinToString(" · "))
            }
            if (!withoutRoot) CapsLine("AT", read.at.ifEmpty { "–" })
            for ((command, reply) in read.logger) CapsLine(command, reply)
        }
        Spacer(Modifier.height(16.dp))
    }
}

/** The logger's state and the filter it gives the modem. */
@Composable
private fun LoggerLines(modem: ModemMonitor) {
    val state by modem.mediatekLogState.collectAsStateWithLifecycle()
    val filter by modem.mediatekFilter.collectAsStateWithLifecycle()
    FadingLine(stringResource(R.string.mtk_log_state), words(state) ?: stringResource(R.string.mtk_log_waiting))
    FadingLine(stringResource(R.string.mtk_filter), when (filter.state) {
        LogFilter.State.PHONE, LogFilter.State.UNABLE, LogFilter.State.ONCE, LogFilter.State.ASKING -> stringResource(R.string.mtk_filter_phone)
        LogFilter.State.OTHER -> filter.other.ifEmpty { "–" }
        else -> said(filter) ?: "–"
    })
}

/** A [CapsLine] whose value changes in a cross-fade, its height with it. */
@Composable
private fun FadingLine(title: String, value: String) {
    AnimatedContent(
        value,
        transitionSpec = { (fadeIn(tween(220)) togetherWith fadeOut(tween(220))).using(SizeTransform { _, _ -> tween(220) }) },
        label = "mtk-line",
    ) { CapsLine(title, it) }
}

private fun bytes(count: Long): String = when {
    count >= 1 shl 20 -> String.format(java.util.Locale.US, "%.1f MB", count / 1048576.0)
    count >= 1 shl 10 -> String.format(java.util.Locale.US, "%.1f KB", count / 1024.0)
    else -> "$count B"
}
