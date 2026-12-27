package com.efira.app.ui.modem

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import com.efira.app.modem.Rat
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.sqrt

/**
 * A colour legend's key: an element the modem bars show (each RAT's separate), i.e. a measurement ([level], which
 * provides the defaults) on a RAT; [rat] null for the map track's rates, which are not per RAT.
 */
internal enum class LegendKey(val rat: Rat?, val level: Level, val title: String, val unit: String) {
    LTE_RSRP(Rat.LTE, Level.RSRP, "RSRP", "dBm"),
    LTE_RSRQ(Rat.LTE, Level.RSRQ, "RSRQ", "dB"),
    LTE_RSSI(Rat.LTE, Level.RSSI, "RSSI", "dBm"),
    LTE_SINR(Rat.LTE, Level.SINR, "SINR", "dB"),
    LTE_BLER(Rat.LTE, Level.BLER, "BLER", "%"),
    LTE_TXPOWER(Rat.LTE, Level.TX_POWER, "TxPower", "dBm"),
    NR_RSRP(Rat.NR, Level.RSRP, "SS-RSRP", "dBm"),
    NR_RSRQ(Rat.NR, Level.RSRQ, "SS-RSRQ", "dB"),
    NR_RSSI(Rat.NR, Level.RSSI, "RSSI", "dBm"),
    NR_SINR(Rat.NR, Level.SINR, "SS-SINR", "dB"),
    NR_BLER(Rat.NR, Level.BLER, "BLER", "%"),
    NR_TXPOWER(Rat.NR, Level.TX_POWER, "TxPower", "dBm"),
    NR_HEADROOM(Rat.NR, Level.HEADROOM, "Pwr Headroom", "dB"),
    WCDMA_RSCP(Rat.WCDMA, Level.RSCP, "RSCP", "dBm"),
    WCDMA_ECN0(Rat.WCDMA, Level.ECN0, "Ec/N0", "dB"),
    WCDMA_RSSI(Rat.WCDMA, Level.RSSI, "RSSI", "dBm"),
    WCDMA_BLER(Rat.WCDMA, Level.BLER, "BLER", "%"),
    WCDMA_TXPOWER(Rat.WCDMA, Level.TX_POWER, "TxPower", "dBm"),
    GSM_RXLEV(Rat.GSM, Level.RXLEV, "RxLev", "dBm"),
    GSM_C2I(Rat.GSM, Level.C2I, "C/I", "dB"),
    GSM_RXQUAL(Rat.GSM, Level.RXQUAL, "RxQual", ""),
    GSM_TXPOWER(Rat.GSM, Level.GSM_TX_POWER, "MS TxPower", "dBm"),
    GSM_BLER(Rat.GSM, Level.BLER, "BLER", "%"),
    CDMA_RSSI(Rat.CDMA, Level.RSSI, "RSSI", "dBm"),
    CDMA_ECIO(Rat.CDMA, Level.ECN0, "Ec/Io", "dB"),
    CDMA_SINR(Rat.CDMA, Level.SINR, "SINR", "dB"),
    CDMA_FER(Rat.CDMA, Level.BLER, "FER / PER", "%"),
    CDMA_TXPOWER(Rat.CDMA, Level.TX_POWER, "TxPower", "dBm"),
    DOWN_RATE(null, Level.DOWN, "DL", "Mbps"),
    UP_RATE(null, Level.UP, "UL", "Mbps");

    /** The built-in legend. */
    val default: Legend get() = level.defaultLegend()

    companion object {
        /**
         * The key for a measurement on [rat]: the RAT's own where it has one, else LTE's. CDMA and EV-DO share theirs.
         * Headroom is shown for NR only; rates have one each.
         */
        fun of(level: Level, rat: Rat): LegendKey = when (level) {
            Level.HEADROOM -> NR_HEADROOM
            Level.RSCP -> WCDMA_RSCP
            Level.ECN0 -> if (rat == Rat.CDMA || rat == Rat.EVDO) CDMA_ECIO else WCDMA_ECN0
            Level.RXLEV -> GSM_RXLEV
            Level.C2I -> GSM_C2I
            Level.RXQUAL -> GSM_RXQUAL
            Level.GSM_TX_POWER -> GSM_TXPOWER
            Level.DOWN -> DOWN_RATE
            Level.UP -> UP_RATE
            else -> {
                val own = if (rat == Rat.EVDO) Rat.CDMA else rat
                entries.firstOrNull { it.level == level && it.rat == own } ?: entries.first { it.level == level && it.rat == Rat.LTE }
            }
        }
    }
}

/**
 * A colour legend: [bounds] from the top of the scale down, one more than [colors], which fill the ranges between them.
 * The top and bottom are where a bar is full and empty.
 */
@Immutable
internal class Legend(val bounds: List<Double>, val colors: List<Color>) {
    init {
        require(colors.isNotEmpty() && bounds.size == colors.size + 1) { "a legend has one bound more than colours" }
    }

    val top: Double get() = bounds.first()
    val bottom: Double get() = bounds.last()

    /**
     * The colour of [value]'s range, or of the nearer end beyond the scale. A value on an inner bound goes to the
     * better side ([betterUp]: the range above).
     */
    fun color(value: Double, betterUp: Boolean): Color {
        if (value >= top) return colors.first()
        if (value <= bottom) return colors.last()
        for (index in colors.indices) {
            val upper = bounds[index]
            val lower = bounds[index + 1]
            if (value == lower) return if (betterUp) colors[index] else colors.getOrElse(index + 1) { colors[index] }
            if (value > lower && value <= upper) return colors[index]
        }
        return colors.last()
    }

    /** How much of a bar [value] fills; error rates scale by square root ([rootShaped]) so a few per cent show. */
    fun ratio(value: Double?, rootShaped: Boolean): Float {
        value ?: return 0f
        val span = top - bottom
        if (span <= 0) return 1f
        val linear = ((value - bottom) / span).coerceIn(0.0, 1.0)
        return (if (rootShaped) sqrt(linear) else linear).toFloat().coerceIn(0.04f, 1f)
    }

    fun withBound(index: Int, value: Double) = Legend(bounds.toMutableList().also { it[index] = value }, colors)

    fun withColor(index: Int, color: Color) = Legend(bounds, colors.toMutableList().also { it[index] = color })

    /** Splits range [index] at [value]; the lower part keeps the range's colour until another is picked. */
    fun split(index: Int, value: Double) =
        Legend(bounds.toMutableList().also { it.add(index + 1, value) }, colors.toMutableList().also { it.add(index + 1, colors[index]) })

    /** Removes the bound under range [index]: the range below merges into it, taking its colour. */
    fun merge(index: Int) =
        Legend(bounds.toMutableList().also { it.removeAt(index + 1) }, colors.toMutableList().also { it.removeAt(index + 1) })

    override fun equals(other: Any?): Boolean = other is Legend && other.bounds == bounds && other.colors == colors
    override fun hashCode(): Int = bounds.hashCode() * 31 + colors.hashCode()
}

/** The measurement's default ranges as a legend: the bar's ends outside, its four limits inside, five colours. */
internal fun Level.defaultLegend(): Legend {
    val inner = limits.toList()
    return if (worseUp) Legend(listOf(high) + inner.reversed() + low, LevelSteps.all.reversed()) else Legend(listOf(high) + inner + low, LevelSteps.all)
}

/** All legends, customised ones where changed. Stored in settings as JSON (`modemLegends`). */
@Immutable
internal class Legends(val custom: Map<LegendKey, Legend>) {
    fun of(key: LegendKey): Legend = custom[key] ?: key.default

    fun changed(key: LegendKey): Boolean = key in custom

    fun with(key: LegendKey, legend: Legend?): Legends =
        Legends(if (legend == null || legend == key.default) custom - key else custom + (key to legend))

    /**
     * A SIM's own legends with [key] set to [legend], over [base] (the all-SIM ones). A legend equal to [base]'s, or
     * null, is dropped so the SIM inherits [base]'s.
     */
    fun with(key: LegendKey, legend: Legend?, base: Legends): Legends =
        Legends(if (legend == null || legend == base.of(key)) custom - key else custom + (key to legend))

    /** These legends with a SIM's [own] on top. */
    fun under(own: Legends?): Legends = if (own == null || own.custom.isEmpty()) this else Legends(custom + own.custom)

    fun toJson(): String = if (custom.isEmpty()) "" else JSONObject().apply {
        for ((key, legend) in custom) {
            put(key.name, JSONObject().put("b", JSONArray(legend.bounds)).put("c", JSONArray(legend.colors.map { hex(it) })))
        }
    }.toString()

    companion object {
        val DEFAULT = Legends(emptyMap())

        /** Parses [toJson]'s output; a legend that doesn't read back fully is dropped (the default stays). */
        fun parse(json: String): Legends {
            if (json.isBlank()) return DEFAULT
            val root = runCatching { JSONObject(json) }.getOrNull() ?: return DEFAULT
            val custom = HashMap<LegendKey, Legend>()
            for (key in LegendKey.entries) {
                val item = root.optJSONObject(key.name) ?: continue
                val bounds = item.optJSONArray("b")?.let { array -> List(array.length()) { array.optDouble(it) } } ?: continue
                val colors = item.optJSONArray("c")?.let { array -> List(array.length()) { parseHex(array.optString(it)) } } ?: continue
                if (bounds.any { it.isNaN() } || colors.any { it == null } || colors.isEmpty() || bounds.size != colors.size + 1) continue
                if (bounds.zipWithNext().any { (upper, lower) -> upper <= lower }) continue
                custom[key] = Legend(bounds, colors.filterNotNull())
            }
            return Legends(custom)
        }

        fun hex(color: Color): String = String.format("%06X", color.toArgb() and 0xFFFFFF)

        /** "C03030" or "#C03030" as an opaque colour; null when invalid. */
        fun parseHex(text: String): Color? {
            val digits = text.trim().removePrefix("#")
            if (digits.length != 6 || !digits.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) return null
            return Color(0xFF000000 or digits.toLong(16))
        }
    }
}

/** Provided to the serving panel and the pages with their size (ModemSized), like [LocalNciShow]. */
internal val LocalLegends = staticCompositionLocalOf { Legends.DEFAULT }
