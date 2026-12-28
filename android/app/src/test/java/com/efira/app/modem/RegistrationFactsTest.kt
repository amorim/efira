package com.efira.app.modem

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The card «Registration & Security» in words ([RegistrationFacts]). */
class RegistrationFactsTest {
    private val sim = ResolvedSim(SimRadio(1, 0, "", NetworkMode.LTE, emptyList()), null, null, emptyList(), emptyList())
    private val home = Registration(Registration.HOME)
    private val away = Registration(Registration.ROAMING)
    private val registered = RegistrationOutcome.REGISTERED

    @Test
    fun oneRegistrationOnLteAnd5g() {
        val agreed = mapOf(
            CoreDomain.EPS to NetworkTerms(Protection(2, 2), Protection(0, 1), registered, periodic = "54 min", equivalent = listOf("262-07")),
            CoreDomain.FIVE_GS to NetworkTerms(outcome = RegistrationOutcome.REJECTED, cause = "11 (PLMN not allowed)", periodic = "22 min", equivalent = listOf("262-01")),
        )
        assertEquals(
            RegistrationFacts(
                CoreRegistration("Registered · Roaming", periodic = "54 min", radio = "AES / AES", nas = "None / SNOW 3G", nasOpen = true),
                manual = true, equivalent = listOf("262-07"),
            ),
            RegistrationFacts.of(sim, Rat.LTE, agreed, AndroidNetwork(voice = home, data = away, manual = true)),
        )
        // What a refused registration had agreed on no longer holds.
        assertEquals(
            RegistrationFacts(CoreRegistration("Rejected", refused = true, cause = "11 (PLMN not allowed)")),
            RegistrationFacts.of(sim, Rat.NR, agreed, null),
        )
    }

    @Test
    fun callsAndDataApartOnOlderNetworks() {
        val agreed = mapOf(
            CoreDomain.UMTS_CS to NetworkTerms(Protection(1, 1), outcome = RegistrationOutcome.REJECTED, cause = "17 (network failure)"),
            CoreDomain.UMTS_PS to NetworkTerms(Protection(1, 2), outcome = registered, periodic = "0 s", equivalent = listOf("262-02")),
            CoreDomain.GSM_CS to NetworkTerms(Protection(0, null), outcome = registered),
            CoreDomain.GSM_PS to NetworkTerms(Protection(3, null), outcome = registered, periodic = "54 min"),
        )
        assertEquals(
            RegistrationFacts(
                CoreRegistration("Rejected", refused = true, cause = "17 (network failure)", radio = "KASUMI / KASUMI"),
                CoreRegistration("Registered", periodic = "Never", radio = "KASUMI / SNOW 3G"), equivalent = listOf("262-02"),
            ),
            RegistrationFacts.of(sim, Rat.WCDMA, agreed, AndroidNetwork(voice = away, data = home), t3212 = "60 min"),
        )
        // The cell's timer is for calls alone, and 2G protects no integrity.
        assertEquals(
            RegistrationFacts(
                CoreRegistration("Registered", periodic = "60 min", radio = "None", radioOpen = true),
                CoreRegistration("Registered", periodic = "54 min", radio = "GEA/3"),
            ),
            RegistrationFacts.of(sim, Rat.GSM, agreed, null, t3212 = "60 min"),
        )
    }

    @Test
    fun nothingIsSaidOfWhatIsNotKnown() {
        assertEquals(RegistrationFacts(CoreRegistration()), RegistrationFacts.of(sim, Rat.LTE, null, null))
        assertEquals(RegistrationFacts(CoreRegistration(), CoreRegistration()), RegistrationFacts.of(sim, Rat.GSM, null, null, "60 min"))
        // Android's word is a registration from before the log.
        assertEquals("Registered", RegistrationFacts.of(sim, Rat.NR, null, AndroidNetwork(voice = home)).main.state)
        assertNull(RegistrationFacts.of(sim, Rat.WCDMA, null, AndroidNetwork(voice = home)).data!!.state)
    }
}
