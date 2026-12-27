package com.efira.app.core

/**
 * A band or carrier shown in its own colour. [key]: "B20" (LTE band), "n78" (NR band), "L1300" (EARFCN) or "N636666"
 * (NR-ARFCN). [hue]: its default colour, a column of the SCell palette (the theme's shade of it); [own]: 0xRRGGBB for
 * both themes, as an SCell's override.
 */
data class Highlight(val key: String, val hue: Int, val own: Int? = null) {
    /** A carrier (EARFCN or NR-ARFCN) rather than a band. */
    val carrier: Boolean get() = key.startsWith(EARFCN) || key.startsWith(NR_ARFCN)

    /** NR (band or NR-ARFCN) rather than LTE. */
    val nr: Boolean get() = key.startsWith(NR_BAND) || key.startsWith(NR_ARFCN)

    /** The band or channel number. */
    val number: Long get() = key.drop(1).toLong()

    companion object {
        const val LTE_BAND = "B"
        const val NR_BAND = "n"
        const val EARFCN = "L"
        const val NR_ARFCN = "N"
    }
}

/** Where highlights show; each is a switch of its own ([key]: its setting), all on by default. */
enum class HighlightPlace(val key: String) {
    /** Band and channel columns of the cell tables. */
    CELLS("modemHighlightCells"),
    /** The serving panel and the head over the cell table. */
    PANEL("modemHighlightPanel"),
    /** CA matrices and the other per-carrier pages: a carrier's whole column or row. */
    MATRIX("modemHighlightMatrix"),
    /** Cell Configurations. */
    CONFIG("modemHighlightConfig"),
    /** UE capabilities: the combination lists. */
    CAPS("modemHighlightCaps"),
    /** The map: the cells of an opened file site. */
    MAP("modemHighlightMap"),
}

/**
 * Highlighted bands and carriers, in the order they were added. Stored as "B20@0,n78@6:AA66CC|L1300@4": bands, then
 * carriers; each key, "@" its hue and ":" its own colour if any.
 */
data class Highlights(val bands: List<Highlight> = emptyList(), val carriers: List<Highlight> = emptyList()) {
    val isEmpty: Boolean get() = bands.isEmpty() && carriers.isEmpty()

    val all: List<Highlight> get() = bands + carriers

    /** [item] in place of the one with its key, or added at the end of its list. */
    fun with(item: Highlight): Highlights {
        fun List<Highlight>.put() = if (any { it.key == item.key }) map { if (it.key == item.key) item else it } else this + item
        return if (item.carrier) copy(carriers = carriers.put()) else copy(bands = bands.put())
    }

    fun without(key: String): Highlights = copy(bands = bands.filter { it.key != key }, carriers = carriers.filter { it.key != key })

    /** The hue a new highlight takes: the first in [HUE_ORDER] not used yet, else the next in turn. */
    fun nextHue(): Int = HUE_ORDER.firstOrNull { hue -> all.none { it.hue == hue } } ?: HUE_ORDER[all.size % HUES]

    val key: String get() = listOf(bands, carriers).joinToString("|") { list ->
        list.joinToString(",") { item -> item.key + "@" + item.hue + (item.own?.let { ":%06X".format(it and 0xFFFFFF) } ?: "") }
    }

    companion object {
        /** Hues of the SCell palette, its grey column last; a new highlight picks among the colours, not the grey. */
        const val HUES = 8
        const val COLUMNS = HUES + 1

        /**
         * Palette columns (red, orange, yellow, green, cyan, blue, violet, pink) in the order new highlights take them:
         * orange and yellow last, as the uplink and a held cell's amber are near them.
         */
        private val HUE_ORDER = listOf(0, 3, 5, 6, 7, 4, 1, 2)

        private val ITEM = Regex("""([BnLN])(\d{1,7})@(\d)(?::([0-9A-Fa-f]{6}))?""")

        fun parse(text: String?): Highlights? {
            if (text == null) return null
            val parts = text.split('|')
            fun list(part: String?, carriers: Boolean): List<Highlight> = part.orEmpty().split(',').mapNotNull { entry ->
                val match = ITEM.matchEntire(entry.trim()) ?: return@mapNotNull null
                val (prefix, number, hue, own) = match.destructured
                Highlight(prefix + number.toLong(), hue.toInt().coerceIn(0, COLUMNS - 1), own.ifEmpty { null }?.toInt(16))
                    .takeIf { it.carrier == carriers }
            }.distinctBy { it.key }
            return Highlights(list(parts.getOrNull(0), false), list(parts.getOrNull(1), true))
        }

        fun lteBand(band: Int?): String? = band?.let { Highlight.LTE_BAND + it }
        fun nrBand(band: Int?): String? = band?.let { Highlight.NR_BAND + it }
        fun earfcn(channel: Long?): String? = channel?.let { Highlight.EARFCN + it }
        fun nrArfcn(channel: Long?): String? = channel?.let { Highlight.NR_ARFCN + it }

        /**
         * The bands a cell file names in its own words: "B20", "20", "LTE 20", "N78", "NR78"; two for "n77/78", a channel
         * both hold. None if there is no such band: files also have frequencies there ("800", "L1800").
         */
        fun namedBands(text: String?, nr: Boolean): List<String> {
            val numbers = text.orEmpty().split('/').map { NAMED.matchEntire(it.trim())?.groupValues?.get(1)?.toInt() ?: return emptyList() }
            if (numbers.any { it !in 1..(if (nr) LAST_NR_BAND else LAST_LTE_BAND) }) return emptyList()
            return numbers.map { (if (nr) Highlight.NR_BAND else Highlight.LTE_BAND) + it }
        }

        private val NAMED = Regex("""(?:B|N|LTE|NR)?[ -]?(\d{1,4})""", RegexOption.IGNORE_CASE)

        /** The last band numbers of TS 36.101 and TS 38.101. */
        private const val LAST_LTE_BAND = 256
        private const val LAST_NR_BAND = 512

        /**
         * A typed band: "20", "b20" or "B20" for LTE, "n78" for NR; null if it is no band number (TS 36.101 bands go up
         * to 256 and beyond for NB-IoT, TS 38.101 to n512).
         */
        fun typedBand(text: String): String? {
            val trimmed = text.trim().replace(" ", "")
            val nr = trimmed.startsWith("n", ignoreCase = true)
            val number = trimmed.removePrefix("n").removePrefix("N").removePrefix("b").removePrefix("B").toIntOrNull() ?: return null
            if (number !in 1..MOST_BAND) return null
            return if (nr) Highlight.NR_BAND + number else Highlight.LTE_BAND + number
        }

        /** A typed channel number: EARFCN (TS 36.101, to 262143) or NR-ARFCN (TS 38.104, to 3279165). */
        fun typedChannel(text: String, nr: Boolean): String? {
            val number = text.trim().toLongOrNull() ?: return null
            return if (number in 0..(if (nr) MOST_NR_ARFCN else MOST_EARFCN)) (if (nr) Highlight.NR_ARFCN else Highlight.EARFCN) + number else null
        }

        private const val MOST_BAND = 1024
        private const val MOST_EARFCN = 262_143L
        private const val MOST_NR_ARFCN = 3_279_165L
    }
}
