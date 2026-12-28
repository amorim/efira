package com.efira.app.modem.moto

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import java.util.Locale

/**
 * How the recorder of a Motorola or a Xiaomi keeps up, for the debug archive: how long the log stood still between its pieces, how much was
 * written, and what the battery gave meanwhile.
 */
internal class MotoPace(private val clock: () -> Long) {
    /**
     * What the phone says of its battery: [level] in percent, the charge [counter] and the [current]. Android has the last
     * two in µAh and µA, but phones differ in the unit and the sign, and some never move the counter: they are reported as
     * they come. Null: the phone has none.
     */
    data class Battery(val level: Int, val counter: Long?, val current: Long?)

    /** Time by how long the log stood still in it, [STEPS]. */
    private val still = LongArray(STEPS.size + 1)
    private var bytes = 0.0
    private var logs = -1L
    private var movedAt = 0L

    private var before: Battery? = null
    private var beforeAt = 0L
    private var unpluggedMs = 0L
    private var level = 0
    private var counter = 0L
    private var currents = 0.0
    private var samples = 0

    /** The reader's count of [logs] so far and its [rate] in bytes a second. */
    @Synchronized
    fun saw(logs: Long, rate: Double) {
        val now = clock()
        if (logs == this.logs) return
        if (this.logs in 0..logs) {
            val stood = now - movedAt
            still[STEPS.indexOfFirst { stood <= it }.let { if (it < 0) STEPS.size else it }] += stood
            bytes += rate * stood / 1000
        }
        this.logs = logs
        movedAt = now
    }

    /** The recorder or its reader is stopped or starts over: the pause is not the log's. */
    @Synchronized
    fun pause() {
        logs = -1
        before = null
    }

    /** The battery [now]; null while the phone is on a charger. */
    @Synchronized
    fun battery(now: Battery?) {
        val at = clock()
        val last = before
        if (now != null && last != null) {
            unpluggedMs += at - beforeAt
            level += now.level - last.level
            if (now.counter != null && last.counter != null) counter += now.counter - last.counter
        }
        if (now?.current != null) {
            currents += now.current
            samples++
        }
        before = now
        beforeAt = at
    }

    /** For the debug archive. */
    @Synchronized
    fun report(): String {
        val all = still.sum()
        if (all == 0L) return "nothing measured\n"
        val parts = still.withIndex().joinToString(", ") { (i, ms) -> (if (i < STEPS.size) "up to ${STEPS[i] / 1000.0} s" else "longer") + " ${ms * 100 / all} %" }
        val read = String.format(Locale.US, "read for %d s, %.1f MB/s; the log stood still %s\n", all / 1000, bytes / 1e6 / (all / 1000.0), parts)
        if (unpluggedMs < 60_000) return read
        return read + String.format(
            Locale.US, "on battery %d min: level %+d %%, charge counter %+d (%s now), current %s on average of %d; Android's units are µAh and µA\n",
            unpluggedMs / 60_000, level, counter, before?.counter ?: "unknown", if (samples == 0) "unknown" else String.format(Locale.US, "%.0f", currents / samples), samples,
        )
    }

    companion object {
        private val STEPS = longArrayOf(1_500, 3_000, 5_000, 10_000, 30_000)

        /** The phone's now; null on a charger. */
        fun battery(context: Context): Battery? {
            val manager = context.getSystemService(BatteryManager::class.java) ?: return null
            val said = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return null
            if (said.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0) return null
            fun value(property: Int) = manager.getLongProperty(property).takeIf { it != Long.MIN_VALUE && it != 0L }
            return Battery(
                said.getIntExtra(BatteryManager.EXTRA_LEVEL, 0), value(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER), value(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW),
            )
        }
    }
}
