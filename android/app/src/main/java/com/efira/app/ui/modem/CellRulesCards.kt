package com.efira.app.ui.modem

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.efira.app.modem.AndroidNetwork
import com.efira.app.modem.CellParameters
import com.efira.app.modem.CellRules
import com.efira.app.modem.CoreDomain
import com.efira.app.modem.CoreRegistration
import com.efira.app.modem.CsFallback
import com.efira.app.modem.LteTdd
import com.efira.app.modem.NetworkServices
import com.efira.app.modem.NetworkTerms
import com.efira.app.modem.PlmnNames
import com.efira.app.modem.RadioCell
import com.efira.app.modem.Rat
import com.efira.app.modem.RegistrationFacts
import com.efira.app.modem.ResolvedSim
import com.efira.app.modem.TddAckNack
import com.efira.app.modem.hostNetwork
import com.efira.app.ui.filters.Reveal
import com.efira.app.ui.settings.Card
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors

/**
 * What the primary [cell] broadcasts about using it ([rules]) and what the SIM and its network [agreed] on.
 * Dashes until the signalling that names a value was read; what most cells and networks leave out has a line only when
 * it is there.
 */
@Composable
internal fun CellRulesCards(sim: ResolvedSim, cell: RadioCell, rules: CellRules?, agreed: Map<CoreDomain, NetworkTerms>?, network: AndroidNetwork?) {
    Spacer(Modifier.height(10.dp))
    Card {
        TitleChip("Cell Parameters", ModemInk.second)
        val told = CellParameters.of(sim, cell, rules, PlmnNames.ready)
        Facts("Min RSRP", told.minLevel, "Margin", told.margin, "P-Max", told.maxPower)
        Reveal(told.minQuality != null) {
            val quality = held(told.minQuality?.let { it to told.qualityMargin })
            Facts("Min RSRQ", quality?.first, "RSRQ Margin", quality?.second)
        }
        Facts("RS Power", told.referencePower, "Path Loss", told.pathLoss, "Idle Own Ch.", told.searchOwn, "Idle Other Ch.", told.searchOthers)
        val context = LocalContext.current
        val barring = told.barring.takeIf { it.isNotEmpty() }?.joinToString("\n") { factText(context, it) }
        Reveal(barring != null) { WrappingFact("Access Barring", held(barring), LevelSteps.poor) }
        val listed = told.networks.takeIf { it.isNotEmpty() }?.joinToString("\n")
        Reveal(listed != null) { WrappingFact("Shared PLMNs", held(listed)) }
        Spacer(Modifier.height(4.dp))
    }
    Spacer(Modifier.height(10.dp))
    Card {
        RegistrationLines(RegistrationFacts.of(sim, cell.rat, agreed, network), cell.rat)
    }
}

/**
 * The SIM's registrations on 2G or 3G, for calls (CS) and for data (PS), and how each one's traffic is protected on
 * the air. [t3212]: the cell's own timer, which holds for calls unless the network gave the phone another.
 */
@Composable
internal fun CallAndDataCard(sim: ResolvedSim, rat: Rat, agreed: Map<CoreDomain, NetworkTerms>?, t3212: String?, network: AndroidNetwork?) {
    Spacer(Modifier.height(10.dp))
    Card { RegistrationLines(RegistrationFacts.of(sim, rat, agreed, network, t3212), rat) }
}

@Composable
private fun RegistrationLines(facts: RegistrationFacts, rat: Rat) {
    TitleChip("Registration & Security", ModemInk.second)
    val main = facts.main
    val data = facts.data
    if (data == null) {
        Facts("Registration", main.state, "Periodic Update", main.periodic, inks = listOf(main.stateInk()))
        RejectCause("Reject Cause", main)
        NetworkSelection(facts.manual)
        Facts("RRC Cipher / Integrity", main.radio, "NAS Cipher / Integrity", main.nas, inks = listOf(protectedInk(main.radioOpen), protectedInk(main.nasOpen)))
    } else {
        Facts("CS Registration", main.state, "PS Registration", data.state, inks = listOf(main.stateInk(), data.stateInk()))
        RejectCause("CS Reject Cause", main)
        RejectCause("PS Reject Cause", data)
        NetworkSelection(facts.manual)
        Facts("CS Periodic Update", main.periodic, "PS Periodic Update", data.periodic)
        val what = if (rat == Rat.WCDMA) "Cipher / Integrity" else "Cipher"
        Facts("CS $what", main.radio, "PS $what", data.radio, inks = listOf(protectedInk(main.radioOpen), protectedInk(data.radioOpen)))
    }
    val equivalent = facts.equivalent.takeIf { it.isNotEmpty() }?.joinToString(", ")
    Reveal(equivalent != null) { WrappingFact("Equivalent PLMNs", held(equivalent)) }
    Spacer(Modifier.height(4.dp))
}

/**
 * NR beside LTE and the ways a call may go, under its title: the ways over 2G / 3G only where there is none over IMS,
 * the emergency bearer only where the network has none. [standalone]: on 5G SA nothing is said of EN-DC.
 */
@Composable
internal fun ServiceFacts(services: NetworkServices?, standalone: Boolean) {
    TitleChip("5G & Calls", ModemInk.second)
    val vops = yes(services?.vops)
    val imsVoice = yes(services?.imsVoice)
    if (standalone) Facts("VoPS", vops, "IMS Voice", imsVoice)
    else Facts(
        "EN-DC", endcText(services?.endc), "DCNR", dcnrText(services?.dcnrRestricted), "VoPS", vops, "IMS Voice", imsVoice,
        inks = listOf(null, settling(if (services?.dcnrRestricted == true) LevelSteps.poor else ModemInk.value)),
    )
    val fallback = services?.fallbackInUse
    val noEmergency = services?.emergency == false
    val shown = fallback != null || noEmergency
    val way = held(fallback)
    val columns = held(((fallback != null) to noEmergency).takeIf { shown })
    Reveal(shown) {
        AnimatedContent(
            columns,
            transitionSpec = {
                fadeIn(tween(SHAPE_IN_MS, delayMillis = SHAPE_IN_DELAY_MS)) togetherWith fadeOut(tween(SHAPE_OUT_MS)) using SizeTransform(clip = false)
            },
            label = "call-ways",
        ) { at ->
            val ink = settling(if (way == CsFallback.REFUSED) LevelSteps.poor else ModemInk.value)
            when {
                at == null -> Unit
                at.first && at.second -> Facts("CS Fallback", way?.text, "Emergency Bearer", "No", inks = listOf(ink))
                at.first -> Facts("CS Fallback", way?.text, null, null, inks = listOf(ink))
                else -> Facts("Emergency Bearer", "No", null, null)
            }
        }
    }
    val cause = services?.fallbackCause?.takeIf { fallback == CsFallback.REFUSED }
    Reveal(cause != null) { WrappingFact("CS Reject Cause", held(cause), LevelSteps.poor) }
}

private val CsFallback.text: String get() = when (this) {
    CsFallback.YES -> "Yes"
    CsFallback.SMS_ONLY -> "SMS only"
    CsFallback.REFUSED -> "Refused"
    CsFallback.NO -> "No"
}

/** Said only of a network chosen by hand: the phone then looks for no other. */
@Composable
private fun NetworkSelection(manual: Boolean) {
    Reveal(manual) { Facts("Network Selection", "Manual", null, null) }
}

@Composable
private fun CoreRegistration.stateInk(): Color = settling(if (refused) LevelSteps.poor else ModemInk.value)

@Composable
private fun protectedInk(open: Boolean): Color = settling(if (open) LevelSteps.bad else ModemInk.value)

/** Why the network refused, folded away without a refusal in force. */
@Composable
private fun RejectCause(label: String, core: CoreRegistration) {
    Reveal(core.cause != null) { WrappingFact(label, held(core.cause), LevelSteps.poor) }
}

/** A value that may take several lines, where [Facts] would shrink it into one. */
@Composable
private fun WrappingFact(label: String, value: String?, ink: Color? = null) {
    Column(
        Modifier.fillMaxWidth().animateContentSize(tween(200)).padding(horizontal = 12.dp, vertical = 5.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(label, style = AppType.px11, color = appColors.mutedForeground)
        Box(Modifier.heightIn(min = 22.dp), contentAlignment = Alignment.Center) {
            Text(value.orEmpty(), style = TableNumber, color = ink ?: ModemInk.value, textAlign = TextAlign.Center)
        }
    }
}

/** The base station's network under the SIM's own ("MOCN 262 / 01"), where it is another operator's. */
@Composable
internal fun HostNetworkLine(cell: RadioCell) {
    val host = cell.hostNetwork(PlmnNames.ready)?.let { "MOCN ${it.replace("-", " / ")}" }
    Reveal(host != null) {
        Text(held(host).orEmpty(), Modifier.fillMaxWidth(), style = AppType.px11, color = appColors.mutedForeground, textAlign = TextAlign.Center)
    }
}

/**
 * An LTE cell's TDD frame and the connection's ACK/NACK [mode], [shown] on TDD bands only: dashes until the cell's SIB1
 * was read, and for the mode without a connection.
 */
@Composable
internal fun LteTddFacts(shown: Boolean, tdd: LteTdd?, mode: TddAckNack?) {
    // Kept only while the lines fold away: another TDD cell must not show the last one's values.
    val last = remember { mutableStateOf(tdd to mode) }
    if (shown) last.value = tdd to mode
    Reveal(shown) {
        val (frame, ackNack) = last.value
        Facts("TDD Config UL/DL", frame?.configName, "TDD ACK/NACK Mode", ackNack?.title)
        Facts("TDD Period", frame?.let { "${it.periodMs} ms" }, "TDD SSF Pattern", frame?.specialName)
    }
}

/** [value], or the last one there was: a line keeps its text while it folds away. */
@Composable
private fun <T : Any> held(value: T?): T? {
    val last = remember { mutableStateOf(value) }
    if (value != null) last.value = value
    return last.value
}

@Composable
private fun settling(ink: Color): Color = animateColorAsState(ink, tween(200), label = "ink").value
