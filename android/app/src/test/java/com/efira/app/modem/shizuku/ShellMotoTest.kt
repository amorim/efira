package com.efira.app.modem.shizuku

import com.efira.app.modem.CellRole
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RadioCell
import com.efira.app.modem.RadioSnapshot
import com.efira.app.modem.Rat
import com.efira.app.modem.Reading
import com.efira.app.modem.SimRadio
import com.efira.app.modem.SourceKind
import com.efira.app.modem.SpeechCodecs
import com.efira.app.modem.qc.DiagStats
import com.efira.app.modem.qc.SourceTotals
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShellMotoTest {
    /** The service's LteData parcel as it comes: public fields of those names. */
    @Suppress("unused")
    private class LteData(@JvmField val dlChannel: Int, @JvmField val txPower: Int, @JvmField val cellId: Int = 0x1234567) {
        @JvmField val rsrp = -1
        @JvmField val band: Byte = 3
    }

    private class Service(var answer: (Int) -> Pair<MotoLte?, String?>) : MotoLteSource {
        val asked = ArrayList<Int>()
        var rrc: String? = "Connected"
        var codec: String? = null
        override fun reach(): String? = null
        override fun lteData(subId: Int): Pair<MotoLte?, String?> {
            asked += subId
            return answer(subId)
        }
        override fun lteRrcState(subId: Int): String? = rrc
        override fun speechCodec(subId: Int): String? = codec
        override fun close() = Unit
    }

    private var now = 1_000_000L

    private fun sim(slot: Int, subId: Int, rat: Rat, arfcn: Int, diag: DiagStats? = null) =
        SimRadio(subId, slot, "X", if (rat == Rat.LTE) NetworkMode.LTE else NetworkMode.NR_SA, listOf(RadioCell(rat, CellRole.PRIMARY, pci = 1, arfcn = arfcn)), diag = diag)

    private fun reading(vararg sims: SimRadio) = Reading.Cells(RadioSnapshot(SourceKind.SHIZUKU, now, sims.toList()))

    private fun ShellMoto.shown(vararg sims: SimRadio = arrayOf(sim(0, 2, Rat.LTE, 1700))) = apply(reading(*sims)).snapshot.sims

    @Test
    fun theParcelIsReadByItsFields() {
        assertEquals(MotoLte(1700, 0x1234567, 123), MotoLte.of(LteData(1700, 123)))
        assertEquals(-46, MotoLte.of(LteData(1700, -46))!!.txPower)
        assertNull(MotoLte.of(LteData(1700, 0))!!.txPower)
        assertEquals(0, MotoLte.of(LteData(0, 123))!!.dlChannel)
        assertNull(MotoLte.of(LteData(-1, 123)))
        assertNull(MotoLte.of("something else"))
    }

    @Test
    fun thePowerIsShownOnceItsUnitIsKnown() {
        var raw = 10
        val moto = ShellMoto(Service { MotoLte(1700, null, raw) to null }, { now })
        moto.observe(reading(sim(0, 2, Rat.LTE, 1700)))
        moto.round()
        // 10 may be dBm or tenths of it.
        assertNull(moto.shown().single().diag!!.totals)
        assertEquals("Connected", moto.shown().single().diag!!.lteRrcState)
        raw = 187
        moto.round()
        assertEquals(18.7, moto.shown().single().diag!!.totals!!.lteTxPower!!, 1e-9)
        raw = 10
        moto.round()
        assertEquals(1.0, moto.shown().single().diag!!.totals!!.lteTxPower!!, 1e-9)
        assertTrue(moto.report().contains("txPower 187"))
    }

    @Test
    fun aSimServedOnLteGetsItsStateOnlyForItsOwnCell() {
        val service = Service { MotoLte(1700, null, 125) to null }
        val moto = ShellMoto(service, { now })
        moto.observe(reading(sim(0, 2, Rat.LTE, 1700), sim(1, 5, Rat.NR, 632448)))
        assertTrue(moto.round())
        // Only the SIM on LTE is asked.
        assertEquals(listOf(2), service.asked)
        val shown = moto.shown(sim(0, 2, Rat.LTE, 1700), sim(1, 5, Rat.NR, 632448))
        assertEquals(12.5, shown[0].diag!!.totals!!.lteTxPower!!, 1e-9)
        assertFalse(shown[0].diag!!.ratesMeasured)
        assertNull(shown[1].diag)
        // Moved to another cell: the figure is not its.
        assertNull(moto.shown(sim(0, 2, Rat.LTE, 6300)).single().diag)
    }

    @Test
    fun aFigureForAnotherCellOrAStaleOneIsNotShown() {
        val service = Service { MotoLte(6300, null, 100) to null }
        val moto = ShellMoto(service, { now })
        moto.observe(reading(sim(0, 2, Rat.LTE, 1700)))
        moto.round()
        assertFalse(moto.hasFresh(now))
        service.answer = { MotoLte(1700, null, 100) to null }
        moto.round()
        assertTrue(moto.hasFresh(now))
        now += ShellMoto.FRESH_MS + 1
        assertFalse(moto.hasFresh(now))
        assertNull(moto.shown().single().diag)
    }

    @Test
    fun anIdleSimHasAStateAndNoPower() {
        assertEquals(listOf("Idle", null, "Connected", "Idle", null, null), listOf(0, 1, 2, 3, 255, null).map(MotorolaService::rrcState))
        val service = Service { MotoLte(1700, null, 100) to null }
        val moto = ShellMoto(service, { now })
        moto.observe(reading(sim(0, 2, Rat.LTE, 1700)))
        moto.round()
        service.rrc = "Idle"
        moto.round()
        assertEquals("Idle", moto.shown().single().diag!!.lteRrcState)
        assertNull(moto.shown().single().diag!!.totals)
        // Not known: the power stands alone.
        service.rrc = null
        moto.round()
        assertNull(moto.shown().single().diag!!.lteRrcState)
        assertEquals(10.0, moto.shown().single().diag!!.totals!!.lteTxPower!!, 1e-9)
    }

    @Test
    fun aFigureTakenWhileTheReadingWasMadeIsFresh() {
        val moto = ShellMoto(Service { MotoLte(1700, null, 100) to null }, { now + 40 })
        moto.observe(reading(sim(0, 2, Rat.LTE, 1700)))
        moto.round()
        assertTrue(moto.hasFresh(now))
        assertEquals("Connected", moto.shown().single().diag!!.lteRrcState)
    }

    @Test
    fun anotherSourceKeepsItsOwn() {
        val moto = ShellMoto(Service { MotoLte(1700, null, 100) to null }, { now })
        moto.observe(reading(sim(0, 2, Rat.LTE, 1700)))
        moto.round()
        val full = reading(sim(0, 2, Rat.LTE, 1700, DiagStats(1_000L, emptyList())))
        assertTrue(moto.apply(full) === full)
        val partial = DiagStats(1_000L, emptyList(), ratesMeasured = false, totals = SourceTotals(lteDown = 5.0, lteTxPower = 3.0))
        val shown = moto.shown(sim(0, 2, Rat.LTE, 1700, partial)).single().diag!!
        assertEquals(SourceTotals(lteDown = 5.0, lteTxPower = 3.0), shown.totals)
        assertEquals("Connected", shown.lteRrcState)
    }

    @Test
    fun theCodecIsAskedForWhileACallIsOn() {
        assertEquals(listOf(null, "AMR", "AMR-WB", null, "EVS-SWB"), listOf(0, 1, 2, 3, 19).map(MotorolaService::codec))
        val service = Service { MotoLte(1700, null, 10) to null }.apply { codec = "EVS-SWB" }
        var calling = emptySet<Int>()
        val moto = ShellMoto(service, { now }, { calling })
        moto.observe(reading(sim(0, 2, Rat.LTE, 1700), sim(1, 5, Rat.LTE, 1500)))
        moto.round()
        assertNull(moto.shown().single().diag!!.speech)
        calling = setOf(0)
        moto.round()
        val shown = moto.shown(sim(0, 2, Rat.LTE, 1700), sim(1, 5, Rat.LTE, 1500))
        assertEquals(SpeechCodecs("EVS-SWB", "EVS-SWB"), shown[0].diag!!.speech)
        assertNull(shown[1].diag?.speech)
    }

    @Test
    fun aServiceThatKeepsGivingNothingIsLeftAlone() {
        val moto = ShellMoto(Service { null to "SecurityException: no" }.apply { rrc = null }, { now })
        moto.observe(reading(sim(0, 2, Rat.LTE, 1700)))
        repeat(ShellMoto.GIVE_UP - 1) { assertTrue(moto.round()) }
        assertFalse(moto.round())
        assertTrue(moto.status.orEmpty().contains("SecurityException"))
    }

    @Test
    fun theRrcStateIsShownWithoutLteData() {
        val moto = ShellMoto(Service { null to "nothing" }, { now })
        moto.observe(reading(sim(0, 2, Rat.LTE, 1700)))
        repeat(ShellMoto.GIVE_UP + 1) { assertTrue(moto.round()) }
        assertEquals("Connected", moto.shown().single().diag!!.lteRrcState)
    }

    @Test
    fun nothingIsAskedWhileTheModemsLogIsRead() = runBlocking {
        val service = Service { MotoLte(1700, null, 100) to null }
        val moto = ShellMoto(service, { now }, logRead = { true })
        moto.observe(reading(sim(0, 2, Rat.LTE, 1700)))
        withTimeoutOrNull(300) { moto.run() }
        assertTrue(service.asked.isEmpty())
        val alone = ShellMoto(service, { now })
        alone.observe(reading(sim(0, 2, Rat.LTE, 1700)))
        withTimeoutOrNull(300) { alone.run() }
        assertEquals(listOf(2), service.asked)
    }
}
