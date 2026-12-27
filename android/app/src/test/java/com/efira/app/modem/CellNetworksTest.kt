package com.efira.app.modem

import com.efira.app.modem.asn1.MessageDecoder
import com.efira.app.modem.log.AnonymousLog
import com.efira.app.modem.log.CellsRecord
import com.efira.app.modem.log.ChunkBuilder
import com.efira.app.modem.log.LogFormat
import com.efira.app.modem.log.LogMeta
import com.efira.app.modem.log.ModemSession
import com.efira.app.modem.log.RrcMaskTest
import com.efira.app.modem.qc.L3
import com.efira.app.modem.qc.QcLogRaw
import com.efira.app.modem.sec.SdmState
import com.efira.app.ui.modem.networksText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.random.Random

/** The networks of a cell several operators share: whose base station it is, and which the SIM uses it in. */
class CellNetworksTest {
    private val names = PlmnNames.parse(sequenceOf("262\tde", "26201\tTelekom", "26202\tVodafone", "23430\tEE", "23432\tEE"))
    private fun cell(mnc: String?, networks: String?, mcc: String = "262", id: Long = 0x23E5B03) =
        RadioCell(Rat.LTE, CellRole.PRIMARY, mcc, mnc, 38165, id, pci = 466, arfcn = 6400, networks = networks)

    @Test
    fun theFirstNetworkIsTheBaseStations() {
        assertEquals("262-01", cell("02", "262-01,262-02").hostNetwork(names))
        assertEquals("a modem writes the MNC its own way", "262-01", cell("2", "262-01,262-02").hostNetwork(null))
        assertNull("its own SIM", cell("01", "262-01,262-02").hostNetwork(names))
        assertNull("not shared, or not read", cell("02", null).hostNetwork(names))
        assertNull("the SIM's network is not among them", cell("03", "262-01,262-02").hostNetwork(names))
        assertNull(cell(null, "262-01,262-02").hostNetwork(names))
        assertNull("two codes of one operator", cell("32", "234-30,234-32", mcc = "234").hostNetwork(names))
        assertEquals("unknown names tell nothing", "234-30", cell("32", "234-30,234-32", mcc = "234").hostNetwork(null))
        assertNull("a test network in front hides whose it is", cell("02", "001-01,262-02,262-01").hostNetwork(names))
    }

    @Test
    fun theListAsText() {
        assertEquals("262 / 01 Telekom · primary\n262 / 02 Vodafone", networksText(listOf("262-01", "262-02"), "262-01", names))
        assertEquals("262 / 02\n262 / 01", networksText(listOf("262-02", "262-01"), "999-99", null))
        assertNull(CellNetworks.join(listOf("262-01", "262-01")))
    }

    @Test
    fun androidsRegistrationNamesTheSimsNetwork() {
        val on = sharedCellOf(Rat.LTE, 0x23E5B03, "26202", "262", "01", listOf("26202"))
        val named = listOf(cell("01", null), cell("01", null, id = 5), cell("01", null).copy(role = CellRole.NEIGHBOUR)).withOwnNetwork(on)
        assertEquals(listOf("02", "01", "01"), named.map { it.mnc })
        assertEquals(listOf("262-01,262-02", null, null), named.map { it.networks })
        // Android may list no other network at all.
        assertEquals("02", sharedCellOf(Rat.LTE, 1, "26202", "262", "01", emptySet())?.mnc)
        assertNull("one network", sharedCellOf(Rat.LTE, 1, "26202", "262", "02", listOf("26201")))
        assertNull("the cell does not list the SIM's", sharedCellOf(Rat.LTE, 1, "26202", "262", "01", listOf("26203")))
        assertNull("another country's", sharedCellOf(Rat.LTE, 1, "26202", "232", "01", emptySet()))
        for (none in listOf(null, "", "262")) assertNull(sharedCellOf(Rat.LTE, 1, none, "262", "01", emptySet()))
        assertNull(sharedCellOf(Rat.LTE, 1, "26202", null, null, emptySet()))
        val cells = listOf(cell("01", null))
        assertSame(cells, cells.withOwnNetwork(null))
    }

    private fun snapshot(at: Long, vararg cells: RadioCell) = RadioSnapshot(SourceKind.ANDROID, at, listOf(SimRadio(1, 0, "vodafone.de", NetworkMode.LTE, cells.toList())))

    @Test
    fun aLogKeepsThem() {
        val cells = arrayOf(cell("02", "262-01,262-02"), cell("260", "310-260,311-490,001-01", mcc = "310"), cell("02", null))
        val builder = ChunkBuilder()
        builder.add(CellsRecord(snapshot(5_000, *cells)))
        val back = LogFormat.decode(builder.seal()!!.raw).single() as CellsRecord
        assertEquals(cells.toList(), back.snapshot.sims.single().cells)
    }

    /** A SIB1 with another network put before its own: 262 01, then 262 03. */
    private fun sharedSib1(): ByteArray {
        val bits = "4849880710001000001814708081844d4c00".chunked(2).joinToString("") { it.toInt(16).toString(2).padStart(8, '0') }
        // Up to the list's length: the message's and SIB1's choices and optional fields.
        val more = RrcMaskTest.Companion.Bits().raw("1").digits("262").raw("0").digits("01").raw("1")
        return RrcMaskTest.Companion.Bits().raw(bits.take(6)).raw("001").raw(more.text()).raw(bits.drop(9)).bytes()
    }

    @Test
    fun aSib1TellsThemToTheReadingsOfItsCell() {
        val decoder = MessageDecoder { File("src/main/assets", it).inputStream() }
        val pdu = sharedSib1()
        val header = intArrayOf(0x1B, 0x10, 0x10, 0x0F, 0x90, 0x01, 51, 0, 0xDC, 0x05, 0, 0, 0x04, 0x19, 3, 0, 0, 0, 0, pdu.size, 0)
        val dir = Files.createTempDirectory("shared-cell").toFile().apply { deleteOnExit() }
        val file = File(dir, "live.mlog")
        val own = cell("03", null, id = 0x1000001)
        fun ModemSession.networks(at: Long) = (view(at).reading as Reading.Cells).snapshot.sims.single().cells.map { it.networks }
        val live = ModemSession.live(file, LogMeta(1_000, "test", "Maker Model", 34, "Europe/Berlin"), ModemProcessor(decoder), SdmState())
        fun add(at: Long, vararg cells: RadioCell) = snapshot(at, *cells).let { live.addReading(CellsRecord(it), Reading.Cells(it)) } as Reading.Cells
        assertNull(add(1_000, own).snapshot.sims.single().primary!!.networks)
        live.addSignals(listOf(QcLogRaw(1, 1_500, 1, L3.LTE_RRC, ByteArray(header.size) { header[it].toByte() } + pdu)))
        // The reading as the live page has it, and as it is unpacked again. Another cell has none.
        assertEquals("262-01,262-03", add(2_000, own, own.copy(role = CellRole.NEIGHBOUR)).snapshot.sims.single().primary!!.networks)
        assertEquals(listOf("262-01,262-03", null), live.networks(2_000))
        add(3_000, own.copy(cellId = 77))
        assertEquals(listOf(null), live.networks(3_000))
        live.close()
        val back = ModemSession.load(file, decoder)
        assertEquals(listOf("262-01,262-03", null), back.networks(2_000))
        assertEquals(listOf("262-01", "262-03"), back.view(2_000).rules(CellRulesTracker.keyOf(own)!!)!!.networks)
        // An anonymous copy keeps the networks; its cell is another one, its times too.
        val copy = File(dir, "anonymous.mlog")
        AnonymousLog.make(file, copy, decoder, Random(7))
        val anonymous = ModemSession.load(copy, decoder)
        assertEquals(listOf("262-01,262-03", null), anonymous.networks(anonymous.firstReadingAt!! + 1_000))
    }
}
