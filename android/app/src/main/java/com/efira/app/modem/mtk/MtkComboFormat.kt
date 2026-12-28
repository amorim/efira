package com.efira.app.modem.mtk

import com.efira.app.modem.qc.CaCombo
import com.efira.app.modem.qc.ComboBand
import org.json.JSONArray
import org.json.JSONObject

/**
 * How a modem's log says which band combinations it supports: numbers and layouts out of the modem's own database
 * (MtkDatabase), since both differ by firmware.
 *
 * LTE: MSG_ID_ERRC_RCM_UE_PRE_CA_COMB_INFO, a protocol-stack message (record 0x15 of kind 0, see MtkNvramProtocol) from
 * the ERRC_RCM task to the logging task MOD_DHL, at every UE Capability Enquiry: the modem's whole table, a message per
 * 111 to 173 combinations, then the tables left after the network's filter, by the same number.
 * MSG_ID_ERRC_RCM_UE_CA_COMB_INFO: what was reported in the end. A bandwidth class is 0 for A, 1 for B …, 6 for none.
 *
 * NR: text traces of the NRRC_MAIN task (record 0x15 of kind 1: after the 8-byte head and, with flag 4, 4 more bytes u32
 * trace id, u16 source module at 6, SIM 2's being the next one, packed parameters from 8), written as the modem builds its
 * capabilities, let through by the phone's default filter: a trace per combination with its
 * feature set combination (FSC), then the FSCs, the feature sets and the sets per carrier they are made of. The id is the
 * task × 2^20 + a number; names and parameters are in the database.
 */
internal class MtkComboFormat(
    /** MOD_DHL. */
    val dhl: Int,
    /** MOD_ERRC_RCM and MOD_ERRC_RCM_2. */
    val lteModules: List<Int>,
    val lte: List<Lte>,
    /** MOD_NRRC_MAIN and MOD_NRRC_MAIN_2. */
    val nrModules: List<Int>,
    val traces: List<Trace>,
    /** The modem branch ("MOLY.NR17.R2.MP1") when these are another build's of it, not out of this firmware's database ([ofBranch]). */
    val branch: String? = null,
) {
    /** Whether NR combinations can be put together: a trace for them and one for their feature set combinations. */
    val hasNr: Boolean get() = traces.any { it.kind == Kind.COMBO } && traces.any { it.kind == Kind.SETS }

    private val traceById = traces.associateBy { it.number }

    /**
     * One message's local parameters, by the byte: [table] rows of [stride] from [tableAt], each with [bands] band entries
     * of [bandStride] from [bandAt] and as many MIMO entries of [mimoStride] from [mimoAt].
     */
    class Lte(
        val number: Int, val whole: Boolean, val size: Int,
        val total: MtkInject.Field, val end: MtkInject.Field, val tableAt: Int, val table: Int, val stride: Int,
        val used: MtkInject.Field, val bandAt: Int, val bands: Int, val bandStride: Int,
        val band: MtkInject.Field, val up: MtkInject.Field, val down: MtkInject.Field,
        val mimoAt: Int, val mimoStride: Int,
        /** Bit masks of the band's carriers with 2, 4 and 8 layers; else the codes below. */
        val masks: List<MtkInject.Field>,
        /** The band's code, whether each carrier has its own, and the first of those. */
        val code: MtkInject.Field?, val perCarrier: MtkInject.Field?, val carrierCodes: MtkInject.Field?,
    ) {
        fun toJson(): JSONObject = JSONObject().put("number", number).put("whole", whole).put("size", size).put("total", json(total)).put("end", json(end))
            .put("tableAt", tableAt).put("table", table).put("stride", stride).put("used", json(used)).put("bandAt", bandAt).put("bands", bands)
            .put("bandStride", bandStride).put("band", json(band)).put("up", json(up)).put("down", json(down)).put("mimoAt", mimoAt).put("mimoStride", mimoStride)
            .put("masks", JSONArray(masks.map(::json))).put("code", code?.let(::json)).put("perCarrier", perCarrier?.let(::json)).put("carrierCodes", carrierCodes?.let(::json))

        companion object {
            fun of(o: JSONObject): Lte {
                fun field(name: String) = field(o.getJSONArray(name))
                fun maybe(name: String) = o.optJSONArray(name)?.let(::field)
                val masks = o.getJSONArray("masks")
                return Lte(
                    o.getInt("number"), o.getBoolean("whole"), o.getInt("size"), field("total"), field("end"), o.getInt("tableAt"), o.getInt("table"), o.getInt("stride"),
                    field("used"), o.getInt("bandAt"), o.getInt("bands"), o.getInt("bandStride"), field("band"), field("up"), field("down"),
                    o.getInt("mimoAt"), o.getInt("mimoStride"), List(masks.length()) { field(masks.getJSONArray(it)) }, maybe("code"), maybe("perCarrier"), maybe("carrierCodes"),
                )
            }
        }
    }

    /** What a trace tells: combinations, their feature set combinations, feature sets, sets per carrier. */
    enum class Kind(val lte: Boolean = false, val up: Boolean = false) {
        COMBO, SETS,
        NR_DL, NR_UL(up = true), LTE_DL(lte = true), LTE_UL(lte = true, up = true),
        NR_DL_CC, NR_UL_CC(up = true), LTE_DL_CC(lte = true), LTE_UL_CC(lte = true, up = true),
    }

    /** What an enum parameter means: [Trace.meanings] gives its values in kHz, MHz, layers, QAM; for SUPPORT and LIST 1 is yes. */
    enum class Role { SCS, WIDTH, SUPPORT, LAYERS, QAM, LIST }

    /** Trace [number] (within its task) with parameters of the database's [kinds]; [down] bands of a COMBO are downlink ones. */
    class Trace(val number: Int, val kind: Kind, val kinds: List<Int>, val down: Int, val roles: Map<Int, Role>, val meanings: Map<Int, Map<Int, Int>>) {
        val size: Int = kinds.sumOf { SIZES.getValue(it) }

        /** The parameters in log record [record] from byte [from] on, or null when it is too short for them. */
        fun values(record: ByteArray, from: Int): LongArray? {
            if (record.size < from + size) return null
            var at = from
            return LongArray(kinds.size) { k ->
                val bytes = SIZES.getValue(kinds[k])
                number(record, at, bytes).also { at += bytes }
            }
        }

        fun toJson(): JSONObject = JSONObject().put("number", number).put("kind", kind.name).put("kinds", JSONArray(kinds)).put("down", down)
            .put("roles", JSONObject().apply { for ((k, role) in roles) put("$k", role.name) })
            .put("meanings", JSONObject().apply { for ((k, values) in meanings) put("$k", JSONObject().apply { for ((v, m) in values) put("$v", m) }) })

        companion object {
            fun of(o: JSONObject): Trace {
                val kinds = o.getJSONArray("kinds")
                val roles = o.getJSONObject("roles")
                val meanings = o.getJSONObject("meanings")
                return Trace(
                    o.getInt("number"), Kind.valueOf(o.getString("kind")), List(kinds.length()) { kinds.getInt(it) }, o.getInt("down"),
                    roles.keys().asSequence().associate { it.toInt() to Role.valueOf(roles.getString(it)) },
                    meanings.keys().asSequence().associate { k -> k.toInt() to meanings.getJSONObject(k).let { m -> m.keys().asSequence().associate { it.toInt() to m.getInt(it) } } },
                )
            }
        }
    }

    /** A message's part of an LTE table of [total] combinations; [last]: the table ends here; [whole]: before the network's filter. */
    class LtePart(val sim: Int, val whole: Boolean, val total: Int, val last: Boolean, val combos: List<CaCombo>)

    /** The LTE list in log record [record], or null when it is no such message. */
    fun lte(record: ByteArray): LtePart? {
        if (record.size < 12 || record[0].toInt() != 0x15 || record[5].toInt() != 0) return null
        val head = 8 + if (record[4].toInt() and 4 != 0) 4 else 0
        if (record.size < head + 24) return null
        val message = lte.firstOrNull { it.number.toLong() == number(record, head + 6, 2) } ?: return null
        val sim = lteModules.indexOf(number(record, head, 2).toInt()) + 1
        val at = head + 24
        // The struct's own length (u16 at 2) must agree: another layout under this number is not read.
        if (sim == 0 || number(record, head + 2, 2).toInt() != dhl || number(record, head + 8, 4) < message.size) return null
        if (record.size < at + message.size || number(record, at + 2, 2).toInt() != message.size) return null
        fun value(base: Int, field: MtkInject.Field) = number(record, at + base + field.offset, field.size).toInt()
        val combos = ArrayList<CaCombo>()
        for (k in 0 until message.table) {
            val row = message.tableAt + k * message.stride
            val used = value(row, message.used)
            if (used == 0) break
            if (used > message.bands) return null
            combos += CaCombo(List(used) { j ->
                val entry = row + message.bandAt + j * message.bandStride
                val band = value(entry, message.band)
                val down = value(entry, message.down)
                val up = value(entry, message.up)
                if (band !in 1..256 || down > NO_CLASS || up > NO_CLASS) return null
                val carriers = if (down == NO_CLASS) 0 else carriers(down)
                ComboBand(
                    band, nr = false, dlClass = letter(if (down == NO_CLASS) maxOf(0, up) else down),
                    dlLayers = layers(message, row + message.mimoAt + j * message.mimoStride, carriers, ::value),
                    // No UL MIMO in the message: LTE has one layer.
                    ulClass = up.takeIf { it != NO_CLASS }?.let(::letter), ulLayers = if (up == NO_CLASS) emptyList() else List(carriers(up)) { 1 },
                )
            })
        }
        return LtePart(sim, message.whole, value(0, message.total), value(0, message.end) != 0, combos)
    }

    /** Each carrier's layers, highest first; 0 where the modem does not say. */
    private fun layers(message: Lte, entry: Int, carriers: Int, value: (Int, MtkInject.Field) -> Int): List<Int> {
        if (message.masks.isNotEmpty()) {
            val masks = message.masks.map { value(entry, it) }
            return List(carriers) { cc -> masks.indexOfLast { it ushr cc and 1 != 0 }.let { if (it < 0) 0 else MASK_LAYERS[it] } }.sortedDescending()
        }
        val code = message.code ?: return List(carriers) { 0 }
        val own = message.carrierCodes?.takeIf { message.perCarrier != null && value(entry, message.perCarrier) == 1 }
        return List(carriers) { cc ->
            CODE_LAYERS.getOrElse(value(entry, own?.let { MtkInject.Field(it.offset + cc * it.size, it.size) } ?: code)) { 0 }
        }.sortedDescending()
    }

    /** A trace of the NR lists: whose ([sim]), which, its parameters. */
    class NrLine(val sim: Int, val trace: Trace, val values: LongArray)

    /** The trace in log record [record], or null when it is none of the NR lists. */
    fun nr(record: ByteArray): NrLine? {
        if (record.size < HEAD || record[0].toInt() != 0x15 || record[5].toInt() != 1) return null
        val at = HEAD + (record[4].toInt() and 4)
        if (record.size < at + PARAMETERS) return null
        val id = number(record, at, 4)
        if ((id ushr 20).toInt() != nrModules.firstOrNull()) return null
        val trace = traceById[(id and 0xFFFFF).toInt()] ?: return null
        val sim = nrModules.indexOf(number(record, at + 6, 2).toInt()) + 1
        if (sim == 0) return null
        // Another build may have another trace under this number: its parameters must fill the record exactly.
        if (branch != null && record.size != at + PARAMETERS + trace.size) return null
        return NrLine(sim, trace, trace.values(record, at + PARAMETERS) ?: return null)
    }

    fun toJson(): JSONObject = JSONObject().put("dhl", dhl).put("lteModules", JSONArray(lteModules)).put("lte", JSONArray(lte.map { it.toJson() }))
        .put("nrModules", JSONArray(nrModules)).put("traces", JSONArray(traces.map { it.toJson() })).put("branch", branch)

    companion object {
        private const val HEAD = 8
        /** Where a text trace's parameters begin, from its id. */
        private const val PARAMETERS = 8
        /** A band's class: none. */
        private const val NO_CLASS = 6
        private val MASK_LAYERS = intArrayOf(2, 4, 8)
        /** errc_capa_ca_mimo_capa_enum: two, four, eight layers; 3 none. */
        private val CODE_LAYERS = listOf(2, 4, 8)

        /**
         * Bytes of a trace's parameter by its kind in the database (0 a character, 1 and 2 numbers of four bytes, 11 of two,
         * 15 an enum, 8 a text that is not there). The sums equal the parameter bytes the database gives for every trace.
         */
        internal val SIZES = mapOf(0 to 1, 1 to 4, 2 to 4, 4 to 4, 5 to 4, 6 to 4, 8 to 0, 9 to 1, 10 to 2, 11 to 2, 13 to 2, 14 to 2, 15 to 1, 16 to 2, 17 to 0)
        private const val CHARACTER = 0
        private const val TEXT = 8
        private const val ENUM = 15

        private fun letter(code: Int): Char = 'A' + code

        /** Carriers of LTE class [code] (0 A, 1 B …): B and C two, D three (TS 36.101 table 5.6A-1). */
        private fun carriers(code: Int): Int = if (code <= 1) code + 1 else code

        internal fun number(b: ByteArray, at: Int, size: Int): Long = (0 until size).fold(0L) { v, k -> v or ((b[at + k].toLong() and 0xFF) shl (8 * k)) }

        private fun json(field: MtkInject.Field): JSONArray = JSONArray().put(field.offset).put(field.size)

        private fun field(json: JSONArray) = MtkInject.Field(json.getInt(0), json.getInt(1))

        /** Formats by modem branch, each out of the database of one of its builds. */
        const val BRANCHES = "mtk_combo_formats.json"

        /**
         * For firmware [version] whose database cannot be had: the format of its branch in [branches] ([BRANCHES]), null for a
         * branch that has none. The numbers are the same in the builds of a branch seen so far, and a message is read only if
         * its length and layout agree too.
         */
        fun ofBranch(version: String, branches: JSONObject): MtkComboFormat? =
            branches.keys().asSequence().firstOrNull { version.startsWith("$it.") }?.let { of(branches.getJSONObject(it).put("branch", it)) }

        fun of(json: JSONObject): MtkComboFormat {
            fun ints(name: String) = json.getJSONArray(name).let { a -> List(a.length()) { a.getInt(it) } }
            fun <T> objects(name: String, make: (JSONObject) -> T) = json.getJSONArray(name).let { a -> List(a.length()) { make(a.getJSONObject(it)) } }
            return MtkComboFormat(json.getInt("dhl"), ints("lteModules"), objects("lte", Lte::of), ints("nrModules"), objects("traces", Trace::of), json.optString("branch").ifEmpty { null })
        }

        /** The column families [parse] reads. */
        val TABLES = setOf("default", "enum", "type", "struct", "message", "sp", "trace")

        /** Out of the database's tables; null when it names neither list. */
        fun parse(tables: Map<String, RocksTable>): MtkComboFormat? {
            val names = MtkDatabase.Names(tables)
            fun task(name: String) = names.item("db_module_type", name)
            fun tasks(name: String): List<Int> = task(name)?.let { first ->
                // SIM 2's task is the next one; its own name only confirms it.
                listOf(first, task(name + "_2") ?: (first + 1))
            }.orEmpty()
            val dhl = task("MOD_DHL")
            val lteTasks = tasks("MOD_ERRC_RCM")
            val lte = if (dhl == null || lteTasks.isEmpty()) emptyList() else listOf("MSG_ID_ERRC_RCM_UE_PRE_CA_COMB_INFO" to true, "MSG_ID_ERRC_RCM_UE_CA_COMB_INFO" to false).mapNotNull { (name, whole) ->
                names.messages(name).mapNotNull { (number, struct) -> lte(names, number, whole, struct) }.singleOrNull()
            }
            val nrTasks = tasks("MOD_NRRC_MAIN")
            val traces = nrTasks.firstOrNull()?.let { traces(names, tables["trace"], it) }.orEmpty()
            return MtkComboFormat(dhl ?: return null, lteTasks, lte, nrTasks, traces).takeIf { it.lte.isNotEmpty() || it.hasNr }
        }

        private fun lte(names: MtkDatabase.Names, number: Int, whole: Boolean, struct: MtkDatabase.Struct): Lte? {
            fun MtkDatabase.Struct.member(name: String) = members.singleOrNull { names.may(it.name, name) }
            fun MtkDatabase.Struct.field(name: String, from: Int = 0) = member(name)?.takeIf { it.size / it.count in 1..4 }?.let { MtkInject.Field(from + it.offset, it.size / it.count) }
            val table = struct.member("ca_table") ?: return null
            val inner = names.struct(table.type) ?: return null
            val rows = inner.member("band_comb")?.takeIf { it.count in 1..4096 } ?: return null
            val row = names.struct(rows.type) ?: return null
            val bands = row.member("band_param")?.takeIf { it.count in 1..32 } ?: return null
            val band = names.struct(bands.type) ?: return null
            val mimo = row.member("band_mimo")?.takeIf { it.count >= bands.count } ?: return null
            val layers = names.struct(mimo.type) ?: return null
            val masks = listOf("two_layer_bitmask", "four_layer_bitmask", "eight_layer_bitmask").mapNotNull { layers.field(it) }
            return Lte(
                number, whole, struct.size, struct.field("ca_total_num") ?: return null, struct.field("table_end") ?: inner.field("table_end", table.offset) ?: return null,
                table.offset + rows.offset, rows.count, rows.size / rows.count,
                row.field("band_param_num") ?: return null, bands.offset, bands.count, bands.size / bands.count,
                band.field("band") ?: return null, band.field("ca_bw_clas_ul") ?: return null, band.field("ca_bw_clas_dl") ?: return null,
                mimo.offset, mimo.size / mimo.count, masks.takeIf { it.size == 3 }.orEmpty(),
                layers.field("mimo_cap_dl_r10"), layers.field("mimo_cap_dl_r12_valid"), layers.field("mimo_cap_dl_r12"),
            ).takeIf { it.masks.isNotEmpty() || it.code != null }
        }

        /** The traces' names after "NRRC_MAIN_TRACE_"; a build may have one for every number of bands besides ("_1" to "_12"). */
        private val TRACES: List<Triple<String, Kind, Int>> = buildList {
            add(Triple("CA_BC_INFO", Kind.COMBO, 0))
            add(Triple("FSC", Kind.SETS, 0))
            for (bands in 1..12) {
                add(Triple("CA_BC_INFO_$bands", Kind.COMBO, bands))
                add(Triple("FSC_$bands", Kind.SETS, bands))
            }
            for ((name, kind) in listOf(
                "NR_DL_FS" to Kind.NR_DL, "NR_UL_FS" to Kind.NR_UL, "EUTRA_DL_FS" to Kind.LTE_DL, "EUTRA_UL_FS" to Kind.LTE_UL,
                "NR_DL_FS_PER_CC" to Kind.NR_DL_CC, "NR_UL_FS_PER_CC" to Kind.NR_UL_CC, "EUTRA_DL_FS_PER_CC" to Kind.LTE_DL_CC, "EUTRA_UL_FS_PER_CC" to Kind.LTE_UL_CC,
            )) add(Triple(name, kind, 0))
        }

        /** Enum items by role: each name with what it means. */
        private val ITEMS: Map<Role, List<Pair<String, Int>>> = mapOf(
            Role.SCS to listOf(15, 30, 60, 120, 240).map { "NL1_CAP_SCS_${it}KHZ" to it },
            Role.WIDTH to listOf(3, 5, 10, 15, 20, 25, 30, 35, 40, 45, 50, 60, 70, 80, 90, 100, 200, 400, 800, 1600, 2000).map { "NL1_CAP_BW$it" to it },
            Role.SUPPORT to listOf("NL1_CAP_NOT_SUPPORT" to 0, "NL1_CAP_SUPPORT" to 1),
            Role.LAYERS to listOf("NL1_CAP_DL", "NL1_CAP_UL", "NL1_EUTRA_CAP_DL", "NL1_EUTRA_CAP_UL").flatMap { side ->
                listOf("ONE" to 1, "TWO" to 2, "FOUR" to 4, "EIGHT" to 8).map { (count, layers) -> "${side}_${count}_LAYER" to layers }
            },
            Role.QAM to listOf("BPSK_HALF_PI" to 2, "BPSK" to 2, "QPSK" to 4, "16QAM" to 16, "64QAM" to 64, "256QAM" to 256, "1024QAM" to 1024, "4096QAM" to 4096).map { (name, qam) -> "NL1_CAP_$name" to qam },
            // Which list a combination's trace is of: the modem's own ("NL1"), or a step of its later filtering.
            Role.LIST to listOf("NL1" to 1, "DO_NOT_REPORT" to 0, "IS_FALLBACK_OF" to 0, "WHITELIST_NOT_ALLOW" to 0),
        )

        /** A meaning by role and values: the role most of the enum's items belong to (a name is known only by its 14-bit hash). */
        private fun meaning(names: MtkDatabase.Names, items: List<Pair<Int, Int>>): Pair<Role, Map<Int, Int>>? = ITEMS.map { (role, known) ->
            val values = LinkedHashMap<Int, Int>()
            for ((value, ref) in items) known.firstOrNull { names.may(ref, it.first) }?.let { values.putIfAbsent(value, it.second) }
            role to values
        }.maxByOrNull { it.second.size }?.takeIf { it.second.size >= 2 }

        private fun traces(names: MtkDatabase.Names, table: RocksTable?, task: Int): List<Trace> {
            val wanted = TRACES.groupBy { MtkDatabase.bucket(PREFIX + it.first) }
            val enums = HashMap<Int, Pair<Role, Map<Int, Int>>?>()
            val found = HashMap<String, ArrayList<Trace>>()
            table?.forEach { key, value ->
                if (key.size != 4 || value.size < 16 || (value.size - 16) % 10 != 0 || number(value, 0, 4).toInt() != task) return@forEach
                val name = number(value, 8, 4).toInt()
                for ((short, kind, bands) in wanted[name and 0x3FFF].orEmpty()) {
                    if (!names.may(name, PREFIX + short)) continue
                    val kinds = List((value.size - 16) / 10) { value[16 + 10 * it + 1].toInt() and 0xFF }
                    if (kinds.any { it !in SIZES } || kinds.sumOf { SIZES.getValue(it) } != number(value, 4, 4).toInt()) continue
                    val roles = HashMap<Int, Role>()
                    val meanings = HashMap<Int, Map<Int, Int>>()
                    for (k in kinds.indices) if (kinds[k] == ENUM) {
                        val ref = number(value, 16 + 10 * k + 6, 4).toInt()
                        enums.getOrPut(ref) { names.enumItems(ref)?.let { meaning(names, it) } }?.let { (role, values) -> roles[k] = role; meanings[k] = values }
                    }
                    val format = names.local(number(value, 12, 4).toInt())
                    val down = if (kind == Kind.COMBO) downs(kinds, bands, format) ?: continue else 0
                    val trace = Trace((number(key, 0, 4) and 0xFFFFF).toInt(), kind, kinds, down, roles, meanings)
                    if (fits(trace)) found.getOrPut(short) { ArrayList() } += trace
                }
            }
            // Two traces that may both have the name: neither is certain.
            return found.values.mapNotNull { it.singleOrNull() }.sortedBy { it.number }
        }

        /** How many of a combination trace's bands ([Trace.kinds]: character, number, character each) are the downlink's. */
        private fun downs(kinds: List<Int>, bands: Int, format: String?): Int? {
            val entries = kinds.count { it == CHARACTER } / 2
            if (bands > 0) return bands.takeIf { entries == 2 * bands }
            // "%%%_%%%_… UL:": a band's three signs are one entry.
            format?.takeIf { "UL:" in it }?.let { return Regex("%%%").findAll(it.substringBefore("UL:")).count().takeIf { n -> n in 1 until entries } }
            // The two forms known: five bands both ways, and twelve down with six up.
            return when (entries) { 10 -> 5; 18 -> 12; else -> null }
        }

        /** Whether the parameters are what a trace of its kind has: a wrong one may share the name's hash. */
        private fun fits(trace: Trace): Boolean {
            fun has(vararg roles: Role) = roles.all { it in trace.roles.values }
            val first = trace.kinds.indexOf(CHARACTER)
            return when (trace.kind) {
                Kind.COMBO -> first >= 1 && (trace.kinds[first - 1] == ENUM || trace.kinds.take(first).any { it == TEXT || it == ENUM }) &&
                    trace.kinds.size > first + 3 * (trace.kinds.count { it == CHARACTER } / 2)
                Kind.SETS -> first in 1..2 && trace.kinds.count { it == CHARACTER } % 2 == 0
                Kind.NR_DL, Kind.NR_UL, Kind.LTE_DL, Kind.LTE_UL -> trace.kinds.size >= 2 && trace.kinds.all { it == trace.kinds[0] }
                Kind.NR_DL_CC, Kind.NR_UL_CC -> has(Role.SCS, Role.WIDTH, Role.LAYERS, Role.QAM)
                Kind.LTE_DL_CC, Kind.LTE_UL_CC -> has(Role.LAYERS)
            }
        }

        private const val PREFIX = "NRRC_MAIN_TRACE_"
    }
}
