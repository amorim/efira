package com.efira.app.core

import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.efira.app.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.roundToInt

enum class LengthUnits(val key: String) { METRIC("metric"), IMPERIAL("imperial") }

/**
 * The units ways and speeds are written in. What the app reads, keeps and saves stays metric, and so do the fields of
 * signalling messages, which the specifications give in metres.
 */
object Lengths {
    // A state, so that what is on the screen is written anew.
    private var units by mutableStateOf(LengthUnits.METRIC)

    val imperial: Boolean get() = units == LengthUnits.IMPERIAL

    fun attach(chosen: Stored<LengthUnits>, scope: CoroutineScope) {
        units = chosen.value
        scope.launch { chosen.state.collect { units = it } }
    }

    /** A way as the number and the string to write it with: feet below a thousand of them, miles from there. */
    fun imperialWay(metres: Double): Pair<Int, String> {
        val feet = (metres / FOOT_M).roundToInt()
        return if (feet < 1_000) R.string.length_ft to feet.toString() else R.string.length_mi to miles(metres)
    }

    /** «0.25», «1.2», «140»: a tenth of a mile is still 500 feet. */
    fun miles(metres: Double): String = (metres / MILE_M).let { String.format(Locale.getDefault(), if (it < 0.995) "%.2f" else if (it < 99.95) "%.1f" else "%.0f", it) }

    fun feet(metres: Double): Double = metres / FOOT_M

    /** The number of a speed, m/s, in what [speedUnit] says. */
    fun speed(metresPerSecond: Double): Double = metresPerSecond * 3_600 / if (imperial) MILE_M else 1_000.0

    @get:StringRes
    val speedUnit: Int get() = if (imperial) R.string.speed_mph else R.string.gps_kmh

    private const val FOOT_M = 0.3048
    private const val MILE_M = 1_609.344
}
