package com.efira.app.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.efira.app.R
import com.efira.app.core.RawDiag
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.theme.appColors

/*
 * [RawDiag.ALL] on Qualcomm records hundreds of log kinds no page reads: up to 8 MB/s from the modem on a connection,
 * about 2 MB/s (7 GB an hour) even packed (X52). Hence the confirmation ([RawDiagAllDialog]) and the warning
 * while it is on ([RawDiagNote]). MediaTek's logger port gives about 6 MB/s, 90 % of it L1 (Dimensity 8400), about
 * 2 MB/s packed. UNISOC's log is 0.5 MB/s idle and 5–10 on a connection, 93 % of it the physical layer's trace points: packed up to
 * 2.6 GB an hour, 16–200 MB without them (UMS9632).
 */

/** Whose words the setting has. */
internal enum class RawDiagMaker { QUALCOMM, MEDIATEK, UNISOC }

@Composable
internal fun RawDiagNote(level: RawDiag, maker: RawDiagMaker, overShizuku: Boolean = false) {
    val colors = appColors
    val all = level == RawDiag.ALL
    val text = when (level) {
        RawDiag.OFF -> R.string.set_raw_diag_off_note
        RawDiag.STANDARD -> when (maker) {
            RawDiagMaker.QUALCOMM -> if (overShizuku) R.string.set_raw_diag_standard_note_log else R.string.set_raw_diag_standard_note
            RawDiagMaker.MEDIATEK -> R.string.set_raw_diag_standard_note_mtk
            RawDiagMaker.UNISOC -> R.string.set_raw_diag_standard_note_unisoc
        }
        RawDiag.ALL -> when (maker) {
            RawDiagMaker.QUALCOMM -> if (overShizuku) R.string.set_raw_diag_all_note_log else R.string.set_raw_diag_all_note
            RawDiagMaker.MEDIATEK -> R.string.set_raw_diag_all_note_mtk
            RawDiagMaker.UNISOC -> R.string.set_raw_diag_all_note_unisoc
        }
    }
    val tint = if (all) colors.amber else colors.mutedForeground
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Top) {
        AppIcon(if (all) R.drawable.ic_alert_circle else R.drawable.ic_info, Modifier.padding(top = 1.dp), tint = tint, size = 15.dp)
        Text(stringResource(text), style = DescriptionStyle, color = tint, modifier = Modifier.weight(1f))
    }
}

/** Confirms [RawDiag.ALL]; [onRecord] turns it on. */
@Composable
internal fun RawDiagAllDialog(onRecord: () -> Unit, onDismiss: () -> Unit, maker: RawDiagMaker, overShizuku: Boolean = false) {
    val colors = appColors
    SetDialog(
        stringResource(R.string.set_raw_diag_all_title),
        description = stringResource(
            when (maker) {
                RawDiagMaker.QUALCOMM -> R.string.set_raw_diag_all_description
                RawDiagMaker.MEDIATEK -> R.string.set_raw_diag_all_description_mtk
                RawDiagMaker.UNISOC -> R.string.set_raw_diag_all_description_unisoc
            },
        ),
        onDismiss = onDismiss,
        footer = {
            SetButton(stringResource(R.string.set_raw_diag_all_record), onRecord, Modifier.fillMaxWidth(), kind = BtnKind.PRIMARY)
            SetButton(stringResource(R.string.set_raw_diag_all_cancel), onDismiss, Modifier.fillMaxWidth())
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val lines = when (maker) {
                RawDiagMaker.MEDIATEK -> listOf(R.string.set_raw_diag_all_size_mtk, R.string.set_raw_diag_all_phone, R.string.set_raw_diag_all_short)
                RawDiagMaker.UNISOC -> listOf(R.string.set_raw_diag_all_size_unisoc, R.string.set_raw_diag_all_phone, R.string.set_raw_diag_all_short)
                // Over DCI, Qualcomm's everything can restart a modem (modemd/diag_raw.h); memory-device mode avoids it.
                RawDiagMaker.QUALCOMM -> if (overShizuku) listOf(R.string.set_raw_diag_all_restart, R.string.set_raw_diag_all_phone, R.string.set_raw_diag_all_short) else listOf(
                    R.string.set_raw_diag_all_size, R.string.set_raw_diag_all_drops, R.string.set_raw_diag_all_dci,
                    R.string.set_raw_diag_all_phone, R.string.set_raw_diag_all_short,
                )
            }
            lines.forEach { line ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("•", style = DescriptionStyle, color = colors.mutedForeground)
                    Text(stringResource(line), style = DescriptionStyle, color = colors.foreground, modifier = Modifier.weight(1f))
                }
            }
        }
    }
}
