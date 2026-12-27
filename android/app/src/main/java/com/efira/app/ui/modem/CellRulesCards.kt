package com.efira.app.ui.modem

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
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
import com.efira.app.modem.CellNetworks
import com.efira.app.modem.CellRules
import com.efira.app.modem.CoreDomain
import com.efira.app.modem.LteTdd
import com.efira.app.modem.NetworkTerms
import com.efira.app.modem.PlmnNames
import com.efira.app.modem.Protection
import com.efira.app.modem.RadioCell
import com.efira.app.modem.Rat
import com.efira.app.modem.RegistrationOutcome
import com.efira.app.modem.ResolvedSim
import com.efira.app.modem.TddAckNack
import com.efira.app.modem.hostNetwork
import com.efira.app.modem.qc.DiagCarrier
import com.efira.app.ui.filters.Reveal
import com.efira.app.ui.settings.Card
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import kotlin.math.roundToInt

/**
 * What the primary [cell] broadcasts about using it ([rules]) and what the SIM and its network [agreed] on.
 * Dashes until the signalling that names a value was read; what most cells and networks leave out has a line only when
 * it is there.
 */
@Composable
internal fun CellRulesCards(sim: ResolvedSim, cell: RadioCell, rules: CellRules?, agreed: Map<CoreDomain, NetworkTerms>?) {
    Spacer(Modifier.height(10.dp))
    Card {
        TitleChip("Cell Parameters", ModemInk.second)
        Facts(
            "Min RSRP", rules?.minLevel?.let(::dbm), "Margin", rules?.margin(cell.rsrp)?.let(::db),
            // Without p-Max the phone's own power class is the limit (36.331, 38.331).
            "P-Max", rules?.maxPower?.let(::dbm) ?: "UE max".takeIf { rules?.selection == true },
        )
        val quality = rules?.leastQuality(cell.rat)
        Reveal(quality != null) {
            val least = held(quality)
            Facts("Min RSRQ", least?.let { db(it.toDouble()) }, "RSRQ Margin", cell.rsrq?.let { own -> least?.let { db(own - it) } })
        }
        val own = ownPower(sim, cell)
        Facts(
            "RS Power", (rules?.referencePower ?: own?.rsPower?.roundToInt())?.let(::dbm),
            "Path Loss", (rules?.pathLoss(cell.rsrp) ?: own?.pathloss)?.let(::db),
            "Idle Own Ch.", searchText(rules, rules?.searchOwnBelow), "Idle Other Ch.", searchText(rules, rules?.searchOthersBelow),
        )
        val context = LocalContext.current
        val barring = rules?.barring?.takeIf { it.isNotEmpty() }?.joinToString("\n") { factText(context, it) }
        Reveal(barring != null) { WrappingFact("Access Barring", held(barring), LevelSteps.poor) }
        val listed = rules?.networks?.filterNot(CellNetworks::isReserved)?.takeIf { it.size > 1 }?.let { networksText(it, rules.networks.first(), PlmnNames.ready) }
        Reveal(listed != null) { WrappingFact("Shared PLMNs", held(listed)) }
        Spacer(Modifier.height(4.dp))
    }
    Spacer(Modifier.height(10.dp))
    Card {
        TitleChip("Registration & Security", ModemInk.second)
        val core = if (cell.rat == Rat.NR) CoreDomain.FIVE_GS else CoreDomain.EPS
        val terms = agreed?.get(core)
        val state = registrationOf(sim, cell.rat, terms)
        val registered = terms?.registered
        Facts(
            "Registration", state?.text, "Periodic Update", registered?.periodic?.let(::periodText),
            inks = listOf(state.ink()),
        )
        RejectCause("Reject Cause", state, terms)
        Facts(
            "RRC Cipher / Integrity", terms?.radio?.let { protectionText(it, core) }, "NAS Cipher / Integrity", terms?.core?.let { protectionText(it, core) },
            inks = listOf(terms?.radio.ink(), terms?.core.ink()),
        )
        EquivalentNetworks(registered)
        Spacer(Modifier.height(4.dp))
    }
}

/**
 * The SIM's registrations on 2G or 3G, for calls (CS) and for data (PS), and how each one's traffic is protected on
 * the air. [t3212]: the cell's own timer, which holds for calls unless the network gave the phone another.
 */
@Composable
internal fun CallAndDataCard(sim: ResolvedSim, rat: Rat, agreed: Map<CoreDomain, NetworkTerms>?, t3212: String?) {
    val umts = rat == Rat.WCDMA
    val callCore = if (umts) CoreDomain.UMTS_CS else CoreDomain.GSM_CS
    val dataCore = if (umts) CoreDomain.UMTS_PS else CoreDomain.GSM_PS
    val calls = agreed?.get(callCore)
    val data = agreed?.get(dataCore)
    Spacer(Modifier.height(10.dp))
    Card {
        TitleChip("Registration & Security", ModemInk.second)
        val callState = registrationOf(sim, rat, calls)
        val dataState = registrationOf(sim, rat, data)
        Facts("CS Registration", callState?.text, "PS Registration", dataState?.text, inks = listOf(callState.ink(), dataState.ink()))
        RejectCause("CS Reject Cause", callState, calls)
        RejectCause("PS Reject Cause", dataState, data)
        Facts(
            "CS Periodic Update", calls?.registered?.let { it.periodic ?: t3212 }?.let(::periodText),
            "PS Periodic Update", data?.registered?.periodic?.let(::periodText),
        )
        // 2G protects no integrity.
        val what = if (umts) "Cipher / Integrity" else "Cipher"
        fun shown(terms: NetworkTerms?, core: CoreDomain) = terms?.radio?.let { if (umts) protectionText(it, core) else it.ciphering?.let(core::nameOf) }
        Facts("CS $what", shown(calls, callCore), "PS $what", shown(data, dataCore), inks = listOf(calls?.radio.ink(), data?.radio.ink()))
        EquivalentNetworks(data?.registered ?: calls?.registered)
        Spacer(Modifier.height(4.dp))
    }
}

private val NetworkTerms.registered: NetworkTerms? get() = takeIf { it.outcome == RegistrationOutcome.REGISTERED }

@Composable
private fun RegistrationState?.ink(): Color = settling(if (this?.refused == true) LevelSteps.poor else ModemInk.value)

@Composable
private fun Protection?.ink(): Color = settling(if (this?.open == true) LevelSteps.bad else ModemInk.value)

/** Why the network refused, folded away without a refusal in force. */
@Composable
private fun RejectCause(label: String, state: RegistrationState?, terms: NetworkTerms?) {
    val cause = terms?.cause?.takeIf { state?.refused == true && terms.outcome == RegistrationOutcome.REJECTED }
    Reveal(cause != null) { WrappingFact(label, held(cause), LevelSteps.poor) }
}

@Composable
private fun EquivalentNetworks(registered: NetworkTerms?) {
    val equivalent = registered?.equivalent?.takeIf { it.isNotEmpty() }?.joinToString(", ")
    Reveal(equivalent != null) { WrappingFact("Equivalent PLMNs", held(equivalent)) }
}

/**
 * The LTE [cell]'s carrier where the modem gives its own path loss and reference signal power, for uplink power control:
 * a phone already camped on the cell does not read SIB2 again. Null while the modem's carrier is another cell.
 */
internal fun ownPower(sim: ResolvedSim, cell: RadioCell): DiagCarrier? = if (cell.rat != Rat.LTE) null else
    sim.sim.diag?.carriers?.firstOrNull { it.slot == 0 && it.pathloss != null && it.pci == cell.pci && it.earfcn == cell.arfcn?.toLong() }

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

/** "262 / 01 Telekom · primary", a line for each of [networks]; [first] is the one the cell lists first. */
internal fun networksText(networks: List<String>, first: String, names: PlmnNames?): String = networks.joinToString("\n") { network ->
    listOfNotNull(network.replace("-", " / "), CellNetworks.nameOf(network, names)).joinToString(" ") + if (network == first) " · primary" else ""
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

/** The least RSRQ where it says something: the lowest code (−34 dB on LTE, −43 dB on NR) lets every level pass. */
internal fun CellRules.leastQuality(rat: Rat): Int? = minQuality?.takeIf { it > if (rat == Rat.NR) -43 else -34 }

/** True where the network turned ciphering or integrity off. */
private val Protection.open: Boolean get() = ciphering == 0 || integrity == 0

/** "AES / SNOW 3G", ciphering first; the number of an algorithm without a name. */
internal fun protectionText(protection: Protection, core: CoreDomain): String =
    listOf(protection.ciphering, protection.integrity).joinToString(" / ") { number -> number?.let { core.nameOf(it) ?: "$it" } ?: "–" }

/** Once the SIB is read, a cell without the threshold has the phone always measure. */
private fun searchText(rules: CellRules?, below: Int?): String? = below?.let { "< $it".replace('-', '−') } ?: "Always".takeIf { rules?.idle == true }

/** [refused]: the network gives no service, or only a limited one. */
internal class RegistrationState(val text: String, val refused: Boolean = false)

/**
 * The SIM's registration: limited service as the modem reports it, on LTE the modem's own EMM state (Qualcomm 0xB0EE,
 * TS 24.301 5.1.3.2), else how the last signalled registration went. The EMM state is LTE's alone: on 5G SA the modem
 * leaves it at its last value.
 */
internal fun registrationOf(sim: ResolvedSim, rat: Rat, terms: NetworkTerms?): RegistrationState? {
    if (sim.sim.limited) return RegistrationState("Limited service", refused = true)
    val emm = if (rat == Rat.LTE) sim.sim.diag?.nas?.emm else null
    return when (emm) {
        1 -> RegistrationState("Deregistered", refused = terms?.outcome == RegistrationOutcome.REJECTED)
        2 -> RegistrationState("Registering")
        3 -> RegistrationState("Registered")
        4 -> RegistrationState("Updating area")
        5 -> RegistrationState("Requesting service")
        else -> when (terms?.outcome) {
            RegistrationOutcome.REGISTERED -> RegistrationState("Registered")
            RegistrationOutcome.REJECTED -> RegistrationState("Rejected", refused = true)
            RegistrationOutcome.DEREGISTERED -> RegistrationState("Deregistered")
            null -> null
        }
    }
}

/** A periodic update's timer as the decoders write it; zero, "deactivated" and "no periodic updating" mean never. */
internal fun periodText(timer: String): String = if (timer == "deactivated" || timer == "no periodic updating" || timer.startsWith("0 ")) "Never" else timer

private fun dbm(value: Int): String = "$value dBm".replace('-', '−')

private fun db(value: Double): String = "${trim(value)} dB"
