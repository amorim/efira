package com.efira.app.ui.modem

import androidx.compose.ui.graphics.Color
import com.efira.app.core.TrackMetric
import com.efira.app.modem.Rat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Colour legends: defaults match the stock bar ranges; custom ones are saved and read back. */
class LegendsTest {
    /** The stock bar colouring: four limits, a value on a limit counts to the better side. */
    private fun before(level: Level, value: Double): Color {
        val step = if (level.worseUp) level.limits.indexOfFirst { value <= it } else level.limits.indexOfFirst { value >= it }
        return LevelSteps.all[if (step < 0) 4 else step]
    }

    @Test
    fun defaultsColourAsTheStockRangesDid() {
        for (level in Level.entries) {
            val legend = level.defaultLegend()
            var value = level.low - 10
            while (value <= level.high + 10) {
                assertEquals("$level at $value", before(level, value), legend.color(value, level.betterUp))
                value += 0.5
            }
            // Same bar range as the stock colouring.
            assertEquals(level.low, legend.bottom, 0.0)
            assertEquals(level.high, legend.top, 0.0)
        }
    }

    @Test
    fun lteAndNrHaveTheirOwn() {
        assertEquals(LegendKey.NR_RSRP, LegendKey.of(Level.RSRP, Rat.NR))
        assertEquals(LegendKey.LTE_RSRP, LegendKey.of(Level.RSRP, Rat.LTE))
        assertEquals(LegendKey.WCDMA_ECN0, LegendKey.of(Level.ECN0, Rat.LTE))
        assertEquals(LegendKey.GSM_RXLEV, LegendKey.of(Level.RXLEV, Rat.GSM))
        assertEquals(LegendKey.WCDMA_RSSI, LegendKey.of(Level.RSSI, Rat.WCDMA))
        assertEquals(LegendKey.WCDMA_BLER, LegendKey.of(Level.BLER, Rat.WCDMA))
        assertEquals(LegendKey.WCDMA_TXPOWER, LegendKey.of(Level.TX_POWER, Rat.WCDMA))
        assertEquals(LegendKey.GSM_BLER, LegendKey.of(Level.BLER, Rat.GSM))
        // CDMA and EV-DO share theirs.
        for (rat in listOf(Rat.CDMA, Rat.EVDO)) {
            assertEquals(LegendKey.CDMA_RSSI, LegendKey.of(Level.RSSI, rat))
            assertEquals(LegendKey.CDMA_ECIO, LegendKey.of(Level.ECN0, rat))
            assertEquals(LegendKey.CDMA_SINR, LegendKey.of(Level.SINR, rat))
            assertEquals(LegendKey.CDMA_FER, LegendKey.of(Level.BLER, rat))
            assertEquals(LegendKey.CDMA_TXPOWER, LegendKey.of(Level.TX_POWER, rat))
        }
        // Headroom is shown for NR only.
        assertEquals(LegendKey.NR_HEADROOM, LegendKey.of(Level.HEADROOM, Rat.LTE))
        // The map track's rates are not per RAT: one legend each.
        assertEquals(LegendKey.DOWN_RATE, LegendKey.of(Level.DOWN, Rat.NR))
        assertEquals(LegendKey.UP_RATE, LegendKey.of(Level.UP, Rat.LTE))
        assertEquals(Legend(listOf(40.0, 20.0, 10.0, 5.0, 0.0, -10.0), LevelSteps.all), LegendKey.NR_HEADROOM.default)
        val red = Color(0xFFFF0000)
        val legends = Legends.DEFAULT.with(LegendKey.NR_RSRP, LegendKey.NR_RSRP.default.withColor(0, red))
        assertEquals(red, legends.of(LegendKey.NR_RSRP).color(-70.0, true))
        assertEquals(LevelSteps.excellent, legends.of(LegendKey.LTE_RSRP).color(-70.0, true))
    }

    @Test
    fun theTrackTakesTheLegendOfItsTechnology() {
        fun key(metric: TrackMetric, rat: Rat) = LegendKey.of(levelOf(metric, rat), rat)
        assertEquals(LegendKey.WCDMA_RSCP, key(TrackMetric.RSRP, Rat.WCDMA))
        assertEquals(LegendKey.WCDMA_ECN0, key(TrackMetric.RSRQ, Rat.WCDMA))
        assertEquals(LegendKey.WCDMA_RSSI, key(TrackMetric.RSSI, Rat.WCDMA))
        assertEquals(LegendKey.WCDMA_TXPOWER, key(TrackMetric.TX_POWER, Rat.WCDMA))
        assertEquals(LegendKey.GSM_RXLEV, key(TrackMetric.RSSI, Rat.GSM))
        assertEquals(LegendKey.GSM_C2I, key(TrackMetric.SINR, Rat.GSM))
        assertEquals(LegendKey.GSM_TXPOWER, key(TrackMetric.TX_POWER, Rat.GSM))
        assertEquals(LegendKey.CDMA_ECIO, key(TrackMetric.RSRQ, Rat.EVDO))
        // Every metric has a legend on every technology.
        for (metric in TrackMetric.entries) for (rat in Rat.entries) key(metric, rat)
        assertEquals(LegendKey.NR_RSRP, key(TrackMetric.RSRP, Rat.NR))
        assertEquals(LegendKey.LTE_SINR, key(TrackMetric.SINR, Rat.LTE))
    }

    @Test
    fun splitAndMerge() {
        val legend = LegendKey.LTE_SINR.default
        val split = legend.split(0, 26.0)
        assertEquals(listOf(30.0, 26.0, 22.0, 15.0, 10.0, 3.0, -5.0), split.bounds)
        assertEquals(6, split.colors.size)
        assertEquals(split.colors[0], split.colors[1])
        assertEquals(legend, split.merge(0))
        // Merging removes the range's lower bound: 15 goes, and 10–22 keeps its colour.
        val merged = legend.merge(1)
        assertEquals(listOf(30.0, 22.0, 10.0, 3.0, -5.0), merged.bounds)
        assertEquals(LevelSteps.good, merged.color(12.0, true))
    }

    @Test
    fun keptAndReadBack() {
        val custom = LegendKey.NR_BLER.default.withBound(1, 40.0).withColor(4, Color(0xFF2196F3))
        val legends = Legends.DEFAULT.with(LegendKey.NR_BLER, custom)
        val again = Legends.parse(legends.toJson())
        assertEquals(custom, again.of(LegendKey.NR_BLER))
        assertTrue(again.changed(LegendKey.NR_BLER))
        assertFalse(again.changed(LegendKey.LTE_BLER))
        // Back to the default: nothing saved.
        assertEquals("", legends.with(LegendKey.NR_BLER, LegendKey.NR_BLER.default).toJson())
    }

    @Test
    fun brokenOnesAreLeftOut() {
        val json = """{"LTE_RSRP":{"b":[-60,-90,-80],"c":["20A040","C03030"]},"LTE_SINR":{"b":[30,0],"c":["zz"]},"NR_SINR":{"b":[30,10,-5],"c":["20A040","C03030"]}}"""
        val legends = Legends.parse(json)
        assertFalse(legends.changed(LegendKey.LTE_RSRP))
        assertFalse(legends.changed(LegendKey.LTE_SINR))
        assertTrue(legends.changed(LegendKey.NR_SINR))
        assertEquals(Legends.DEFAULT.custom, Legends.parse("not json").custom)
    }

    @Test
    fun aSimsOwnOverTheOnesForAll() {
        val red = Color(0xFFF44336)
        val blue = Color(0xFF2196F3)
        val base = Legends.DEFAULT.with(LegendKey.LTE_RSRP, LegendKey.LTE_RSRP.default.withColor(0, red))
        // The SIM changes NR's legend; LTE's stays the all-SIM one.
        val own = Legends.DEFAULT.with(LegendKey.NR_RSRP, LegendKey.NR_RSRP.default.withColor(0, blue), base)
        val sim = base.under(own)
        assertEquals(red, sim.of(LegendKey.LTE_RSRP).color(-70.0, true))
        assertEquals(blue, sim.of(LegendKey.NR_RSRP).color(-70.0, true))
        assertFalse(own.changed(LegendKey.LTE_RSRP))
        // A SIM may keep the default where the all-SIM legend changed; that counts as its own and reads back.
        val stock = own.with(LegendKey.LTE_RSRP, LegendKey.LTE_RSRP.default, base)
        assertTrue(stock.changed(LegendKey.LTE_RSRP))
        assertEquals(LevelSteps.excellent, base.under(Legends.parse(stock.toJson())).of(LegendKey.LTE_RSRP).color(-70.0, true))
        // Matching the all-SIM legend again: no longer the SIM's own.
        assertFalse(stock.with(LegendKey.LTE_RSRP, base.of(LegendKey.LTE_RSRP), base).changed(LegendKey.LTE_RSRP))
        assertFalse(stock.with(LegendKey.LTE_RSRP, null, base).changed(LegendKey.LTE_RSRP))
    }
}
