package com.efira.app.modem

import com.efira.app.modem.asn1.MessageDecoder
import com.efira.app.modem.log.LogMeta
import com.efira.app.modem.log.ModemSession
import com.efira.app.modem.sec.SdmState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** One cell in use on a channel, and LTE RSSI over the whole carrier on MediaTek. */
class CellFixesTest {
    private val anchor = RadioCell(Rat.LTE, CellRole.PRIMARY, pci = 316, arfcn = 6200, band = 20, bandwidthKhz = 10_000, rsrp = -106.0, rsrq = -11.0, rssi = -95.0)
    private fun nr(pci: Int, arfcn: Int? = 154570, role: CellRole = CellRole.SECONDARY, rsrp: Double? = -112.0, width: Int? = null) =
        RadioCell(Rat.NR, role, pci = pci, arfcn = arfcn, band = 28, bandwidthKhz = width, rsrp = rsrp)

    private fun snapshot(vararg cells: RadioCell, mode: NetworkMode = NetworkMode.NR_NSA) =
        RadioSnapshot(SourceKind.SHIZUKU, 1_000, listOf(SimRadio(1, 0, "", mode, cells.toList())))

    private fun RadioSnapshot.sim() = sims.single()
    private fun SimRadio.shape() = cells.map { Triple(it.role, it.arfcn, it.pci) }

    @Test
    fun aCellChangeIsNotAggregation() {
        // The cell list has the new PSCell, the radio's carriers still the old one, a neighbour in the list.
        val sim = snapshot(anchor, nr(253), nr(254, width = 10_000), nr(145, 635232, CellRole.NEIGHBOUR)).corrected(false).sim()
        assertEquals(listOf(253), sim.secondary.map { it.pci })
        assertEquals(listOf(254, 145), sim.neighbours.map { it.pci })
        assertNull(sim.neighbours.first().bandwidthKhz)
        assertEquals(NetworkMode.NR_NSA, sim.mode)
        // Without levels it is known from the list of carriers alone.
        assertEquals(listOf(316, 253), snapshot(anchor, nr(253), nr(254, rsrp = null)).corrected(false).sim().cells.map { it.pci })
    }

    @Test
    fun thePrimaryCellKeepsItsChannel() {
        val scell = anchor.copy(role = CellRole.SECONDARY, pci = 494, rsrp = -72.0)
        val sim = snapshot(anchor, scell, mode = NetworkMode.LTE_CA).corrected(false).sim()
        assertEquals(listOf(Triple(CellRole.PRIMARY, 6200, 316), Triple(CellRole.NEIGHBOUR, 6200, 494)), sim.shape())
        assertEquals(NetworkMode.LTE, sim.mode)
        // The serving cell itself once more, as an SCell.
        assertEquals(1, snapshot(anchor, anchor.copy(role = CellRole.SECONDARY, rsrp = null), mode = NetworkMode.LTE_CA).corrected(false).sim().cells.size)
    }

    @Test
    fun aggregationStays() {
        // Other channels, other technologies, and cells whose channel is not told.
        val told = snapshot(anchor, anchor.copy(role = CellRole.SECONDARY, arfcn = 1300), nr(1), nr(1, 431070), nr(7, null), nr(8, null))
        assertSame(told, told.corrected(false))
    }

    @Test
    fun mediatekRssiIsMadeTheCarriers() {
        // 50 blocks: 17 dB over one.
        assertEquals(-78.0, snapshot(anchor).corrected(true).sim().primary!!.rssi!!, 0.1)
        assertEquals(-95.0, snapshot(anchor).corrected(false).sim().primary!!.rssi!!, 0.0)
        assertNull(snapshot(anchor.copy(bandwidthKhz = null)).corrected(true).sim().primary!!.rssi)
        // Of LTE alone; and once put right it stays.
        val leg = nr(253).copy(rssi = -77.0)
        val once = snapshot(anchor, leg).corrected(true)
        assertEquals(-77.0, once.sim().secondary.single().rssi!!, 0.0)
        assertEquals(once, once.corrected(true))
    }

    @Test
    fun aLogWrittenBeforeReadsRight() {
        val decoder = MessageDecoder { File("src/main/assets", it).inputStream() }
        val file = File(Files.createTempDirectory("cells").toFile(), "a.mlog")
        val meta = LogMeta(1_000, "test", "Maker Model", 36, "Europe/Berlin", chip = "Mediatek MT6991", baseband = "MOLY.NR17")
        val live = ModemSession.live(file, meta, ModemProcessor(decoder), SdmState())
        val shown = live.addReading(Reading.Cells(snapshot(anchor, nr(253), nr(254, width = 10_000)))) as Reading.Cells
        live.close()
        // Live and read back alike; the file keeps the reading as given.
        val back = ModemSession.load(file, decoder)
        for (sim in listOf(shown.snapshot.sim(), (back.view(1_000).reading as Reading.Cells).snapshot.sim())) {
            assertEquals(listOf(253), sim.secondary.map { it.pci })
            assertEquals(-78.0, sim.primary!!.rssi!!, 0.1)
        }
        assertEquals(-78f, back.samplesUpTo(0).single().rssi!!.toFloat(), 0.1f)
    }
}
