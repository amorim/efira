package com.efira.app.core

import com.efira.app.modem.FileCellIndex
import com.efira.app.modem.Geo
import com.efira.app.modem.RadioCell
import com.efira.app.modem.SitePlacer
import com.efira.app.modem.WorkedOutPlace
import com.efira.app.modem.nrArfcnMhz
import com.efira.app.modem.qc.lteDownlinkMhz
import java.time.LocalDate
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil

/** Which cell of which network (MCC × 1000 + MNC). */
data class CellKey(val network: Int, val tech: CellTech, val id: Long)

/**
 * Which eNB or gNB of which network, one place all the same; [gnbBits], of the 36 of an NCI, is 0 for an eNB. [part] tells
 * the masts of a node apart where a network gives several the same number ([NodeParts], [NodeSplit]).
 */
data class NodeKey(val network: Int, val tech: CellTech, val node: Long, val gnbBits: Int, val part: Int = 0) {
    /** «1001-gnb24-1000»: also the name of its file in [com.efira.app.modem.SiteFinder]. */
    val text: String get() = "$network-${if (tech == CellTech.NR) "gnb$gnbBits" else "enb"}-$node" + if (part > 0) "-$part" else ""
}

/**
 * Which of a node's cells stand together. A network may number up to four masts as one eNB: cells 1–6, 7–12, 13–18 and
 * 19–24.
 */
internal object NodeParts {
    private const val SIX = 6

    /** From 1; 0 for a node that is one mast. */
    fun of(network: Int, tech: CellTech, cell: Long): Int = if (network == 262_023 && tech == CellTech.LTE && cell in 1L..4L * SIX) ((cell - 1) / SIX).toInt() + 1 else 0

    /** The cells of a [part], «7–12». */
    fun cells(part: Int): String = "${(part - 1) * SIX + 1}–${part * SIX}"
}

/**
 * A cell the phone itself was on, kept for what the person's files lack of it: the cell, or its PCI, channel or TAC of now.
 * Its site, with its place, is the file's. No file may have the site: then the place is worked out from where the phone was
 * ([com.efira.app.modem.SitePlacer]), or the person has set it. [mcc] and [mnc] as the network writes them («02», «410»).
 */
class CollectedCell(
    val tech: CellTech, val mcc: String, val mnc: String,
    /** TAC. */
    val area: Int,
    /** The whole identity: ECI or NCI. */
    val id: Long,
    /** NR: how many of the NCI's 36 bits are the gNB's. */
    val gnbBits: Int,
    /** PCI. */
    val code: Int, val channel: Int, val azimuth: Int, val name: String,
    val site: String, val operator: String?, val address: String?,
    /** NaN while not known. */
    val lat: Double, val lon: Double,
    val first: LocalDate, val last: LocalDate,
    /** How far off the place may be, metres; 0 where it is a file's or the person's. */
    val accuracyM: Int = 0,
    /** The site's description in its file. */
    val description: String? = null,
    /**
     * Set where the person has said which mast it is on ([MastJoin]): the [NodeKey.text] of the eNB or gNB whose place that
     * mast had, the same for all of them, or [MastJoin.ON_FILE].
     */
    val joined: String? = null,
    /** What the person calls its eNB or gNB; [site] has it, or that of the mast it was put on ([MastJoin]). */
    val named: String? = null,
    /** [azimuth] is what the person says, not a file. */
    val turned: Boolean = false,
    /** The part of its eNB or gNB it is, as the person has split it ([NodeSplit]); 0 for where the node stands. */
    val split: Int = 0,
) {
    val key = CellKey((mcc.toIntOrNull() ?: 0) * 1000 + (mnc.toIntOrNull() ?: 0), tech, id)

    private val cellBits: Int get() = if (tech == CellTech.NR) 36 - gnbBits else 8

    /** eNB or gNB, and the cell within it. */
    val node: Long get() = id shr cellBits
    val cell: Long get() = id and ((1L shl cellBits) - 1)
    val nodeKey: NodeKey get() = if (split > 0) homeKey.copy(part = split) else homeKey

    /** [nodeKey] as if the person had not split it. */
    val homeKey: NodeKey get() = NodeKey(key.network, tech, node, if (tech == CellTech.NR) gnbBits else 0, NodeParts.of(key.network, tech, cell))

    val placed: Boolean get() = !lat.isNaN()

    /** It stands exactly there: the rest is still to be worked out. */
    val exact: Boolean get() = placed && accuracyM == 0

    private fun with(
        area: Int = this.area, code: Int = this.code, channel: Int = this.channel, azimuth: Int = this.azimuth, site: String = this.site, lat: Double = this.lat, lon: Double = this.lon,
        first: LocalDate = this.first, last: LocalDate = this.last, accuracyM: Int = this.accuracyM, joined: String? = this.joined, named: String? = this.named,
        turned: Boolean = this.turned, split: Int = this.split,
    ) = CollectedCell(tech, mcc, mnc, area, id, gnbBits, code, channel, azimuth, name, site, operator, address, lat, lon, first, last, accuracyM, description, joined, named, turned, split)

    /** Of another part of its node, still called as before. */
    fun inPart(split: Int) = with(split = split)

    fun at(first: LocalDate = this.first, last: LocalDate = this.last) = with(first = first, last = last)

    fun placedAt(lat: Double, lon: Double, accuracyM: Int, joined: String? = this.joined) = with(lat = lat, lon = lon, accuracyM = accuracyM, joined = joined)

    /** The person says its antenna looks towards [azimuth], degrees or [FileCell.ALL_ROUND]; −1 takes that back. */
    fun aimed(azimuth: Int) = with(azimuth = azimuth, turned = azimuth >= 0)

    /** With what the person has said of the azimuth of [was], this very cell, unless a file has it. */
    fun turnedAs(was: CollectedCell) = if (was.turned && azimuth < 0) aimed(was.azimuth) else this

    /** Its site is called [name] by the person; null for its number again. */
    fun called(name: String?) = with(site = name ?: nameOf(nodeKey), named = name)

    /** On a mast called [site], whatever it is called itself. */
    fun under(site: String) = if (site == this.site) this else with(site = site)

    /** With the PCI, channel and TAC of [met], the same cell. */
    fun heardAs(met: RadioCell) = with(area = met.tac ?: area, code = met.pci ?: code, channel = met.arfcn ?: channel)

    /** What the person has said of [was], this very cell from before the length of its gNB's number was learned, and its place. */
    fun after(was: CollectedCell) = turnedAs(was).with(site = was.named ?: site, lat = was.lat, lon = was.lon, accuracyM = was.accuracyM, named = was.named, split = was.split)

    /** This cell on the site of [other], of the same eNB or gNB; if [other] is this very cell, with its azimuth and name. */
    fun beside(other: CollectedCell): CollectedCell {
        val same = other.key == key
        return CollectedCell(
            tech, mcc, mnc, area, id, gnbBits, code, channel, if (same) other.azimuth else azimuth, if (same) other.name else name,
            other.site, other.operator, other.address, other.lat, other.lon, first, last, other.accuracyM, other.description, other.joined, other.named,
            if (same) other.turned else turned, other.split,
        )
    }

    /** This cell on a file's [site]; [joined] if only the person says so. */
    fun on(site: FileSite, joined: String? = null) =
        CollectedCell(
            tech, mcc, mnc, area, id, gnbBits, code, channel, azimuth, name, site.name, site.network.operator, site.address, site.lat, site.lon, first, last, site.accuracyM,
            site.description, joined, named, turned, split,
        )

    /** This cell on a site of its own, by [named] or its number, at the same place and on its mast alone. */
    fun alone() =
        CollectedCell(tech, mcc, mnc, area, id, gnbBits, code, channel, azimuth, name, named ?: nameOf(nodeKey), null, null, lat, lon, first, last, accuracyM, named = named, turned = turned, split = split)

    /**
     * This cell with its site's place by [found], if that tells something: a first place, good enough for the map, another
     * one, a surer one; or that the one there was is not to be trusted.
     */
    fun foundAt(found: WorkedOutPlace): CollectedCell? {
        val radius = ceil(found.radiusM).toInt()
        if (!placed) return if (found.usable) placedAt(found.lat, found.lon, radius) else null
        if (radius > 1.5 * SitePlacer.USABLE_M) return placedAt(Double.NaN, Double.NaN, 0)
        val moved = Geo.distance(lat, lon, found.lat, found.lon)
        return if (moved > maxOf(NOTICED_M, accuracyM / 4.0) || radius < accuracyM * 0.75 || radius > accuracyM * 1.5) placedAt(found.lat, found.lon, radius) else null
    }

    /** The same cell with the same of all a file has of it. */
    fun saysAs(other: CollectedCell): Boolean =
        key == other.key && area == other.area && code == other.code && channel == other.channel && gnbBits == other.gnbBits && azimuth == other.azimuth &&
            name == other.name && site == other.site && operator == other.operator && address == other.address && description == other.description &&
            accuracyM == other.accuracyM && joined == other.joined && named == other.named && turned == other.turned && split == other.split &&
            (placed == other.placed && (!placed || abs(lat - other.lat) < WRITTEN && abs(lon - other.lon) < WRITTEN))

    internal companion object {
        /** Positions are written to six digits after the point, 0.1 m. */
        private const val WRITTEN = 1e-6
        private const val NOTICED_M = 25.0
        fun degrees(value: Double): String = if (value.isNaN()) "" else String.format(Locale.ROOT, "%.6f", value)

        /** What a site no file has is called without a name: «eNB 1000», «eNB 2000 (7–12)», «gNB 3000», «gNB 3000 #2» for what was split off first. */
        fun nameOf(node: NodeKey): String = (if (node.tech == CellTech.NR) "gNB ${node.node}" else "eNB ${node.node}") +
            if (node.part >= NodeSplit.FIRST) " #${node.part - NodeSplit.FIRST + 2}" else if (node.part > 0) " (${NodeParts.cells(node.part)})" else ""

        /** [met], an LTE or NR cell whose site no file has and that stands nobody knows where yet; null if it is not whole. */
        fun ofItsOwnSite(met: RadioCell, gnbBits: Int, day: LocalDate): CollectedCell? {
            val tech = FileCellIndex.techOf(met.rat) ?: return null
            val id = met.cellId ?: return null
            val network = FileCellIndex.networkOf(met.mcc, met.mnc)
            if (network == null || tech != CellTech.LTE && tech != CellTech.NR) return null
            return CollectedCell(
                tech, met.mcc!!.trim(), met.mnc!!.trim(), met.tac ?: -1, id, if (tech == CellTech.NR) gnbBits else FileCell.DEFAULT_GNB_BITS, met.pci ?: -1, met.arfcn ?: -1,
                azimuth = -1, name = "", site = "", operator = null, address = null, lat = Double.NaN, lon = Double.NaN, first = day, last = day,
            ).alone()
        }
    }
}

/** The collected cells as a file: the app's own CSV (docs/cell-file.md) with the days each was seen. */
object CollectedCells {
    private val COLUMNS = listOf(
        "tech", "mcc", "mnc", "operator", "site", "address", "description", "lat", "lon", "accuracy", "area", "node", "cell", "gnb_bits", "code", "channel", "band", "azimuth", "name",
        "bandwidth", "ports", "azimuth_estimate", "status", "first_seen", "last_seen",
    )
    private const val JOINED = "joined"
    private const val NAMED = "named"
    private const val TURNED = "azimuth_by_hand"
    private const val SPLIT = "split"

    /**
     * [status]: «new», «changed» or «known» against the files; it is for who reads the file, [read] leaves it, as it does
     * what [details] has. [joins]: with [CollectedCell.joined], [CollectedCell.named], [CollectedCell.turned] and [CollectedCell.split], for the app's own copy.
     */
    fun write(out: Appendable, cells: Collection<CollectedCell>, joins: Boolean = false, details: (CellKey) -> CellDetails? = { null }, status: (CollectedCell) -> String) {
        out.append((if (joins) COLUMNS + JOINED + NAMED + TURNED + SPLIT else COLUMNS).joinToString(";")).append('\n')
        for (cell in cells) {
            val more = details(cell.key)
            val fields = listOf(
                cell.tech.title, cell.mcc, cell.mnc, cell.operator.orEmpty(), cell.site, cell.address.orEmpty(), cell.description.orEmpty(),
                CollectedCell.degrees(cell.lat), CollectedCell.degrees(cell.lon),
                if (cell.accuracyM > 0) cell.accuracyM.toString() else "",
                shown(cell.area), cell.node.toString(), cell.cell.toString(), if (cell.tech == CellTech.NR) cell.gnbBits.toString() else "", shown(cell.code),
                shown(cell.channel), CellFileParser.bandOf(cell.tech, cell.channel).orEmpty(), CellFileParser.azimuthText(cell.azimuth), cell.name,
                more?.widthKhz?.takeIf { it >= 0 }?.let(CellDetails::megahertz).orEmpty(), shown(more?.portCount ?: -1), shown(if (cell.azimuth >= 0) -1 else more?.azimuth ?: -1), status(cell), cell.first.toString(), cell.last.toString(),
            ) + if (joins) listOf(cell.joined.orEmpty(), cell.named.orEmpty(), if (cell.turned) "1" else "", if (cell.split > 0) cell.split.toString() else "") else emptyList()
            out.append(fields.joinToString(";", transform = ::quoted)).append('\n')
        }
    }

    /** What [write] has written; a row that is not whole is left out. */
    fun read(lines: Sequence<String>): List<CollectedCell> {
        val rows = lines.filter { it.isNotBlank() }.iterator()
        if (!rows.hasNext()) return emptyList()
        val at = CellFileParser.splitRow(rows.next(), ';').withIndex().associate { (index, name) -> name.trim() to index }
        return rows.asSequence().mapNotNull { row ->
            val fields = CellFileParser.splitRow(row, ';')
            fun text(column: String): String = at[column]?.let(fields::getOrNull).orEmpty()
            fun number(column: String): Int = text(column).toIntOrNull() ?: -1
            val tech = CellTech.parse(text("tech")) ?: return@mapNotNull null
            val bits = number("gnb_bits").let { if (it in 22..32) it else FileCell.DEFAULT_GNB_BITS }
            val node = text("node").toLongOrNull() ?: return@mapNotNull null
            val cell = text("cell").toLongOrNull() ?: return@mapNotNull null
            val lat = text("lat").toDoubleOrNull()
            val lon = text("lon").toDoubleOrNull()
            CollectedCell(
                tech, text("mcc"), text("mnc"), number("area"), (node shl if (tech == CellTech.NR) 36 - bits else 8) or cell, bits,
                number("code"), number("channel"), CellFileParser.azimuthOf(text("azimuth")), text("name"), text("site"), text("operator").ifEmpty { null }, text("address").ifEmpty { null },
                if (lon == null) Double.NaN else lat ?: Double.NaN, if (lat == null) Double.NaN else lon ?: Double.NaN,
                day(text("first_seen")) ?: return@mapNotNull null, day(text("last_seen")) ?: return@mapNotNull null,
                accuracyM = number("accuracy").coerceAtLeast(0), description = text("description").ifEmpty { null },
                joined = text(JOINED).ifEmpty { null }, named = text(NAMED).ifEmpty { null }, turned = text(TURNED) == "1", split = number(SPLIT).let { if (it >= NodeSplit.FIRST) it else 0 },
            )
        }.toList()
    }

    private fun day(text: String): LocalDate? = runCatching { LocalDate.parse(text) }.getOrNull()

    fun keyOf(cell: RadioCell): CellKey? = FileCellIndex.networkOf(cell.mcc, cell.mnc)?.let { network -> cell.cellId?.let { id -> FileCellIndex.techOf(cell.rat)?.let { CellKey(network, it, id) } } }

    /**
     * The [collected] cells after the phone was on [cell] for certain on [day], of which the files lack what [lacks] says.
     * [gnbBits] is for a cell of a site that no file has: how long its network's gNB ids are.
     */
    fun after(collected: Map<CellKey, CollectedCell>, cell: RadioCell, day: LocalDate, lacks: FileCellIndex.Lacking, gnbBits: Int): Map<CellKey, CollectedCell> = when (lacks) {
        // A file's site of its node is not where a cell of a split one stands.
        is FileCellIndex.Lacking.Cell -> (if (lacks.known) null else onItsOwn(collected, cell, day, lacks.cell.gnbBits)?.takeIf { it.split > 0 }).let { with(collected, it ?: lacks.cell, day) }
        FileCellIndex.Lacking.Site -> onItsOwn(collected, cell, day, gnbBits)?.let { with(collected, it, day) } ?: collected
        // The cell is as the file has it again. An azimuth goes only once the file has one, as the index says.
        FileCellIndex.Lacking.Nothing -> keyOf(cell)?.let(collected::get)?.takeIf { it.last <= day }?.let { was ->
            if (!was.turned) collected - was.key else with(collected, was.heardAs(cell), day)
        } ?: collected
        FileCellIndex.Lacking.Unclear -> collected
    }

    /** [cell] on a site that no file has, with what is known of that. */
    private fun onItsOwn(collected: Map<CellKey, CollectedCell>, cell: RadioCell, day: LocalDate, gnbBits: Int): CollectedCell? {
        val met = CollectedCell.ofItsOwnSite(cell, gnbBits, day) ?: return null
        // Its site may be known by now, by this cell or by another; or the cell's place alone, from before the length of its
        // gNB was learned.
        val was = collected[met.key]
        val here = met.inPart(was?.split ?: NodeSplit.partOf(met, collected.values)).called(null)
        val known = was?.takeIf { it.nodeKey == here.nodeKey } ?: collected.values.firstOrNull { it.nodeKey == here.nodeKey }
        return if (known != null) here.beside(known).let { if (was != null) it.turnedAs(was) else it } else if (was != null) here.after(was) else here
    }

    /** An older log does not undo what is known from a later day. */
    private fun with(collected: Map<CellKey, CollectedCell>, met: CollectedCell, day: LocalDate): Map<CellKey, CollectedCell> {
        val kept = collected[met.key] ?: return collected + (met.key to met)
        // Met again, it has no azimuth where the file has none: the person's stays.
        val lacking = met.turnedAs(kept)
        val first = minOf(kept.first, day)
        val last = maxOf(kept.last, day)
        return when {
            !kept.saysAs(lacking) && day >= kept.last -> collected + (kept.key to lacking.at(first, last))
            first != kept.first || last != kept.last -> collected + (kept.key to kept.at(first, last))
            else -> collected
        }
    }

    private fun shown(number: Int): String = if (number >= 0) number.toString() else ""

    internal fun quoted(text: String): String = if (text.none { it == ';' || it == '"' || it == '\n' || it == '\r' }) text else "\"" + text.replace("\"", "\"\"").replace('\n', ' ').replace('\r', ' ') + "\""

    /**
     * Whether a file's [channel] of a cell is the carrier the phone names [air]. LTE bands overlap, so one carrier has
     * several numbers; of NR a file may have another point than the SSB, up to a carrier's width away.
     */
    fun sameCarrier(tech: CellTech, channel: Int, air: Int): Boolean {
        if (channel == air) return true
        if (channel < 0 || air < 0) return false
        if (tech == CellTech.LTE) return lteDownlinkMhz(channel)?.let { mhz -> lteDownlinkMhz(air)?.let { abs(it - mhz) < 0.05 } } == true
        return abs(nrArfcnMhz(channel) - nrArfcnMhz(air)) <= if (nrArfcnMhz(air) > 7_125) 400 else 100
    }
}
