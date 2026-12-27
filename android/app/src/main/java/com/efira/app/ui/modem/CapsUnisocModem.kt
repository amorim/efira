package com.efira.app.ui.modem

import android.os.Build
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.efira.app.R
import com.efira.app.modem.ModemMonitor
import com.efira.app.modem.unisoc.UnisocDetails
import com.efira.app.ui.components.AppButton
import com.efira.app.ui.components.ButtonKind
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors

/**
 * UNISOC modem info without root: the chip and firmware the modem's log names, the phone's baseband and radio
 * identifiers read through telephony as the shell user, the SIM's operators and APNs, the carrier-config switches and
 * the live log's progress. The SIM card's own files are in the SIM tab ([SimPart]).
 */
@Composable
internal fun ColumnScope.UnisocModemPart(modem: ModemMonitor, slot: Int, details: UnisocDetails?, reading: Boolean) {
    val colors = appColors
    var showIds by remember { mutableStateOf(false) }
    Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(bottom = LocalCapsBottom.current)) {
        DeviceLines()
        CapsHeading(stringResource(R.string.modem_caps_modem))
        val chip = listOfNotNull(
            details?.chip,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL.takeIf { it.isNotEmpty() && it != Build.UNKNOWN } else null,
            Build.HARDWARE,
        ).filter { it.isNotEmpty() }.distinct().joinToString(" · ")
        CapsLine(stringResource(R.string.modem_caps_chip), chip.ifEmpty { "–" })
        CapsLine(stringResource(R.string.modem_caps_firmware), details?.firmware ?: "–", AsShown)
        val baseband = (details?.baseband ?: Build.getRadioVersion())?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }?.distinct()?.joinToString(", ")
        CapsLine(stringResource(R.string.modem_caps_baseband), baseband ?: "–", AsShown)

        val imei = details?.imei
        val imeisv = details?.imeisv
        if (imei != null || imeisv != null) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp).padding(horizontal = 4.dp, vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.modem_caps_imei), style = AppType.smMedium, color = colors.foreground, modifier = Modifier.width(104.dp))
                Text(
                    imei?.let { if (showIds) spaced(it) else maskedId(it) } ?: "–",
                    style = AppType.sm, color = colors.foreground, modifier = Modifier.weight(1f),
                )
                AppButton(
                    stringResource(if (showIds) R.string.modem_caps_hide_ids else R.string.modem_caps_show_ids),
                    { showIds = !showIds }, kind = ButtonKind.GHOST, height = 28.dp,
                )
            }
            imeisv?.let { CapsLine(stringResource(R.string.modem_caps_imeisv), if (showIds) spaced(it) else maskedId(it)) }
        } else if (reading) {
            Muted(stringResource(R.string.modem_caps_reading))
        }

        CapsHeading(stringResource(R.string.modem_caps_carrier))
        val simLine = listOfNotNull(
            details?.simOperator,
            details?.simCarrier,
            plmn(details?.simPlmn),
            details?.simCountry?.uppercase(),
        ).filter { it.isNotEmpty() }.distinct().joinToString(" · ")
        CapsLine(stringResource(R.string.modem_caps_sim_operator), simLine.ifEmpty { "–" })
        val networkLine = listOfNotNull(
            details?.networkOperator,
            plmn(details?.networkPlmn),
            details?.networkCountry?.uppercase(),
        ).filter { it.isNotEmpty() }.distinct().joinToString(" · ")
        CapsLine(stringResource(R.string.modem_caps_network_operator), networkLine.ifEmpty { "–" })
        details?.roaming?.let {
            CapsLine(stringResource(R.string.modem_caps_roaming), stringResource(if (it) R.string.modem_caps_yes else R.string.modem_caps_no))
        }
        details?.carrierConfig?.let { c ->
            val flags = listOfNotNull(
                c.nsa?.let { "5G NSA" to it }, c.sa?.let { "5G SA" to it },
                c.volte?.let { "VoLTE" to it }, c.vonr?.let { "VoNR" to it }, c.vowifi?.let { "VoWiFi" to it },
            )
            if (flags.isNotEmpty()) {
                CapsHeading(stringResource(R.string.modem_caps_carrier_config))
                for ((name, on) in flags) CapsLine(name, stringResource(if (on) R.string.modem_caps_yes else R.string.modem_caps_no))
            }
        }

        CapsHeading(stringResource(R.string.modem_caps_apn))
        val links = details?.links.orEmpty()
        if (links.isEmpty()) {
            Muted(stringResource(if (reading) R.string.modem_caps_reading else R.string.modem_caps_no_data_connection))
        } else {
            for (link in links) {
                val name = link.apn ?: link.name ?: link.types.firstOrNull() ?: "–"
                val tail = listOfNotNull(
                    link.types.takeIf { it.isNotEmpty() }?.joinToString(" "),
                    link.network,
                    link.state.takeIf { it != "CONNECTED" },
                    link.ipv4, link.ipv6, link.iface,
                ).joinToString(" · ")
                CapsLine(name, tail.ifEmpty { "–" }, AsShown)
            }
        }

        CapsHeading(stringResource(R.string.modem_caps_log_file))
        val logFile = details?.logFile
        if (logFile != null) {
            CapsLine(stringResource(R.string.modem_caps_file), logFile, AsShown)
            CapsLine(stringResource(R.string.modem_caps_log_blocks), (details.blocks).toString())
            CapsLine(stringResource(R.string.modem_caps_log_records), (details.records).toString())
        } else {
            Muted(stringResource(R.string.modem_caps_no_modem_log))
        }
        Spacer(Modifier.height(16.dp))
    }
}

private fun plmn(code: String?): String? = code?.takeIf { it.length >= 5 }?.let { "${it.take(3)} / ${it.drop(3)}" } ?: code?.takeIf { it.isNotEmpty() }

private fun spaced(id: String): String = id.chunked(4).joinToString(" ")

private fun maskedId(id: String): String =
    id.mapIndexed { index, c -> if (index < 6 || index >= id.length - 1) c else '•' }.joinToString("").chunked(4).joinToString(" ")
