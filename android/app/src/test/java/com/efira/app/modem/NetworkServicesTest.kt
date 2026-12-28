package com.efira.app.modem

import com.efira.app.modem.qc.ImsVoiceLog
import com.efira.app.modem.qc.ShellLogs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The network's own word, then Android's ([NetworkServices]). */
class NetworkServicesTest {
    private val android = AndroidSide(AndroidNetwork(endc = true, dcnrRestricted = false, vops = true, emergencyBearer = true, imsVoice = true))
    private val agreed = NetworkTerms(
        outcome = RegistrationOutcome.REGISTERED, voice = false, emergency = false, dcnrRestricted = true, fallback = CsFallback.REFUSED, fallbackCause = "18 (CS domain not available)",
    )

    @Test
    fun theSignallingComesFirst() {
        val told = NetworkServices.of(true, false, agreed, android)
        assertEquals(NetworkServices(false, true, false, true, false, CsFallback.REFUSED, "18 (CS domain not available)"), told)
        // An accept that leaves a field out, and a registration no longer held, leave it to Android.
        assertEquals(false, NetworkServices.of(true, null, agreed.copy(dcnrRestricted = null), android).dcnrRestricted)
        assertEquals(NetworkServices(null, false, true, true, true), NetworkServices.of(true, null, agreed.copy(outcome = RegistrationOutcome.REJECTED), android))
        assertEquals(NetworkServices(), NetworkServices.of(true, null, null, null))
    }

    @Test
    fun on5gSaThereIsNoLteToSpeakOf() {
        assertEquals(NetworkServices(vops = false, imsVoice = true, emergency = false), NetworkServices.of(false, true, agreed, android))
    }

    @Test
    fun theFallbackMattersWithoutImsCalls() {
        val yes = agreed.copy(voice = true, fallback = CsFallback.YES)
        assertNull(NetworkServices.of(true, null, yes, android).fallbackInUse)
        assertEquals(CsFallback.YES, NetworkServices.of(true, null, yes, AndroidSide(imsTold = true)).fallbackInUse)
        assertEquals(CsFallback.YES, NetworkServices.of(true, null, yes.copy(voice = false), android).fallbackInUse)
        // Nothing says calls are impossible over IMS.
        assertNull(NetworkServices.of(true, null, yes.copy(voice = null), null).fallbackInUse)
    }

    @Test
    fun imsVoiceIsKnownOnceAsked() {
        fun read(voice: ImsVoice?, told: Boolean) = (ShellLogs.log(ShellLogs.imsVoice(1, 2, 1, voice, told)) as ImsVoiceLog).let { it.voice to it.told }
        assertEquals(ImsVoice.LTE to true, read(ImsVoice.LTE, true))
        assertEquals(null to true, read(null, true))
        assertEquals(null to false, read(null, false))
        assertEquals(false, AndroidSide(imsTold = true).imsVoice)
        assertEquals(true, AndroidSide(ims = ImsVoice.WIFI, imsTold = true).imsVoice)
        assertNull(AndroidSide().imsVoice)
    }
}
