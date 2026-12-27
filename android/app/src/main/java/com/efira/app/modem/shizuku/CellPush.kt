package com.efira.app.modem.shizuku

import android.app.ActivityManager
import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import android.telephony.SubscriptionManager
import com.efira.app.modem.ModemJournal
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.concurrent.thread

/**
 * Has the modem send its cells by itself, at the interval chosen, instead of being asked: Android asks it every 2 s at
 * most (every 10 s on Wi-Fi without charging), while the shell user may set the interval of the modem's own reports. A
 * Qualcomm X52 keeps to it. An Exynos 5400 ignores the number, sends each measurement it makes (every 0.1 s connected,
 * 0.3 s idle) and stops after about a second while idle, so a silent modem is told again.
 *
 * The request stays with the modem until taken back, whatever becomes of this app: it is held only while readings are
 * collected with the screen on, and a shell process beside it ([Port.watch]) takes it back if the app or Shizuku dies.
 *
 * Called from the coroutine of the readings only, but for [answers].
 */
internal class CellPush(
    /** The interval chosen, ms. */
    private val chosen: () -> Long,
    private val port: Port,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    private val note: (String) -> Unit = { ModemJournal.add(it) },
    /** Whether anyone shows Android's cells: beside the modem's own log they are not asked for. */
    private val shown: () -> Boolean = { true },
) {
    /** The phone as this needs it. */
    interface Port {
        /** Whether calls can be made as the shell user now. */
        val allowed: Boolean
        val screenOn: Boolean

        /** The SIMs among [present] whose modem can be told now. */
        fun reachable(present: Set<Int>): Set<Int>

        /** Tells the modem of a SIM the interval, ms ([STOP]: no reports). */
        fun tell(subscriptionId: Int, ms: Int)

        /** Starts what tells the modem of [subscriptionIds] to stop once this app is gone. */
        fun watch(subscriptionIds: Set<Int>): Watch
    }

    /** [leave]: [done] when the request was taken back already; otherwise the watch does it. */
    fun interface Watch {
        fun leave(done: Boolean)
    }

    /** One SIM's lists: when the newest was made, when it was seen here and when the modem was last told. */
    private class Heard(var told: Long) {
        var stamp = 0L
        var seen = 0L

        /** When lists came closer together than Android asks for them, the last few. */
        val fast = ArrayDeque<Long>()
    }

    private val heard = HashMap<Int, Heard>()
    private var watch: Watch? = null

    /** When the modem was first told, or last sent lists faster than Android asks; moved on while there are no cells. */
    private var goodAt = 0L
    private var roundAt = 0L

    /** Not tried before this time: the modem did not answer. */
    private var restUntil = 0L

    /** The SIMs whose cells the modem sends more often than Android asks for them. */
    val answers: StateFlow<Set<Int>> get() = answering
    private val answering = MutableStateFlow(emptySet<Int>())

    /** The interval the modem is told now, ms, and so the one for the readings; null while it is told none. */
    val interval: Long? get() = if (heard.isEmpty()) null else chosen()

    /** After each reading: the time of the newest cell list of each SIM present, ms; null where it has no cells. */
    fun read(newest: Map<Int, Long?>) {
        val now = clock()
        if (!port.allowed || !shown()) {
            release()
            answering.value = emptySet()
            return
        }
        if (!port.screenOn || now < restUntil) return release()
        val sims = port.reachable(newest.keys)
        if (sims.isEmpty()) return release()
        if (sims != heard.keys) {
            release()
            if (!hold(sims, now)) return
        }
        for ((sim, state) in heard) take(state, newest[sim], now)
        // Without service there is nothing to send: that says nothing of the modem.
        if (heard.keys.all { newest[it] == null }) goodAt += now - roundAt
        roundAt = now
        val proven = heard.filterValues { it.fast.size >= PROOF }.keys
        if (!answering.value.containsAll(proven)) {
            if (answering.value.isEmpty()) note("Cells: the modem sends them by itself, asked for every ${chosen()} ms")
            answering.value += proven
        }
        if (now - goodAt > if (answering.value.isEmpty()) TRIAL_MS else LOST_MS) return giveUp(now)
        val ms = chosen()
        for ((sim, state) in heard) {
            if (ms == toldMs && now - maxOf(state.told, state.seen) < maxOf(ms * 3 / 2, QUIET_MS)) continue
            if (!tell(sim, ms)) return giveUp(now)
            state.told = now
        }
        toldMs = ms
    }

    /** The interval last told, ms. */
    private var toldMs = 0L

    private fun take(state: Heard, stamp: Long?, now: Long) {
        if (stamp == null || stamp <= state.stamp) return
        if (state.stamp > 0 && stamp - state.stamp < FASTER_MS) {
            state.fast.addLast(now)
            goodAt = now
        }
        while (state.fast.isNotEmpty() && now - state.fast.first() > TRIAL_MS) state.fast.removeFirst()
        state.stamp = stamp
        state.seen = now
    }

    private fun hold(sims: Set<Int>, now: Long): Boolean {
        try {
            watch = port.watch(sims)
        } catch (failure: Exception) {
            note("Cells: nothing to take the modem's reports back with — ${failure.message ?: failure.javaClass.simpleName}")
            giveUp(now)
            return false
        }
        val ms = chosen()
        answering.value = answering.value intersect sims
        for (sim in sims) heard[sim] = Heard(now)
        goodAt = now
        roundAt = now
        toldMs = ms
        if (sims.all { tell(it, ms) }) return true
        giveUp(now)
        return false
    }

    private fun tell(sim: Int, ms: Long): Boolean = try {
        port.tell(sim, ms.toInt())
        true
    } catch (failure: Exception) {
        note("Cells: the modem could not be told to send them — ${failure.message ?: failure.javaClass.simpleName}")
        false
    }

    private fun giveUp(now: Long) {
        release()
        if (restUntil == 0L || answering.value.isNotEmpty()) note("Cells: the modem does not send them faster than Android asks")
        restUntil = now + if (answering.value.isEmpty()) REST_MS else REST_LOST_MS
        answering.value = emptySet()
    }

    /** Takes the request back; also when the readings end. */
    fun release() {
        if (heard.isEmpty() && watch == null) return
        val done = heard.keys.map { sim -> runCatching { port.tell(sim, STOP) }.isSuccess }.all { it }
        heard.clear()
        watch?.let { runCatching { it.leave(done) } }
        watch = null
    }

    companion object {
        /** Telephony's "no reports by interval". */
        const val STOP = Int.MAX_VALUE

        /** Two lists closer than this were not both asked for by Android (2 s apart at least, less the modem's delay). */
        private const val FASTER_MS = 1_700L

        /** That many such pairs of one SIM within [TRIAL_MS] prove it. */
        private const val PROOF = 3
        private const val TRIAL_MS = 10_000L

        /** A modem that did answer is given up after this long without. */
        private const val LOST_MS = 60_000L

        /** Until the next try: with a modem that never answered, and with one that did before. */
        private const val REST_MS = 600_000L
        private const val REST_LOST_MS = 60_000L

        /** The shortest silence after which the modem is told again. */
        private const val QUIET_MS = 400L
    }
}

/** The phone through Shizuku. */
internal class ShizukuCells(context: Context) : CellPush.Port {
    private val app = context.applicationContext

    override val allowed: Boolean get() = ShizukuAccess.allowed()

    override val screenOn: Boolean get() = app.getSystemService(PowerManager::class.java)?.isInteractive != false

    /**
     * Telephony that takes no SIM tells the modem of Android's default one. Held there with the app in front only: with
     * another SIM made the default meanwhile, the request could not be taken back.
     */
    override fun reachable(present: Set<Int>): Set<Int> = when {
        ShellCalls.cellRateBySim -> present
        inFront() -> setOf(SubscriptionManager.getDefaultSubscriptionId()) intersect present
        else -> emptySet()
    }

    private fun inFront(): Boolean =
        ActivityManager.RunningAppProcessInfo().also(ActivityManager::getMyMemoryState).importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND

    override fun tell(subscriptionId: Int, ms: Int) = ShellCalls.cellRate(subscriptionId, ms)

    /**
     * A shell that waits on its input, which closes with this app or Shizuku. Shizuku ends its processes with SIGTERM when
     * the app dies, hence the trap.
     */
    override fun watch(subscriptionIds: Set<Int>): CellPush.Watch {
        val stops = subscriptionIds.map { ShellCalls.cellRateCommand(it, CellPush.STOP) }.distinct().joinToString("; ")
        val session = ShizukuShell.open(arrayOf("/system/bin/sh", "-c", "trap '' TERM HUP; read -r said; [ \"\$said\" = $DONE ] || { $stops; }"))
        return CellPush.Watch { done ->
            if (done) runCatching { session.input.write("$DONE\n".toByteArray()) }
            runCatching { session.input.close() }
            // Its end is waited for: stopped sooner, it might not have read the word.
            thread(name = "efira-cell-push", isDaemon = true) {
                runCatching { session.output.readBytes() }
                session.stop()
            }
        }
    }

    private companion object {
        const val DONE = "done"
    }
}
