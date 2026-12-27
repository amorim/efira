package com.efira.app.modem

import com.efira.app.ui.modem.onlySlot
import com.efira.app.ui.modem.switchSlots
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Parses `service call` output (Pixel 9, Android 17 beta). */
class SimControlTest {
    @Test
    fun oneLine() {
        // ISub.getDefaultDataSubId: no exception, sub 24.
        assertEquals(listOf(0, 24), SimControl.parcelWords("Result: Parcel(\t00000000 00000018   '........')"))
        // A void call.
        assertEquals(listOf(0), SimControl.parcelWords("Result: Parcel(\t00000000    '....')"))
    }

    @Test
    fun theProfilesTheHelperLists() {
        assertEquals(SimControl.Esim(2, 1, 0, 1, true, "vf unlim"), SimControl.esimOf("esim|2|1|0|1|0|1|vf unlim"))
        // Inactive profile with applications disabled; the name contains the separator.
        assertEquals(SimControl.Esim(5, 1, -1, -1, false, "a|b"), SimControl.esimOf("esim|5|1|-1|-1|0|0|a|b"))
        assertNull(SimControl.esimOf("esim|7|1|0|1|1|1|Satellite"))
        assertNull(SimControl.esimOf("error|SecurityException: no"))
        assertNull(SimControl.esimOf(""))
    }

    @Test
    fun notAnAnswer() {
        assertNull(SimControl.parcelWords("service: Service isub does not exist"))
    }

    @Test
    fun exceptionOverLinesWithAQuote() {
        // setUiccApplicationsEnabled(true, 99999): IllegalArgumentException (-3); "doesn't" adds a quote to the text.
        val out = """
            Result: Parcel(
            0x00000000: fffffffd 00000043 00650073 00550074 '....C...s.e.t.U.'
            0x00000010: 00630069 00410063 00700070 0069006c 'i.c.c.A.p.p.l.i.'
            0x00000020: 00610063 00690074 006e006f 00450073 'c.a.t.i.o.n.s.E.'
            0x00000030: 0061006e 006c0062 00640065 0020003a 'n.a.b.l.e.d.:. .'
            0x00000040: 00750053 00730062 00720063 00700069 'S.u.b.s.c.r.i.p.'
            0x00000050: 00690074 006e006f 00640020 0065006f 't.i.o.n. .d.o.e.'
            0x00000060: 006e0073 00740027 00650020 00690078 's.n.'.t. .e.x.i.'
            0x00000070: 00740073 0020002e 00750073 00490062 's.t... .s.u.b.I.'
            0x00000080: 003d0064 00390039 00390039 00000039 'd.=.9.9.9.9.9...'
            0x00000090: 00000000                            '....            ')
        """.trimIndent()
        val words = SimControl.parcelWords(out)!!
        assertEquals(37, words.size)
        assertEquals(-3, words[0])
        assertEquals("setUiccApplicationsEnabled: Subscription doesn't exist. subId=99999", SimControl.exceptionMessage(words))
    }

    /** A clock that moves a second with each question. */
    private fun awaited(vararg answers: Boolean?): Pair<SimControl.Registration, Int> = runBlocking {
        var asked = 0
        val now = SimControl.awaitRegistration(60_000, 0, { asked * 1_000L }) { answers[asked.coerceAtMost(answers.lastIndex)].also { asked++ } }
        now to asked
    }

    @Test
    fun waitsUntilTheSimIsRegistered() {
        assertEquals(SimControl.Registration.Back(1_000) to 1, awaited(true))
        assertEquals(SimControl.Registration.Back(4_000) to 4, awaited(false, false, false, true))
        // Given up at the end of the wait, not before.
        assertEquals(SimControl.Registration.Away to 60, awaited(false))
        // Android doesn't say: no use in waiting.
        assertEquals(SimControl.Registration.Unknown to 1, awaited(null))
    }

    @Test
    fun aCallIsWaitedOut() = runBlocking {
        // Whether the change is still wanted is asked only once the call is over.
        fun held(vararg calls: Boolean, still: Boolean): List<Any> = runBlocking {
            var asked = 0
            var overAt = -1
            val wanted = SimControl.afterCall(0, { calls[asked++] }) { overAt = asked; still }
            listOf(wanted, overAt)
        }
        assertEquals(listOf(true, 1), held(false, still = true))
        assertEquals(listOf(true, 4), held(true, true, true, false, still = true))
        assertEquals(listOf(false, 2), held(true, false, still = false))
    }

    @Test
    fun readsTheServiceStateFromTheRegistry() {
        // Android 12: SIM 1 detached from packet data, SIM 2's radio off.
        val dump = """
              Phone Id=0
                mServiceState={mVoiceRegState=0(IN_SERVICE), mDataRegState=1(OUT_OF_SERVICE), mChannelNumber=1600, duplexMode()=1, mCellBandwidths=[20000]}
              Phone Id=1
                mServiceState={mVoiceRegState=3(POWER_OFF), mDataRegState=3(POWER_OFF), mChannelNumber=-1, duplexMode()=0, mCellBandwidths=[]}
        """
        assertEquals(SimControl.Service(voice = 0, data = 1), SimControl.serviceOf(dump, 0))
        assertEquals(SimControl.Service(voice = 3, data = 3), SimControl.serviceOf(dump, 1))
        assertNull(SimControl.serviceOf(dump, 2))
        // No state for the slot: not the next one's.
        assertNull(SimControl.serviceOf("  Phone Id=0\n    mCallState=0\n  Phone Id=1\n    mServiceState={mVoiceRegState=0(IN_SERVICE), mDataRegState=0(IN_SERVICE)}", 0))
        assertNull(SimControl.serviceOf("", 0))
    }

    @Test
    fun theSwitchNeedsTwoSims() {
        fun sim(slot: Int, enabled: Boolean) = SimControl.PhoneSim(slot, slot + 1, "", embedded = false, data = false, dataOn = false, enabled = enabled)
        assertEquals(listOf(0, 1), switchSlots(listOf(1, 0), emptyList()))
        // A turned-off SIM counts, one that is on but not read doesn't.
        assertEquals(listOf(0, 1), switchSlots(listOf(0), listOf(sim(0, true), sim(1, false))))
        assertEquals(emptyList<Int>(), switchSlots(listOf(0), listOf(sim(0, true), sim(1, true))))
        assertEquals(emptyList<Int>(), switchSlots(listOf(0), listOf(sim(0, true))))
        // Nothing read: no switch at all.
        assertEquals(emptyList<Int>(), switchSlots(emptyList(), listOf(sim(0, false), sim(1, false))))
    }

    @Test
    fun theTitleOpensTheOnlySim() {
        fun sim(slot: Int, enabled: Boolean = true) = SimControl.PhoneSim(slot, slot + 1, "", embedded = false, data = false, dataOn = false, enabled = enabled)
        assertEquals(0, onlySlot(listOf(0), listOf(sim(0))))
        assertEquals(1, onlySlot(listOf(1), listOf(sim(0), sim(1))))
        // Nothing read, as with the modem silent: the phone's own.
        assertEquals(1, onlySlot(emptyList(), listOf(sim(1))))
        // The switch is there, with a turned-off SIM too.
        assertNull(onlySlot(listOf(0, 1), listOf(sim(0), sim(1))))
        assertNull(onlySlot(listOf(0), listOf(sim(0), sim(1, enabled = false))))
        // No phone permission, or a reading of a SIM the phone doesn't have.
        assertNull(onlySlot(listOf(0), emptyList()))
        assertNull(onlySlot(listOf(1), listOf(sim(0))))
    }
}
