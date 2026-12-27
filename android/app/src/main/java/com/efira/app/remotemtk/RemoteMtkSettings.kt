package com.efira.app.remotemtk

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.efira.app.R
import com.efira.app.core.Settings
import com.efira.app.ui.settings.BtnKind
import com.efira.app.ui.settings.RowHint
import com.efira.app.ui.settings.SetBadge
import com.efira.app.ui.settings.SetButton
import com.efira.app.ui.settings.SetInput
import com.efira.app.ui.settings.SettingsGroup
import com.efira.app.ui.settings.StackedRow
import com.efira.app.ui.settings.SwitchRow
import com.efira.app.ui.settings.plain
import kotlinx.coroutines.flow.StateFlow

/**
 * Isolated Settings section for the remote MediaTek TCP diagnostic stream.
 * Mounted from `SettingsScreen.kt` via a single call so upstream merges stay minimal.
 */
@Composable
fun RemoteMtkSettingsGroup(
    settings: Settings,
    statusFlow: StateFlow<RemoteMtkStatus>,
) {
    val enabled by settings.remoteMtkEnabled.state.collectAsStateWithLifecycle()
    val storedEndpoint by settings.remoteMtkEndpoint.state.collectAsStateWithLifecycle()
    val status by statusFlow.collectAsStateWithLifecycle()

    var draft by remember { mutableStateOf(storedEndpoint) }
    LaunchedEffect(storedEndpoint) { draft = storedEndpoint }
    val dirty = draft.trim() != storedEndpoint.trim()
    val valid = RemoteMtkClient.parseEndpoint(draft) != null

    fun applyEndpoint() {
        val cleaned = draft.trim()
        if (RemoteMtkClient.parseEndpoint(cleaned) != null) {
            settings.remoteMtkEndpoint.set(cleaned)
        }
    }

    SettingsGroup(
        title = stringResource(R.string.remote_mtk_group),
        action = if (enabled) {
            {
                val badge = when {
                    status.connected -> stringResource(R.string.remote_mtk_connected)
                    status.connecting -> stringResource(R.string.remote_mtk_connecting)
                    else -> stringResource(R.string.remote_mtk_offline)
                }
                SetBadge(badge, outline = !status.connected)
            }
        } else {
            null
        },
    ) {
        SwitchRow(
            title = stringResource(R.string.remote_mtk_enable),
            hint = stringResource(R.string.remote_mtk_enable_hint),
            checked = enabled,
            onChange = { settings.remoteMtkEnabled.set(it) },
        )

        AnimatedVisibility(visible = enabled) {
            StackedRow(
                title = stringResource(R.string.remote_mtk_endpoint),
                description = plain(statusLine(status)),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SetInput(
                        value = draft,
                        onChange = { draft = it },
                        modifier = Modifier.weight(1f),
                        placeholder = RemoteMtkClient.DEFAULT_ENDPOINT,
                        imeAction = ImeAction.Done,
                        onAction = { applyEndpoint() },
                    )
                    if (dirty) {
                        SetButton(
                            text = stringResource(R.string.remote_mtk_apply),
                            onClick = { applyEndpoint() },
                            kind = BtnKind.PRIMARY,
                            enabled = valid,
                        )
                    }
                }
                if (!valid && draft.isNotBlank()) {
                    RowHint(plain(stringResource(R.string.remote_mtk_invalid)))
                }
            }
        }
    }
}

private fun statusLine(status: RemoteMtkStatus): String {
    if (status.connected) {
        val chip = listOf(status.hardware, status.software).filter { it.isNotEmpty() }.joinToString(" · ")
        val rate = formatRate(status.rateBps)
        return listOfNotNull(
            chip.ifEmpty { status.endpoint },
            rate,
            "${status.records} rec",
            if (status.otaCount > 0) "${status.otaCount} OTA" else null,
        ).joinToString(" · ")
    }
    if (status.error.isNotEmpty()) return status.error
    if (status.connecting) return "Connecting to ${status.endpoint}…"
    return "MediaTek emdlogger1 TCP (host:port)"
}

private fun formatRate(bps: Long): String = when {
    bps >= 1_048_576L -> "%.1f MB/s".format(bps / 1_048_576.0)
    bps >= 1_024L -> "%d KB/s".format(bps / 1_024L)
    else -> "$bps B/s"
}
