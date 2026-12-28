package com.efira.app.ui.modem

import com.efira.app.modem.CellRole
import com.efira.app.modem.CellRules
import com.efira.app.modem.CoreDomain
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.NetworkTerms
import com.efira.app.modem.Protection
import com.efira.app.modem.RadioCell
import com.efira.app.modem.Rat
import com.efira.app.modem.Registration
import com.efira.app.modem.RegistrationOutcome
import com.efira.app.modem.ResolvedSim
import com.efira.app.modem.SimRadio
import com.efira.app.modem.leastQuality
import com.efira.app.modem.ownPower
import com.efira.app.modem.periodText
import com.efira.app.modem.protectionText
import com.efira.app.modem.qc.DiagCarrier
import com.efira.app.modem.qc.DiagNasState
import com.efira.app.modem.qc.DiagStats
import com.efira.app.modem.registrationOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** How the registration card words what the modem and the signalling say. */
class CellRulesCardsTest {
    private fun sim(emm: Int? = null, limited: Boolean = false) = ResolvedSim(
        SimRadio(1, 0, "", NetworkMode.NONE, emptyList(), diag = DiagStats(windowMs = 1_000, carriers = emptyList(), nr = emptyList(), nas = emm?.let { DiagNasState(emm = it) }), limited = limited),
        null, null, emptyList(), emptyList(),
    )

    private fun text(sim: ResolvedSim, rat: Rat, terms: NetworkTerms?) = registrationOf(sim, rat, terms)?.text

    @Test
    fun theEmmStateIsLtesAlone() {
        val rejected = NetworkTerms(outcome = RegistrationOutcome.REJECTED)
        assertEquals("Registered", text(sim(emm = 3), Rat.LTE, rejected))
        // On 5G SA the modem leaves it at the last LTE value.
        assertEquals("Rejected", text(sim(emm = 3), Rat.NR, rejected))
        assertNull(text(sim(emm = 3), Rat.NR, null))
        assertEquals("Deregistered", text(sim(), Rat.LTE, NetworkTerms(outcome = RegistrationOutcome.DEREGISTERED)))
    }

    @Test
    fun limitedServiceOverridesAnEarlierAccept() {
        val accepted = NetworkTerms(outcome = RegistrationOutcome.REGISTERED)
        assertEquals("Registered", text(sim(), Rat.NR, accepted))
        assertEquals("Limited service", text(sim(emm = 3, limited = true), Rat.NR, accepted))
    }

    @Test
    fun onlyARefusalIsMarked() {
        val rejected = NetworkTerms(outcome = RegistrationOutcome.REJECTED)
        assertTrue(registrationOf(sim(), Rat.LTE, rejected)!!.refused)
        assertTrue(registrationOf(sim(emm = 1), Rat.LTE, rejected)!!.refused)
        assertTrue(registrationOf(sim(limited = true), Rat.LTE, null)!!.refused)
        // The modem has registered since.
        assertFalse(registrationOf(sim(emm = 3), Rat.LTE, rejected)!!.refused)
        assertFalse(registrationOf(sim(emm = 1), Rat.LTE, null)!!.refused)
        assertFalse(registrationOf(sim(), Rat.NR, NetworkTerms(outcome = RegistrationOutcome.DEREGISTERED))!!.refused)
    }

    /** Android names roaming, and a registration from before the log; the signalling's refusals stand over it. */
    @Test
    fun androidFillsInTheRegistration() {
        val home = Registration(Registration.HOME)
        val away = Registration(Registration.ROAMING)
        val agreed = NetworkTerms(outcome = RegistrationOutcome.REGISTERED)
        assertEquals("Registered", registrationOf(sim(), Rat.LTE, agreed, home)?.text)
        assertEquals("Registered · Roaming", registrationOf(sim(), Rat.LTE, agreed, away)?.text)
        assertEquals("Registered · Roaming", registrationOf(sim(emm = 3), Rat.LTE, null, away)?.text)
        assertEquals("Registered", registrationOf(sim(), Rat.NR, null, home)?.text)
        assertNull(registrationOf(sim(), Rat.NR, null, Registration("Searching")))
        assertEquals("Rejected", registrationOf(sim(), Rat.LTE, NetworkTerms(outcome = RegistrationOutcome.REJECTED), away)?.text)
    }

    /** 2G and 3G have a registration for calls and one for data; LTE's own state says nothing of either. */
    @Test
    fun olderCoresGoByTheirOwnSignalling() {
        assertEquals("Rejected", text(sim(emm = 3), Rat.GSM, NetworkTerms(outcome = RegistrationOutcome.REJECTED)))
        assertEquals("Registered", text(sim(emm = 1), Rat.WCDMA, NetworkTerms(outcome = RegistrationOutcome.REGISTERED)))
        assertNull(text(sim(emm = 3), Rat.GSM, null))
    }

    @Test
    fun protectionIsCipheringThenIntegrity() {
        assertEquals("AES / SNOW 3G", protectionText(Protection(2, 1), CoreDomain.EPS))
        assertEquals("None / ZUC", protectionText(Protection(0, 3), CoreDomain.FIVE_GS))
        assertEquals("5 / –", protectionText(Protection(5, null), CoreDomain.EPS))
        assertEquals("KASUMI / SNOW 3G", protectionText(Protection(1, 2), CoreDomain.UMTS_CS))
    }

    @Test
    fun theModemsOwnPathLossIsTheLteCellsAlone() {
        val carrier = DiagCarrier(0, 2850, 494, 7, 20.0, 2, -98.0, -10.0, 12.0, 0, 0.0, null, null, null, null, null, null, null, null, null, pathloss = 115.6, rsPower = 18.0)
        fun sim(vararg carriers: DiagCarrier) =
            ResolvedSim(SimRadio(1, 0, "", NetworkMode.LTE, emptyList(), diag = DiagStats(windowMs = 1_000, carriers = carriers.toList(), nr = emptyList())), null, null, emptyList(), emptyList())
        val cell = RadioCell(rat = Rat.LTE, role = CellRole.PRIMARY, pci = 494, arfcn = 2850)
        assertEquals(115.6, ownPower(sim(carrier), cell)?.pathloss)
        // Right after a handover the modem's figures may still be the last cell's.
        assertNull(ownPower(sim(carrier), cell.copy(pci = 238)))
        assertNull(ownPower(sim(carrier), cell.copy(arfcn = 100)))
        assertNull(ownPower(sim(carrier), cell.copy(rat = Rat.NR)))
        // Qualcomm gives none.
        assertNull(ownPower(sim(carrier.copy(pathloss = null, rsPower = null)), cell))
    }

    @Test
    fun theLowestQualityIsNoLimit() {
        assertNull(CellRules().leastQuality(Rat.LTE))
        assertNull(CellRules(minQuality = -34).leastQuality(Rat.LTE))
        assertEquals(-34, CellRules(minQuality = -34).leastQuality(Rat.NR))
        assertNull(CellRules(minQuality = -43).leastQuality(Rat.NR))
        assertEquals(-18, CellRules(minQuality = -18).leastQuality(Rat.LTE))
    }

    @Test
    fun aTimerOfZeroOrTurnedOffIsNever() {
        assertEquals("54 min", periodText("54 min"))
        assertEquals("Never", periodText("0 s"))
        assertEquals("Never", periodText("deactivated"))
        assertEquals("Never", periodText("no periodic updating"))
    }
}
