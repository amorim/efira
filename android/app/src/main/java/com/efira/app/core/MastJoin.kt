package com.efira.app.core

import com.efira.app.modem.FileCellIndex
import com.efira.app.modem.Geo
import com.efira.app.modem.WorkedOutPlace
import kotlin.math.ceil

/**
 * Collected eNBs and gNBs that the person says stand on one mast ([CollectedCell.joined]): their places are worked out one
 * by one, so those of one mast come out up to a few hundred metres apart.
 */
object MastJoin {
    /** [CollectedCell.joined] of cells put on a file's site: they have its name, address and place. */
    const val ON_FILE = "file"

    /** How far apart two masts' places may be for one to be offered to the other, metres, besides what either may be off. */
    private const val REACH_M = 300.0

    /** A mast near another, as [site] stands for it; [nodes] are its collected eNBs and gNBs, none for a file's. */
    class Near(val site: FileSite, val nodes: Set<NodeKey>, val distanceM: Double) {
        /** The sites on it. */
        val mast: List<FileSite> = site.onMast
    }

    /** The masts of its network that [mast], with the collected [nodes], may be the same as, the nearest first. */
    fun near(files: FileCellIndex, mast: FileSite, nodes: Set<NodeKey>): List<Near> {
        val own = files.own?.takeIf { it.enabled }?.data?.table
        val nodesOf = files.collected.filter { it.fileId == FileCellIndex.OWN }.groupBy { it.site.mast.index }.mapValues { (_, cells) -> cells.mapTo(LinkedHashSet()) { it.cell.nodeKey } }
        val out = ArrayList<Near>()
        fun look(table: CellTable, ownNodes: (FileSite) -> Set<NodeKey>?) {
            val row = CellTable.squareOf(mast.lat)
            val column = CellTable.squareOf(mast.lon)
            for (atRow in row - 1..row + 1) for (atColumn in column - 1..column + 1) table.byPlace.forEach(CellTable.placeKey(atRow, atColumn)) { at ->
                val site = FileSite(table, at)
                if (table.mast(at) != at || site == mast) return@forEach
                val away = Geo.distance(mast.lat, mast.lon, site.lat, site.lon)
                if (away <= REACH_M + mast.accuracyM + site.accuracyM) ownNodes(site)?.let { out += Near(site, it, away) }
            }
        }
        if (own != null) look(own) { site -> nodesOf[site.index]?.takeIf { site.network.key == mast.network.key && it.none(nodes::contains) } }
        val numbers = nodes.mapTo(HashSet()) { it.network }
        for (entry in files.entries) if (entry.enabled) entry.data?.table?.let { table ->
            // Only a site that stands there for certain: otherwise its place is no better than the collected one's. By the
            // network's codes: a file may call the operator by another name.
            look(table) { site -> if (site.accuracyM == 0 && (site.mcc !in 0..999 || numbers == setOf(site.mcc * 1000 + site.mnc))) emptySet() else null }
        }
        return out.sortedBy { it.distanceM }
    }

    /** The eNBs and gNBs on [node]'s mast, itself among them. */
    fun with(cells: Collection<CollectedCell>, node: NodeKey): Set<NodeKey> {
        val joined = cells.firstOrNull { it.nodeKey == node }?.joined?.takeIf { it != ON_FILE } ?: return setOf(node)
        return cells.filter { it.joined == joined }.mapTo(LinkedHashSet()) { it.nodeKey }
    }

    /**
     * [collected] with [nodes] on the mast of [others]: at the place of those that stand exactly, of [others] first; if none
     * does, at [found], worked out for all of them, or at the surest there is. They are all called what the person calls
     * [others], or else [nodes]. Parts of one eNB or gNB that meet there are one part again ([NodeSplit]).
     */
    fun join(collected: Map<CellKey, CollectedCell>, nodes: Set<NodeKey>, others: Set<NodeKey>, found: WorkedOutPlace?): Map<CellKey, CollectedCell> {
        val collected = NodeSplit.together(collected, nodes, others)
        val cells = collected.values.filter { it.nodeKey in nodes || it.nodeKey in others }
        val surest = cells.filter { it.placed }.minWithOrNull(compareBy({ it.accuracyM }, { it.nodeKey !in others })) ?: return collected
        val joined = if (cells.all { it.nodeKey == surest.nodeKey }) null else surest.nodeKey.text
        val place = found?.takeIf { it.usable && !surest.exact }
        val name = cells.sortedBy { it.nodeKey !in others }.firstNotNullOfOrNull { it.named }
        return collected + cells.associate { cell ->
            val there = if (place != null) cell.placedAt(place.lat, place.lon, ceil(place.radiusM).toInt(), joined) else cell.placedAt(surest.lat, surest.lon, surest.accuracyM, joined)
            cell.key to if (name != null) there.under(name) else there
        }
    }

    /** [collected] with the mast of [nodes] called [name] by the person, or by their numbers again if it is blank. */
    fun named(collected: Map<CellKey, CollectedCell>, nodes: Set<NodeKey>, name: String): Map<CellKey, CollectedCell> =
        collected + collected.values.filter { it.nodeKey in nodes }.associate { it.key to it.called(name.trim().ifEmpty { null }) }

    /** [collected] with [nodes] on a file's [site]. */
    fun onFile(collected: Map<CellKey, CollectedCell>, nodes: Set<NodeKey>, site: FileSite): Map<CellKey, CollectedCell> =
        collected + collected.values.filter { it.nodeKey in nodes }.associate { it.key to it.on(site, ON_FILE) }

    /**
     * [collected] with each of [nodes] that were joined on its own again, where [found] has it. The one whose exact place the
     * others had taken stays there; of one that nothing is known of the place is not known either. A name that was given to
     * all of them stays with that one, or with the first.
     */
    fun apart(collected: Map<CellKey, CollectedCell>, nodes: Set<NodeKey>, found: (NodeKey) -> WorkedOutPlace?): Map<CellKey, CollectedCell> {
        val parted = collected.values.filter { it.nodeKey in nodes && it.joined != null }
        val keepsName = HashMap<String, NodeKey>()
        for (cell in parted.sortedWith(compareBy({ it.joined != it.nodeKey.text }, { it.nodeKey.text }))) cell.named?.let { keepsName.putIfAbsent(it, cell.nodeKey) }
        return collected + parted.associate { cell ->
            val place = found(cell.nodeKey)
            val first = cell.joined == cell.nodeKey.text
            val alone = (if (cell.joined == ON_FILE) cell.alone() else cell).let { it.called(it.named?.takeIf { name -> keepsName[name] == cell.nodeKey }) }
            cell.key to when {
                first && (cell.exact || place == null) -> alone.placedAt(cell.lat, cell.lon, cell.accuracyM, joined = null)
                place?.usable == true -> alone.placedAt(place.lat, place.lon, ceil(place.radiusM).toInt(), joined = null)
                else -> alone.placedAt(Double.NaN, Double.NaN, 0, joined = null)
            }
        }
    }
}
