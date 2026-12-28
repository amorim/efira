package com.efira.app.core

import com.efira.app.modem.AntennaDirection
import java.time.LocalDate

/**
 * A figure the modem repeats with every reading: the one told the most, by [lead] readings more than all others. For
 * moments past a handover, and on some modems now and then later, the figure is another cell's.
 */
class Prevailing(val value: Int, val lead: Int) {
    /** Told often enough to be shown. */
    val sure: Boolean get() = lead >= SURE

    fun with(told: Int): Prevailing = with(Prevailing(told, 1))

    /** This one, then [other]: they add up, or the one with the longer lead is left with the rest of it. */
    fun with(other: Prevailing): Prevailing = when {
        value == other.value -> if (lead == MOST) this else Prevailing(value, minOf(lead + other.lead, MOST))
        lead > other.lead -> Prevailing(value, lead - other.lead)
        lead < other.lead -> Prevailing(other.value, other.lead - lead)
        else -> Prevailing(other.value, 0)
    }

    override fun equals(other: Any?): Boolean = other is Prevailing && other.value == value && other.lead == lead
    override fun hashCode(): Int = value * 31 + lead

    companion object {
        private const val SURE = 3

        /** So that a change on the air is taken after some two minutes, however long the figure before was told. */
        private const val MOST = 120
    }
}

/**
 * What the phone has learned of a cell it was on, whether or not a file has the cell: its downlink width, its antenna
 * [ports] (LTE: those of the cell-specific signals; NR: CSI-RS ports as the network set them for the phone, not a count of
 * antennas) and the direction its antenna looks, worked out from where the phone was on it
 * ([AntennaDirection]).
 */
class CellDetails(
    val key: CellKey,
    /** kHz. */
    val width: Prevailing? = null,
    val ports: Prevailing? = null,
    /** Degrees, an estimate; −1 for none. */
    val azimuth: Int = -1,
    /** The day [width] and [ports] were told last. */
    val last: LocalDate,
) {
    /** −1 while not known, like a file's. */
    val widthKhz: Int get() = width?.takeIf { it.sure }?.value ?: -1
    val portCount: Int get() = ports?.takeIf { it.sure }?.value ?: -1

    /** Something of it is known by now. */
    val any: Boolean get() = widthKhz >= 0 || portCount >= 0 || azimuth >= 0

    /** With what a stay on [day] told; an older log only fills in what is missing. */
    fun told(width: Prevailing?, ports: Prevailing?, day: LocalDate): CellDetails {
        fun after(was: Prevailing?, now: Prevailing?): Prevailing? = when {
            now == null -> was
            was == null -> now
            day < last && was.sure -> was
            else -> was.with(now)
        }
        val wide = after(this.width, width)
        val many = after(this.ports, ports)
        return if (wide == this.width && many == this.ports && day <= last) this else CellDetails(key, wide, many, azimuth, maxOf(last, day))
    }

    fun looking(azimuth: Int): CellDetails = if (azimuth == this.azimuth) this else CellDetails(key, width, ports, azimuth, last)

    companion object {
        /** LTE's narrowest carrier and NR's widest (TS 36.101, TS 38.101-2), kHz: more or less is a modem's filler. */
        private val WIDTHS = 1_400..400_000
        private val PORTS = 1..32

        fun widthOf(khz: Int?): Int? = khz?.takeIf { it in WIDTHS }
        fun portsOf(count: Int?): Int? = count?.takeIf { it in PORTS }

        /** «20», «1.4»: MHz. */
        fun megahertz(khz: Int): String = if (khz % 1000 == 0) (khz / 1000).toString() else (khz / 1000.0).toString()

        /** Lines of the app's own file of them. */
        fun write(out: Appendable, all: Collection<CellDetails>) {
            for (each in all) with(each) {
                fun told(figure: Prevailing?) = if (figure == null) ";" else "${figure.value};${figure.lead}"
                out.append("${key.network};${key.tech.name};${key.id};${told(width)};${told(ports)};$azimuth;$last\n")
            }
        }

        /** What [write] has written; a line that is not whole is left out. */
        fun read(lines: Sequence<String>): Map<CellKey, CellDetails> {
            val out = LinkedHashMap<CellKey, CellDetails>()
            for (line in lines) runCatching {
                val parts = line.split(';')
                fun told(at: Int) = parts[at].toIntOrNull()?.let { Prevailing(it, parts[at + 1].toInt()) }
                val key = CellKey(parts[0].toInt(), CellTech.valueOf(parts[1]), parts[2].toLong())
                // Older versions kept the estimate to the degree.
                val azimuth = parts[7].toInt().let { if (it >= 0) AntennaDirection.usual(it) else it }
                out[key] = CellDetails(key, told(3), told(5), azimuth, LocalDate.parse(parts[8]))
            }
            return out
        }
    }
}
