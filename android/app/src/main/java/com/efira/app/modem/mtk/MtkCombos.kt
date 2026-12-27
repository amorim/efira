package com.efira.app.modem.mtk

import com.efira.app.modem.qc.CaCombo
import com.efira.app.modem.qc.CaComboSet
import com.efira.app.modem.qc.ComboBand
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File

/**
 * Keeps, per SIM, the band combinations a MediaTek modem last wrote into its log ([MtkComboFormat]): the log records they
 * were read from go to [dir], as the modem writes them only when its capabilities are asked for or built.
 */
internal class MtkCombos(private val dir: File) {
    /** A log record and when it was made (wall clock, ms). */
    class Raw(val at: Long, val bytes: ByteArray)

    private val lte = HashMap<Int, ArrayList<Raw>>()
    private val nr = HashMap<Int, ArrayList<Raw>>()
    private var loaded = false

    /** The lists kept from before, by 0-based slot. */
    @Synchronized
    fun known(format: MtkComboFormat): Map<Int, CaComboSet> {
        load()
        return sets(format)
    }

    /** Takes [batch] of log records in the order they came; the new lists by slot, or null if it had none of theirs. */
    @Synchronized
    fun on(format: MtkComboFormat, batch: List<Raw>): Map<Int, CaComboSet>? {
        load()
        val touched = HashSet<Int>()
        for (raw in batch) {
            val part = format.lte(raw.bytes)
            val (kept, sim) = if (part != null) lte to part.sim else nr to (format.nr(raw.bytes)?.sim ?: continue)
            kept.getOrPut(sim) { ArrayList() } += raw
            touched += sim
        }
        if (touched.isEmpty()) return null
        for (sim in touched) {
            lte[sim]?.let { list -> prune(list, LteLists.of(format, list)?.raws) }
            nr[sim]?.let { list -> prune(list, NrLists.of(format, list)?.raws) }
            runCatching { save(sim) }
        }
        return sets(format)
    }

    /** Forgets everything: records of another firmware can't be read by this one's numbers. */
    @Synchronized
    fun forget() {
        lte.clear()
        nr.clear()
        loaded = true
        for (sim in 1..2) file(sim).delete()
    }

    private fun sets(format: MtkComboFormat): Map<Int, CaComboSet> = (lte.keys + nr.keys).mapNotNull { sim ->
        val four = lte[sim]?.let { LteLists.of(format, it) }
        val five = nr[sim]?.let { NrLists.of(format, it) }
        if (four == null && five == null) return@mapNotNull null
        (sim - 1) to CaComboSet(
            four?.combos?.let(CaComboSet::tidy), five?.endc?.let(CaComboSet::tidy), five?.nrca?.let(CaComboSet::tidy), null, null, emptySet(),
            maxOf(four?.at ?: 0, five?.at ?: 0), emptyList(), partial = listOfNotNull(four?.partial, five?.partial), nrAt = five?.at ?: 0,
            nrdc = five?.nrdc?.takeIf { it.isNotEmpty() }?.let(CaComboSet::tidy),
        )
    }.toMap()

    /** Drops what is neither in the lists now shown ([used]) nor among the last [RECENT_MS], a list still coming. */
    private fun prune(list: ArrayList<Raw>, used: Collection<Raw>?) {
        val newest = list.maxOf { it.at }
        val keep = used.orEmpty().toHashSet()
        list.retainAll { it in keep || newest - it.at <= RECENT_MS }
        while (list.size > MOST) list.removeAt(0)
    }

    private fun file(sim: Int) = File(dir, "mtk_combos_sim$sim.bin")

    private fun save(sim: Int) {
        dir.mkdirs()
        val bytes = ByteArrayOutputStream()
        val raws = lte[sim].orEmpty() + nr[sim].orEmpty()
        DataOutputStream(bytes).use { out ->
            out.writeInt(MAGIC)
            out.writeInt(raws.size)
            for (raw in raws) {
                out.writeLong(raw.at)
                out.writeInt(raw.bytes.size)
                out.write(raw.bytes)
            }
        }
        val part = File(dir, file(sim).name + ".part")
        part.writeBytes(bytes.toByteArray())
        if (!part.renameTo(file(sim))) part.delete()
    }

    private fun load() {
        if (loaded) return
        loaded = true
        for (sim in 1..2) {
            val raws = runCatching { read(file(sim)) }.getOrNull() ?: continue
            // A message is of kind 0, a trace of kind 1.
            val (messages, traces) = raws.partition { it.bytes[5].toInt() == 0 }
            if (messages.isNotEmpty()) lte[sim] = ArrayList(messages)
            if (traces.isNotEmpty()) nr[sim] = ArrayList(traces)
        }
    }

    private fun read(file: File): List<Raw>? {
        if (!file.isFile) return null
        return DataInputStream(file.inputStream().buffered()).use { input ->
            if (input.readInt() != MAGIC) return null
            val count = input.readInt()
            require(count in 0..2 * MOST)
            List(count) {
                val at = input.readLong()
                val size = input.readInt()
                require(size in 16..MOST_BYTES)
                Raw(at, ByteArray(size).also(input::readFully))
            }
        }
    }

    /**
     * The LTE list of one enquiry. The modem writes several tables a time, each in parts that end with a marked one: its
     * whole table first, then what the network's filter leaves of it. So the longest is taken, of those before the filter
     * where there are any.
     */
    class LteLists private constructor(val combos: List<CaCombo>, val at: Long, val raws: List<Raw>, val partial: CaComboSet.Partial?) {
        private class Table(val whole: Boolean, val total: Int) {
            val combos = ArrayList<CaCombo>()
            val raws = ArrayList<Raw>()
        }

        companion object {
            fun of(format: MtkComboFormat, raws: List<Raw>): LteLists? {
                val tables = ArrayList<Table>()
                var open: Table? = null
                for (raw in raws) {
                    val part = format.lte(raw.bytes) ?: continue
                    val table = open?.takeIf { it.whole == part.whole && it.total == part.total && it.combos.size < it.total && raw.at - it.raws.last().at < PAUSE_MS }
                        ?: Table(part.whole, part.total).also { tables += it }
                    table.combos += part.combos
                    table.raws += raw
                    open = table.takeUnless { part.last }
                }
                val newest = tables.maxOfOrNull { it.raws.last().at } ?: return null
                val burst = tables.filter { newest - it.raws.last().at < PAUSE_MS }
                val best = burst.filter { it.whole }.ifEmpty { burst }.maxWithOrNull(compareBy({ it.total }, { it.combos.size })) ?: return null
                val missing = best.combos.size < best.total
                return LteLists(best.combos, best.raws.last().at, best.raws, if (missing) CaComboSet.Partial("LTE CA", best.combos.size, best.total) else null)
            }
        }
    }

    /** The NR lists of one build of the capabilities: combinations first, then the feature sets they name. */
    class NrLists private constructor(
        val endc: List<CaCombo>, val nrca: List<CaCombo>, val nrdc: List<CaCombo>, val at: Long, val raws: List<Raw>, val partial: CaComboSet.Partial?,
    ) {
        /** A band as a combination names it; [up]: its UL class, null for none. */
        private class Named(val nr: Boolean, val band: Int, val down: Char, val up: Char?)

        private class Row(val number: Int?, val bands: List<Named>, val sets: Int)

        /** A band's DL and UL feature sets in a feature set combination (0: none). */
        private data class Served(val nr: Boolean, val down: Int, val up: Int)

        private class Carrier(val layers: Int, val mhz: Int, val scs: Int, val qam: Int)

        private class Build {
            val rows = ArrayList<Row>()
            val combinations = HashMap<Int, LinkedHashSet<List<Served>>>()
            val sets = HashMap<MtkComboFormat.Kind, HashMap<Int, List<Int>>>()
            val carriers = HashMap<MtkComboFormat.Kind, HashMap<Int, Carrier>>()
            val raws = ArrayList<Raw>()
        }

        companion object {
            private val ON_CARRIER = mapOf(
                MtkComboFormat.Kind.NR_DL to MtkComboFormat.Kind.NR_DL_CC, MtkComboFormat.Kind.NR_UL to MtkComboFormat.Kind.NR_UL_CC,
                MtkComboFormat.Kind.LTE_DL to MtkComboFormat.Kind.LTE_DL_CC, MtkComboFormat.Kind.LTE_UL to MtkComboFormat.Kind.LTE_UL_CC,
            )

            fun of(format: MtkComboFormat, raws: List<Raw>): NrLists? {
                val builds = ArrayList<Build>()
                var defined = false
                for (raw in raws) {
                    val line = format.nr(raw.bytes) ?: continue
                    val combination = line.trace.kind == MtkComboFormat.Kind.COMBO
                    // A combination after feature sets, or after a pause, is the next build's first.
                    val next = builds.isEmpty() || raw.at - builds.last().raws.last().at > PAUSE_MS || combination && defined
                    if (next) {
                        builds += Build()
                        defined = false
                    }
                    val build = builds.last()
                    build.raws += raw
                    if (combination) row(line)?.let { build.rows += it } else {
                        defined = true
                        define(build, line)
                    }
                }
                // The newest whole build: one still coming has no feature sets yet.
                val build = builds.lastOrNull { it.rows.isNotEmpty() && it.combinations.isNotEmpty() } ?: builds.lastOrNull { it.rows.isNotEmpty() } ?: return null
                val combos = build.rows.flatMap { combos(build, it) }
                val (lte, alone) = combos.partition { it.hasLte }
                val (both, one) = alone.partition { combo -> combo.bands.any { it.band > FR2 } && combo.bands.any { it.band <= FR2 } }
                val numbers = build.rows.mapNotNull { it.number }.toSet()
                val total = numbers.maxOrNull()?.plus(1) ?: 0
                return NrLists(lte, one, both, build.raws.last().at, build.raws, if (numbers.size < total) CaComboSet.Partial("EN-DC + NR CA", numbers.size, total) else null)
            }

            /** A combination's trace: [its number,] which list, [how many bands,] the bands DL and UL, its feature set combination. */
            private fun row(line: MtkComboFormat.NrLine): Row? {
                val kinds = line.trace.kinds
                val first = kinds.indexOf(0)
                val list = line.trace.roles.entries.firstOrNull { it.value == MtkComboFormat.Role.LIST && it.key < first }
                if (list != null && line.trace.meanings[list.key]?.get(line.values[list.key].toInt()) != 1) return null
                val entries = kinds.count { it == 0 } / 2
                fun band(entry: Int): Pair<Pair<Boolean, Int>, Char>? {
                    val at = first + 3 * entry
                    val type = line.values[at].toInt().toChar()
                    val cls = line.values[at + 2].toInt().toChar()
                    val number = line.values[at + 1].toInt()
                    if ((type != 'N' && type != 'B') || cls !in 'A'..'Z' || number !in 1..1024) return null
                    return (type == 'N') to number to cls
                }
                val downs = (0 until line.trace.down).map(::band)
                val ups = (line.trace.down until entries).map(::band).toMutableList()
                val bands = downs.mapIndexedNotNull { k, down ->
                    val (which, cls) = down ?: return@mapIndexedNotNull null
                    // Its UL stands at the same place, or, in lists that leave no gaps, wherever the band is.
                    val at = if (ups.getOrNull(k)?.first == which) k else ups.indices.firstOrNull { u -> ups[u]?.first == which && downs.getOrNull(u)?.first != which } ?: -1
                    val up = ups.getOrNull(at)?.second?.also { ups[at] = null }
                    Named(which.first, which.second, cls, up)
                }
                if (bands.isEmpty()) return null
                val number = if (list != null && list.key > 0 || list == null && kinds.firstOrNull() != TEXT) line.values[0].toInt() else null
                return Row(number, bands, line.values[first + 3 * entries].toInt())
            }

            private fun define(build: Build, line: MtkComboFormat.NrLine) {
                val trace = line.trace
                val number = line.values[0].toInt()
                when (trace.kind) {
                    MtkComboFormat.Kind.COMBO -> Unit
                    MtkComboFormat.Kind.SETS -> {
                        val first = trace.kinds.indexOf(0)
                        val pairs = (0 until trace.kinds.count { it == 0 } / 2).mapNotNull { k ->
                            fun set(at: Int): Pair<Char, Int> = line.values[at].toInt().toChar() to line.values[at + 1].toInt()
                            val (down, d) = set(first + 4 * k)
                            val (up, u) = set(first + 4 * k + 2)
                            if (down != 'N' && down != 'E' && up != 'N' && up != 'E') null
                            else Served(down == 'N' || up == 'N', if (down == 'N' || down == 'E') d else 0, if (up == 'N' || up == 'E') u else 0)
                        }
                        // One number may come several times: each is another way to serve the combination.
                        if (pairs.isNotEmpty()) build.combinations.getOrPut(number) { LinkedHashSet() } += pairs
                    }
                    MtkComboFormat.Kind.NR_DL, MtkComboFormat.Kind.NR_UL, MtkComboFormat.Kind.LTE_DL, MtkComboFormat.Kind.LTE_UL ->
                        build.sets.getOrPut(trace.kind) { HashMap() }[number] = line.values.drop(1).map { it.toInt() }.filter { it > 0 }
                    else -> {
                        fun said(role: MtkComboFormat.Role, after: Int = 0): Int? = trace.roles.filter { (k, r) -> r == role && k > after }.keys.sorted()
                            .firstNotNullOfOrNull { k -> trace.meanings[k]?.get(line.values[k].toInt()) }
                        val width = said(MtkComboFormat.Role.WIDTH) ?: 0
                        val widthAt = trace.roles.entries.firstOrNull { it.value == MtkComboFormat.Role.WIDTH }?.key
                        // 90 MHz came to the lists as a flag beside 80.
                        val ninety = widthAt != null && trace.roles[widthAt + 1] == MtkComboFormat.Role.SUPPORT && trace.meanings[widthAt + 1]?.get(line.values[widthAt + 1].toInt()) == 1
                        // LTE's UL: whether it has 256-QAM.
                        val lteUp = if (trace.kind == MtkComboFormat.Kind.LTE_UL_CC) said(MtkComboFormat.Role.SUPPORT)?.let { if (it == 1) 256 else 64 } else null
                        build.carriers.getOrPut(trace.kind) { HashMap() }[number] = Carrier(
                            said(MtkComboFormat.Role.LAYERS) ?: 0, if (width == 80 && ninety) 90 else width, said(MtkComboFormat.Role.SCS) ?: 0, said(MtkComboFormat.Role.QAM) ?: lteUp ?: 0,
                        )
                    }
                }
            }

            private fun combos(build: Build, row: Row): List<CaCombo> {
                val ways = build.combinations[row.sets] ?: return listOf(CaCombo(row.bands.map { band(build, it, null) }))
                return ways.map { way -> CaCombo(row.bands.mapIndexed { k, named -> band(build, named, way.getOrNull(k)?.takeIf { it.nr == named.nr }) }) }.distinct()
            }

            private fun band(build: Build, named: Named, pair: Served?): ComboBand {
                fun carriers(kind: MtkComboFormat.Kind, set: Int): List<Carrier> =
                    build.sets[kind]?.get(set).orEmpty().mapNotNull { build.carriers[ON_CARRIER.getValue(kind)]?.get(it) }.sortedByDescending { it.layers }
                val down = pair?.let { carriers(if (named.nr) MtkComboFormat.Kind.NR_DL else MtkComboFormat.Kind.LTE_DL, it.down) }.orEmpty()
                val up = if (named.up == null) emptyList() else pair?.let { carriers(if (named.nr) MtkComboFormat.Kind.NR_UL else MtkComboFormat.Kind.LTE_UL, it.up) }.orEmpty()
                return ComboBand(
                    named.band, named.nr, named.down, down.map { it.layers }.ifEmpty { List(count(named.nr, named.down)) { 0 } },
                    named.up, if (named.up == null) emptyList() else up.map { maxOf(1, it.layers) }.ifEmpty { List(count(named.nr, named.up)) { 1 } },
                    dlMhz = down.map { it.mhz }.takeIf { named.nr && it.all { mhz -> mhz > 0 } }.orEmpty(),
                    ulQam = up.map { it.qam }.takeIf { it.all { qam -> qam > 0 } }.orEmpty(),
                    scs = if (named.nr) down.firstOrNull()?.scs ?: 0 else 0,
                    ulMhz = up.map { it.mhz }.takeIf { named.nr && it.all { mhz -> mhz > 0 } }.orEmpty(),
                    dlQam = down.map { it.qam }.takeIf { it.any { qam -> qam >= 1024 } }.orEmpty(),
                )
            }

            /** Carriers in a class: LTE as TS 36.101 table 5.6A-1, NR as TS 38.101-1 and -2, tables 5.3A.5-1. */
            private fun count(nr: Boolean, cls: Char): Int = when {
                cls == 'A' -> 1
                !nr || cls <= 'F' -> if (cls <= 'C') 2 else cls - 'A'
                cls <= 'M' -> cls - 'E'
                cls <= 'Q' -> cls - 'M'
                else -> 1
            }
        }
    }

    private companion object {
        const val MAGIC = 0x4D544B43   // "MTKC"
        const val MOST = 20_000
        const val MOST_BYTES = 65_536
        const val RECENT_MS = 60_000L
        /** Records further apart belong to two enquiries. */
        const val PAUSE_MS = 10_000L
        /** NR bands above are FR2's. */
        const val FR2 = 256
        const val TEXT = 8
    }
}
