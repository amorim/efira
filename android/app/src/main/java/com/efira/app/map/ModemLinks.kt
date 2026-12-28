package com.efira.app.map

import com.efira.app.EfiraApp
import com.efira.app.core.SiteLink
import com.efira.app.modem.ModemState
import com.efira.app.modem.ResolvedCell
import com.efira.app.modem.ResolvedSim
import com.efira.app.modem.log.Cursor
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf

/** Map lines (MapEngine.setModemLinks) from the phone to the sites in the imported cell files that name its cells. */
object ModemLinks {
    const val SERVING = 0
    const val CARRIER = 1
    const val NEIGHBOUR = 2

    private class Target(val lat: Double, val lon: Double, val rgb: Int, val color: String)

    /**
     * SIMs of [state] whose lines are drawn: those in [slots] (the first read SIM if none of them is, as the modem page
     * picks), or all if [slots] is null. Other SIMs' lines would get mixed in.
     */
    fun shownSims(state: ModemState, slots: List<Int>?): List<ResolvedSim> =
        if (slots == null) state.sims else state.sims.filter { it.sim.slot in slots }.ifEmpty { state.sims.take(1) }

    /** With [SiteLink.BEAM] a serving site's line is there as far as the phone is outside its beam ([Sectors.aside]). */
    fun build(state: ModemState?, slots: List<Int>? = null, link: SiteLink = SiteLink.LINE): String {
        val from = state?.location ?: return MapEngine.EMPTY
        val aside = if (link == SiteLink.BEAM) Sectors.aside(state, slots) else emptyMap()
        // One line per mast, of its closest tie: serving cell, then carrier, then neighbour.
        val kinds = LinkedHashMap<String, Int>()
        val places = HashMap<String, Target>()
        // Guessed names draw no line (except the serving cell's): it could point at a site the phone doesn't hear.
        fun add(cell: ResolvedCell?, kind: Int) {
            val file = cell?.file ?: return
            if (kind != SERVING && file.ambiguous) return
            val mast = file.site.mast
            val key = "${file.fileId}:${mast.index}"
            val known = kinds[key]
            if (known == null || kind < known) kinds[key] = kind
            places[key] = Target(mast.lat, mast.lon, mast.network.look.rgb, mast.network.look.hex)
        }
        for (sim in shownSims(state, slots)) {
            add(sim.primary, SERVING)
            for (cell in sim.secondary) add(cell, CARRIER)
            for (cell in sim.neighbours) add(cell, NEIGHBOUR)
        }
        if (kinds.isEmpty()) return MapEngine.EMPTY
        val out = StringBuilder(kinds.size * 160 + 64)
        out.append("""{"type":"FeatureCollection","features":[""")
        var first = true
        // Neighbours first, the serving cell's line last, so it is on top where lines cross.
        for ((key, kind) in kinds.entries.sortedByDescending { it.value }) {
            val target = places.getValue(key)
            val seen = if (kind == SERVING) aside[key] ?: 1.0 else 1.0
            if (seen <= 0.0) continue
            if (!first) out.append(',')
            first = false
            out.append("""{"type":"Feature","geometry":{"type":"LineString","coordinates":[[""")
            out.append(from.lon).append(',').append(from.lat).append("],[").append(target.lon).append(',').append(target.lat)
            out.append("""]]},"properties":{"c":"""").append(if (seen < 1) Sectors.rgba(target.rgb, seen) else target.color)
            if (seen < 1) out.append("""","e":"""").append(Sectors.rgba(0xFFFFFF, seen))
            out.append("""","k":""").append(kind).append("}}")
        }
        if (first) return MapEngine.EMPTY
        out.append("]}")
        return out.toString()
    }

    /**
     * How long the phone's dot (with the camera tied to it, MapEngine.tie) takes to a new place, ms. A picked moment
     * ([Cursor.sought]) is shown almost at once: scrubbing brings a place every few frames, and a longer move would
     * trail behind it. Playback moves for the time to the next fix (one a second) at its speed.
     */
    private fun moveMs(cursor: Cursor?): Int = when {
        cursor == null -> MapEngine.MOVE_MS
        cursor.sought -> MapEngine.QUICK_MOVE_MS
        else -> (1000 / cursor.speed).coerceIn(MapEngine.QUICK_MOVE_MS, MapEngine.MOVE_MS)
    }

    /**
     * Draws the phone's dot and its lines on [engine] until cancelled, for the moment the modem page shows: live, or
     * held (a log, the lock). [link]: how the serving site's is drawn, null for only the dot. [slots]: SIMs whose tracks
     * the map draws (ModemMapHost.slots); only their lines are drawn; null: all. Readings (four a second with root) go
     * straight to the map, not through screen state, which would recompose the whole screen each time.
     */
    suspend fun follow(engine: MapEngine, services: EfiraApp.Services, link: SiteLink?, slots: Flow<List<Int>?> = flowOf(null)) {
        var shownLinks: String? = null
        var shownSectors: String? = null
        var shownLat = Double.NaN
        var shownLon = Double.NaN
        val player = services.modemPlayer
        // Each state, with its cursor if it is a held moment (log, lock) rather than live.
        val shown = combine(services.modem.state, player.cursor, player.frame) { live, cursor, frame ->
            if (cursor == null || frame == null) live to null else frame.state to frame.cursor
        }
        combine(shown, slots, services.cellFiles.azimuths, ::Triple).collect { (moment, picked, petals) ->
            val (state, held) = moment
            val links = if (link != null) build(state, picked, link) else MapEngine.EMPTY
            if (links != shownLinks) {
                shownLinks = links
                engine.setModemLinks(links, link)
            }
            val sectors = if (link != null) Sectors.lit(state, picked, link, petals) else Sectors.Lit.NONE
            if (sectors.json != shownSectors) {
                shownSectors = sectors.json
                engine.setModemSectors(sectors)
            }
            // Lines start at the phone, whose dot is drawn whether or not the camera follows it. Compared by value:
            // every reading brings a new object for the same place.
            val place = state.location
            if (place != null && (place.lat != shownLat || place.lon != shownLon)) {
                shownLat = place.lat
                shownLon = place.lon
                engine.setMyLocation(place.lat, place.lon, moveMs(held))
            } else if (place == null && held != null && !shownLat.isNaN()) {
                // A log moment before its first fix: no position yet, rather than the current one.
                shownLat = Double.NaN
                shownLon = Double.NaN
                engine.setMyLocation(null, null)
            }
        }
    }
}
