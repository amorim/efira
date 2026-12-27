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
        val listening = LinkedHashMap<Int, (String, Any?) -> Unit>()
        override fun reach(): String? = null
        override fun lteData(subId: Int): Pair<MotoLte?, String?> {
            asked += subId
            return answer(subId)
        }
        override fun lteRrcState(subId: Int): String? = rrc
        override fun speechCodec(subId: Int): String? = codec
        override fun listen(subId: Int, heard: (String, Any?) -> Unit): AutoCloseable? {
            listening[subId] = heard
            return AutoCloseable { listening.remove(subId) }
        }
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
    fun theNrReportsAreHeardOnceForEachSim() {
        val service = Service { MotoLte(1700, null, 10) to null }
        val moto = ShellMoto(service, { now })
        moto.observe(reading(sim(0, 2, Rat.LTE, 1700), sim(1, 5, Rat.NR, 632448)))
        moto.listen()
        val first = service.listening.getValue(2)
        moto.listen()
        assertEquals(setOf(2, 5), service.listening.keys)
        assertTrue(service.listening.getValue(2) === first)
        service.listening.getValue(5)("onNRTxPwrChanged", 17)
        assertTrue(moto.report().contains("SIM 2 onNRTxPwrChanged: 17"))
        // Another card in the slot.
        moto.observe(reading(sim(0, 7, Rat.LTE, 1700), sim(1, 5, Rat.NR, 632448)))
        moto.listen()
        assertEquals(setOf(5, 7), service.listening.keys)
        moto.stop()
        assertTrue(service.listening.isEmpty())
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

    @Suppress("unused")
    private class Carrier(@JvmField val mPci: Int, @JvmField val mSSBArfcn: Int, @JvmField val mBand: Int, @JvmField val mDlCarrierBw: Int = 0)

    @Suppress("unused")
    private class Info(@JvmField val mConnectivityMode: Int, @JvmField val mRrcControllerState: Int, @JvmField val mBWlist: List<Any>?)

    @Suppress("unused")
    private class Layer(@JvmField val mSSBIndex: Int)

    @Suppress("unused")
    private class Beams(@JvmField val mNRLayerlist: List<Any>?)

    @Suppress("unused")
    private class Failure(@JvmField val mScgFailureType: String, @JvmField val mRsrp: Int, @JvmField val mTxPwr: Int, @JvmField val mNrBand: Int) {
        @JvmField val mPci = -1
        @JvmField val mRsrq = -45
        @JvmField val mSnr = 7
    }

    @Suppress("unused")
    private class Text(@JvmField val mRrcInfo: String? = null, @JvmField val mRachInfo: String? = null)

    @Suppress("unused")
    private class Sip(@JvmField val mSipLine1: String, @JvmField val mCSeq: String, @JvmField val mOrigin: String) {
        @JvmField val mFrom = "+4915112345678"
    }

    @Suppress("unused")
    private class RtcpInfo(@JvmField val mRoundtripTime: Long, @JvmField val mCodecType: String)

    @Suppress("unused")
    private class Loss(@JvmField val mTotalLost: Int, @JvmField val mPktCount: Int, @JvmField val mLossType: String)

    @Test
    fun theReportsAreReadByTheirFields() {
        assertEquals(MotoReport.NrPower(17), MotoReport.of("onNRTxPwrChanged", 17))
        // None, and more than a phone sends.
        assertNull(MotoReport.of("onNRTxPwrChanged", -41))
        assertNull(MotoReport.of("onNRTxPwrChanged", 170))
        assertEquals(
            MotoReport.NrState("CONNECTED", true, listOf(MotoNrCarrier(97, 632448, 78), MotoNrCarrier(null, null, 28))),
            MotoReport.of("onNRInfoDetailChanged", Info(2, 2, listOf(Carrier(97, 632448, 78), Carrier(-1, 0, 28)))),
        )
        assertEquals(MotoReport.NrState(null, false, emptyList()), MotoReport.of("onNRInfoDetailChanged", Info(1, 0, null)))
        assertEquals(MotoReport.NrBeam(5), MotoReport.of("onNRSsbChanged", Beams(listOf(Layer(5), Layer(5)))))
        assertNull(MotoReport.of("onNRSsbChanged", Beams(listOf(Layer(5), Layer(6)))))
        assertEquals(MotoReport.Event("NR_Radio_Link_Failure", "randomAccessProblem, n78, RSRP: -101 dBm, SINR: 7 dB, Tx: 21 dBm"), MotoReport.of("onScgFailChanged", Failure("randomAccessProblem", -101, 21, 78)))
        assertEquals(MotoReport.Event("NR_Radio_Link_Failure", "RLF, SINR: 7 dB"), MotoReport.of("onScgFailChanged", Failure("RLF", -158, -41, 0)))
        assertEquals(MotoReport.Rtcp(84, "AMR-WB"), MotoReport.of("onImsRTCPEvent", RtcpInfo(84, "AMR_WB_1")))
        assertNull(MotoReport.of("onImsRTCPEvent", RtcpInfo(0, "NA")))
        assertEquals(MotoReport.Event("RTP_Packets_Lost", "3 of 512, network loss"), MotoReport.of("onImsRTPPktLossEvent", Loss(3, 512, "RTP NETWORK LOSS")))
        assertEquals(MotoReport.Event("RTP_Report", "1333 packets, none lost"), MotoReport.of("onImsRTPPktLossEvent", Loss(0, 1333, "RTP NETWORK LOSS")))
        assertNull(MotoReport.of("onImsRTPPktLossEvent", Loss(0, 0, "RTP NETWORK LOSS")))
        assertNull(MotoReport.of("onMl1SnsEvent", Any()))
        assertNull(MotoReport.of("onScgFailChanged", null))
    }

    @Test
    fun rrcAndRandomAccessComeAsTheAppsOwnEvents() {
        fun lte(text: String) = MotoReport.of("onLteRrcInitial", Text(text)) as MotoReport.Event
        assertEquals(MotoReport.Event("ERRC_Connection_Attempt", null), lte("CONNECTIONREQUEST"))
        assertEquals(MotoReport.Event("ERRC_Connection_Complete", null), lte("CONNECTIONSETUPCOMPLETE"))
        assertEquals(MotoReport.Event("ERRC_Reconfiguration_Complete", null), lte("CONNECTIONRECONFIGURATIONCOMPLETE"))
        assertEquals(MotoReport.Event("ERRC_Reconfiguration", null), lte("CONNECTIONRECONFIGURATION"))
        assertEquals(MotoReport.Event("ERRC_Reestablishment_Attempt", "HO_FAILURE"), lte("REESTABLISHMENTREQUEST_HO_FAILURE"))
        assertEquals(MotoReport.Event("LTE_RRC", "SOMETHINGNEW"), lte("SOMETHINGNEW"))
        assertEquals(MotoReport.Event("NRRC_Connection_Attempt", null), MotoReport.of("onNrRrcInitial", Text("SETUPREQUEST")))
        assertEquals(MotoReport.Event("LTE_RACH_Attempt_OK", "RACH_SUCCESSFUL_HO"), MotoReport.of("onLteRachAttempt", Text(mRachInfo = "RACH_SUCCESSFUL_HO")))
        assertEquals(MotoReport.Event("LTE_RACH_Attempt", null), MotoReport.of("onLteRachAttempt", Text(mRachInfo = "Unknown")))
        assertEquals(MotoReport.Event("NR_RACH_Failure", "RACH_PROBLEM"), MotoReport.of("onNrRachAttempt", Text("RACH_PROBLEM")))
    }

    @Test
    fun aSipMessageIsKeptWithoutItsNumbers() {
        assertEquals(MotoReport.Event("SIP_Sent", "INVITE"), MotoReport.of("onImsSignalling", Sip("INVITE sip:+4915112345678@ims.example SIP/2.0", "1 INVITE", "SENT")))
        assertEquals(MotoReport.Event("SIP_Received", "183 Session Progress (INVITE)"), MotoReport.of("onImsSignalling", Sip("SIP/2.0 183 Session Progress", "1 INVITE", "RECEIVED")))
        val service = Service { MotoLte(1700, null, 10) to null }
        val said = ArrayList<String>()
        val moto = ShellMoto(service, { now }, onEvent = { slot, _, title, detail -> said += "$slot $title $detail" })
        moto.observe(reading(sim(0, 2, Rat.LTE, 1700)))
        moto.listen()
        service.listening.getValue(2)("onImsSignalling", Sip("INVITE sip:+4915112345678@ims.example SIP/2.0", "1 INVITE", "SENT"))
        assertEquals(listOf("0 SIP_Sent INVITE"), said)
        assertTrue("SIP_Sent" in moto.report())
        assertFalse("4915112345678" in moto.report())
    }

    @Test
    fun theNrReportsGoToTheSimsNrCell() {
        val service = Service { MotoLte(1700, null, 10) to null }
        var calling = emptySet<Int>()
        val moto = ShellMoto(service, { now }, { calling })
        fun cell(pci: Int?, role: CellRole = CellRole.PRIMARY) = RadioCell(Rat.NR, role, pci = pci, arfcn = 632448)
        fun sa(pci: Int?) = SimRadio(2, 0, "X", NetworkMode.NR_SA, listOf(cell(pci)))
        moto.observe(reading(sa(97)))
        moto.listen()
        val hear = service.listening.getValue(2)
        hear("onNRTxPwrChanged", 17)
        hear("onNRInfoDetailChanged", Info(2, 2, listOf(Carrier(97, 632448, 78))))
        hear("onNRSsbChanged", Beams(listOf(Layer(5))))
        val shown = moto.shown(sa(97)).single()
        assertEquals(17.0, shown.diag!!.totals!!.nrTxPower!!, 1e-9)
        assertEquals("CONNECTED", shown.diag!!.nrRrcState)
        assertEquals(listOf(78, 5), shown.cells.single().let { listOf(it.band, it.beam) })
        // On another cell neither the band nor the beam is its.
        assertEquals(listOf(null, null), moto.shown(sa(98)).single().cells.single().let { listOf(it.band, it.beam) })
        // On LTE nothing of NR's.
        assertNull(moto.shown().single().diag?.nrRrcState)
        now += 11_000
        assertNull(moto.shown(sa(97)).single().diag!!.totals)
        // The round trip only while the SIM's call lasts.
        hear("onImsRTCPEvent", RtcpInfo(84, "AMR_WB_1"))
        assertNull(moto.shown(sa(97)).single().diag!!.callLink)
        calling = setOf(0)
        assertEquals(42, moto.shown(sa(97)).single().diag!!.callLink!!.latencyMs)
        assertEquals("AMR-WB", moto.shown(sa(97)).single().diag!!.speech!!.down)
        // Idle: no power.
        hear("onNRTxPwrChanged", 17)
        hear("onNRInfoDetailChanged", Info(2, 1, listOf(Carrier(97, 632448, 78))))
        assertNull(moto.shown(sa(97)).single().diag!!.totals)
    }

    @Test
    fun anNsaLegAndroidHasNoCellForIsAdded() {
        val service = Service { MotoLte(1700, null, 10) to null }
        val moto = ShellMoto(service, { now })
        val nsa = sim(0, 2, Rat.LTE, 1700).copy(mode = NetworkMode.NR_NSA)
        moto.observe(reading(nsa))
        moto.listen()
        service.listening.getValue(2)("onNRInfoDetailChanged", Info(1, 2, listOf(Carrier(300, 0, 78))))
        val leg = moto.shown(nsa).single().cells.last()
        assertEquals(RadioCell(Rat.NR, CellRole.SECONDARY, pci = 300, band = 78), leg)
        service.listening.getValue(2)("onNRInfoDetailChanged", Info(1, 2, emptyList()))
        assertEquals(1, moto.shown(nsa).single().cells.size)
    }

    /** n28 + n3 + n78 as a Snapdragon's service named them, on a phone Android lists one cell of. */
    private val threeCarriers = listOf(Carrier(668, 156510, 28, 10), Carrier(598, 372750, 3, 20), Carrier(625, 628800, 78, 80))

    @Test
    fun everyNrCarrierTheModemNamesIsShown() {
        val service = Service { MotoLte(1700, null, 10) to null }
        val moto = ShellMoto(service, { now })
        fun sa(vararg more: RadioCell) = SimRadio(4, 1, "X", NetworkMode.NR_SA, listOf(RadioCell(Rat.NR, CellRole.PRIMARY, pci = 668, arfcn = 156510, band = 28, rsrp = -102.0)) + more)
        moto.observe(reading(sa()))
        moto.listen()
        val hear = service.listening.getValue(4)
        hear("onNRInfoDetailChanged", Info(2, 2, threeCarriers))
        fun names(sim: SimRadio) = sim.cells.map { "${it.role} n${it.band} ${it.pci} ${it.arfcn} ${it.bandwidthKhz} ${it.rsrp}" }
        assertEquals(
            listOf("PRIMARY n28 668 156510 10000 -102.0", "SECONDARY n3 598 372750 20000 null", "SECONDARY n78 625 628800 80000 null"),
            names(moto.shown(sa()).single()),
        )
        // One Android lists as a neighbour keeps its levels; another cell stays a neighbour.
        val n78 = RadioCell(Rat.NR, CellRole.NEIGHBOUR, pci = 625, arfcn = 628800, band = 78, rsrp = -110.0)
        val other = RadioCell(Rat.NR, CellRole.NEIGHBOUR, pci = 300, arfcn = 628800, band = 78, rsrp = -115.0)
        assertEquals(
            listOf("PRIMARY n28 668 156510 10000 -102.0", "SECONDARY n78 625 628800 80000 -110.0", "SECONDARY n3 598 372750 20000 null", "NEIGHBOUR n78 300 628800 null -115.0"),
            names(moto.shown(sa(n78, other)).single()),
        )
        // A carrier Android has without a PCI is the same one.
        val blank = RadioCell(Rat.NR, CellRole.SECONDARY, arfcn = 372750, band = 3)
        assertEquals(3, moto.shown(sa(blank)).single().cells.size)
        // Of another cell: none is taken over.
        assertEquals(1, moto.shown(SimRadio(4, 1, "X", NetworkMode.NR_SA, listOf(RadioCell(Rat.NR, CellRole.PRIMARY, pci = 12, arfcn = 156510)))).single().cells.size)
        // Released.
        hear("onNRInfoDetailChanged", Info(2, 1, emptyList()))
        assertEquals(1, moto.shown(sa()).single().cells.size)
        assertEquals("IDLE", moto.shown(sa()).single().diag!!.nrRrcState)
    }

    @Test
    fun anNsaLegTurnsTheModeBeforeAndroidDoes() {
        val service = Service { null to "nothing" }
        val moto = ShellMoto(service, { now })
        val lte = sim(1, 4, Rat.LTE, 100)
        moto.observe(reading(lte))
        moto.listen()
        service.listening.getValue(4)("onNRInfoDetailChanged", Info(1, 2, threeCarriers.drop(1)))
        val shown = moto.shown(lte).single()
        assertEquals(NetworkMode.NR_NSA, shown.mode)
        assertEquals(listOf(100, 372750, 628800), shown.cells.map { it.arfcn })
        service.listening.getValue(4)("onNRInfoDetailChanged", Info(1, 1, emptyList()))
        assertEquals(NetworkMode.LTE, moto.shown(lte).single().mode)
    }

    @Suppress("unused")
    private class Dated(@JvmField val mRrcInfo: String, @JvmField val mTimestamp: Long)

    @Test
    fun anEventHasTheModemsOwnTime() {
        val service = Service { MotoLte(1700, null, 10) to null }
        val at = ArrayList<Long>()
        val moto = ShellMoto(service, { now }, onEvent = { _, time, _, _ -> at += time })
        moto.observe(reading(sim(0, 2, Rat.LTE, 1700)))
        moto.listen()
        val hear = service.listening.getValue(2)
        hear("onNrRrcHandover", Dated("RECONFIGURATION", now - 1_400))
        // Of another clock, or none.
        hear("onNrRrcHandover", Dated("RECONFIGURATION", now - 3_600_000))
        hear("onNrRrcHandover", Dated("RECONFIGURATION", now + 5_000))
        hear("onNrRrcHandover", Text("RECONFIGURATION"))
        assertEquals(listOf(now - 1_400, now, now, now), at)
    }
}
