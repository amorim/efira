package com.efira.app.map

import com.efira.app.core.CellDetails
import com.efira.app.core.CellTable
import com.efira.app.core.CellTech
import com.efira.app.core.FileCell
import com.efira.app.core.FileSite
import com.efira.app.core.SiteLink
import com.efira.app.modem.Azimuth
import com.efira.app.modem.FileCellIndex
import com.efira.app.modem.Geo
import com.efira.app.modem.LatLon
import com.efira.app.modem.ModemState
import com.efira.app.modem.ResolvedCell
import com.efira.app.modem.nrArfcnMhz
import com.efira.app.modem.qc.gsmBandForArfcn
import com.efira.app.modem.qc.lteDownlinkMhz
import com.efira.app.modem.qc.wcdmaDownlinkMhz
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Where the antennas of a cell file's masts look: petals on the map, and those the phone is on now ([lit]). Lower bands
 * reach farther, so their petals are longer and wider.
 */
internal object Sectors {
    /** A petal's radius on the map, metres, and half of its opening, degrees. */
    enum class Reach(val metres: Double, val half: Double) {
        MHZ_700(145.0, 34.0), MHZ_900(127.0, 31.0), MHZ_1800(110.0, 28.0), MHZ_2100(97.0, 26.0), MHZ_2600(80.0, 23.0), MHZ_3500(55.0, 16.0), MMWAVE(40.0, 10.0);

        companion object {
            /** Of a cell whose frequency is not known. */
            private val DEFAULT = MHZ_2100

            fun of(tech: CellTech, channel: Int): Reach {
                val mhz = when {
                    channel < 0 -> null
                    tech == CellTech.GSM -> (gsmBandForArfcn(channel) ?: 1800).toDouble()
                    tech == CellTech.UMTS -> wcdmaDownlinkMhz(channel)
                    tech == CellTech.LTE -> lteDownlinkMhz(channel)
                    else -> nrArfcnMhz(channel)
                } ?: return DEFAULT
                return when {
                    mhz < 800 -> MHZ_700
                    mhz < 1000 -> MHZ_900
                    mhz < 2000 -> MHZ_1800
                    mhz < 2300 -> MHZ_2100
                    mhz < 3000 -> MHZ_2600
                    mhz < 7200 -> MHZ_3500
                    else -> MMWAVE
                }
            }
        }
    }

    /**
     * A direction of a mast, and the reaches of its cells there, the longest first. The azimuth is NaN for the antennas
     * that look everywhere: a circle, not a petal.
     */
    class Sector(val azimuth: Double, val reaches: List<Reach>) {
        /** Whether [other] is of the same direction as good as. */
        fun near(other: Sector): Boolean = if (azimuth.isNaN()) other.azimuth.isNaN() else apart(azimuth, other.azimuth) < JOINED
    }

    /**
     * The sectors of a mast whose cells look towards [azimuths] (degrees or [FileCell.ALL_ROUND]; −1 for one that is not known). Azimuths of one
     * antenna's bands differ, where they are worked out cell by cell by tens of degrees: those less than [JOINED] apart
     * are one direction, their mean.
     */
    fun of(azimuths: IntArray, reaches: List<Reach>): List<Sector> {
        class Group(var azimuth: Double, var cells: Int, val reaches: MutableSet<Reach>)
        val round = azimuths.indices.filter { azimuths[it] == FileCell.ALL_ROUND }.map { reaches[it] }.distinct()
        val groups = azimuths.indices.filter { azimuths[it] >= 0 && azimuths[it] != FileCell.ALL_ROUND }.groupBy { azimuths[it] % 360 }.toSortedMap()
            .mapTo(ArrayList()) { (azimuth, cells) -> Group(azimuth.toDouble(), cells.size, cells.mapTo(HashSet()) { reaches[it] }) }
        // The closest two neighbours become one until none are close.
        while (groups.size > 1) {
            val at = groups.indices.minBy { turn(groups[it].azimuth, groups[(it + 1) % groups.size].azimuth) }
            if (turn(groups[at].azimuth, groups[(at + 1) % groups.size].azimuth) >= JOINED) break
            val first = groups[at]
            val second = groups[(at + 1) % groups.size]
            val cells = first.cells + second.cells
            first.azimuth = (first.azimuth + turn(first.azimuth, second.azimuth) * second.cells / cells) % 360
            first.cells = cells
            first.reaches += second.reaches
            groups.remove(second)
            groups.sortBy { it.azimuth }
        }
        return listOfNotNull(if (round.isEmpty()) null else Sector(Double.NaN, round.sorted())) + groups.map { Sector(it.azimuth, it.reaches.sorted()) }
    }

    /**
     * Petals of the directions the files' sites have from the phone, of those in use with [techs] and not of a [hidden]
     * network, for the map (MapEngine.setFileEstimates): worked out ([CellDetails.azimuth]), or set by the person for a
     * collected cell. `c` the network's colour, `s` on those that a longer one of their direction covers, `h` on those set
     * by hand. A direction the files have on that mast is left to them, a worked out one also to those set.
     */
    fun estimated(files: FileCellIndex, details: Collection<CellDetails>, techs: Int, hidden: Set<String>): String {
        class Mast(val site: FileSite) {
            val azimuths = ArrayList<Int>()
            val reaches = ArrayList<Reach>()
            val sectors: List<Sector> get() = of(azimuths.toIntArray(), reaches)
        }
        val masts = LinkedHashMap<FileSite, Mast>()
        val set = LinkedHashMap<FileSite, Mast>()
        // Those on sites of their own are in that file's table.
        for (on in files.collected) {
            if (on.fileId == FileCellIndex.OWN || !on.cell.turned || (on.was?.azimuth ?: -1) >= 0 || on.cell.tech.bit and techs == 0) continue
            val mast = on.site.mast
            if (mast.network.key in hidden) continue
            val there = set.getOrPut(mast) { Mast(mast) }
            there.azimuths += on.cell.azimuth
            there.reaches += Reach.of(on.cell.tech, on.cell.channel)
        }
        for (each in details) {
            if (each.azimuth < 0 || each.key.tech.bit and techs == 0) continue
            val cell = files.shownCell(each.key)?.takeIf { it.azimuth < 0 } ?: continue
            val mast = files.shownSite(each.key)?.mast ?: continue
            if (mast.network.key in hidden) continue
            val on = masts.getOrPut(mast) { Mast(mast) }
            on.azimuths += each.azimuth
            on.reaches += Reach.of(cell.tech, cell.channel)
        }
        val out = StringBuilder()
        fun draw(mast: FileSite, sectors: List<Sector>, known: List<Sector>, byHand: Boolean) {
            for (sector in sectors) {
                if (known.any(sector::near)) continue
                sector.reaches.forEachIndexed { index, reach ->
                    out.append(if (out.isEmpty()) """{"type":"FeatureCollection","features":[""" else ",")
                    out.append("""{"type":"Feature","geometry":{"type":"Polygon","coordinates":[""")
                    ring(out, mast, sector.azimuth, reach)
                    out.append("""]},"properties":{"c":"""").append(mast.network.look.hex).append('"')
                    out.append(if (index > 0) ""","s":1""" else "").append(if (byHand) ""","h":1}}""" else "}}")
                }
            }
        }
        for ((mast, on) in set) draw(mast, on.sectors, ofMast(mast.table, mast.index, techs), byHand = true)
        for ((mast, on) in masts) draw(mast, on.sectors, ofMast(mast.table, mast.index, techs) + set[mast]?.sectors.orEmpty(), byHand = false)
        return if (out.isEmpty()) MapEngine.EMPTY else out.append("]}").toString()
    }

    /** A petal's or a circle's outline on the map, closed. */
    private fun ring(out: StringBuilder, mast: FileSite, azimuth: Double, reach: Reach) {
        out.append('[')
        val first = out.length
        var end = first
        outline(azimuth, reach, 1.0) { east, south ->
            if (out.length > first) out.append(',')
            place(out, mast, east, south)
            if (end == first) end = out.length
        }
        out.append(',').append(out.substring(first, end)).append(']')
    }

    /** The point [east] and [south] of a mast, metres. */
    private fun place(out: StringBuilder, mast: FileSite, east: Double, south: Double) {
        out.append('[').append(mast.lon + east / (METRES_PER_DEGREE * cos(Math.toRadians(mast.lat)))).append(',')
        out.append(mast.lat - south / METRES_PER_DEGREE).append(']')
    }

    /** Degrees from [from] clockwise to [to]. */
    private fun turn(from: Double, to: Double): Double = (to - from + 360) % 360

    private fun apart(a: Double, b: Double): Double = abs((a - b + 540) % 360 - 180)

    /** The sectors of a mast's cells of [techs]; see [of]. */
    fun ofMast(table: CellTable, mast: Int, techs: Int): List<Sector> {
        val azimuths = ArrayList<Int>()
        val reaches = ArrayList<Reach>()
        var site = mast
        while (site >= 0) {
            for (row in table.firstCell(site) until table.firstCell(site + 1)) {
                if (table.tech(row).bit and techs == 0 || table.azimuth(row) < 0) continue
                azimuths += table.azimuth(row)
                reaches += Reach.of(table.tech(row), table.channel(row))
            }
            site = table.nextOnMast(site)
        }
        return of(azimuths.toIntArray(), reaches)
    }

    /**
     * The outline of a petal towards [azimuth] from its point, or of the circle for NaN: [visit] gets each corner's offset
     * east and south of the mast, in units of which a metre has [metre]; clockwise, a petal's point first.
     */
    inline fun outline(azimuth: Double, reach: Reach, metre: Double, visit: (east: Double, south: Double) -> Unit) {
        val round = azimuth.isNaN()
        val half = if (round) 180.0 else reach.half
        val length = reach.metres * metre * if (round) ROUND else 1.0
        val from = if (round) 0.0 else azimuth - half
        val steps = maxOf(2, (half * 2 / STEP).toInt())
        // A circle has no point, and its last corner is the first.
        for (corner in (if (round) 0 else -1)..(if (round) steps - 1 else steps)) {
            val angle = Math.toRadians(from + half * 2 * corner / steps)
            if (corner < 0) visit(0.0, 0.0) else visit(sin(angle) * length, -cos(angle) * length)
        }
    }

    /** The lit sectors for the map, and [key], the same while they only reach nearer or farther. */
    class Lit(val json: String, val key: String) {
        companion object {
            val NONE = Lit(MapEngine.EMPTY, "")
        }
    }

    /** A direction of a mast the phone is on; [id] the mast's, as the lines have it. [reach] is its farthest reaching cell's. */
    private class Beam(val id: String, val cell: ResolvedCell, val looks: Azimuth, val azimuth: Double, val kind: Int, var reach: Reach) {
        val mast: FileSite get() = cell.file!!.site.mast

        /** Whether it can reach out to the phone; a circle has no way to. */
        val reaches: Boolean get() = kind == ModemLinks.SERVING && !azimuth.isNaN()

        /** Degrees [phone] is outside of it, below 0 within. */
        fun off(phone: LatLon): Double = apart(Geo.bearing(LatLon(mast.lat, mast.lon), phone), azimuth) - reach.half
    }

    private fun beams(state: ModemState, slots: List<Int>?): Collection<Beam> {
        val beams = LinkedHashMap<String, Beam>()
        fun add(cell: ResolvedCell?, kind: Int) {
            val file = cell?.file ?: return
            // A guessed site, other than the serving cell's, may be one the phone does not hear, as in ModemLinks.
            val looks = cell.azimuth
            if (looks == null || file.ambiguous && kind != ModemLinks.SERVING) return
            val mast = file.site.mast
            val own = if (looks.degrees == FileCell.ALL_ROUND) Double.NaN else looks.degrees.toDouble()
            // An estimate, or one set by hand on a file's site, is not among the table's directions.
            val direction = if (own.isNaN()) own else ofMast(mast.table, mast.index, ALL_TECHS).filterNot { it.azimuth.isNaN() }.minByOrNull { apart(it.azimuth, own) }?.azimuth
                ?.takeIf { !looks.estimated && file.cell.isOf(mast) || apart(it, own) < JOINED } ?: own
            val reach = Reach.of(file.cell.tech, file.cell.channel)
            val id = "${file.fileId}:${mast.index}"
            val beam = beams.getOrPut("$id:$direction") { Beam(id, cell, looks, direction, kind, reach) }
            if (reach < beam.reach) beam.reach = reach
        }
        val sims = ModemLinks.shownSims(state, slots)
        for (sim in sims) add(sim.primary, ModemLinks.SERVING)
        for (sim in sims) for (cell in sim.secondary) add(cell, ModemLinks.CARRIER)
        return beams.values
    }

    /**
     * The masts with a beam to the phone ([lit]) and how much of a line each needs beside it: none (0) within the beam, a
     * whole one (1) some degrees outside, in between by the angle, so that it does not blink at the beam's side.
     */
    fun aside(state: ModemState, slots: List<Int>?): Map<String, Double> {
        val phone = state.location ?: return emptyMap()
        val out = HashMap<String, Double>()
        for (beam in beams(state, slots)) {
            if (!beam.reaches) continue
            val seen = ((beam.off(phone) + ASIDE_FROM) / (ASIDE_FROM + ASIDE_TO)).coerceIn(0.0, 1.0)
            out[beam.id] = minOf(out[beam.id] ?: 1.0, seen)
        }
        return out
    }

    /**
     * The sectors the phone is on, for the map (MapEngine.setModemSectors): the serving cells' and those of the carriers
     * they aggregate, a wedge over the petals of each direction, and the cell's azimuth at its end. `c` the network's
     * colour, `f` the same as see-through as the wedge is, `w` how wide its edge is, `t` the azimuth, `an` which side of the
     * text is at the wedge, `k` as in [ModemLinks]. An estimated direction is paler and has «~» before its azimuth.
     * With [SiteLink.BEAM] the serving ones reach out to the phone ([reachOut]), also without [petals], which has only them.
     */
    fun lit(state: ModemState?, slots: List<Int>?, link: SiteLink = SiteLink.LINE, petals: Boolean = true): Lit {
        state ?: return Lit.NONE
        val phone = if (link == SiteLink.BEAM) state.location else null
        // The serving cell's last, over the carriers'.
        val beams = beams(state, slots).filter { petals || phone != null && it.reaches }.sortedByDescending { it.kind }
        if (beams.isEmpty()) return Lit.NONE
        val out = StringBuilder(beams.size * 900 + 64)
        val key = StringBuilder()
        out.append("""{"type":"FeatureCollection","features":[""")
        for (beam in beams) {
            val mast = beam.mast
            val serving = beam.kind == ModemLinks.SERVING
            val strength = (if (serving) SERVING_INK else CARRIER_INK) * if (beam.looks.estimated) PALER else 1.0
            val reaching = phone != null && beam.reaches
            key.append(beam.id).append(':').append(beam.azimuth).append(beam.looks.text).append(beam.reach).append(beam.kind).append(mast.network.look.hex).append(reaching).append(petals).append(';')
            if (phone != null && reaching) reachOut(out, beam, phone, strength)
            out.append("""{"type":"Feature","geometry":{"type":"Polygon","coordinates":[""")
            ring(out, mast, beam.azimuth, beam.reach)
            out.append("""]},"properties":{"c":"""").append(mast.network.look.hex)
            out.append("""","f":"""").append(rgba(mast.network.look.rgb, strength)).append("""","w":""").append(if (serving) SERVING_EDGE else 1.1)
            out.append("}},")
            if (beam.azimuth.isNaN() || !petals) continue
            out.append("""{"type":"Feature","geometry":{"type":"Point","coordinates":""")
            val end = Math.toRadians(beam.azimuth)
            place(out, mast, sin(end) * beam.reach.metres * LABEL_AT, -cos(end) * beam.reach.metres * LABEL_AT)
            out.append("""},"properties":{"t":"""").append(beam.looks.text).append("""","an":"""").append(anchor(beam.azimuth))
            out.append("""","k":""").append(beam.kind).append("}},")
        }
        out.setLength(out.length - 1)
        return Lit(out.append("]}").toString(), key.toString())
    }

    /**
     * What a lit petal has beyond it, past the [phone], see-through to nothing at its end: rings, each paler by the same
     * step, and pieces of both sides. Fainter than the petal, as it may cover kilometres. Where the phone is outside, it
     * shrinks to nothing with the angle.
     */
    private fun reachOut(out: StringBuilder, beam: Beam, phone: LatLon, strength: Double) {
        val mast = beam.mast
        val look = mast.network.look
        val half = beam.reach.half
        val from = beam.reach.metres
        val outside = beam.off(phone).coerceIn(0.0, 90.0)
        val more = Geo.distance(mast.lat, mast.lon, phone.lat, phone.lon) / PHONE_AT * cos(Math.toRadians(outside)) - from
        if (more <= 0) return
        val steps = maxOf(2, (half * 2 / STEP).toInt())
        fun corner(ring: Int, step: Int) {
            val angle = Math.toRadians(beam.azimuth - half + half * 2 * step / steps)
            // Paler by the square of the way: rings of one step are at its roots.
            val metres = from + more * sqrt(ring.toDouble() / RINGS)
            place(out, mast, sin(angle) * metres, -cos(angle) * metres)
        }
        for (ring in 0 until RINGS) {
            out.append("""{"type":"Feature","geometry":{"type":"Polygon","coordinates":[[""")
            for (step in 0..steps) {
                corner(ring + 1, step)
                out.append(',')
            }
            for (step in steps downTo 0) {
                corner(ring, step)
                out.append(',')
            }
            corner(ring + 1, 0)
            out.append("""]]},"properties":{"f":"""").append(rgba(look.rgb, strength * BEYOND * (1 - (ring + 0.5) / RINGS))).append(""""}},""")
        }
        for (side in intArrayOf(0, steps)) for (ring in 0 until RINGS) {
            out.append("""{"type":"Feature","geometry":{"type":"LineString","coordinates":[""")
            corner(ring, side)
            out.append(',')
            corner(ring + 1, side)
            out.append("""]},"properties":{"c":"""").append(rgba(look.rgb, 1 - (ring + 0.5) / RINGS)).append("""","w":""").append(SERVING_EDGE).append("}},")
        }
    }

    /** A colour of the map's, [alpha] of it. */
    fun rgba(rgb: Int, alpha: Double): String = "rgba(${rgb shr 16 and 255},${rgb shr 8 and 255},${rgb and 255},${(alpha * 1000).roundToInt() / 1000.0})"

    /** The side of a text that is to be nearest a wedge towards [azimuth], at its end. */
    private fun anchor(azimuth: Double): String = when (((azimuth + 22.5) % 360 / 45).toInt()) {
        0 -> "bottom"
        1 -> "bottom-left"
        2 -> "left"
        3 -> "top-left"
        4 -> "top"
        5 -> "top-right"
        6 -> "right"
        else -> "bottom-right"
    }

    private val ALL_TECHS = CellTech.entries.fold(0) { mask, tech -> mask or tech.bit }
    private const val JOINED = 45.0
    private const val PALER = 0.6
    private const val SERVING_INK = 0.6
    private const val CARRIER_INK = 0.36
    private const val SERVING_EDGE = 1.8

    /** Where along a beam the phone is, of its length from the mast. */
    private const val PHONE_AT = 0.8
    private const val RINGS = 20

    /** How strong it is where it leaves the petal, of the petal's strength. */
    private const val BEYOND = 0.6

    /** Degrees within a beam's side where its line starts to show, and outside where it is whole. */
    private const val ASIDE_FROM = 3.0
    private const val ASIDE_TO = 5.0
    const val STEP = 7.0

    /** A circle's radius beside a petal's length: antennas that look everywhere are small cells' and indoor ones. */
    const val ROUND = 0.5
    private const val LABEL_AT = 1.05
    private const val METRES_PER_DEGREE = 111_195.0
}
