package com.efira.app.modem

import com.efira.app.modem.asn1.MessageCarriers
import com.efira.app.modem.asn1.MessageDecoder
import com.efira.app.modem.qc.L3
import com.efira.app.modem.qc.L3Message
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Carriers of a Telekom site (X52, EARFCN 1300 PCI 429): per message and merged per site. */
class SiteCarrierTrackerTest {
    private val decoder = MessageDecoder { File("src/main/assets", it).inputStream() }
    private val tracker = SiteCarrierTracker { decoder.decode(it) }
    private var number = 0L

    /** LTE RRC OTA, header version 27: PCI 429 on EARFCN 1300, channel number [pdu], then the message. */
    private fun rrc(pdu: Int, hex: String): L3Message {
        val message = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        val header = intArrayOf(0x1B, 0x10, 0x10, 0x0F, 0x90, 0x01, 0xAD, 0x01, 0x14, 0x05, 0, 0, 0x04, 0x19, pdu, 0, 0, 0, 0, message.size and 0xFF, message.size shr 8)
        return L3.parse(++number, 5_000, 1, L3.LTE_RRC, ByteArray(header.size) { header[it].toByte() } + message)!!
    }

    private fun overview(pdu: Int, hex: String) = rrc(pdu, hex).let { message -> MessageCarriers.of(message, decoder.decode(message)!!) }

    private val key = BroadcastTracker.key(0, 1300, 429)

    @Test
    fun aMessagesOwnOverview() {
        val sib5 = overview(BCCH, SIB5)!!
        assertEquals(listOf(3050, 3749, 6400, 1444), sib5.map { it.channel })
        assertEquals(listOf(3.0, 1.0, 1.0, null), sib5.map { it.priority })
        assertTrue(sib5.all { it.source == "SIB5" })
        assertEquals("B7  3050  20 MHz  P3  SIB5", MessageCarriers.text(sib5).lines().first())
        val sib24 = overview(BCCH, SIB24)!!
        assertEquals(listOf("n78", "n1", "n28"), sib24.map(MessageCarriers::label))
        assertEquals(listOf(0.6, 0.4, 0.2), sib24.map { it.priority })
        // SIB3 names only the serving frequency: no list.
        assertNull(overview(BCCH, SIB3))
        val objects = RECONFIGURATIONS.mapNotNull { overview(DL_DCCH, it) }.flatten()
        assertTrue(objects.any { it.channel == 641760 && it.band == 78 && it.source.startsWith("Obj ") })
    }

    @Test
    fun theBroadcastNamesTheCarriersWithTheirPriorities() {
        assertTrue(tracker.on(rrc(BCCH, SIB3)))
        assertTrue(tracker.on(rrc(BCCH, SIB5)))
        assertTrue(tracker.on(rrc(BCCH, SIB24)))
        assertFalse(tracker.on(rrc(BCCH, SIB5)))
        val carriers = tracker.carriers().getValue(key)
        val lte = carriers.filter { it.rat == Rat.LTE }
        assertEquals(listOf(1300, 3050, 3749, 6400, 1444), lte.map { it.channel })
        assertEquals(listOf(4.0, 3.0, 1.0, 1.0, null), lte.map { it.priority })
        assertEquals(listOf(3, 7, 8, 20, 3), lte.map { it.band })
        val nr = carriers.filter { it.rat == Rat.NR }
        assertEquals(listOf(641760, 431070, 154570), nr.map { it.channel })
        assertTrue(carriers.all { it.broadcast && !it.measured })
    }

    @Test
    fun reconfigurationsAddWhatIsMeasured() {
        tracker.on(rrc(BCCH, SIB5))
        assertTrue(RECONFIGURATIONS.map { tracker.on(rrc(DL_DCCH, it)) }.any { it })
        val carriers = tracker.carriers().getValue(key).associateBy { it.rat to it.channel }
        assertTrue(carriers.getValue(Rat.LTE to 3749).let { it.broadcast && it.measured })
        assertTrue(carriers.getValue(Rat.LTE to 6400).let { it.broadcast && !it.measured })
        assertTrue(carriers.getValue(Rat.NR to 641760).let { it.measured && !it.broadcast && it.band == 78 })
    }

    /** Shannon logs name no cell: the SIM's serving cell from the readings stands in, also for SIB3's own channel. */
    @Test
    fun aShannonMessageTakesTheServingCell() {
        fun shannon(hex: String) = L3.lteRrcMessage(++number, 5_000, 1, "BCCH-DL-SCH", ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }, null, null)
        assertFalse(tracker.on(shannon(SIB3)))
        assertTrue(tracker.on(shannon(SIB3), 1300 to 429))
        assertTrue(tracker.on(shannon(SIB5), 1300 to 429))
        val lte = tracker.carriers().getValue(key).filter { it.rat == Rat.LTE }
        assertEquals(listOf(1300, 3050, 3749, 6400, 1444), lte.map { it.channel })
        // In the processor, messages wait for the SIM's next reading and take its serving cell.
        val processor = ModemProcessor(decoder)
        assertNull(processor.onLogs(listOf(shannon(SIB3), shannon(SIB5))).single().carriers)
        val cell = RadioCell(Rat.LTE, CellRole.PRIMARY, pci = 429, arfcn = 1300)
        processor.onReading(RadioSnapshot(SourceKind.SHANNON, 6_000, listOf(SimRadio(1, 0, "Telekom", NetworkMode.LTE, listOf(cell)))))
        assertEquals(listOf(1300, 3050, 3749, 6400, 1444), processor.onLogs(listOf(shannon(SIB3))).single().carriers!!.getValue(key).map { it.channel })
    }

    private companion object {
        const val BCCH = 3
        const val DL_DCCH = 9
        const val SIB3 = "00830b86230dfc179f06b1131c02000140121dcb2d540880c012b986818908406000620214629836b58400000000000000"
        const val SIB5 = "000cd405f513a9316daa03a949d4a0ae55032004ea505722005a4275262ba000"
        const val SIB24 = "004515a25699395c00135022231871f5fc8cad31a4f7800020402630e3ebf9195a612de5001b40800c61c7d7f231000000"
        val RECONFIGURATIONS = listOf(
            "201015404010028a58f08c017d563c0406404504004cb6e600001c030384610011bdc08a029806384f4400",
            "2212aa00482119072a54d72d85422020620300977006a030002b10000a08282284009a82820874e83170c82d65c40b04031c" +
                "637d0420f85b81fa98f1c18c91684223041079c2420d6ec1bb8eec69395c004d271b580000bd18897cd7f48ee08040000445" +
                "07e4042a001000011140010083646a432897cc856240e8581ec200002f4e1844be6d4c800e0ccd52e8f016c04f3066e1cdc4" +
                "9b8d371e6e44dc1a9895306de25bd80ebfc842a03a0094f75d5c40006104b8064c232c44be61f771002000022283f2421500" +
                "08000088a0009104b23521944be642b120742c0f32a0123fffffffffe020400178c11dc5108001d495dd4008000088a09483" +
                "a13c8176017601001200002481036281b110a460319548e3915874a211001ff11400e0027fc850038021258a00700522b540" +
                "0e00c496a801c041100442428c885311c32e225f36a640070666a974780b6027983370e6e24dc69b8f37226e0d4c4a9836f1" +
                "2dec04cbb199aaaa4a0e0008206102860e4e2048a163068e1e4700007a12a03817a0009501c1001e84e80e0de80027407080" +
                "07a14a03857a000a501c3001e85680e1de8002b407100378b0a0c4bc406c28314f20130a0c5809e4c283180378b0a0c6bc40" +
                "6c2831cf20130a0c7809e4c28320f40013a01a87683585040938604a48646789bc184673cbe92e8297410800c10ad61cdc49" +
                "b8d371e6e44dc4a931ffa8c65294a250b800043601c130010838ec006000c4168135822c45d801004168135822d85d802004" +
                "168135822dd5d803004168135822e25d86115aa8a8164000210800e02dd94324020220800e02dd94324040210800e02dd943" +
                "44060220800e02dd94344080810800e02fe943240a0820800e02fe943240c0810800e02fe943440e0820800e02fe94344406" +
                "7bd5003811763bc44267bd5003811763a844467bd50038117639444667bd5003811763801080180008101882182028303816" +
                "1901091118dc17000e0779c37000e0751c57000e0729c77000e0700000c0110c1802000c02801305202cc17000c0378080a1" +
                "648ec2a0f1bfffe10ffffffffffffffff87b2c0002a8000f280272b80a0195fec8cc81e020589a01805c8886807f7c704808" +
                "842608e01101138503fc0320419258dff06000002002100106006bc8420e42100d400001c501407499861400",
            "2212d5e94010028a58f10c01d4ae3c04064083002d238f0101902c08668272b80811845e0102189a01a043340d27bc408422" +
                "f00810c0000f0219a025bca20421178040860d805002884818f0822a4b7b01011a25a080c0800b9040811840092b7e5d0604" +
                "000021ec030103e406004000008022008601904429086294e62a0e5c66303102a000aa00028202c0d0e047ee700c9d82ba80" +
                "0ec3a8a0f91efb05bc07fdd4016a24142faa41a4a082120205024a05ebf09b0800",
            "261015000010028a58f010100130db808020",
            "26101500483002d23af01019010c01d4aebc04064046022a2b0303880012a25bd8204000c80a06eca92194232c87608ed221" +
                "c240",
            "26101f00023005f55af0101900104500321b0303010c158181c4000c80a06ec0411425304c709c",
        )
    }
}
