package efira.raw

import com.efira.app.modem.CellRole
import com.efira.app.modem.ModemProcessor
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RachAccess
import com.efira.app.modem.RachReason
import com.efira.app.modem.RachResult
import com.efira.app.modem.Reading
import com.efira.app.modem.SourceKind
import com.efira.app.modem.asn1.MessageDecoder
import com.efira.app.modem.log.DiagExport
import com.efira.app.modem.log.DiagRecord
import com.efira.app.modem.log.LogFormat
import com.efira.app.modem.log.LogMeta
import com.efira.app.modem.log.ModemSession
import com.efira.app.modem.log.SignalRecord
import com.efira.app.modem.qc.GsmSpeech
import com.efira.app.modem.qc.L3Message
import com.efira.app.modem.qc.L3Stream
import com.efira.app.modem.qc.QcDecode
import com.efira.app.modem.qc.SourceTotals
import com.efira.app.modem.sec.SdmState
import com.efira.app.modem.unisoc.UnisocTrace
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.PrintStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A UNISOC modem's log made a modem log, and a log's raw stream written as the phone's own files are. Its bytes are made here. */
class RawUnisocTest {
    // 2026-12-25 14:25:34.749 in Berlin (UTC+1), the modem up for 3 652 111 ms.
    private val startMs = 1_798_205_134_749L
    private val startTick = 3_652_111L
    private val zone = "Europe/Berlin"

    private fun bytes(size: Int, fill: ByteBuffer.() -> Unit): ByteArray = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN).apply(fill).array()

    private fun smp(channel: Int, type: Int, payload: ByteArray): ByteArray {
        val length = payload.size + 8
        var sum = length + (type shl 8 or channel) + 0x5A5A
        sum = (sum and 0xFFFF) + (sum ushr 16)
        return bytes(12) {
            putInt(0x7E7E7E7E).putShort(length.toShort()).put(channel.toByte()).put(type.toByte()).putShort(0x5A5A).putShort(sum.inv().toShort())
        } + payload
    }

    private var number = 100

    private fun block(tick: Long, vararg records: ByteArray, stream: Int = 0xFF): ByteArray {
        val body = records.fold(ByteArray(0)) { all, r -> all + r }
        return smp(0, 0, bytes(32) {
            putInt(number++).putShort((32 + body.size).toShort()).put(0xF8.toByte()).put(stream.toByte()).putInt(0).putInt(1_000).putInt(tick.toInt())
        } + body)
    }

    private fun record(kind: Int, data: ByteArray): ByteArray {
        val words = data.size / 4
        return (if (words < 15) bytes(4) { putInt(kind shl 4 or words) } else bytes(8) { putInt(kind shl 4 or 15).putInt(words) }) + data
    }

    private fun signal(module: Int, code: Int, body: ByteArray): ByteArray = record(0x20, bytes(56) {
        put(16, module.toByte()).putShort(18, code.toShort()).putShort(22, body.size.toShort()).putShort(24, body.size.toShort())
    } + body)

    /** A signal with a message after its body; [from]: the task that sent it. */
    private fun carrying(module: Int, code: Int, body: ByteArray, pdu: ByteArray, from: Int = 0): ByteArray = record(0x20, bytes(56) {
        put(14, from.toByte()).put(16, module.toByte()).putShort(18, code.toShort()).putShort(22, body.size.toShort())
    } + body + bytes(4) { putShort(0x28).putShort(pdu.size.toShort()) } + pdu.copyOf((pdu.size + 3) / 4 * 4))

    private fun hex(text: String) = ByteArray(text.length / 2) { text.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

    private class Near(val pci: Int, val rsrp: Int, val rsrq: Int, val sinr: Int, val rssi: Int, val second: Int = 0)

    private fun ByteBuffer.entries(at: Int, cells: List<Near>) = cells.forEachIndexed { i, c ->
        val o = at + 32 * i
        putShort(o + 4, c.rsrp.toShort()).putShort(o + 6, c.pci.toShort()).putShort(o + 8, c.rsrq.toShort()).putShort(o + 10, c.sinr.toShort())
        putShort(o + 12, c.rsrp.toShort()).putShort(o + 14, c.second.toShort()).putShort(o + 20, c.rsrq.toShort()).putShort(o + 28, c.rssi.toShort())
    }

    private fun sameChannel(earfcn: Int, cells: List<Near>, carrier: Int = 1) = signal(0xFC, 0x0F, bytes(2_856) {
        putShort(2, 2_852)
        entries(32, cells)
        putInt(544, earfcn).putShort(548, 1).putShort(550, carrier.toShort())
    })

    /** An NR channel's list: the serving cell, the neighbours, the beams (SSB index, PCI, RSRP); [index] 0: standalone. */
    private fun nrChannel(arfcn: Int, index: Int, own: Near, near: List<Near>, beams: List<Triple<Int, Int, Int>>, stale: Near) = signal(0xF9, 0x199, bytes(2_080) {
        putShort(2, 2_076).putInt(8, index).putInt(12, arfcn).putShort(16, own.pci.toShort())
        putShort(24, own.rsrp.toShort()).putShort(26, own.rsrq.toShort()).putShort(28, own.sinr.toShort())
        for (k in 0 until 4) putShort(32 + 8 * k, if (k < 2) (own.rsrp - 16 * k).toShort() else 0x7FFF).putShort(36 + 8 * k, if (k < 2) own.sinr.toShort() else 0x7FFF)
        putShort(68, near.size.toShort()).putShort(70, beams.size.toShort())
        (near + stale).forEachIndexed { i, c ->
            putShort(72 + 20 * i, c.pci.toShort()).putShort(76 + 20 * i, c.rsrp.toShort()).putShort(78 + 20 * i, c.rsrq.toShort()).putShort(80 + 20 * i, c.sinr.toShort())
        }
        (beams + Triple(5, stale.pci, stale.rsrp)).forEachIndexed { i, (ssb, pci, rsrp) ->
            val o = 412 + 12 * i
            put(o, 1).put(o + 1, ssb.toByte()).putShort(o + 2, pci.toShort()).putShort(o + 4, rsrp.toShort()).putShort(o + 6, -200).putShort(o + 8, 10)
        }
    })

    private fun otherChannel(earfcn: Int, count: Int, cells: List<Near>) = signal(0xFC, 0x0A, bytes(4_252) {
        putShort(2, 4_248)
        entries(20, cells)
        putInt(532, earfcn).putShort(536, count.toShort()).putShort(538, 1)
    })

    /** A record too long for a block: in pieces of [size] bytes. */
    private fun pieces(whole: ByteArray, id: Int, size: Int = 968): List<ByteArray> = (whole.indices step size).map { from ->
        val part = whole.copyOfRange(from, minOf(whole.size, from + size))
        record(0x16, bytes(16) { putInt(0x20).putInt(id).putInt(whole.size).putInt(from) } + part)
    }

    private fun event(earfcn: Int, pci: Int, rsrp: Int, rsrq: Int, band: Int = 1, second: Pair<Int, Int>? = null) = signal(0x45, 0x6802, bytes(24 + 596) {
        putShort(2, 16).putInt(4, 1).putInt(8, 3_001).putInt(12, 596).putShort(40, 100)
        if (second != null) putShort(96, 75).putInt(112, second.first).putShort(122, second.second.toShort())
        putShort(24, 1).putShort(26, 1).putShort(28, 2).putInt(32, 4_660).putInt(36, 0x0ABCD07)
        putInt(56, earfcn).putInt(60, earfcn + 18_000).putShort(64, band.toShort()).putShort(66, pci.toShort()).putShort(68, rsrp.toShort()).putShort(70, rsrq.toShort())
    })

    private fun sim(slot: Int): ByteArray {
        val format = "stat_handler: card_id=%d , eventid=%d ".toByteArray().let { it.copyOf((it.size / 4 + 1) * 4) }
        return record(0x03, bytes(4) { putInt(format.size / 4 shl 5 or 2) } + format + bytes(8) { putInt(slot).putInt(3_001) })
    }

    private fun head(tick: Long = startTick) = bytes(16) { putInt(0x12345678).putInt(1_798_208_734).putInt(749_244).putInt(tick.toInt()) }

    private val version = smp(1, 0x9D, bytes(8) { putInt(-1).putShort(100) } +
        "\nPlatform Version: MOCORTM\nProject Version:   P5\nBASE  Version:    5G_MODEM_V2_24A\nHW Version:        ums9632_modem\n".toByteArray())

    private val serving = Near(254, -1_585, -185, 148, -1_080, second = -1_740)

    /** Three seconds: the serving cell every 320 ms, a cell on its channel measured once, one channel more. */
    private fun frames(slot: Int = 0): List<ByteArray> {
        val out = arrayListOf(version)
        // What the modem held of the recording before: minutes old.
        out += block(startTick - 145_000, event(100, 17, -90, -9), sim(slot))
        out += block(startTick - 200, event(100, 254, -99, -11), sim(slot))
        val old = Near(37, -1_716, -312, -132, -1_084)
        for (i in 0 until 10) {
            val tick = startTick + 320L * i
            val near = if (i < 2) Near(460, -1_914, -385, -168, -1_081) else Near(460, -1_900, -380, -160, -1_081)
            pieces(sameChannel(100, listOf(serving, near, old)), 0x80 + i).forEach { out += block(tick, it) }
            out += block(tick, event(100, 254, -99, -11), sim(slot))
            out += block(tick, bytes(4) { putInt(0x1D002AE0) }, stream = 0xF5)
            // The third entry was measured on another channel before: the count leaves it out.
            if (i == 3) pieces(otherChannel(1_801, 2, listOf(Near(21, -1_737, -233, 24, -1_280), Near(183, -1_746, -239, -24, -1_283), Near(412, -1_647, -193, 92, -1_230))), 0x70)
                .forEach { out += block(tick + 20, it) }
        }
        out += block(startTick + 3_100, signal(0x27, 0x8002, ByteArray(4)))
        return out
    }

    private fun file(name: String, vararg parts: ByteArray): File = File(directory, name).apply { outputStream().use { out -> parts.forEach(out::write) } }

    private val directory = File.createTempFile("unisoc", "").apply {
        delete()
        mkdir()
        deleteOnExit()
    }

    private fun asset(name: String) = FileInputStream(File("src/main/assets", name))

    private fun open(input: File, vararg more: String): Pair<File?, List<String>> {
        Open.assets = java.util.function.Function { asset(it) }
        val out = File(directory, input.name + ".mlog")
        val said = ByteArrayOutputStream()
        val why = Open.make(arrayOf(input.path, out.path, "--zone", zone, *more), PrintStream(said, true))
        return (if (why == null) out else null) to said.toString("UTF-8").trim().lines() + listOfNotNull(why)
    }

    private fun readings(log: File): List<Reading.Cells> {
        val session = ModemSession.load(log, MessageDecoder(::asset))
        return (startMs - 200_000..startMs + 10_000 step 100).mapNotNull { session.view(it).reading as? Reading.Cells }.distinctBy { it.snapshot.takenAt }
    }

    @Test
    fun blocksOnAnotherFrameChannelAreReadToo() {
        // A firmware generation may tag the same record block differently in its SMP envelope.
        val trace = UnisocTrace()
        trace.clock(1_000, 10_000)
        val block = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(1).putShort(32).put(0xF8.toByte()).put(0xFF.toByte()).putInt(0).putInt(1_000).putInt(1_000)
        }.array()
        trace.frame(5, 7, block, java.util.function.LongConsumer { })
        assertEquals(1L, trace.blocks)
    }

    @Test
    fun aPhonesOwnFileIsToldByItsBytes() {
        val frames = frames()
        assertEquals("smpraw", Detect.of(file("md_1.log", head(), *frames.toTypedArray()).toPath()).word())
        assertEquals("smpraw", Detect.of(file("log.smpraw", *frames.toTypedArray()).toPath()).word())
        val torn = frames[0].copyOf().also { it[10] = (it[10] + 1).toByte() }
        assertEquals("unknown", Detect.of(file("torn.bin", torn).toPath()).word())
    }

    @Test
    fun theCellsAndTheirNeighboursByTheModemsClock() {
        val (log, said) = open(file("md_2.log", head(), *frames().toTypedArray()))
        assertTrue(said.last(), log != null)
        val info = org.json.JSONObject(said.first { it.startsWith("I ") }.substring(2))
        assertEquals("unisoc", info.getString("vendor"))
        assertEquals(false, info.getBoolean("timeGuessed"))
        assertEquals(1, info.getJSONObject("unreadSignals").getInt("27:8002"))
        assertEquals(0, info.getInt("badBytes"))
        assertEquals(0, info.getInt("torn"))

        val readings = readings(log!!)
        // None of the old cell from before the recording.
        assertEquals(startMs + 1_000, readings.first().snapshot.takenAt)
        assertTrue(readings.all { it.snapshot.source == SourceKind.UNISOC && it.snapshot.sims.single().slot == 0 })
        val sim = readings.last().snapshot.sims.single()
        val cell = sim.primary!!
        assertEquals("001/01", cell.mcc + "/" + cell.mnc)
        assertEquals(4_660, cell.tac)
        assertEquals(0x0ABCD07L, cell.cellId)
        assertEquals(listOf(100, 1, 254), listOf(cell.arfcn, cell.band, cell.pci))
        assertEquals(-99.1, cell.rsrp!!, 0.01)
        assertEquals(-11.6, cell.rsrq!!, 0.01)
        assertEquals(9.25, cell.sinr!!, 0.06)
        assertEquals(-67.5, cell.rssi!!, 0.01)
        assertEquals(listOf(-99.1, -108.7), sim.diag!!.carriers.single().rsrpRx!!.map { Math.round(it!! * 10) / 10.0 })
        // PCI 37 never changed, so it was never measured here; 412 is another channel's.
        assertEquals(setOf(100 to 460, 1_801 to 21, 1_801 to 183), sim.cells.filter { it.role == CellRole.NEIGHBOUR }.map { it.arfcn to it.pci }.toSet())
        val meta = RandomAccessFile(log, "r").use { LogFormat.open(it.channel).meta }
        assertEquals("UNISOC UMS9632", meta.chip)
        assertEquals("5G_MODEM_V2_24A", meta.baseband)
    }

    @Test
    fun theSecondSimIsNamedByThePrint() {
        val (log, _) = open(file("md_3.log", head(), *frames(slot = 1).toTypedArray()))
        assertEquals(1, readings(log!!).last().snapshot.sims.single().slot)
    }

    /** A signal's record from the task [from] to [to]. */
    private fun between(from: Int, to: Int, record: ByteArray): ByteArray = record.copyOf().also {
        val head = if (it[0].toInt() and 15 == 15) 8 else 4
        it[head + 14] = from.toByte()
        it[head + 15] = to.toByte()
    }

    /** The first SIM on 5G SA, the second on LTE, each receiving, then on 2G: each by its own tasks. */
    @Test
    fun twoSimsAtOnce() {
        val nr = pieces(between(0x9D, 0x9B, nrChannel(372_750, 0, Near(342, -1_709, -256, -56, 0), emptyList(), emptyList(), Near(1, -1_600, -200, 0, 0))), 3)
        val lte = pieces(between(0xD9, 0x63, sameChannel(100, listOf(serving))), 1)
        // With the gain of the other SIM's reception.
        val loud = pieces(between(0xD9, 0x63, sameChannel(100, listOf(Near(254, -1_103, -127, 84, -752)))), 2)
        val request = between(0x9B, 0x9B, carrying(0xF9, 0x06, bytes(16) { putShort(2, 12).putInt(8, 342) }, hex("1d0c2f4a96c6")))
        val asked = between(0xD9, 0x61, carrying(0xFC, 0x07, bytes(20) { putShort(2, 16).putInt(12, 254) }, hex("5d0c2f4a96c6")))
        // An LTE block for the second SIM too: its PCell's number is 2.
        val blocks = received(8, 2, 193, 360, 1, 2) + point(0x1D003D2, 2, 3, 12, 0, 3, 3, 1, 0, 0, 4) + point(0x1D003D3, 2, 1, 1, 0, 328)
        fun both(tick: Long) = (nr + lte).map { block(tick, it) }.toTypedArray()
        val (log, said) = open(file("two.log", head(), version, *both(startTick + 100), block(startTick + 150, request), block(startTick + 160, asked),
            *(0 until 13).map { block(startTick + 200 + 100 * it, blocks, stream = 0xF5) }.toTypedArray(), *both(startTick + 900), *loud.map { block(startTick + 1_300, it) }.toTypedArray(),
            *pieces(between(0xD9, 0x63, otherChannel(3_600, 2, listOf(Near(279, -924, -235, 0, -465), Near(280, -1_600, -235, 0, -1_141)))), 4).map { block(startTick + 1_350, it) }.toTypedArray(),
            *both(startTick + 1_500), *nr.map { block(startTick + 6_000, it) }.toTypedArray(), block(startTick + 6_000, between(0x30, 0x92, gsmCell(-71))), block(startTick + 7_200, signal(0x27, 0x8002, ByteArray(4)))))
        assertTrue(said.last(), log != null)
        val read = readings(log!!).map { it.snapshot.sims }
        val (first, second) = read.first { sims -> sims.size == 2 && sims[0].diag!!.nr.single().transportBlocks > 5 }
        assertEquals(listOf<Any?>(0, NetworkMode.NR_SA, 342, 8.0), listOf(first.slot, first.mode, first.primary!!.pci, first.diag!!.nr.single().rbs))
        assertEquals(listOf<Any?>(1, NetworkMode.LTE, 254, 1), listOf(second.slot, second.mode, second.primary!!.pci, second.diag!!.carriers.single().transportBlocks.coerceAtMost(1)))
        assertTrue(read.flatten().filter { it.mode == NetworkMode.LTE }.all { it.primary!!.rsrp!! < -90 })
        assertEquals(setOf(280), read.flatten().flatMap { it.cells }.filter { it.arfcn == 3_600 }.map { it.pci }.toSet())
        assertEquals(listOf(NetworkMode.NR_SA, NetworkMode.GSM), read.last().map { it.mode })
        val sims = RandomAccessFile(log, "r").use { input -> LogFormat.open(input.channel).chunks.flatMap { LogFormat.records(input.channel, it).toList() }.filterIsInstance<SignalRecord>().map { it.raw.sim } }
        assertEquals(listOf(1, 2), sims)
    }

    private fun messages(log: File): List<String> = RandomAccessFile(log, "r").use { input ->
        val opened = LogFormat.open(input.channel)
        val stream = L3Stream()
        opened.chunks.flatMap { LogFormat.records(input.channel, it).toList() }.filterIsInstance<SignalRecord>().map { r ->
            val m = QcDecode.log(r.raw, stream, SdmState()) as L3Message
            listOfNotNull(m.name, when (m.uplink) { true -> "up"; false -> "down"; null -> null }, m.pci, m.arfcn).joinToString(" ")
        }
    }

    @Test
    fun theSignallingByItsSignals() {
        val lteBody = bytes(20) { putShort(2, 16).putInt(12, 254) }
        val broadcast = bytes(48) { putInt(8, 4).putShort(12, 45) }.also { hex("49061b000100f11000011234567890abcdef1234562b2b").copyInto(it, 14) }
        val (log, said) = open(file("messages.log", head(), version,
            block(startTick + 100, pieces(sameChannel(100, listOf(serving)), 1).fold(ByteArray(0)) { a, b -> a + b }, event(100, 254, -99, -11), sim(0)),
            block(startTick + 200, carrying(0xFC, 0x02, lteBody, hex("a87800"))),
            // A MIB of another cell, whose channel is not known.
            block(startTick + 210, carrying(0xFC, 0x02, bytes(20) { putInt(12, 17) }, hex("a87800"))),
            block(startTick + 220, carrying(0xA4, 0x3F, ByteArray(16), hex("07430003520000"))),
            // Protected copies of what goes in the clear.
            block(startTick + 230, carrying(0xA4, 0x99, ByteArray(16), hex("170102030401074300035200"))),
            block(startTick + 240, carrying(0xC9, 0x67, ByteArray(16), hex("7e0043")), carrying(0xC9, 0x11D, ByteArray(16), hex("7e02010203040107"))),
            block(startTick + 250, carrying(0x33, 0x17, ByteArray(16), hex("055b"), from = 0x09), carrying(0x33, 0x15, ByteArray(8), hex("051201000102030405060708090a0b0c0d0e0f"), from = 0x2C)),
            // The same block to two tasks: from layer 1 once.
            block(startTick + 260, record(0x20, bytes(56) { put(14, 0x5B).put(16, 0xA8.toByte()).putShort(18, 5).putShort(22, 48) } + broadcast)),
            block(startTick + 261, record(0x20, bytes(56) { put(14, 0x5D).put(16, 0xA8.toByte()).putShort(18, 5).putShort(22, 48) } + broadcast)),
            block(startTick + 1_200, signal(0x27, 0x8002, ByteArray(4))),
        ))
        assertTrue(said.last(), log != null)
        assertEquals(
            listOf(
                "Master Information Block down 254 100", "Master Information Block down 17", "Attach Complete up", "Registration Complete up",
                "TMSI Reallocation Complete up", "Authentication Request down", "System Information Type 3 down",
            ),
            messages(log!!),
        )
    }

    @Test
    fun anSaCellWithItsSib1sNetwork() {
        // It names 246-01 and NCI 2097170, and no tracking area.
        val sib1 = hex("6c848c0000248c01000200012800c50010810c0aa081b00f0000033636c910f9b820040000084000208342021061001de206c22d480000033d5c6d922d02c013ab8d44199002c0bce08dc21b8637106fb65f10495b8205455ee43000")
        val chosen = signal(0x45, 0x680A, bytes(92) {
            putShort(2, 16).putInt(8, 9_000).putInt(12, 68).putShort(24, -10_200).putShort(26, -1_212).putShort(28, 493).putShort(30, 18)
            putInt(32, 154_570).putInt(36, 28).putLong(40, 2_097_170L).putInt(48, 10).putInt(52, 10)
        })
        val own = Near(18, -1_661, -207, 38, 0)
        val (log, _) = open(file("sa.log", head(), version,
            block(startTick + 100, chosen, carrying(0xF9, 0x02, bytes(16) { putShort(2, 12).putInt(8, 18) }, sib1)),
            *pieces(nrChannel(154_570, 0, own, listOf(Near(456, -1_711, -250, -50, 0)), listOf(Triple(2, 18, -1_661), Triple(1, 456, -1_711)), Near(914, -1_700, -230, -20, 0)), 7)
                .map { block(startTick + 900, it) }.toTypedArray(),
            block(startTick + 1_100, signal(0x27, 0x8002, ByteArray(4))),
        ))
        val sim = readings(log!!).last().snapshot.sims.single()
        assertEquals(NetworkMode.NR_SA, sim.mode)
        val cell = sim.primary!!
        assertEquals(listOf<Any?>("246", "01", null, 2_097_170L, 18, 154_570, 28, 10_000, 2), listOf(cell.mcc, cell.mnc, cell.tac, cell.cellId, cell.pci, cell.arfcn, cell.band, cell.bandwidthKhz, cell.beam))
        assertEquals(-103.8, cell.rsrp!!, 0.01)
        // What follows the counted neighbour and beams is old.
        assertEquals(listOf(456), sim.neighbours.map { it.pci })
        assertEquals(listOf(456 to 1), sim.diag!!.nrNeighbours!!.map { it.pci to it.beam })
        assertEquals(2, sim.diag!!.nr.single().rsrpRx!!.size)
        assertEquals(15, sim.diag!!.nr.single().scsKhz)
    }

    @Test
    fun anScellAndAnNrLegBesideLte() {
        fun lte(tick: Long) = pieces(sameChannel(100, listOf(serving)), 1).map { block(tick, it) } +
            pieces(sameChannel(1_801, listOf(Near(183, -1_750, -200, -10, -1_200)), carrier = 2), 2).map { block(tick + 10, it) }
        val leg = pieces(nrChannel(156_510, 7, Near(243, -1_709, -256, -56, 0), emptyList(), emptyList(), Near(1, -1_600, -200, 0, 0)), 3)
        val (log, _) = open(file("nsa.log", head(), version, block(startTick + 50, event(100, 254, -99, -11, second = 1_801 to 183), sim(0)),
            *(lte(startTick + 100) + leg.map { block(startTick + 200, it) } + lte(startTick + 1_100) + lte(startTick + 3_100)).toTypedArray(),
            block(startTick + 4_050, signal(0x27, 0x8002, ByteArray(4)))))
        val readings = readings(log!!).map { it.snapshot.sims.single() }
        val nsa = readings.first()
        assertEquals(NetworkMode.NR_NSA, nsa.mode)
        assertEquals(listOf(100 to 254, 1_801 to 183, 156_510 to 243), nsa.cells.map { it.arfcn to it.pci })
        assertEquals(listOf(20_000, 15_000, null), nsa.cells.map { it.bandwidthKhz })
        assertEquals(CellRole.SECONDARY, nsa.cells[2].role)
        // The leg not measured for two seconds is gone.
        assertEquals(NetworkMode.LTE_CA, readings.last().mode)
    }

    @Test
    fun theLegsBandAndWidthFromTheRrcThatAddedIt() {
        val adds = hex(javaClass.getResourceAsStream("/modem/frame/vodafone_nsa_leg_added.hex")!!.bufferedReader().readText().trim())
        val leg = pieces(nrChannel(631_968, 7, Near(386, -1_509, -186, 156, 0), emptyList(), emptyList(), Near(1, -1_600, -200, 0, 0)), 3)
        val (log, _) = open(file("leg.log", head(), version, *pieces(sameChannel(100, listOf(serving)), 1).map { block(startTick + 100, it) }.toTypedArray(),
            block(startTick + 150, carrying(0xFC, 0x06, bytes(20) { putShort(2, 16).putInt(12, 254) }, adds)),
            *leg.map { block(startTick + 200, it) }.toTypedArray(), block(startTick + 1_300, signal(0x27, 0x8002, ByteArray(4)))))
        val sim = readings(log!!).last().snapshot.sims.single()
        val cell = sim.cells.single { it.rat == com.efira.app.modem.Rat.NR }
        assertEquals(listOf<Any?>(386, 631_968, 78, 80_000), listOf(cell.pci, cell.arfcn, cell.band, cell.bandwidthKhz))
        assertEquals(listOf<Any?>(78, 80, 30), sim.diag!!.nr.single().let { listOf(it.band, it.bandwidthMhz, it.scsKhz) })
    }

    /** A SIP message to ([sent]) or from the network, as the IMS stack's signal has it. */
    private fun sip(sent: Boolean, name: String, text: String): ByteArray {
        val said = text.replace("\n", "\r\n").toByteArray()
        return signal(0xFA, if (sent) 3 else 4, bytes(32) {
            putShort(2, 24).put(4, '['.code.toByte()).put(5, '0'.code.toByte()).put(6, ']'.code.toByte())
            position(7)
            put(name.toByteArray())
            putInt(20, said.size).putInt(24, 0x18987400).putShort(28, 24).putShort(30, said.size.toShort())
        } + said.copyOf((said.size + 3) / 4 * 4))
    }

    /** A packet of a call as the log has it, its speech all ones; [where]: 8 from the IMS stack, 9 to it, 1 and 2 what the air carried. */
    private fun rtp(where: Int, tick: Long, number: Int, stamp: Int, payload: Int, type: Int = 110, v4: Boolean = false): ByteArray {
        val udp = java.nio.ByteBuffer.allocate(20 + payload).putShort(24_216.toShort()).putShort(59_000.toShort()).putShort((20 + payload).toShort()).putShort(0.toShort())
            .put(0x80.toByte()).put(type.toByte()).putShort(number.toShort()).putInt(stamp).putInt(0x1234ABCD).array()
        java.util.Arrays.fill(udp, 20, udp.size, 0xFF.toByte())
        val ip = if (v4) java.nio.ByteBuffer.allocate(20).put(0x45).put(0).putShort((20 + udp.size).toShort()).putInt(0).put(64).put(17).array()
        else java.nio.ByteBuffer.allocate(40).putInt(0x60000000).putShort(udp.size.toShort()).put(17).put(64).array()
        val packet = ip + udp
        val kept = if (where < 8) packet.copyOf(minOf(packet.size, 60)) else packet
        return record(0x28, bytes(16) { putInt(where).putInt(kept.size).putInt(packet.size).putInt(tick.toInt()) } + kept.copyOf((kept.size + 3) / 4 * 4))
    }

    @Test
    fun aCallsSipAndItsSpeech() {
        val sdp = "v=0\nc=IN IP6 2001:db8::1\nm=audio 59000 RTP/AVP 110 103\na=rtpmap:110 AMR/8000\na=rtpmap:103 telephone-event/8000\n"
        fun said(first: String, body: String = "") = "$first\nCall-ID: abc@example\nCSeq: 1 INVITE\nContent-Length: ${body.length}\n\n$body"
        fun lte(tick: Long) = pieces(sameChannel(100, listOf(serving)), 1).map { block(tick, it) }
        val out = arrayListOf(version)
        out += lte(startTick + 100)
        pieces(sip(true, "INVITE", said("INVITE tel:1000 SIP/2.0", sdp)), 5).forEach { out += block(startTick + 200, it) }
        out += block(startTick + 300, sip(false, "200", said("SIP/2.0 200 OK", sdp)))
        // Of the Wi-Fi tunnel: no SIP.
        out += block(startTick + 310, sip(true, "KEEP_ALIVE", "~"), sip(false, "INFORMATION", "\u0001\u0002INVITE"))
        // Two seconds of speech received, the 60th packet lost, each also as the air carried it; sent: silence.
        for (i in 0 until 100) {
            val tick = startTick + 400 + 20L * i
            if (i % 50 == 0) out += lte(tick)
            if (i != 60) out += block(tick, rtp(2, tick, 65_500 + i, 160 * i, 32), rtp(9, tick, 65_500 + i, 160 * i, 32, v4 = false))
            if (i % 8 == 0) out += block(tick, rtp(8, tick, i / 8, 160 * i, 7, v4 = true))
        }
        out += lte(startTick + 2_390)
        out += lte(startTick + 5_500)
        out += block(startTick + 6_600, signal(0x27, 0x8002, ByteArray(4)))
        val (log, _) = open(file("call.log", head(), *out.toTypedArray()))
        assertEquals(listOf("INVITE up", "200 OK down"), messages(log!!))
        val diags = readings(log).map { it.snapshot.takenAt to it.snapshot.sims.single().diag!! }
        val talk = diags.last { it.second.rtpDown != null && it.first < startMs + 2_600 }.second
        val down = talk.rtpDown!!
        // A log keeps no SSRC.
        assertEquals(listOf<Any?>(110, 32, 32, 8_000, 0L, 1L), listOf(down.payloadType, down.payloadBytes, down.speechBytes, down.clockHz, down.ssrc, down.totalLost))
        assertEquals(12.8, down.kbps!!, 0.8)
        assertEquals("AMR 12.20", com.efira.app.modem.speechBySize("AMR/8000", down.speechBytes!!))
        assertEquals(0.0, down.jitterMs, 0.01)
        // Silence is no speech, whatever its size.
        assertEquals(7 to null, talk.rtpUp!!.let { it.payloadBytes to it.speechBytes })
        assertNull(diags.last().second.rtpDown)
    }

    @Test
    fun aCallsSecondIsTheLogsNotTheClocks() {
        val trace = UnisocTrace()
        trace.clock(startTick, startMs)
        fun take(frame: ByteArray) = trace.frame(0, 0, frame.copyOfRange(12, frame.size)) {}
        pieces(sameChannel(100, listOf(serving)), 1).forEach { take(block(startTick, it)) }
        // A packet is a little later than its block, and the block after it may be earlier.
        for (i in 0..100) take(block(startTick + 20L * i, rtp(9, startTick + 20L * i + 7, i, 160 * i, 32)))
        take(block(startTick + 2_002, bytes(4) { putInt(0x1D002AE0) }, stream = 0xF5))
        // Live the last burst is 0.6 s old when it is shown.
        val down = trace.reading(startMs + 2_600)!!.snapshot.sims.single().diag!!.rtpDown!!
        assertEquals(50 to 1_000, down.packets to down.spanMs)
        assertEquals(12.8, down.kbps!!, 0.01)
    }

    /** A second's figures: LTE's bytes, and with event 9500 NR's too. */
    private fun second(number: Int, code: Int, lteDown: Int, lteUp: Int, nrDown: Int = 0, nrUp: Int = 0) = signal(0x45, code, bytes(24 + 1_112) {
        putShort(2, 16).putInt(8, number).putInt(12, 1_112).putInt(24 + 396, lteUp).putInt(24 + 400, lteDown).putInt(24 + 812, nrUp).putInt(24 + 816, nrDown)
    })

    @Test
    fun theRatesOfTheTechnologiesInUse() {
        fun lte(tick: Long) = pieces(sameChannel(100, listOf(serving)), 1).map { block(tick, it) }
        val leg = pieces(nrChannel(156_510, 7, Near(243, -1_709, -256, -56, 0), emptyList(), emptyList(), Near(1, -1_600, -200, 0, 0)), 3)
        val (log, _) = open(file("rates.log", head(), version, *(lte(startTick + 100) + leg.map { block(startTick + 150, it) }).toTypedArray(),
            block(startTick + 900, second(3_002, 0x6802, 1_250_000, 125_000)),
            *(lte(startTick + 1_100) + leg.map { block(startTick + 1_200, it) }).toTypedArray(),
            block(startTick + 1_900, second(9_500, 0x680A, 125, 250, 12_500_000, 2_500_000)),
            *(lte(startTick + 2_100) + lte(startTick + 5_100)).toTypedArray()))
        val totals = readings(log!!).map { it.snapshot.sims.single().diag!!.totals }
        // An event without NR says nothing of the leg.
        assertEquals(SourceTotals(lteDown = 10.0, lteUp = 1.0), totals[0])
        assertEquals(SourceTotals(lteDown = 0.001, lteUp = 0.002, nrDown = 100.0, nrUp = 20.0), totals[1])
        assertNull(totals.last())
    }

    /** [second] with LTE's scheduling: blocks, counts by MCS index, resource blocks and error rate, received and sent. */
    private fun scheduled(number: Int, code: Int, down: Map<Int, Int>, up: Map<Int, Int>) = signal(0x45, code, bytes(24 + 1_112) {
        putShort(2, 16).putInt(8, number).putInt(12, 1_112)
        val e = 24
        putInt(e + 396, 125_000).putInt(e + 400, 1_250_000).putInt(e + 812, 125_000).putInt(e + 816, 1_250_000)
        putInt(e + 372, 200).putInt(e + 376, 880).putInt(e + 404, 13)
        for ((index, count) in up) putInt(e + 408 + 4 * index, count)
        for ((index, count) in down) putInt(e + 536 + 4 * index, count)
        putInt(e + 664, 27).putInt(e + 668, 100).putInt(e + 672, 7).putInt(e + 676, 11)
    })

    /** A trace point of the physical layer. */
    private fun point(number: Int, vararg words: Int) = record(number, bytes(4 * words.size) { words.forEach(::putInt) })

    /** An LTE carrier's assignment and its block: new, or sent again. */
    private fun assigned(carrier: Int, rbs: Int, mcs: Int, bits: Int, new: Boolean = true) =
        point(if (carrier == 0) 0x1D003D2 else 0x1D003D5, carrier, 3, rbs, 0, 3, 3, 1, 0, 0, 4) + point(if (carrier == 0) 0x1D003D3 else 0x1D003D6, carrier, 1, if (new) 1 else 0, mcs, bits)

    private fun received(rbs: Int, mcs: Int, rate: Int, bits: Int, layers: Int, order: Int, new: Int = 1) = point(0x2880363, 0, 7, new, 6, rbs, mcs, 0xC0010, rate, bits, bits + 40, layers, 0x70200 or order, 106, 9_323)

    /** What the phone reported of its channel, by carrier: rank and CQI. */
    private fun reported(first: Pair<Int, Int>, second: Pair<Int, Int>) = signal(0xFC, 0x0B, bytes(732) {
        putShort(2, 728).putShort(24, first.first.toShort()).putShort(26, first.second.toShort()).putShort(456, second.first.toShort()).putShort(458, second.second.toShort())
    })

    /** LTE's rates by layer, kbit/s: RLC received and sent, MAC received and sent. */
    private fun lteLayers(rlcDown: Int, rlcUp: Int, macDown: Int, macUp: Int) = signal(0xFC, 0x28F, bytes(208) {
        putShort(2, 204).putInt(44, rlcDown).putInt(68, rlcUp).putInt(76, macDown).putInt(100, macUp)
    })

    /** NR's: sent and received from the physical layer up to PDCP. */
    private fun nrLayers(up: List<Int>, down: List<Int>) = signal(0xF9, 0x27F, bytes(352) {
        putShort(2, 348)
        up.forEachIndexed { i, v -> putInt(8 + 4 * i, v) }
        down.forEachIndexed { i, v -> putInt(28 + 4 * i, v) }
    })

    private fun counted(number: Int, lteDown: Int, nrDown: Int, nrUp: Int = 0) = signal(0x45, if (number == 9_500) 0x680A else 0x6802, bytes(24 + 1_112) {
        putShort(2, 16).putInt(8, number).putInt(12, 1_112).putInt(24 + 400, lteDown).putInt(24 + 812, nrUp).putInt(24 + 816, nrDown).putInt(24 + 316, 5_000).putInt(24 + 320, 100)
    })

    /** The serving cells and a second of blocks, 100 ms apart, on the points' own clock, a third of a second behind. */
    private fun traced(leg: Boolean, blocks: (Int) -> ByteArray, vararg told: ByteArray): Array<ByteArray> {
        val cells = pieces(sameChannel(100, listOf(serving)), 1) + pieces(sameChannel(1_801, listOf(Near(183, -1_750, -200, -10, -1_200)), carrier = 2), 2) +
            if (leg) pieces(nrChannel(156_510, 7, Near(243, -1_709, -256, -56, 0), emptyList(), emptyList(), Near(1, -1_600, -200, 0, 0)), 3) else emptyList()
        return (cells.map { block(startTick + 100, it) } + (0 until 13).map { block(startTick - 200 + 100 * it, blocks(it), stream = 0xF5) } +
            told.map { block(startTick + 1_050, it) } + cells.map { block(startTick + 1_100, it) } + cells.map { block(startTick + 1_400, it) }).toTypedArray()
    }

    @Test
    fun theBlocksOfEachCarrier() {
        // By two MCS tables: 25 456 bits are index 14 of the one without 256QAM on 100 blocks, 55 056 index 17 of the one with it on 100.
        val (log, _) = open(file("blocks.log", head(), version, *traced(true, { i ->
            assigned(0, 100, 14, 25_456) + assigned(0, 96, 14, 24_496) + assigned(0, 100, 30, 25_456, new = false) + point(0x1D00026, 0, 0, 0xFFFF, 4, 50) + assigned(0, 25, 10, 328, new = false) + point(0x1D00026, 1, 0, 0x5ADB, 4, 50) +
                assigned(1, 100, 17, 55_056) + point(0x1A00091, 0, 3, 1, 3, 80, 0, 0, 14_112, 1, 32) + point(0x1A00091, 0, 0x203, 0, 3, 80, 0, 0, 14_112, 0, 32) +
                received(106, 16, 1_438, 53_248, 1, 6) + received(50, 3, 898, 10_504, 2, 2) + received(106, 29, 0, 53_248, 1, 4, new = 0) +
                point(0x288030A, 0, 881, 0, 7, 25_252, 3, 1, 10, 81, 0, 14, 4, 10) + point(0x290028A, 14_112, i % 16) +
                point(0x29800C1, 1, 2, 6, 0x50000000, 5, 5, 0x40000000, 0, 0, 0, 0) +
                // A PUSCH at the limit and one 5 dB under it, then PUCCH; one block of a PUSCH is no PUCCH.
                point(0x1A00084, 0, 2, 80, -16, 23, 0) + point(0x1A00084, 0, 2, 4, 5, 23, 0) + point(0x1A8001C, 144, 11, 0, 1, 0, 19_300, 5) + point(0x1A8001C, 368, 25, -12, 80, 0, 19_300, 5) +
                point(0x2980128, 221, 368, 888, 0, 312, 576, -331, 0, 0) + point(0x2980127, 1, 192, 192, 0, 364, 2_016, -1_824, 0, 192, 0, 0) + point(0x17021B8, 0, -12, 23, 300, 13, 160) + point(0x1980EAE, 1, if (i % 4 == 0) 2 else 4, 0, 0, 0)
        }, reported(1 to 10, 2 to 8), lteLayers(9_000, 300, 10_000, 400), nrLayers(listOf(1_200, 1_100, 1_000, 900), listOf(6_500, 6_400, 6_300, 9_000)), counted(9_500, 130_000, 79_000, 17_000))))
        val diag = readings(log!!).last().snapshot.sims.single().diag!!
        assertTrue(diag.ratesMeasured)
        assertNull(diag.totals)
        val (first, second) = diag.carriers
        assertEquals(listOf<Any?>(30, 98.667, 14.0, 33.333, "16QAM", 3, 10.0, 1), listOf(first.transportBlocks, first.rbs, first.mcs, first.bler, first.modulation, first.transmissionMode, first.cqi0, first.reportedRank))
        assertEquals(listOf<Any?>(listOf(0.754, 0.0), listOf(14.0, null)), listOf(first.cwMbps, first.cwMcs))
        assertEquals(0.754, first.mbps, 1e-9)
        assertEquals(listOf<Any?>(10, 100.0, 17.0, 0.0, "64QAM", 8.0, 2), listOf(second.transportBlocks, second.rbs, second.mcs, second.bler, second.modulation, second.cqi0, second.reportedRank))
        assertEquals(listOf<Any?>(0.282, 80.0, 50.0), listOf(first.ulMbps, first.ulRbs, first.ulBler))
        assertNull(second.ulMbps)
        assertEquals(listOf<Any?>(20.5, 9.0, null), listOf(first.ulPower, first.ulPucch, second.ulPower))
        assertEquals(listOf(2, 2) to listOf(100L, 1_801L), diag.caCarriers.map { it.state } to diag.caCarriers.map { it.earfcn })
        assertEquals(false, diag.caCarriers[1].goesUp)
        assertEquals(listOf<Any?>("16QAM", 0L, 10L, null), listOf(first.ulModulation, first.ulMods!![0], first.ulMods!!.sum(), second.ulModulation))
        val nr = diag.nr.single()
        assertEquals(listOf<Any?>(13.8, 12.0, -12.0), listOf(Math.round(nr.ulPower!! * 10) / 10.0, nr.ulPucch, nr.ulHeadroom))
        assertEquals(listOf<Any?>(30, 9.5, 1.333, "QPSK", 4, 2), listOf(nr.transportBlocks, nr.mcs, nr.layers, nr.modulation, nr.cqi, nr.ri))
        assertEquals(1.17, nr.mbps, 1e-9)
        assertEquals(listOf<Any?>(0.141, 81.0, 4.0, 30.0, 10.0), listOf(nr.ulMbps, nr.ulRbs, nr.ulMcs, nr.dlGrants, nr.ulGrants))
        // The one block whose process had a grant.
        assertEquals("QPSK" to listOf(0L, 1L, 0L, 0L, 0L, 0L), nr.ulModulation to nr.ulMods)
        assertEquals(listOf<Any?>(10.24, 0.41, 9.216, 0.307), diag.lteLayers!!.let { listOf(it.macDown, it.macUp, it.rlcDown, it.rlcUp) })
        assertEquals(listOf<Any?>(6.554, 1.126, 6.451, 1.024, 9.216, 0.922, 6.656), diag.nrLayers!!.let { listOf(it.macDown, it.macUp, it.rlcDown, it.rlcUp, it.pdcpDown, it.pdcpUp, it.phyDown) })
    }

    /** Points that do not add up to the modem's own counters are other points: the technology's totals are shown, as without them. */
    /** An SCell measured without blocks or a report of its channel is configured, not activated. */
    @Test
    fun anScellThatIsNotUsed() {
        val (log, _) = open(file("quiet.log", head(), version, *traced(false, { assigned(0, 12, 10, 3_624) }, reported(1 to 11, 0 to 0), counted(9_500, 5_000, 0))))
        assertEquals(listOf(2, 1), readings(log!!).last().snapshot.sims.single().diag!!.caCarriers.map { it.state })
    }

    /** Two codewords an assignment, the second in a point of its own; one left out has no bits. */
    @Test
    fun twoLayersOnLte() {
        fun second(bits: Int) = point(0x1D003D4, 0, 1, 1, if (bits > 0) 10 else 0, bits)
        val (log, _) = open(file("rank2.log", head(), version, *traced(false, { i ->
            assigned(0, 12, 10, 3_624) + second(3_624) + assigned(0, 12, 10, 3_624) + second(if (i % 2 == 0) 3_624 else 0)
        }, reported(2 to 11, 1 to 8), counted(9_500, 15_000, 0))))
        val carrier = readings(log!!).last().snapshot.sims.single().diag!!.carriers.first()
        assertEquals(listOf<Any?>(35, 2, listOf(5L, 15L, 0L, 0L), 1.75, 2), listOf(carrier.transportBlocks, carrier.rank, carrier.ranks, carrier.layers, carrier.reportedRank))
        assertEquals(listOf<Any?>(0.126, listOf(0.072, 0.054), listOf(10.0, 10.0), listOf("16QAM", "16QAM")), listOf(carrier.mbps, carrier.cwMbps!!.map { Math.round(it * 1e5) / 1e5 }, carrier.cwMcs, carrier.cwModulation))
    }

    /** A VoNR call's second: a block of 360 bits for each packet, MCS 2 of the table without 256QAM, 193/1024. */
    @Test
    fun theBlocksOfACall() {
        val (log, _) = open(file("vonr.log", head(), version, *traced(true, { i ->
            received(8, 2, 193, 360, 1, 2) + received(8, 0, 120, 448, 2, 2) + point(0x288030A, 0, 881, 0, 7, 25_252, 3, 1, 10, 3, 0, 14, 5, i % 16)
        }, counted(9_500, 0, 1_010))))
        val nr = readings(log!!).last().snapshot.sims.single().diag!!.nr.single()
        assertEquals(listOf<Any?>(20, 1.0, 8.0, 1.5, "QPSK", 0.008), listOf(nr.transportBlocks, nr.mcs, nr.rbs, nr.layers, nr.modulation, nr.mbps))
    }

    @Test
    fun pointsTheCountersContradict() {
        val wrong = { _: Int -> assigned(0, 100, 14, 25_456) }
        val (log, _) = open(file("wrong.log", head(), version, *traced(false, wrong, counted(3_002, 2_500_000, 0), counted(3_002, 2_500_000, 0), counted(3_002, 2_500_000, 0))))
        val diag = readings(log!!).last().snapshot.sims.single().diag!!
        assertFalse(diag.ratesMeasured)
        assertEquals(SourceTotals(lteDown = 20.0, lteUp = 0.0), diag.totals)
        assertNull(diag.carriers[0].modulation)
        // Another firmware's are not taken until they agree.
        val other = smp(1, 0x9D, bytes(8) { putInt(-1).putShort(100) } + "\nBASE  Version:    5G_MODEM_V3_25B\nHW Version:        ums9632_modem\n".toByteArray())
        val right = { _: Int -> assigned(0, 100, 14, 25_456) + assigned(1, 100, 14, 25_456) }
        val (unknown, _) = open(file("other.log", head(), other, *traced(false, right, counted(3_002, 20_000, 0))))
        assertFalse(readings(unknown!!).last().snapshot.sims.single().diag!!.ratesMeasured)
        val (agreed, _) = open(file("agreed.log", head(), other, *traced(false, right, counted(3_002, 63_640, 0))))
        assertTrue(readings(agreed!!).last().snapshot.sims.single().diag!!.ratesMeasured)
    }

    private fun accesses(log: File): List<RachAccess> {
        val session = ModemSession.load(log, MessageDecoder(::asset))
        return session.view(startMs + 20_000).rach[0].orEmpty()
    }

    /** A preamble with its power, and the response: timing advance, when the preamble went, Msg3's scrambling. */
    private fun preamble(index: Int, dbm: Int) = point(0x1A0008E, 0, 16 * dbm, 0, -110, 260, 384) + point(0x1A00094, 0, index, 3, 100)

    private fun response(advance: Int, frame: Int, subframe: Int, rnti: Int, pci: Int) = point(0x1A00057, 0xF000 or advance, 0) + point(0x1A00064, subframe shl 16 or frame) + point(0x1A00064, 0x1C10) +
        listOf(10, 0, 0, 0, 0, rnti shl 14 or (7 shl 9) or pci, 0, 0).fold(ByteArray(0)) { all, v -> all + point(0x1A00065, v) }

    private fun access(frame: Int, subframe: Int) = signal(0xFC, 0x210, bytes(40) { putShort(2, 36).putShort(32, subframe.toShort()).putShort(34, frame.toShort()).putShort(36, 9) })

    @Test
    fun randomAccessOnLte() {
        fun lte(tick: Long) = pieces(sameChannel(100, listOf(serving)), 1).map { block(tick, it) }.toTypedArray()
        val request = carrying(0xFC, 7, bytes(32) { putInt(12, 254) }, hex("4012345678A6"))
        val setup = carrying(0xFC, 5, bytes(48) { putInt(12, 254) }, hex("60"))
        val (log, _) = open(file("rach.log", head(), version, *lte(startTick + 100),
            block(startTick + 400, preamble(28, 5), stream = 0xF5), block(startTick + 440, preamble(33, 7), stream = 0xF5),
            block(startTick + 700, request), block(startTick + 450, response(10, 385, 7, 0x5ADB, 254), stream = 0xF5),
            block(startTick + 715, access(385, 7)), block(startTick + 730, setup), *lte(startTick + 1_000),
            // The access told of before its points, which come within half a second.
            block(startTick + 2_000, access(12, 4)), block(startTick + 1_680, preamble(52, 7) + response(11, 12, 4, 0x5C23, 254), stream = 0xF5),
            *lte(startTick + 2_100), *lte(startTick + 5_000)))
        val (first, second) = accesses(log!!)
        assertEquals(RachReason.CONNECTION_REQUEST to RachResult.SUCCESS, first.reason to first.result)
        assertEquals(listOf<Any?>(28, 5, RachResult.NO_RESPONSE, null), first.attempts[0].let { listOf(it.preamble, it.actualTxPower, it.result, it.timingAdvance) })
        assertEquals(listOf<Any?>(33, 7, "385.7", 8, 10, 0x5ADB, true, 254), first.attempts[1].let { listOf(it.preamble, it.actualTxPower, it.sent.toString(), it.raRnti, it.timingAdvance, it.temporaryRnti, it.contentionPassed, it.pci) })
        // Nothing of the stack says why, nor how it ended.
        assertEquals(null to null, second.reason to second.result)
        assertEquals(listOf<Any?>(52, 11, 5), second.last!!.let { listOf(it.preamble, it.timingAdvance, it.raRnti) })
        assertEquals(11, readings(log).last().snapshot.sims.single().diag!!.lteTimingAdvance)
    }

    @Test
    fun randomAccessOnNr() {
        val cell = pieces(nrChannel(372_750, 0, Near(342, -1_709, -256, -56, 0), emptyList(), emptyList(), Near(1, -1_600, -200, 0, 0)), 3)
        fun nr(tick: Long) = cell.map { block(tick, it) }.toTypedArray()
        val sent = point(0x290005E, 1, 0, 7, 149, 10) + point(0x298012D, 126, 256, 256, 1, 0, -69, -69) + point(0x298001E, 366, 12, 0, 0, 5, 0, 17)
        val answer = point(0x20800E7, 7, 0x135106, 0x4A16) + point(0x29008F6, 7, 0x135106, 1, 150, 3, 4, 0, 0, 0, 9)
        val served = point(0x288027B, 0x4A16, 69, 0, 1, 0, 3, 1, 0, 0, 112, 0)
        val (log, _) = open(file("nr.log", head(), version, *nr(startTick + 100), block(startTick + 200, sent, stream = 0xF5), block(startTick + 208, answer, stream = 0xF5),
            block(startTick + 240, served, stream = 0xF5), *nr(startTick + 700), *nr(startTick + 1_200), *nr(startTick + 5_000)))
        val access = accesses(log!!).single()
        assertEquals(RachResult.SUCCESS, access.result)
        assertEquals(listOf<Any?>(5, 16, "149.7", "150.3", 99, 7, 0x4A16), access.last!!.let { listOf(it.preamble, it.actualTxPower, it.sent.toString(), it.answered.toString(), it.raRnti, it.timingAdvance, it.temporaryRnti) })
        assertEquals(7, readings(log).last().snapshot.sims.single().diag!!.nrTimingAdvance)
    }

    private fun named(log: File): List<String> = RandomAccessFile(log, "r").use { input ->
        val opened = LogFormat.open(input.channel)
        val stream = L3Stream()
        opened.chunks.flatMap { LogFormat.records(input.channel, it).toList() }.filterIsInstance<SignalRecord>().mapNotNull { (QcDecode.log(it.raw, stream, SdmState()) as? L3Message)?.name }
    }

    private fun gsmCell(dbm: Int) = signal(0xA8, 0x6804, bytes(48) {
        putShort(2, 44).putInt(8, 5_000).putInt(12, 24).putShort(24, 262).putShort(26, 2).putShort(28, 2).putShort(30, 666).putInt(32, 63_488)
        putShort(36, 4).put(43, 27).putShort(44, dbm.toShort())
    })

    /** The cells kept for reselection: ARFCN, BSIC, RXLEV, C1, C2. */
    private fun gsmCells(vararg cells: List<Int>) = signal(0xA8, 0x10, bytes(108) {
        cells.forEachIndexed { i, (arfcn, bsic, level, c1, c2) ->
            val o = 8 + 14 * i
            putShort(o, 1).putShort(o + 2, arfcn.toShort()).put(o + 4, bsic.toByte()).put(o + 5, level.toByte()).putShort(o + 6, c1.toShort()).putShort(o + 8, c2.toShort())
        }
    })

    private fun gsmMessage(up: Boolean, pdu: ByteArray) = signal(0xA8, if (up) 1 else 3, bytes(if (up) 268 else 272) {
        putInt(8, 1).putInt(12, pdu.size)
        position(16)
        put(pdu)
    })

    @Test
    fun aCallOn2G() {
        val granted = signal(0xA8, 6, bytes(48) {
            putShort(6, 4).putInt(8, 6).putInt(16, 2_517_151)
            position(20)
            put(hex("2d063f0059600449ec9101002b2b2b2b2b2b2b2b2b2b2b"))
        })
        fun request(copy: Int) = signal(0xA8, 0x20B, bytes(20) { putInt(4, 0x241D4901).put(8, 0x11).put(13, copy.toByte()) })
        fun sacch(level: Int, advance: Int) = signal(0xA8, 0x15C, bytes(40) { putInt(12, 23).put(16, level.toByte()).put(17, advance.toByte()) })
        val report = signal(0xA8, 2, bytes(44) {
            putInt(16, 18)
            position(20)
            put(hex("0615df1f11a713720ea80bfbc485b332bab2"))
        })
        val paging = signal(0xA8, 6, bytes(48) {
            putInt(16, 2_517_200)
            position(20)
            put(hex("15062100") + hex("01f0") + ByteArray(17) { 0x2B })
        })
        val cells = gsmCells(listOf(4, 27, 39, 35, 35), listOf(6, 42, 37, 26, 26), listOf(43, 63, 32, 0, 0))
        val (log, said) = open(file("2g.log", head(), version, block(startTick + 100, gsmCell(-71), cells),
            block(startTick + 200, request(0), request(1)), block(startTick + 280, granted, granted, paging), block(startTick + 500, sacch(5, 1), report),
            block(startTick + 700, gsmMessage(false, hex("063517")), gsmMessage(true, hex("0332"))), block(startTick + 1_000, gsmCell(-72), sacch(5, 1), report),
            block(startTick + 1_100, gsmMessage(false, hex("062ec7b0f1050510000000000000000000001f000000fc00634103062095") + ByteArray(4)), sacch(9, 0)),
            block(startTick + 1_600, point(0x19007A4, 4, 0) + point(0x19007A4, 4, 3) + point(0x19003EA, 0x0302), stream = 0xF5),
            block(startTick + 2_000, gsmCell(-72), cells, sacch(9, 0), report), block(startTick + 2_100, gsmMessage(false, hex("060d00"))), block(startTick + 3_100, gsmCell(-72), cells)))
        assertEquals(said.toString(), true, log != null)
        val sims = readings(log!!).map { it.snapshot.sims.single() }
        assertEquals(listOf<Any?>(listOf(6, 42, -73.0), listOf(43, 63, -78.0)), sims.last().cells.drop(1).map { listOf(it.arfcn, it.pci, it.rssi) })
        assertEquals(listOf(4 to 35, 6 to 26), sims.last().diag!!.gsm!!.reselection.map { it.arfcn to it.c2 })
        val channels = sims.map { it.diag!!.gsm!!.dedicated }
        val first = channels.first { it?.cipher != null }!!
        assertEquals(listOf<Any?>(3, 3, 1, 4, 3, 5, 1, 31, 1), listOf(first.type, first.subchannel, first.timeslot, first.arfcn, first.cipher, first.txLevel, first.timingAdvance, first.rxLevFull, first.rxQualFull))
        val voice = channels.last { it != null }!!
        assertEquals(listOf<Any?>(0, null, 7, true, 3, 49, 0x41, 9, 0), listOf(voice.type, voice.arfcn, voice.timeslot, voice.hopping, voice.maio, voice.hsn, voice.mode, voice.txLevel, voice.timingAdvance))
        assertNull(channels.last())
        // Modes 0, 2, 4 and 7 of AMR on a full rate channel: 7.40 kbit/s sent is the third of them, 12.2 received the fourth.
        assertEquals(GsmSpeech(11, 7, 2, 0x95, 0x95, null), sims.mapNotNull { it.diag!!.gsm!!.speech }.first { it.ulIndex != null })
        assertNull(sims.last().diag!!.gsm!!.speech)
        val names = named(log)
        assertEquals(listOf("Channel Request", "Immediate Assignment"), names.filter { it.startsWith("Channel Req") || it.startsWith("Immediate") })
        assertEquals(listOf("Ciphering Mode Command", "Assignment Command", "Channel Release"), names.filter { it.endsWith("Command") || it.endsWith("Release") })
        assertTrue(names.none { it.startsWith("Paging") })
    }

    /** A block period on the packet channel: scheme (9 is MCS-1; 0 a control block), halves that failed, the block's first octets. */
    private fun radio(vararg blocks: Triple<Int, Int, String>) = signal(0xA8, 7, bytes(44 + 176 * blocks.size) {
        blocks.forEachIndexed { i, (scheme, failed, head) ->
            val o = 32 + 176 * i
            putInt(o + 8, 2_517_151).putShort(o + 12, 32).putShort(o + 14, 172).putInt(o + 16, failed).putInt(o + 20, 10).putInt(o + 24, scheme)
            hex(head).forEachIndexed { k, v -> put(o + 28 + k, v) }
        }
    })

    @Test
    fun edgeOn2G() {
        fun sent(scheme: Int, new: Boolean, frame: Int) = signal(0xA8, 0x178, bytes(192) { putInt(8, frame).putInt(12, if (new) 5 else 1).putInt(24, 10).putInt(28, 0x100 + scheme) })
        val llc = signal(0xA8, 0x1CE, bytes(64) { putInt(12, 506) }) + signal(0xA8, 0x198, bytes(552) { putInt(28, 44) })
        val assigned = radio(Triple(0, 0, "4208010014141b00492004c321512b2b2b2b2b2b2b2b2b"), Triple(0, 0, "40942b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b"))
        val (log, _) = open(file("edge.log", head(), version, block(startTick + 100, gsmCell(-71)),
            block(startTick + 300, assigned, radio(Triple(17, 0, "008f"), Triple(17, 1, "00c2")), radio(Triple(17, 3, "008f")), radio(Triple(13, 0, "18c2"))),
            block(startTick + 600, sent(16, true, 7), sent(16, false, 7), sent(16, true, 12), sent(11, true, 16), llc), block(startTick + 1_050, gsmCell(-70)), block(startTick + 4_000, gsmCell(-70))))
        val diags = readings(log!!).map { it.snapshot.sims.single().diag!! }
        val gprs = diags.first { it.gprs != null }.gprs!!
        // 148 and 74 octets of MCS-9, 56 of MCS-5 came whole; 136 twice and 37 were new.
        assertEquals(listOf<Any?>(4.0, 15, 2.224, 4.048, 2, 1), listOf(gprs.dlBlocks, gprs.dlCodingScheme, gprs.dlRlcKbps, gprs.dlKbps, gprs.dlTimeslots, gprs.dlTbf!!.timeslotList.size))
        assertEquals(listOf<Any?>(4.0, 14, 2.472, 0.352, 2, 25.0), listOf(gprs.ulBlocks, gprs.ulCodingScheme, gprs.ulRlcKbps, gprs.ulKbps, gprs.ulTimeslots, gprs.rlcRetx))
        assertEquals(1, gprs.timingAdvance)
        assertNull(diags.last().gprs)
        assertEquals(listOf("Packet Downlink Assignment"), named(log).filter { it.startsWith("Packet") })
    }

    /** The physical layer's report of an NR cell: MCS and error rate, received and sent. */
    private fun nrReport(arfcn: Int, pci: Int, down: Pair<Int, Int>, up: Pair<Int, Int>) = signal(0xF9, 0x1AF, bytes(1_216) {
        putShort(2, 1_212).putInt(4, 1).putShort(14, pci.toShort()).putInt(16, arfcn)
        put(32, down.first.toByte()).put(33, 6).putShort(40, 106).putShort(44, down.second.toShort()).putInt(20, 1_770_100).putInt(24, 1_865_100).putInt(28, 371_112).put(64, up.first.toByte()).put(69, up.second.toByte())
    })

    @Test
    fun theSchedulingOfASecond() {
        fun lte(tick: Long) = pieces(sameChannel(100, listOf(serving)), 1).map { block(tick, it) }
        val leg = pieces(nrChannel(156_510, 7, Near(243, -1_709, -256, -56, 0), emptyList(), emptyList(), Near(1, -1_600, -200, 0, 0)), 3)
        val near = mapOf(14 to 10, 16 to 20, 29 to 5)
        val sent = mapOf(25 to 4, 27 to 4)
        val (log, _) = open(file("air.log", head(), version, *(lte(startTick + 100) + leg.map { block(startTick + 150, it) }).toTypedArray(),
            block(startTick + 800, nrReport(156_510, 243, 18 to 12, 14 to 9)),
            block(startTick + 900, scheduled(9_500, 0x680A, near, sent)),
            *(lte(startTick + 1_100) + leg.map { block(startTick + 1_150, it) }).toTypedArray(),
            // With an SCell the counts by MCS are of both, the rest the PCell's.
            *pieces(sameChannel(1_801, listOf(Near(183, -1_750, -200, -10, -1_200)), carrier = 2), 2).map { block(startTick + 1_800, it) }.toTypedArray(),
            block(startTick + 1_900, scheduled(3_002, 0x6802, mapOf(10 to 50, 12 to 50), sent)),
            *(lte(startTick + 2_100) + lte(startTick + 5_100)).toTypedArray()))
        val diags = readings(log!!).map { it.snapshot.sims.single().diag!! }
        val cell = diags[0].carriers.single()
        assertEquals(listOf<Any?>(15.33, 100.0, 11.0, 26.0, 27.0, 7.0, 13.0), listOf(Math.round(cell.mcs!! * 100) / 100.0, cell.rbs, cell.bler, cell.ulMcs, cell.ulRbs, cell.ulBler, cell.cqi0))
        val nr = diags[0].nr.single()
        assertEquals(listOf<Any?>(18.0, 12.0, 14.0, 9.0, null), listOf(nr.mcs, nr.bler, nr.ulMcs, nr.ulBler, nr.rbs))
        assertEquals(listOf<Any?>(373_020L, 354_020L, 15, 20), listOf(nr.dlArfcn, nr.uplinkArfcn, nr.scsKhz, nr.bandwidthMhz))
        assertEquals(listOf(listOf<Any?>(null, 100.0, 11.0, 26.0), listOf<Any?>(null, null, null, null)), diags[1].carriers.map { listOf(it.mcs, it.rbs, it.bler, it.ulMcs) })
        assertNull(diags.last().carriers.single().ulMcs)
    }

    @Test
    fun aGsmCell() {
        val cell = signal(0xA8, 0x6804, bytes(48) {
            putShort(2, 16).putInt(8, 5_000).putInt(12, 24).putShort(24, 1).putShort(26, 1).putShort(28, 2).putShort(30, 666).putInt(32, 4_660).putShort(36, 45).put(43, 25).putShort(44, -82)
        })
        val (log, _) = open(file("gsm.log", head(), version, block(startTick + 100, cell), block(startTick + 1_100, signal(0x27, 0x8002, ByteArray(4)))))
        val sim = readings(log!!).last().snapshot.sims.single()
        assertEquals(NetworkMode.GSM, sim.mode)
        val c = sim.primary!!
        assertEquals(listOf<Any?>("001", "01", 666, 4_660L, 45, 25, 900, -82.0), listOf(c.mcc, c.mnc, c.tac, c.cellId, c.arfcn, c.pci, c.band, c.rssi))
    }

    @Test
    fun framesWithoutAClockBeginWhenTold() {
        val frames = frames().drop(2)
        val (log, said) = open(file("bare.smpraw", *frames.toTypedArray()), "--start", (startMs - 200).toString())
        val info = org.json.JSONObject(said.first { it.startsWith("I ") }.substring(2))
        assertEquals("given", info.getString("timeFrom"))
        assertEquals(startMs + 3_100, readings(log!!).last().snapshot.takenAt)
    }

    @Test
    fun aLogWithoutCellsIsRefused() {
        val (log, said) = open(file("empty.log", head(), version, block(startTick, signal(0x27, 0x8002, ByteArray(4)))))
        assertNull(log)
        assertEquals("the modem had no cell in the log", said.last())
        assertTrue(!File(directory, "empty.log.mlog").exists())
    }

    // ── A log's raw stream back into a file ───────────────────────────────

    private fun entry(ms: Long, frame: ByteArray) = bytes(14) { put(0x74).put(0).putLong(ms).putInt(frame.size) } + frame

    private fun exported(name: String, entries: List<ByteArray>): ByteArray {
        val file = File(directory, name)
        val meta = LogMeta(startMs, "", "", 0, zone)
        val session = ModemSession.live(file, meta, ModemProcessor(MessageDecoder(::asset)), SdmState())
        entries.forEachIndexed { i, e -> session.addDiag(DiagRecord(startMs + i, DiagRecord.UNISOC, e)) }
        session.close()
        val out = ByteArrayOutputStream()
        RandomAccessFile(file, "r").use {
            assertEquals(DiagExport.SMPRAW, DiagExport.extension(it.channel))
            DiagExport.write(it.channel, out)
        }
        return out.toByteArray()
    }

    @Test
    fun theExportIsThePhonesOwnFile() {
        val frames = frames()
        // Each frame read 40 ms after the modem made it, the older ones when the recording began.
        val ticks = frames.map { com.efira.app.modem.unisoc.UnisocTrace.tick(it, 0, it.size) }
        val made = exported("raw.mlog", frames.mapIndexed { i, f -> entry(startMs + 40 + maxOf(0, ticks[i] - startTick), f) })
        val head = ByteBuffer.wrap(made).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0x12345678, head.getInt(0))
        assertEquals(1_798_208_734, head.getInt(4))
        assertEquals(789_000, head.getInt(8))
        assertEquals(startTick, head.getInt(12).toLong())
        assertArrayEquals(frames.fold(ByteArray(0)) { all, f -> all + f }, made.copyOfRange(16, made.size))

        val (log, _) = open(file("again.smpraw", made))
        assertEquals(254, readings(log!!).last().snapshot.sims.single().primary!!.pci)
    }

    @Test
    fun aModemStartedAnewGetsAHeadOfItsOwn() {
        val first = block(500_000, event(100, 254, -99, -11))
        val second = block(9_000, event(100, 254, -98, -10))
        val made = exported("restart.mlog", listOf(entry(startMs, first), entry(startMs + 60_000, second)))
        assertEquals(16 + first.size + 16 + second.size, made.size)
        val head = ByteBuffer.wrap(made).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0x12345678, head.getInt(16 + first.size))
        assertEquals(1_798_208_734 + 60, head.getInt(16 + first.size + 4))
        assertEquals(9_000, head.getInt(16 + first.size + 12))
    }
}
