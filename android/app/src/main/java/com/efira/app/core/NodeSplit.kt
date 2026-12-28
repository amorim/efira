package com.efira.app.core

/**
 * Collected eNBs and gNBs whose cells stand at several places, miles apart at times, as those of small cells and of indoor
 * antenna systems do. The person says which cells stand elsewhere: they are a part of the node with a place, a name and a
 * mast of its own ([CollectedCell.split]).
 */
object NodeSplit {
    /** The first part by hand: the ones before are [NodeParts]'. */
    const val FIRST = 5

    /** The cells of the node [home], whatever part of it they are. */
    private fun ofNode(cells: Collection<CollectedCell>, home: NodeKey) = cells.filter { it.homeKey == home }

    private fun next(cells: Collection<CollectedCell>): Int = maxOf(FIRST - 1, cells.maxOfOrNull { it.split } ?: 0) + 1

    /**
     * The part that [met], a cell that was not collected yet, is of: 0 while its node is whole. Of a split one nobody knows
     * where it stands, so it is a part of its own; an equal PCI is often another sector's.
     */
    fun partOf(met: CollectedCell, collected: Collection<CollectedCell>): Int = ofNode(collected, met.homeKey).let { node -> if (node.any { it.split > 0 }) next(node) else 0 }

    /** What the split off cells [keys] are called until the person names them. */
    fun nameOf(collected: Map<CellKey, CollectedCell>, keys: Set<CellKey>): String =
        split(collected, keys, Double.NaN, Double.NaN).values.filter { it.key in keys }.map { it.site }.distinct().joinToString(" · ")

    /** [collected] with the cells [keys] of one mast on a mast of their own, at [lat], [lon]. */
    fun split(collected: Map<CellKey, CollectedCell>, keys: Set<CellKey>, lat: Double, lon: Double): Map<CellKey, CollectedCell> {
        val moved = keys.mapNotNull(collected::get).groupBy { it.nodeKey }.flatMap { (node, cells) ->
            // All there is of a node goes as it is, with its name.
            if (collected.values.none { it.nodeKey == node && it.key !in keys }) cells
            else next(ofNode(collected.values, cells[0].homeKey)).let { part -> cells.map { it.inPart(part).called(null) } }
        }
        val joined = moved.map { it.nodeKey }.distinct().takeIf { it.size > 1 }?.first()?.text
        val after = collected + moved.associate { it.key to it.placedAt(lat, lon, 0, joined) }
        // Those left may have been called one mast by a node that has gone.
        val left = keys.mapNotNullTo(HashSet()) { key -> collected[key]?.joined?.takeIf { it != MastJoin.ON_FILE } }
        return after + after.values.filter { it.key !in keys && it.joined != null && it.joined in left }.groupBy { it.joined }.flatMap { (was, cells) ->
            val nodes = cells.map { it.nodeKey }.distinct()
            val now = if (nodes.any { it.text == was }) was else nodes.takeIf { it.size > 1 }?.first()?.text
            cells.map { it.key to it.placedAt(it.lat, it.lon, it.accuracyM, now) }
        }
    }

    /** [collected] with the parts [nodes] at their nodes' other cells again. */
    fun whole(collected: Map<CellKey, CollectedCell>, nodes: Set<NodeKey>): Map<CellKey, CollectedCell> =
        collected + collected.values.filter { it.split > 0 && it.nodeKey in nodes }.associate { it.key to into(it, it.homeKey, collected.values) }

    /** [cell] as one of [node]'s, at its place; where that has none left, at its own. */
    private fun into(cell: CollectedCell, node: NodeKey, cells: Collection<CollectedCell>): CollectedCell =
        cells.firstOrNull { it.nodeKey == node }?.let(cell::beside) ?: cell.inPart(0).let { it.called(it.named) }

    /** [collected] with those of [nodes] that are parts of the same eNBs and gNBs as [others] made one with them. */
    fun together(collected: Map<CellKey, CollectedCell>, nodes: Set<NodeKey>, others: Set<NodeKey>): Map<CellKey, CollectedCell> {
        val homes = collected.values.filter { it.nodeKey in others }.associateBy({ it.homeKey }, { it.nodeKey })
        val met = collected.values.filter { it.nodeKey in nodes && it.homeKey in homes }
        val after = collected + met.associate { it.key to into(it, homes.getValue(it.homeKey), collected.values) }
        // Where the node's own cells have come to a part, that is the node now.
        val gone = met.map { it.homeKey }.filterTo(HashSet()) { home -> after.values.none { it.nodeKey == home } }
        return after + after.values.filter { it.homeKey in gone && it.nodeKey == homes[it.homeKey] }.associate { it.key to it.inPart(0).let { cell -> if (cell.site == nameOf(it)) cell.called(null) else cell } }
    }

    private fun nameOf(cell: CollectedCell) = CollectedCell.nameOf(cell.nodeKey)
}
