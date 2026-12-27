package com.efira.app.modem

import com.efira.app.core.CellKey
import com.efira.app.core.CellTech
import java.io.File
import java.io.IOException
import java.util.Locale

/**
 * Spots where the phone was on cells whose azimuth no file has, for [AntennaDirection]: kept in [dir], a small file for the
 * cells of each eNB or about each gNB. For one thread at a time.
 */
internal class SpotKeeper(private val dir: File) {
    /** The last files, for the phone goes back and forth between a few. */
    private val recent = object : LinkedHashMap<String, Map<Long, List<LatLon>>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<String, Map<Long, List<LatLon>>>) = size > 12
    }

    /** Whether [sights] have a spot of the cell that was not there. */
    fun add(key: CellKey, sights: List<Sight>): Boolean {
        val name = nameOf(key)
        val all = read(name)
        val before = all[key.id].orEmpty()
        val after = sights.fold(before) { spots, sight -> add(spots, LatLon(sight.lat, sight.lon)) }
        if (after === before) return false
        write(name, all + (key.id to after))
        return true
    }

    fun of(key: CellKey): List<LatLon> = read(nameOf(key))[key.id].orEmpty()

    fun forget(keys: Collection<CellKey>) {
        for ((name, gone) in keys.groupBy(::nameOf)) {
            val all = read(name)
            val left = all - gone.map { it.id }.toSet()
            if (left.size != all.size) write(name, left)
        }
    }

    fun clear() {
        recent.clear()
        dir.listFiles()?.forEach { it.delete() }
    }

    private fun read(name: String): Map<Long, List<LatLon>> = recent.getOrPut(name) {
        val out = LinkedHashMap<Long, MutableList<LatLon>>()
        runCatching {
            File(dir, name).takeIf { it.isFile }?.forEachLine { line ->
                val parts = line.split(';')
                if (parts.size == 3) out.getOrPut(parts[0].toLong()) { ArrayList() } += LatLon(parts[1].toDouble(), parts[2].toDouble())
            }
        }
        out
    }

    private fun write(name: String, cells: Map<Long, List<LatLon>>) {
        recent[name] = cells
        runCatching {
            if (cells.isEmpty()) {
                File(dir, name).delete()
                return
            }
            dir.mkdirs()
            val next = File(dir, NEXT)
            next.bufferedWriter().use { out -> for ((id, spots) in cells) for (spot in spots) out.append("%d;%.6f;%.6f\n".format(Locale.ROOT, id, spot.lat, spot.lon)) }
            if (!next.renameTo(File(dir, name))) throw IOException("not renamed")
        }
    }

    companion object {
        private const val NEXT = "next"

        /** Spots nearer to each other than this are one, so that a halt weighs no more than a pass. */
        private const val SPOT_M = 50.0

        /** Spots a cell keeps. */
        internal const val MOST = 40

        /** [spots] with one more: the same list if it is near one of them; past [MOST] without the most crowded. */
        internal fun add(spots: List<LatLon>, more: LatLon): List<LatLon> {
            if (spots.any { away(it, more) <= SPOT_M }) return spots
            val all = spots + more
            if (all.size <= MOST) return all
            val crowded = all.indices.minBy { index -> all.indices.minOf { if (it == index) Double.MAX_VALUE else away(all[index], all[it]) } }
            return if (crowded == all.lastIndex) spots else all.filterIndexed { index, _ -> index != crowded }
        }

        private fun away(a: LatLon, b: LatLon): Double = Geo.distance(a.lat, a.lon, b.lat, b.lon)

        /** An eNB's cells are in the last 8 bits; a gNB's in 4 to 14, so by 12 a network's gNB is in one file or a few. */
        private fun nameOf(key: CellKey): String = "${key.network}-${key.tech.name.lowercase()}-${key.id ushr if (key.tech == CellTech.NR) 12 else 8}"
    }
}
