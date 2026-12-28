package com.efira.app.modem.qc

import com.efira.app.modem.ModemJournal
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Fills the gaps in the lists of the SIM in [slot]. A flagship's lists span a hundred packets written at once, and some
 * get lost on the way: in the kernel's buffers with root, in the trace itself without. Other ones each time, so the
 * copies fill each other's gaps ([CaComboSet.of]).
 *
 * [again] has the modem write its lists once more; false if it could not. Ends once they are whole, after [rounds], when
 * none came within [waitMs], or when a round brought nothing new.
 */
internal suspend fun fillGaps(
    lists: StateFlow<Map<Int, CaComboSet>>, slot: Int, waitMs: Long, settleMs: Long = SETTLE_MS, rounds: Int = FILL_ROUNDS,
    again: suspend () -> Boolean,
) {
    settled(lists, slot, settleMs)
    for (round in 1..rounds) {
        val short = lists.value[slot]?.takeIf { it.partial.isNotEmpty() } ?: return
        ModemJournal.add("Combination lists short, asking again ($round of $rounds): ${told(short)}", slot)
        if (!again()) return
        withTimeoutOrNull(waitMs) { lists.first { (it[slot]?.nrAt ?: 0L) > short.nrAt } } ?: return
        settled(lists, slot, settleMs)
        val now = lists.value[slot] ?: return
        if (now.partial.isEmpty()) ModemJournal.add("Combination lists whole after $round of $rounds", slot)
        else if (now.partial.sumOf { it.missing } >= short.partial.sumOf { it.missing } || round == rounds) {
            ModemJournal.add("Combination lists still short after $round of $rounds: ${told(now)}", slot)
            return
        }
    }
}

/** "EN-DC 4143 of 4443 without 700–999, NR CA …": the records missing by their numbers in the list. */
private fun told(set: CaComboSet): String = set.partial.joinToString { short ->
    "${short.name} ${short.got} of ${short.total}" + if (short.gaps.isEmpty()) "" else short.gaps.joinToString(", ", " without ") { "${it.first}–${it.last}" }
}

/** Waits until the lists of the SIM in [slot] stop coming: they arrive one helper round at a time. */
private suspend fun settled(lists: StateFlow<Map<Int, CaComboSet>>, slot: Int, quietMs: Long) {
    withTimeoutOrNull(SETTLE_MAX_MS) {
        var last = lists.value[slot]?.at
        while (true) {
            delay(quietMs)
            val now = lists.value[slot]?.at
            if (now == last) break
            last = now
        }
    }
}

private const val FILL_ROUNDS = 3
private const val SETTLE_MS = 3_000L
private const val SETTLE_MAX_MS = 30_000L
