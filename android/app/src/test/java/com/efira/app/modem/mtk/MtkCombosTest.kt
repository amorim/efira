package com.efira.app.modem.mtk

import com.efira.app.modem.qc.CaCombo
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.util.zip.GZIPInputStream

/**
 * Band combinations out of a MediaTek modem's log. combos_nr17.json and combos_nr15.json are what [MtkComboFormat.parse]
 * makes of the databases of a Dimensity 8400 (MOLY.NR17.R2) and an 800U (MOLY.NR15.R3); dimensity8400_combos_lte.gz are the
 * 8400's own messages at one UE Capability Enquiry, dimensity9400_combos_lte.gz a Dimensity 9400's (MOLY.NR17.R2.MP1), read
 * without its database, dimensity8400_combos_nr.gz its traces as it built its 5G capabilities,
 * with the phone's default filter. The other NR traces are made here by the databases' layouts.
 */
class MtkCombosTest {
    @get:Rule
    val folder = TemporaryFolder()

    private fun resource(name: String) = javaClass.getResourceAsStream("/mtk/$name")!!

    private fun format(name: String) = MtkComboFormat.of(JSONObject(resource(name).bufferedReader().readText()))

    private fun log(name: String, records: Int): List<MtkCombos.Raw> = DataInputStream(GZIPInputStream(resource(name))).use { input ->
        List(records) { MtkCombos.Raw(input.readLong(), ByteArray(input.readInt()).also(input::readFully)) }.also { assertEquals(-1, input.read()) }
    }

    private fun enquiry() = log("dimensity8400_combos_lte.gz", 5)

    private fun CaCombo.text() = bands.joinToString(" ") { b ->
        b.name + b.dlClass + b.dlLayers.joinToString("") + b.dlMhz.joinToString("+", "@").takeIf { b.dlMhz.isNotEmpty() }.orEmpty() +
            (b.ulClass?.let { "^$it" + b.ulLayers.joinToString("") } ?: "")
    }

    @Test
    fun formatSurvivesItsJson() {
        for (name in listOf("combos_nr17.json", "combos_nr15.json")) {
            val read = format(name)
            assertTrue(read.hasNr)
            assertEquals(read.toJson().toString(), MtkComboFormat.of(JSONObject(read.toJson().toString())).toJson().toString())
        }
    }

    @Test
    fun wholeTableOfAnEnquiry() {
        val format = format("combos_nr17.json")
        val parts = enquiry().map { format.lte(it.bytes)!! }
        assertEquals(listOf(173, 173, 37, 25, 96), parts.map { it.combos.size })
        assertEquals(listOf(383, 383, 383, 25, 96), parts.map { it.total })
        assertEquals(listOf(false, false, true, true, true), parts.map { it.last })
        // The modem's own table, not the two the network's filter left of it.
        val set = MtkCombos(folder.root).on(format, enquiry())!!.getValue(0)
        assertEquals(383, set.lte!!.size)
        assertTrue(set.partial.isEmpty())
        assertNull(set.endc)
        val lists = set.lte!!.map { it.text() }.toSet()
        assertTrue("3C44^A1" in lists)
        assertTrue("20A2 38C44^A1" in lists || "20A2^A1 38C44" in lists)
        assertTrue("1A4^A1 3A2 41C22" in lists)
    }

    @Test
    fun lostPartIsSaid() {
        val set = MtkCombos(folder.root).on(format("combos_nr17.json"), enquiry().filterIndexed { k, _ -> k != 1 })!!.getValue(0)
        val short = set.partial.single()
        assertEquals("LTE CA", short.name)
        assertEquals(383, short.total)
        assertEquals(210, short.got)
    }

    @Test
    fun keptListsComeBack() {
        val format = format("combos_nr17.json")
        val lists = MtkCombos(folder.root).on(format, enquiry())!!.getValue(0)
        assertEquals(lists.lte, MtkCombos(folder.root).known(format).getValue(0).lte)
        MtkCombos(folder.root).forget()
        assertTrue(MtkCombos(folder.root).known(format).isEmpty())
    }

    @Test
    fun otherLayoutsAreNotRead() {
        val format = format("combos_nr17.json")
        val message = enquiry()[0].bytes
        // The struct's own length, the logging task, a cut record. This record has a caller's address after its head.
        assertEquals(4, message[4].toInt() and 4)
        assertNull(format.lte(message.copyOf().also { it[12 + 24 + 2] = 1 }))
        assertNull(format.lte(message.copyOf().also { it[12 + 2] = 1 }))
        assertNull(format.lte(message.copyOf(4000)))
        // The same message as another generation's: another number, nothing is taken for it.
        assertNull(format("combos_nr15.json").lte(message))
    }

    @Test
    fun nrListsOfAModemsOwnTraces() {
        val format = format("combos_nr17.json")
        val traces = log("dimensity8400_combos_nr.gz", 273)
        // Every record is one of the traces asked for, read whole.
        val lines = traces.map { format.nr(it.bytes)!! }
        assertEquals(152, lines.count { it.trace.kind == MtkComboFormat.Kind.COMBO })
        for (raw in traces) {
            val number = MtkComboFormat.number(raw.bytes, 12, 4).toInt() and 0xFFFFF
            assertEquals(20 + format.traces.first { it.number == number }.size, raw.bytes.size)
        }
        val lists = MtkCombos(folder.root).on(format, traces)!!.values.single()
        assertTrue(lists.partial.isEmpty())
        assertNull(lists.nrdc)
        assertEquals(106, lists.endc!!.size)
        assertEquals(57, lists.nrca!!.size)
        val endc = lists.endc!!.map { it.text() }
        assertTrue("1A2^A1 n78A4@80^A1 n78A4@100" in endc)
        assertTrue("7C22 20A2^A1 n1A4@50^A1" in endc)
        val nrca = lists.nrca!!.map { it.text() }
        assertTrue("n1A4@40^A1 n78A4@100^A1 n78A2@20" in nrca)
        assertTrue("n28A2@30 n41A4@100^A1" in nrca)
    }

    private fun branch(version: String) = MtkComboFormat.ofBranch(version, JSONObject(java.io.File("src/main/assets", MtkComboFormat.BRANCHES).readText()))

    @Test
    fun aBranchsFormatReadsItsOtherBuilds() {
        // The asset's is of build TC19.PR2.SP.V1.P97; the messages are of another one's enquiry.
        val format = branch("MOLY.NR17.R2.MP1.TC19.PR1.SP.V1.P220")!!
        assertEquals("MOLY.NR17.R2.MP1", format.branch)
        val messages = log("dimensity9400_combos_lte.gz", 7)
        val parts = messages.map { format.lte(it.bytes)!! }
        assertEquals(listOf(173, 173, 173, 173, 173, 87, 9), parts.map { it.combos.size })
        assertEquals(listOf(952, 952, 952, 952, 952, 952, 9), parts.map { it.total })
        val set = MtkCombos(folder.root).on(format, messages)!!.getValue(0)
        assertTrue(set.partial.isEmpty())
        assertEquals(952, parts.take(6).sumOf { it.combos.size })
        val lists = set.lte!!.map { it.text() }.toSet()
        assertTrue("5A2 7C44^C11" in lists)
        assertTrue("3A4 7A4^A1 20A2 28A2" in lists)
        assertTrue(set.lte!!.all { combo -> combo.bands.all { it.band in 1..88 && it.dlLayers.all { layers -> layers in listOf(2, 4) } } })
    }

    @Test
    fun aBranchWithoutAFormatHasNone() {
        assertNull(branch("MOLY.NR15.R3.TC8.PR5.SP.V4.P119"))
        assertNull(branch("MOLY.NR17.R2.MP10.TC8"))
        assertNull(branch(""))
        val own = format("combos_nr17.json")
        assertNull(own.branch)
        // The Dimensity 8400's own is its branch's.
        val lent = branch("MOLY.NR17.R2.MP2.TC8.PR1.SP.V3.P20")!!
        assertEquals("MOLY.NR17.R2.MP2", MtkComboFormat.of(JSONObject(lent.toJson().toString())).branch)
        assertEquals(own.toJson().toString(), lent.toJson().apply { remove("branch") }.toString())
        assertEquals(273, log("dimensity8400_combos_nr.gz", 273).count { lent.nr(it.bytes) != null })
    }

    @Test
    fun aLentTraceFillsItsRecord() {
        val lent = branch("MOLY.NR17.R2.MP1.TC19")!!
        for (record in build(lent)) {
            assertNotNull(lent.nr(record))
            assertNull(lent.nr(record + 0))
            assertNull(lent.nr(record.copyOf(record.size - 1)))
        }
        // From the phone's own database a longer record is read.
        val own = format("combos_nr17.json")
        assertNotNull(own.nr(build(own)[0] + 0))
        val lists = MtkCombos(folder.root).on(lent, raws(build(lent)))!!.getValue(0)
        assertEquals(setOf("n1A4@50^A1", "n78C42@100+90^A2"), lists.nrca!!.map { it.text() }.toSet())
    }

    /** The two branches' databases give the same traces the same numbers and parameters. */
    @Test
    fun branchesAgreeOnTheirTraces() {
        val (first, second) = listOf("MOLY.NR17.R2.MP1.", "MOLY.NR17.R2.MP2.").map { branch(it)!! }
        val others = second.traces.associateBy { it.number }
        for (trace in first.traces) {
            val other = others.getValue(trace.number)
            assertEquals(trace.kind, other.kind)
            assertEquals(trace.kinds, other.kinds)
            assertEquals(trace.roles, other.roles)
            for ((k, values) in trace.meanings) for ((value, meaning) in values) assertEquals(meaning, other.meanings.getValue(k)[value])
        }
    }

    /** A log record of [trace] with [values], from SIM [sim]'s task; [flagged]: with 4 bytes more after its head. */
    private fun record(format: MtkComboFormat, trace: MtkComboFormat.Trace, values: List<Int>, sim: Int = 1, flagged: Boolean = false): ByteArray {
        assertEquals(trace.kinds.size, values.size)
        val out = ByteArrayOutputStream()
        fun put(value: Long, size: Int) = repeat(size) { out.write((value ushr (8 * it)).toInt() and 0xFF) }
        val size = 16 + trace.size + if (flagged) 4 else 0
        put(0x15, 1); put(size.toLong(), 3); put(if (flagged) 0x0104 else 0x0100, 2); put(0, 2)
        if (flagged) put(0x90123456, 4)
        put((format.nrModules[0].toLong() shl 20) or trace.number.toLong(), 4); put(0x0106, 2); put(format.nrModules[sim - 1].toLong(), 2)
        values.forEachIndexed { k, value -> put(value.toLong() and 0xFFFFFFFFL, MtkComboFormat.SIZES.getValue(trace.kinds[k])) }
        return out.toByteArray()
    }

    /** Traces of a small build: n1A, n78C with UL n78A, 1A-3A_n78A. */
    private fun build(format: MtkComboFormat, sim: Int = 1): List<ByteArray> {
        fun trace(kind: MtkComboFormat.Kind, bands: Int = 0) = format.traces.first { it.kind == kind && (bands == 0 || it.down == bands || kind == MtkComboFormat.Kind.SETS && it.kinds.count { k -> k == 0 } == 2 * bands) }
        fun code(trace: MtkComboFormat.Trace, k: Int, meaning: Int) = trace.meanings.getValue(k).entries.first { it.value == meaning }.key
        val none = listOf('_'.code, 0, '_'.code)
        fun band(type: Char, number: Int, cls: Char) = listOf(type.code, number, cls.code)
        fun combo(index: Int, down: List<List<Int>>, up: List<List<Int>>, set: Int) = trace(MtkComboFormat.Kind.COMBO, down.size).let { t ->
            record(format, t, listOf(index, code(t, 1, 1)) + (down + up).flatten() + listOf(set, 16), sim)
        }
        fun sets(number: Int, vararg pairs: List<Any>) = trace(MtkComboFormat.Kind.SETS, pairs.size).let { t ->
            record(format, t, listOf(number) + pairs.flatMap { p -> p.map { if (it is Char) it.code else it as Int } }, sim)
        }
        fun set(kind: MtkComboFormat.Kind, number: Int, vararg carriers: Int) = trace(kind).let { t -> record(format, t, (listOf(number) + carriers.toList() + List(16) { 0 }).take(t.kinds.size), sim) }
        fun carrier(kind: MtkComboFormat.Kind, number: Int, scs: Int, mhz: Int, layers: Int, ninety: Int = 0) = trace(kind).let { t ->
            record(format, t, t.kinds.indices.map { k ->
                when (t.roles[k]) {
                    MtkComboFormat.Role.SCS -> code(t, k, scs)
                    MtkComboFormat.Role.WIDTH -> code(t, k, mhz)
                    MtkComboFormat.Role.LAYERS -> if (k == t.roles.filterValues { it == MtkComboFormat.Role.LAYERS }.keys.min()) code(t, k, layers) else 3
                    MtkComboFormat.Role.QAM -> code(t, k, 256)
                    MtkComboFormat.Role.SUPPORT -> code(t, k, if (k == 3) ninety else 1)
                    else -> if (k == 0) number else 255
                }
            }, sim)
        }
        return listOf(
            combo(0, listOf(band('N', 1, 'A')), listOf(band('N', 1, 'A')), 1),
            combo(1, listOf(band('N', 78, 'C')), listOf(band('N', 78, 'A')), 2),
            combo(2, listOf(band('B', 1, 'A'), band('B', 3, 'A'), band('N', 78, 'A')), listOf(none, band('B', 3, 'A'), band('N', 78, 'A')), 3),
            sets(1, listOf('N', 1, 'N', 1)), sets(2, listOf('N', 2, 'N', 2)),
            sets(3, listOf('E', 1, '_', 0), listOf('E', 2, 'E', 1), listOf('N', 3, 'N', 2)),
            // The same number again: another way to serve the combination.
            sets(3, listOf('E', 2, '_', 0), listOf('E', 2, 'E', 1), listOf('N', 3, 'N', 2)),
            set(MtkComboFormat.Kind.NR_DL, 1, 1), set(MtkComboFormat.Kind.NR_DL, 2, 2, 3), set(MtkComboFormat.Kind.NR_DL, 3, 3),
            set(MtkComboFormat.Kind.NR_UL, 1, 1), set(MtkComboFormat.Kind.NR_UL, 2, 2), set(MtkComboFormat.Kind.LTE_DL, 1, 1), set(MtkComboFormat.Kind.LTE_DL, 2, 2), set(MtkComboFormat.Kind.LTE_UL, 1, 1),
            carrier(MtkComboFormat.Kind.NR_DL_CC, 1, 15, 50, 4), carrier(MtkComboFormat.Kind.NR_DL_CC, 2, 30, 80, 2, ninety = 1), carrier(MtkComboFormat.Kind.NR_DL_CC, 3, 30, 100, 4, ninety = 1),
            carrier(MtkComboFormat.Kind.NR_UL_CC, 1, 15, 50, 1), carrier(MtkComboFormat.Kind.NR_UL_CC, 2, 30, 100, 2, ninety = 1),
            carrier(MtkComboFormat.Kind.LTE_DL_CC, 1, 0, 0, 4), carrier(MtkComboFormat.Kind.LTE_DL_CC, 2, 0, 0, 2), carrier(MtkComboFormat.Kind.LTE_UL_CC, 1, 0, 0, 1),
        )
    }

    private fun raws(records: List<ByteArray>, from: Long = 1_000_000L) = records.mapIndexed { k, bytes -> MtkCombos.Raw(from + k, bytes) }

    @Test
    fun nrListsByTheirFeatureSets() {
        val format = format("combos_nr17.json")
        val set = MtkCombos(folder.root).on(format, raws(build(format, sim = 2)))!!
        assertEquals(setOf(1), set.keys)
        val lists = set.getValue(1)
        assertNull(lists.lte)
        assertEquals(setOf("n1A4@50^A1", "n78C42@100+90^A2"), lists.nrca!!.map { it.text() }.toSet())
        assertEquals(setOf("1A4 3A2^A1 n78A4@100^A2", "1A2 3A2^A1 n78A4@100^A2"), lists.endc!!.map { it.text() }.toSet())
        assertNull(lists.nrdc)
        assertTrue(lists.partial.isEmpty())
        val n78 = lists.nrca!!.first { it.bands[0].band == 78 }.bands[0]
        assertEquals(30, n78.scs)
        assertEquals(listOf(256), n78.ulQam)
        assertEquals(listOf(100), n78.ulMhz)
    }

    @Test
    fun aTraceIsReadWithTheHeadsFlagAndWithout() {
        val format = format("combos_nr17.json")
        val trace = format.traces.first { it.kind == MtkComboFormat.Kind.NR_DL }
        val values = trace.kinds.indices.map { it + 1 }
        val plain = format.nr(record(format, trace, values, sim = 2))!!
        val flagged = format.nr(record(format, trace, values, sim = 2, flagged = true))!!
        assertEquals(trace, flagged.trace)
        assertEquals(2, flagged.sim)
        assertEquals(plain.values.toList(), flagged.values.toList())
    }

    @Test
    fun nextBuildReplacesOnlyOnceItHasItsSets() {
        val format = format("combos_nr17.json")
        val catcher = MtkCombos(folder.root)
        val whole = build(format)
        catcher.on(format, raws(whole))
        // The next build begins: combinations alone, no feature sets yet.
        val meanwhile = catcher.on(format, raws(whole.take(2), from = 1_005_000L))!!.getValue(0)
        assertEquals(2, meanwhile.endc!!.size)
        val done = catcher.on(format, raws(whole.drop(3), from = 1_005_100L))!!.getValue(0)
        assertEquals(0, done.endc!!.size)
        assertEquals(2, done.nrca!!.size)
    }

    @Test
    fun missingCombinationsAreCounted() {
        val format = format("combos_nr17.json")
        val short = MtkCombos(folder.root).on(format, raws(build(format).filterIndexed { k, _ -> k != 1 }))!!.getValue(0).partial.single()
        assertEquals(2, short.got)
        assertEquals(3, short.total)
    }

    @Test
    fun tracesOfOthersAreLeft() {
        val format = format("combos_nr17.json")
        val record = build(format)[0]
        assertNotNull(format.nr(record))
        assertNull(format.nr(record.copyOf(20)))
        assertNull(format.nr(record.copyOf(9)))
        assertNull(format.nr(record.copyOf().also { it[14] = 0 }))
        assertNull(MtkCombos(folder.root).on(format, listOf(MtkCombos.Raw(1, ByteArray(40).also { it[0] = 0x15 }))))
    }
}
