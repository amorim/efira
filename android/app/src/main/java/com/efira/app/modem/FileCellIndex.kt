package com.efira.app.modem

import com.efira.app.core.CellDetails
import com.efira.app.core.CellFileData
import com.efira.app.core.CellFileFormat
import com.efira.app.core.CellFileParser
import com.efira.app.core.CellFiles
import com.efira.app.core.CellKey
import com.efira.app.core.CellTable
import com.efira.app.core.CellTableBuilder
import com.efira.app.core.CellTech
import com.efira.app.core.CollectedCell
import com.efira.app.core.CollectedCells
import com.efira.app.core.FileCell
import com.efira.app.core.FileSite
import com.efira.app.core.LongTable
import com.efira.app.core.MastJoin
import com.efira.app.core.NodeParts
import com.efira.app.core.RowsByKey
import com.efira.app.modem.asn1.NamedCell
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max

/**
 * A reported cell matched in an imported cell file (docs/cell-file.md): the file's site and cell, its position
 * ([fileId], [siteIndex]) and distance from the phone (or the serving site). [exact] means matched by cell identity,
 * otherwise by channel and code near the phone, never another identity than the cell gives; [ambiguous] means that may be wrong: another site with the same channel
 * and code is not much farther, dozens of the network's other sites are nearer, or a carrier's site is far from the
 * serving cell's.
 */
class FileMatch(
    val fileId: String,
    val fileName: String,
    val siteIndex: Int,
    val site: FileSite,
    val cell: FileCell,
    val distanceM: Double?,
    val exact: Boolean,
    val ambiguous: Boolean,
) {
    /** What the cell is shown by: its site's name, or its own where the file names only cells. */
    val title: String get() = if (site.isNamed || cell.name.isEmpty()) site.name else cell.name
}

/**
 * A collected cell on the file's site it is of, or on a site of its own that no file has ([FileCellIndex.own]); [was] is the
 * file's own row of it, null for a cell the file lacks.
 */
class CollectedOnSite internal constructor(
    val cell: CollectedCell, val fileId: String, val fileName: String, val siteIndex: Int, val site: FileSite, val was: FileCell?,
    /** As the files' cells are read. */
    val now: FileCell,
)

/**
 * Looks cells up in all enabled files, for every technology: by identity (CI with LAC, UMTS RNC and C-Id, ECI, NCI) or,
 * for cells that report only channel and code (neighbours: BSIC, PSC or PCI), the nearest file cell with both. Each
 * file's sorted rows are its table's ([CellTable.byId] and the others), made once and kept while it is turned off.
 *
 * Collected cells lie over the files: one takes the place of the file's row of the same identity. Those of sites that no
 * file has are a file more, [own].
 */
class FileCellIndex private constructor(
    /** What it was built of. */
    val entries: List<CellFiles.Entry>,
    private val used: List<CellFiles.Entry>,
    collecting: Collecting,
    last: FileCellIndex?,
) {
    /** The collected [cells]; [shown]: whether the sites no file has are in use, as a file called [name]. */
    class Collecting(val cells: Collection<CollectedCell>, val name: String = "Collected", val shown: Boolean = true)

    /** The files' tables; [tables] has that of [own] after them, if it is in use, and [files] itself. */
    private val filed: List<CellTable> = used.map { it.data!!.table }
    private var tables: List<CellTable> = filed
    private var files: List<CellFiles.Entry> = used

    /** What [standing] has found, for as long as the files are the same; [NONE] for what they do not have. */
    private val stands: ConcurrentHashMap<CellKey, Stand> =
        if (last != null && last.filed.size == filed.size && filed.indices.all { last.filed[it] === filed[it] }) last.stands else ConcurrentHashMap()

    val isEmpty: Boolean get() = tables.isEmpty()

    /** The collected cells that have a place and say something else than the files; [told] say the same. */
    val collected: List<CollectedOnSite>
    val told: List<CollectedCell>

    /** The collected cells' sites that no file in use has, with the places known so far, as a file; null for none. */
    val own: CellFiles.Entry?
    private val ownCells: List<CollectedCell>

    private val overById = HashMap<CellKey, Over>()
    private val overByRadio = HashMap<Long, ArrayList<Over>>()

    /** The files' rows whose cells have another PCI or channel now, by [rowKey]. */
    private val replaced = HashSet<Long>()

    private class Over(val file: Int, val site: Int, val cell: CollectedOnSite)

    init {
        val placed = ArrayList<CollectedOnSite>(collecting.cells.size)
        val same = ArrayList<CollectedCell>()
        val over = ArrayList<OnFile>()
        val apart = ArrayList<CollectedCell>()
        for (cell in collecting.cells) {
            val rows = rowsOf(cell.key)
            if (rows.any { !differs(filed[it.file], it.row, cell.tech, cell.code, cell.channel, cell.area) && (!cell.turned || filed[it.file].azimuth(it.row) >= 0) }) {
                same += cell
                continue
            }
            val known = rows.firstOrNull()
            val at = if (known != null) known.file to known.site else siteAt(cell)
            if (at != null) over += OnFile(cell, at.first, at.second, rows) else apart += cell
        }
        val stand = standing(apart.map { it.key })
        val free = apart.filter { cell ->
            // One of a split node stands where the person says, or nobody knows where.
            val at = stand[cell.key]?.takeIf { it.site >= 0 && cell.split == 0 } ?: return@filter true
            over += OnFile(cell, at.file, at.site, emptyList())
            false
        }
        val table = tableOf(over.map { it.cell })
        for (each in over) {
            val cell = each.cell
            val on = CollectedOnSite(
                cell, used[each.file].id, used[each.file].name, each.site, FileSite(filed[each.file], each.site),
                each.rows.firstOrNull()?.let { FileCell(filed[each.file], each.site, it.row) }, cellIn(table, cell) ?: continue,
            )
            placed += on
            val lies = Over(each.file, each.site, on)
            overById[cell.key] = lies
            if (cell.code >= 0 && cell.channel >= 0) overByRadio.getOrPut(CellTable.radioKey(cell.tech, cell.channel, cell.code)) { ArrayList(1) } += lies
            for (row in each.rows) replaced += rowKey(row.file, row.row)
        }
        val mine = free.filter { it.placed }
        // The same sites stay the same file, so that the map has nothing to draw anew.
        val before = last?.own?.takeIf { it.name == collecting.name && last.ownCells.size == mine.size && last.ownCells.indices.all { at -> last.ownCells[at].saysAs(mine[at]) } }
        own = when {
            mine.isEmpty() -> null
            before != null -> if (before.enabled == collecting.shown) before else before.with(enabled = collecting.shown)
            else -> CellFiles.Entry(OWN, collecting.name, 0, 0, collecting.shown, null, dataOf(tableOf(mine)))
        }
        ownCells = mine
        own?.data?.table?.let { ownTable ->
            for (cell in mine) cellIn(ownTable, cell)?.let { now -> placed += CollectedOnSite(cell, OWN, collecting.name, now.siteIndex, FileSite(ownTable, now.siteIndex), null, now) }
            if (collecting.shown) {
                tables = filed + ownTable
                files = used + own
            }
        }
        collected = placed
        told = same
    }

    private class OnFile(val cell: CollectedCell, val file: Int, val site: Int, val rows: List<Candidate>)

    private fun tableOf(cells: Collection<CollectedCell>): CellTable {
        val builder = CellTableBuilder(cells.size)
        fun idOf(text: String, texts: com.efira.app.core.TextTable): Int = texts.idOf(text.toCharArray(), 0, text.length)
        // A file's rows of one name are one site. The person may give two masts one name: they stay two.
        val called = HashMap<Triple<String, Double, Double>, Int>()
        val names = HashSet<String>()
        fun siteOf(cell: CollectedCell): Int {
            if (cell.joined == null && cell.named == null) return idOf(cell.site, builder.siteNames)
            return called.getOrPut(Triple(cell.site, cell.lat, cell.lon)) { if (names.add(cell.site)) idOf(cell.site, builder.siteNames) else builder.siteNames.again(cell.site) }
        }
        for (cell in cells) builder.add(
            site = siteOf(cell), network = builder.network(cell.key.network / 1000, cell.key.network % 1000, cell.operator?.let { idOf(it, builder.operatorNames) } ?: -1),
            lat = cell.lat, lon = cell.lon, tech = cell.tech, area = cell.area, node = cell.node, cell = cell.cell, code = cell.code, channel = cell.channel,
            band = CellFileParser.bandOf(cell.tech, cell.channel)?.let(builder::band) ?: 0, azimuth = cell.azimuth, gnbBits = cell.gnbBits, name = cell.name,
            address = cell.address?.let { idOf(it, builder.addresses) } ?: -1, description = cell.description?.let { idOf(it, builder.descriptions) } ?: -1,
            accuracy = cell.accuracyM,
        )
        return builder.build()
    }

    private fun dataOf(table: CellTable) = CellFileData(CellFileFormat.CSV, ';', emptyList(), emptyList(), noNetwork = false, table.cellCount, table, emptyMap())

    private fun cellIn(table: CellTable, cell: CollectedCell): FileCell? {
        var found: FileCell? = null
        table.byId.forEach(CellTable.idKey(cell.tech, cell.id)) { row -> table.siteOf(row).let { site -> if (netOf(table, site) == cell.key.network) found = FileCell(table, site, row) } }
        return found
    }

    /** The files' own rows of a cell: its network's, or those of files that name no network. */
    private fun rowsOf(key: CellKey): List<Candidate> {
        for (network in listOf(key.network, null)) {
            val found = ArrayList<Candidate>(1)
            filed.forEachIndexed { file, table ->
                table.byId.forEach(CellTable.idKey(key.tech, key.id)) { row -> table.siteOf(row).let { site -> if (netOf(table, site) == network) found += Candidate(file, site, row) } }
            }
            if (found.isNotEmpty()) return found
        }
        return emptyList()
    }

    /** Where [cell] was put when it was collected, the site of its eNB or gNB there, or by the person since. */
    private fun siteAt(cell: CollectedCell): Pair<Int, Int>? {
        if (!cell.exact) return null
        val byHand = cell.joined == MastJoin.ON_FILE
        val node = cell.nodeKey.part
        filed.forEachIndexed { file, table ->
            var found = -1
            table.byPlace.forEach(CellTable.placeKey(CellTable.squareOf(cell.lat), CellTable.squareOf(cell.lon))) { site ->
                if (found < 0 && netOf(table, site).let { it == null || it == cell.key.network } &&
                    (if (byHand) table.isCalled(site, cell.site) else table.hasNode(site, cell.tech, cell.id)) &&
                    (node == 0 && !byHand || Geo.distance(cell.lat, cell.lon, table.lat(site), table.lon(site)) <= ONE_PLACE_M)
                ) found = site
            }
            if (found >= 0) return file to found
        }
        return null
    }

    /** A file's site with the cells of an eNB or gNB; −1 for several that stand apart. */
    private class Stand(val file: Int, val site: Int)

    /** Where the files have the eNBs and gNBs that the cells [keys] are of; null for none. */
    private fun standing(keys: List<CellKey>): Map<CellKey, Stand?> {
        val asked = keys.filter { !stands.containsKey(it) }
        if (asked.isNotEmpty()) {
            val found = find(asked)
            for (key in asked) stands[key] = found[key] ?: NONE
        }
        return keys.associateWith { key -> stands[key]?.takeIf { it !== NONE } }
    }

    /**
     * The same from the files; an operator's indoor cells may share an eNB across a town. Looks through all the files'
     * cells, once for all the [keys]: how much of an NCI the gNB is, the rows say.
     */
    private fun find(keys: List<CellKey>): Map<CellKey, Stand> {
        val out = HashMap<CellKey, Stand>()
        filed.forEachIndexed { file, table ->
            val numbers = IntArray(table.networks.size) { table.networks[it].run { mcc * 1000 + mnc } }
            val wanted = keys.filter { it !in out && it.network in numbers }
            if (wanted.isEmpty()) return@forEachIndexed
            val networks = wanted.mapTo(HashSet()) { it.network }
            val groups = LongTable()
            val members = ArrayList<ArrayList<CellKey>>()
            fun nodeKey(network: Int, bits: Int, node: Long, part: Int): Long = (((((network.toLong() shl 6) or bits.toLong()) shl 3) or part.toLong()) shl 32) or node
            for (key in wanted) for (bits in if (key.tech == CellTech.NR) NciSplit.LENGTHS else LTE_BITS) {
                val cellBits = if (key.tech == CellTech.NR) NciSplit.NCI_BITS - bits else 8
                val node = nodeKey(key.network, bits, key.id ushr cellBits, NodeParts.of(key.network, key.tech, key.id and ((1L shl cellBits) - 1)))
                if (groups[node] < 0) {
                    groups[node] = members.size
                    members += ArrayList<CellKey>(1)
                }
                members[groups[node]] += key
            }
            val found = IntArray(members.size) { NOWHERE }
            for (site in 0 until table.siteCount) {
                val network = numbers[table.networkId(site)]
                if (network !in networks) continue
                for (row in table.firstCell(site) until table.firstCell(site + 1)) {
                    val bits = when (table.tech(row)) {
                        CellTech.LTE -> 0
                        CellTech.NR -> table.gnbBits(row)
                        else -> continue
                    }
                    val node = table.node(row)
                    val group = if (node < 0 || node ushr 32 != 0L) -1 else groups[nodeKey(network, bits, node, NodeParts.of(network, table.tech(row), table.cell(row)))]
                    if (group < 0 || found[group] == site || found[group] == APART) continue
                    val first = found[group]
                    if (first == NOWHERE) found[group] = site
                    else if (Geo.distance(table.lat(first), table.lon(first), table.lat(site), table.lon(site)) > ONE_PLACE_M) found[group] = APART
                }
            }
            found.forEachIndexed { group, site -> if (site != NOWHERE) for (key in members[group]) out[key] = Stand(file, if (site == APART) -1 else site) }
        }
        return out
    }

    /** Whether a file has the cell as another network's: operators share cells, each with its own code. */
    private fun shared(key: CellKey, code: Int, channel: Int): Boolean = filed.any { table ->
        var found = false
        table.byId.forEach(CellTable.idKey(key.tech, key.id)) { row -> if (table.code(row) == code && CollectedCells.sameCarrier(key.tech, table.channel(row), channel)) found = true }
        found
    }

    /** The files' own row of the cell [key], the first file's, and its site; null if none has it. */
    fun rowOf(key: CellKey): FileCell? = rowsOf(key).firstOrNull()?.let { FileCell(filed[it.file], it.site, it.row) }
    fun siteOf(key: CellKey): FileSite? = rowsOf(key).firstOrNull()?.let { FileSite(filed[it.file], it.site) }

    /** The files whose rows lack or gainsay the width or the ports of [details], each with those; a CLF has no place for them. */
    fun lacking(details: Collection<CellDetails>): Map<CellFiles.Entry, List<CellDetails>> {
        val out = LinkedHashMap<CellFiles.Entry, ArrayList<CellDetails>>()
        for (each in details) {
            if (each.widthKhz < 0 && each.portCount < 0) continue
            val row = rowsOf(each.key).firstOrNull() ?: continue
            val table = filed[row.file]
            val entry = used[row.file]
            if (entry.data?.format != CellFileFormat.CSV) continue
            if (each.widthKhz >= 0 && table.widthKhz(row.row) != each.widthKhz || each.portCount >= 0 && table.ports(row.row) != each.portCount) out.getOrPut(entry) { ArrayList() } += each
        }
        return out
    }

    /** The cell [key] as the files have it, for a list of cells with their details of [day]; null if none has it. */
    fun asCollected(key: CellKey, day: java.time.LocalDate): CollectedCell? {
        val at = rowsOf(key).firstOrNull() ?: return null
        val table = filed[at.file]
        return CollectedCell(
            key.tech, (key.network / 1000).toString().padStart(3, '0'), (key.network % 1000).toString().padStart(2, '0'), table.area(at.row), key.id, table.gnbBits(at.row),
            table.code(at.row), table.channel(at.row), table.azimuth(at.row), table.cellName(at.row), table.name(at.site), table.network(at.site).operator, table.address(at.site),
            table.lat(at.site), table.lon(at.site), day, day, table.accuracy(at.site), table.description(at.site),
        )
    }

    /** Whether the collected cell [key] stands on a file's site. */
    fun hasSiteOf(key: CellKey): Boolean = key in overById

    private val collectedBy: Map<CellKey, CollectedOnSite> by lazy { collected.associateBy { it.cell.key } }

    /** The cell [key] as the map has it: collected, or the files' own; null if it is on none of the sites in use. */
    fun shownCell(key: CellKey): FileCell? {
        val on = collectedBy[key] ?: return rowOf(key)
        return on.now.takeIf { on.fileId != OWN || own?.enabled == true }
    }

    /** The site of [shownCell]. */
    fun shownSite(key: CellKey): FileSite? = collectedBy[key]?.site ?: siteOf(key)

    /** What [lacking] finds. */
    sealed interface Lacking {
        /** The files have the cell as it is. */
        object Nothing : Lacking

        /** The files have it otherwise, and not so that it could be told where a new cell of it stands. */
        object Unclear : Lacking

        /** No file has its site. */
        object Site : Lacking

        /** [cell] is what to keep of it; [known]: a file has it, only otherwise. */
        class Cell(val cell: CollectedCell, val known: Boolean) : Lacking
    }

    /** Looks the sites of the cells [met] up at once, which [lacking] would do one by one, each time through all the files. */
    fun prepare(met: List<RadioCell>) {
        standing(met.mapNotNull { cell -> networkOf(cell.mcc, cell.mnc)?.let { network -> cell.cellId?.let { id -> techOf(cell.rat)?.let { CellKey(network, it, id) } } } }.filter { rowsOf(it).isEmpty() })
    }

    /** What the files lack of [met], a cell the phone is on for certain ([CellCollector]). Slow for one of no site known. */
    fun lacking(met: RadioCell, day: java.time.LocalDate): Lacking {
        val network = networkOf(met.mcc, met.mnc) ?: return Lacking.Unclear
        val tech = techOf(met.rat) ?: return Lacking.Unclear
        val id = met.cellId ?: return Lacking.Unclear
        val key = CellKey(network, tech, id)
        val code = met.pci ?: -1
        val channel = met.arfcn ?: -1
        val rows = rowsOf(key)
        if (rows.any { !differs(filed[it.file], it.row, tech, code, channel, met.tac ?: -1) }) return Lacking.Nothing
        val row = rows.firstOrNull()
        val (file, site) = if (row != null) row.file to row.site else {
            val stand = standing(listOf(key))[key] ?: return if (shared(key, code, channel)) Lacking.Nothing else Lacking.Site
            if (stand.site >= 0) stand.file to stand.site else return Lacking.Unclear
        }
        val table = filed[file]
        // A new cell has its gNB split as its site's others.
        val like = row?.row ?: (table.firstCell(site) until table.firstCell(site + 1)).first { table.tech(it) == tech && table.node(it) >= 0 }
        return Lacking.Cell(
            CollectedCell(
                tech, met.mcc!!.trim(), met.mnc!!.trim(), met.tac ?: row?.let { table.area(it.row) } ?: -1, id, table.gnbBits(like), code, channel,
                azimuth = row?.let { table.azimuth(it.row) } ?: -1, name = row?.let { table.cellName(it.row) }.orEmpty(),
                site = table.name(site), operator = table.network(site).operator, address = table.address(site), lat = table.lat(site), lon = table.lon(site), first = day, last = day,
            ),
            known = row != null,
        )
    }

    /** Whether a file's [row] has another PCI, carrier or TAC than the air, or none. */
    private fun differs(table: CellTable, row: Int, tech: CellTech, code: Int, channel: Int, area: Int): Boolean =
        table.code(row) != code || !CollectedCells.sameCarrier(tech, table.channel(row), channel) || area >= 0 && table.area(row) != area

    /**
     * The file's cell for [cell]. [network] (MCC × 1000 + MNC, the SIM's serving network) applies to cells that name
     * none; [reference] is the phone's location, or the serving site while that is unknown.
     */
    fun resolve(cell: RadioCell, network: Int?, reference: LatLon?): FileMatch? = resolve(cell, network, reference, Search(reference))

    /** The file's cell for one that a message names. */
    fun resolve(cell: NamedCell, network: Int?, reference: LatLon?): FileMatch? = resolve(cell, network, reference, Search(reference))

    /**
     * The same for a carrier used together with the serving cell (an SCell, the NR leg of an LTE cell): by channel and code
     * it is looked for around [serving], the serving cell's site, or around [reference] while that is unknown.
     */
    fun resolveCarrier(cell: RadioCell, network: Int?, reference: LatLon?, serving: LatLon?): FileMatch? =
        resolve(cell, network, reference, Search(serving ?: reference, CARRIER_MOST_M, CARRIER_SURE_M))

    fun resolveCarrier(cell: NamedCell, network: Int?, reference: LatLon?, serving: LatLon?): FileMatch? =
        resolve(cell, network, reference, Search(serving ?: reference, CARRIER_MOST_M, CARRIER_SURE_M))

    /** Where a cell with only a channel and a code is looked for: up to [mostM] from [from], ambiguous beyond [sureM]. */
    private class Search(val from: LatLon?, val mostM: Double = MAX_DISTANCE_M, val sureM: Double = MAX_DISTANCE_M)

    private fun resolve(cell: RadioCell, network: Int?, reference: LatLon?, search: Search): FileMatch? =
        resolve(cell.rat, networkOf(cell.mcc, cell.mnc) ?: network, cell.cellId, cell.tac, cell.arfcn, cell.pci, reference, search, CellNetworks.split(cell.networks).mapNotNullTo(HashSet(2), CellNetworks::number))

    private fun resolve(cell: NamedCell, network: Int?, reference: LatLon?, search: Search): FileMatch? {
        fun Int.known(): Int? = takeIf { it >= 0 }
        return resolve(cell.rat, cell.network.known() ?: network, cell.id, cell.area.known(), cell.channel.known(), cell.code.known(), reference, search, cell.networks)
    }

    private fun resolve(rat: Rat, network: Int?, identity: Long?, area: Int?, channel: Int?, code: Int?, reference: LatLon?, search: Search, shared: Set<Int>): FileMatch? {
        if (isEmpty) return null
        val tech = techOf(rat) ?: return null
        val id = identity?.takeIf { it >= 0 }
        if (id != null) {
            // Its network's cells first, then those of files that name no network.
            if (network != null) byIdentity(tech, network, id, area, reference)?.let { return it }
            byIdentity(tech, null, id, area, reference)?.let { return it }
            if (network != null && (tech == CellTech.LTE || tech == CellTech.NR)) byOtherNetwork(tech, network, shared, id, area, channel ?: -1, code ?: -1, reference)?.let { return it }
        }
        return byRadio(tech, network, channel ?: return null, code ?: return null, id, reference, search)
    }

    /** A cell that may be the one asked for: its file, site and row there, or the collected one on that site. */
    private class Candidate(val file: Int, val site: Int, val row: Int, val over: CollectedOnSite? = null)

    /**
     * A cell the files have as another network's: operators share cells, and a file may hold one under the base station's
     * network alone. That is one of the networks the cell lists ([shared]) or, where they are not known, a network of the
     * same country whose cell of this identity has the same channel and code too.
     */
    private fun byOtherNetwork(tech: CellTech, network: Int, shared: Set<Int>, id: Long, area: Int?, channel: Int, code: Int, reference: LatLon?): FileMatch? {
        val others = LinkedHashSet<Int>(4)
        for (other in shared) if (other != network) others += other
        for (table in tables) table.byId.forEach(CellTable.idKey(tech, id)) { row ->
            val other = netOf(table, table.siteOf(row))
            if (other != null && other != network && other / 1000 == network / 1000 && code >= 0 && table.code(row) == code && CollectedCells.sameCarrier(tech, table.channel(row), channel)) others += other
        }
        return others.firstNotNullOfOrNull { byIdentity(tech, it, id, area, reference) }
    }

    private fun byIdentity(tech: CellTech, network: Int?, id: Long, area: Int?, reference: LatLon?): FileMatch? {
        if (network != null) overById[CellKey(network, tech, id)]?.let { return match(Candidate(it.file, it.site, -1, it.cell), reference, exact = true, ambiguous = false) }
        val found = ArrayList<Candidate>(2)
        fun collect(rows: (CellTable) -> RowsByKey, key: Long) = tables.forEachIndexed { file, table ->
            rows(table).forEach(key) { row ->
                val site = table.siteOf(row)
                if (netOf(table, site) == network && found.none { it.file == file && it.row == row }) found += Candidate(file, site, row)
            }
        }
        collect(CellTable::byId, CellTable.idKey(tech, id))
        // GSM's CI and UMTS's C-Id are told apart only within their LAC.
        if (area != null && area >= 0 && (tech == CellTech.GSM || tech == CellTech.UMTS)) collect(CellTable::byArea, CellTable.areaKey(tech, area, id))
        if (found.isEmpty()) return null
        // The same identity in several places (a CI reused across LACs, a site listed twice): prefer the reported LAC,
        // then the nearest.
        val inArea = if (area != null) found.filter { tables[it.file].area(it.row) == area }.ifEmpty { found } else found
        val chosen = inArea.minByOrNull { away(it.file, it.site, reference) ?: Double.MAX_VALUE } ?: return null
        val unsure = inArea.any { it.file != chosen.file || it.site != chosen.site }
        return match(chosen, reference, exact = !unsure, ambiguous = unsure)
    }

    /** By [channel] and [code]; [id] is the cell's identity where it gives one, which no file has. */
    private fun byRadio(tech: CellTech, network: Int?, channel: Int, code: Int, id: Long?, reference: LatLon?, search: Search): FileMatch? {
        val from = search.from
        var best: Candidate? = null
        var bestAway: Double? = null
        var second: Double? = null
        var secondSeen = false
        fun look(file: Int, site: Int, row: Int, over: CollectedOnSite?) {
            val table = tables[file]
            // Skip other networks' cells; a file without a network matches any.
            val net = over?.cell?.key?.network ?: netOf(table, site)
            if (network != null && net != null && net != network) return
            if (id != null && isAnother(tech, over?.cell?.node ?: table.node(row), over?.cell?.cell ?: table.cell(row), id)) return
            // A country has hundreds of cells with one channel and code; most are too far by latitude alone.
            if (from != null && abs(table.lat(site) - from.lat) > search.mostM / METRES_PER_DEGREE) return
            val away = away(file, site, from)
            if (away != null && away > search.mostM) return
            val kept = best
            when {
                kept == null -> {
                    best = Candidate(file, site, row, over)
                    bestAway = away
                }
                // Two cells of one site (e.g. a sector listed per band) count as one candidate.
                kept.file == file && kept.site == site -> Unit
                (away ?: Double.MAX_VALUE) < (bestAway ?: Double.MAX_VALUE) -> {
                    second = bestAway
                    secondSeen = true
                    best = Candidate(file, site, row, over)
                    bestAway = away
                }
                !secondSeen || (away ?: Double.MAX_VALUE) < (second ?: Double.MAX_VALUE) -> {
                    second = away
                    secondSeen = true
                }
            }
        }
        val key = CellTable.radioKey(tech, channel, code)
        overByRadio[key]?.forEach { look(it.file, it.site, -1, it.cell) }
        tables.forEachIndexed { file, table -> table.byRadio.forEach(key) { row -> if (replaced.isEmpty() || rowKey(file, row) !in replaced) look(file, table.siteOf(row), row, null) } }
        val chosen = best ?: return null
        // Without a reference location, only a unique candidate is accepted.
        if (bestAway == null && secondSeen) return null
        val other = second
        val near = bestAway
        if (near == null || from == null) return match(chosen, reference, exact = false, ambiguous = false)
        val nearer = if (near < SURE_M) 0 else nearer(tech, network, channel, from, near)
        if (nearer > CROWD_MOST) return null
        val unsure = near > search.sureM || nearer > CROWD || other != null && other < max(near * AMBIGUOUS_RATIO, near + AMBIGUOUS_MARGIN_M)
        return match(chosen, reference, exact = false, ambiguous = unsure)
    }

    /**
     * How many of the network's sites on this channel are nearer to [reference] than [away], counted up to just over
     * [CROWD_MOST]. A phone hears the nearest few: past dozens of them, the cell is another one with the same code, and its
     * own site is not in the files. Codes repeat within 4–50 km.
     */
    private fun nearer(tech: CellTech, network: Int?, channel: Int, reference: LatLon, away: Double): Int {
        val row = CellTable.squareOf(reference.lat)
        val column = CellTable.squareOf(reference.lon)
        val rows = ceil(away / METRES_PER_DEGREE / CellTable.SQUARE).toInt()
        val columns = ceil(away / (METRES_PER_DEGREE * cos(Math.toRadians(reference.lat)).coerceAtLeast(0.1)) / CellTable.SQUARE).toInt()
        var count = 0
        // Rings of squares around the phone's, so that a city is counted off at once.
        for (ring in 0..max(rows, columns)) {
            for (down in -ring..ring) {
                if (abs(down) > rows) continue
                val step = if (abs(down) == ring) 1 else 2 * ring
                for (right in -ring..ring step step) {
                    if (abs(right) > columns) continue
                    tables.forEachIndexed { file, table ->
                        table.byPlace.forEach(CellTable.placeKey(row + down, column + right)) { site ->
                            if (count <= CROWD_MOST && has(table, site, tech, network, channel) && away(file, site, reference)!! < away) count++
                        }
                    }
                    if (count > CROWD_MOST) return count
                }
            }
        }
        return count
    }

    private fun has(table: CellTable, site: Int, tech: CellTech, network: Int?, channel: Int): Boolean {
        if (table.techs(site) and tech.bit == 0) return false
        val net = netOf(table, site)
        if (network != null && net != null && net != network) return false
        return (table.firstCell(site) until table.firstCell(site + 1)).any { table.tech(it) == tech && table.channel(it) == channel }
    }

    private fun match(found: Candidate, reference: LatLon?, exact: Boolean, ambiguous: Boolean): FileMatch {
        val entry = files[found.file]
        val site = FileSite(tables[found.file], found.site)
        return FileMatch(
            entry.id, entry.name, found.site, site, found.over?.now ?: FileCell(tables[found.file], found.site, found.row),
            away(found.file, found.site, reference), exact, ambiguous,
        )
    }

    /** Distance from [reference] to a site, in metres. */
    private fun away(file: Int, site: Int, reference: LatLon?): Double? {
        reference ?: return null
        return Geo.distance(reference.lat, reference.lon, tables[file].lat(site), tables[file].lon(site))
    }

    companion object {
        val EMPTY = FileCellIndex(emptyList(), emptyList(), Collecting(emptyList()), null)

        /** The id of [own], beside the files' own. */
        const val OWN = "collected"

        /** Sites of one eNB or gNB up to this far apart are one place. */
        private const val ONE_PLACE_M = 100.0
        private val NONE = Stand(-1, -1)
        private const val NOWHERE = -1
        private const val APART = -2
        private val LTE_BITS = 0..0

        private fun rowKey(file: Int, row: Int): Long = (file.toLong() shl 32) or row.toLong()

        /** Candidates beyond this are ignored; ambiguous when the runner-up is within the ratio or margin. */
        private const val MAX_DISTANCE_M = Geo.MAX_DISTANCE_M
        private const val AMBIGUOUS_RATIO = 1.6
        private const val AMBIGUOUS_MARGIN_M = 1_500.0

        /**
         * Nearer sites on the channel ([nearer]) that make a cell ambiguous, and that rule it out: the cells a phone is
         * on have few nearer sites, the next ones with the same code dozens.
         */
        private const val CROWD = 30
        private const val CROWD_MOST = 100

        /** No network gives a channel's code out twice this close. */
        private const val SURE_M = 2_000.0

        /**
         * A carrier's site is the serving cell's or one near it: within 4 km on one technology and 5 km for an NR leg.
         * Beyond the first a match is ambiguous, beyond the second it is another cell with the same code.
         * [CROWD] alone does not tell that where the files have few sites.
         */
        private const val CARRIER_SURE_M = 5_000.0
        private const val CARRIER_MOST_M = 10_000.0

        /** A little under a degree of a meridian, 111.2 km, so that a limit in degrees cuts nothing off. */
        private const val METRES_PER_DEGREE = 111_000.0

        /**
         * Indexes the enabled, loaded files of [entries], with the [collecting] cells over them; [last] is the index before.
         * Slow for a file not indexed before, call off the main thread.
         */
        fun build(entries: List<CellFiles.Entry>, collecting: Collecting = Collecting(emptyList()), last: FileCellIndex? = null): FileCellIndex {
            val used = entries.filter { it.enabled && (it.data?.cellCount ?: 0) > 0 }
            for (table in used.map { it.data!!.table }) {
                table.byId
                table.byArea
                table.byRadio
                table.byPlace
                table.hasAzimuths
            }
            return FileCellIndex(entries, used, collecting, last)
        }

        fun build(entries: List<CellFiles.Entry>, collected: Collection<CollectedCell>): FileCellIndex = build(entries, Collecting(collected))

        /** The files' technology of [rat]; null for CDMA and 1xEV, whose cells (SID, NID, BID) the files do not hold. */
        fun techOf(rat: Rat): CellTech? = when (rat) {
            Rat.GSM -> CellTech.GSM
            Rat.WCDMA -> CellTech.UMTS
            Rat.LTE -> CellTech.LTE
            Rat.NR -> CellTech.NR
            Rat.CDMA, Rat.EVDO -> null
        }

        /** MCC × 1000 + MNC from the modem's strings ("255", "03"); null when missing. */
        fun networkOf(mcc: String?, mnc: String?): Int? {
            val country = mcc?.trim()?.toIntOrNull() ?: return null
            val net = mnc?.trim()?.toIntOrNull() ?: return null
            return if (country in 0..999 && net in 0..999) country * 1000 + net else null
        }

        /**
         * Whether a file's cell, by its [node] and [cell] number (−1 unknown), is certainly not the one of the identity [id].
         * An eNB or gNB has a channel and PCI once, so its number is enough, by any length of a gNB's: a file may not give
         * it. An RNC repeats its codes, so there the cell's own number counts.
         */
        private fun isAnother(tech: CellTech, node: Long, cell: Long, id: Long): Boolean = when (tech) {
            CellTech.GSM -> cell >= 0 && cell != id
            CellTech.UMTS -> cell >= 0 && cell != (id and 0xFFFF) || node >= 0 && id > 0xFFFF && node != id ushr 16
            CellTech.LTE -> node >= 0 && node != id ushr 8
            CellTech.NR -> node >= 0 && NciSplit.LENGTHS.none { NciSplit.gnb(id, it) == node }
        }

        /** The site's network the same way; null for a file that names none. */
        private fun netOf(table: CellTable, site: Int): Int? {
            val mcc = table.mcc(site)
            val mnc = table.mnc(site)
            return if (mcc in 0..999 && mnc in 0..999) mcc * 1000 + mnc else null
        }
    }
}
