package com.efira.app.modem.mtk

import com.efira.app.modem.BandFamily
import com.efira.app.modem.NrMode
import com.efira.app.modem.Rat
import java.io.IOException

/**
 * MediaTek forcing commands (NOT TESTED on a phone): what the modem may use is set by MediaTek's own AT commands.
 * - `+ERAT=<rat>,<preferred>`: technologies; <rat> is a bit set minus one (1 GSM, 2 UMTS, 4 LTE, 8 C2K, 16 NR: 3 =
 *   LTE only, 6 = GSM/UMTS/LTE, 19 = LTE/NR), <preferred> the one searched first (see [erat]).
 * - `+EPBSEH="<gsm>","<umts>","<lte>","<nr>"`: bands as hex bitmaps. GSM 0x02 900, 0x08 1800, 0x10 1900, 0x80 850;
 *   UMTS band n = bit n−1; LTE and NR as 32-bit words with band n = bit n−1, each word eight digits, word 1 first,
 *   trailing empty words dropped down to three (a Pixel 11 uses whole words). Older modems (no `+EPBSEH=?`) take
 *   `+EPBSE=<gsm>,<umts>,<lte 1–32>,<lte 33–64>` in decimal.
 * - `+EMMCHLCK=1,<act>,0,<channel>,<pci>,<mode>` locks to a cell (act 7 LTE, 11 NR), <pci> −1 for the whole channel,
 *   which a modem may read back as 0; `+EMMCHLCK=0` releases. <mode> says when the lock holds: 0 idle only, 3 idle and connected; omitted, as the modem
 *   last had it. The mode is always written, whatever `+EMMCHLCK=?` lists: a Helio A22 (MT6761, LR12A modem)
 *   answers "(0-1),(0,2,7),(0,1),(0-46589),(0-511)", an MT6899 "(0-3),(0,2,7,11),(0,1),(0-2279165),(0-1007)",
 *   five fields both. Locked without the mode, the MT6899 held B8 3749/29 in idle but a handover in a connection took
 *   it to B3. The list's second field is the lock's technologies.
 *
 * Seen on that Helio A22 (through /dev/radio/pttynwcmd): `+ERAT: 7,0,6,4`, `+EPBSE: 154,147,524511,160,0,…` (GSM
 * 850/900/1800/1900, UMTS B1/2/5/8, LTE B1/2/3/4/5/7/8/20/38/40), `+EPBSEH` → +CME ERROR: 100.
 */
object MediatekAt {
    val GSM_BITS = mapOf(900 to 0x02, 1800 to 0x08, 1900 to 0x10, 850 to 0x80)
    private val RAT_BITS = mapOf(Rat.GSM to 1, Rat.WCDMA to 2, Rat.LTE to 4, Rat.NR to 16)

    /** Bands assumed when the modem doesn't report its hardware (`+EPBSE=?` gave nothing readable). */
    val DEFAULT_HARDWARE: Map<BandFamily, Set<Int>> = mapOf(
        BandFamily.GSM to setOf(850, 900, 1800, 1900),
        BandFamily.WCDMA to setOf(1, 2, 4, 5, 8),
        BandFamily.LTE to setOf(1, 2, 3, 4, 5, 7, 8, 12, 13, 17, 18, 19, 20, 25, 26, 28, 32, 38, 39, 40, 41, 42, 66, 71),
        BandFamily.NR to setOf(1, 2, 3, 5, 7, 8, 20, 25, 28, 38, 40, 41, 66, 71, 75, 77, 78, 79),
    )

    // ── Technologies ──

    /**
     * `+ERAT=<rat>,<preferred>`: the second number is the technology searched first, as a bit of the same kind (4 LTE).
     * Omitted, the modem takes 0 (none): a Helio A22 whose own setting was "6,4" then stayed on GSM after a reselection
     * and never returned to LTE. The [current] preference (`+ERAT?`'s fourth number) is kept while the new set includes
     * it; else LTE where LTE comes with an older technology, else none, as MediaTek's own RIL and engineering mode
     * write it ("AT+ERAT=6,4").
     */
    fun erat(technologies: Set<Rat>, current: Int? = null): String {
        val mask = technologies.sumOf { RAT_BITS[it] ?: 0 }
        require(mask > 0) { "no technology left" }
        val preferred = when {
            technologies.size < 2 -> 0
            // With NR among several technologies the modem searches NR first: 128, a value of its own beside the bits.
            Rat.NR in technologies -> PREFER_NR
            current != null && current > 0 && current and mask == current -> current
            Rat.LTE in technologies && (Rat.GSM in technologies || Rat.WCDMA in technologies) -> RAT_BITS.getValue(Rat.LTE)
            else -> 0
        }
        return "AT+ERAT=${mask - 1},$preferred"
    }

    private const val PREFER_NR = 128

    // ── Packet network ──

    /**
     * Detaches from the packet network and attaches again; [ask] sends a command and throws on an error or without an
     * answer. Each answer comes once the network has done its part, which may outlast the wait for it, so the state
     * itself (`+CGATT?`) decides. Null when attached again, else what the modem said.
     */
    fun reattach(ask: (String) -> String): String? {
        fun attached(): Boolean? = runCatching { ATTACHED.find(ask("AT+CGATT?"))?.groupValues?.get(1)?.let { it == "1" } }.getOrNull()
        try {
            ask("AT+CGATT=0")
        } catch (failure: IOException) {
            if (attached() == true) return "the detach: ${failure.message}"
        }
        var said: String? = null
        repeat(ATTACH_TRIES) {
            try {
                ask("AT+CGATT=1")
                return null
            } catch (failure: IOException) {
                said = failure.message
            }
            if (attached() == true) return null
        }
        return "detached, but the attach after it: $said"
    }

    private const val ATTACH_TRIES = 3
    private val ATTACHED = Regex("\\+CGATT: ?(\\d)")

    /** The preferred technology of an `+ERAT?` answer (its fourth number); null if absent. */
    fun preferred(reply: String): Int? = numbersAfter(reply, "+ERAT:")?.getOrNull(3)?.toInt()?.takeIf { it >= 0 }

    /**
     * The technologies of an `+ERAT?` answer, "+ERAT: <current>,<gprs>,<rat>,<preferred>": the third is the one set; a
     * shorter answer gives the first. Null without a number.
     */
    fun technologies(reply: String): Set<Rat>? {
        val numbers = numbersAfter(reply, "+ERAT:") ?: return null
        val rat = (if (numbers.size >= 3) numbers[2] else numbers.firstOrNull())?.toInt() ?: return null
        if (rat < 0) return null
        val mask = rat + 1
        return RAT_BITS.filterValues { mask and it != 0 }.keys
    }

    // ── Bands ──

    /** Band n of a list as bit n−1 of [count] 32-bit words. */
    fun words(bands: Set<Int>, count: Int = 8): IntArray {
        val words = IntArray(count)
        for (band in bands) if (band in 1..count * 32) words[(band - 1) / 32] = words[(band - 1) / 32] or (1 shl ((band - 1) % 32))
        return words
    }

    fun bandsOf(words: List<Long>): Set<Int> = buildSet {
        words.forEachIndexed { index, word -> for (bit in 0 until 32) if (word shr bit and 1L == 1L) add(index * 32 + bit + 1) }
    }

    /** Eight hex digits per word, as many words as the bands need (mmWave, n257 and up, a ninth), at least three. */
    fun hex(bands: Set<Int>): String = words(bands, maxOf(3, ((bands.maxOrNull() ?: 1) + 31) / 32)).joinToString("") { "%08X".format(it) }

    /** Bands of a hex bitmap as [hex] writes it. */
    fun bandsOfHex(text: String): Set<Int> = bandsOf(text.trim().chunked(8).map { word -> word.padEnd(8, '0').toLongOrNull(16) ?: 0L })

    fun gsmMask(bands: Set<Int>): Int = bands.sumOf { GSM_BITS[it] ?: 0 }

    fun gsmBands(mask: Long): Set<Int> = GSM_BITS.filterValues { mask and it.toLong() != 0L }.keys

    fun umtsMask(bands: Set<Int>): Int = bands.filter { it in 1..32 }.fold(0) { mask, band -> mask or (1 shl (band - 1)) }

    fun umtsBands(mask: Long): Set<Int> = (1..32).filter { mask shr (it - 1) and 1L == 1L }.toSet()

    /**
     * The command restricting the modem to [bands] (every family the modem has; a missing family keeps nothing).
     * [allWords]: the old command with all eight LTE words; a modem without `+EPBSEH` that has bands past B64 lists
     * them that way (its `+EPBSE=?` has ten numbers) and accepts them only that way.
     */
    fun bandCommand(bands: Map<BandFamily, Set<Int>>, extended: Boolean, allWords: Boolean = false): String {
        val gsm = gsmMask(bands[BandFamily.GSM].orEmpty())
        val umts = umtsMask(bands[BandFamily.WCDMA].orEmpty())
        val lte = bands[BandFamily.LTE].orEmpty()
        return if (extended) {
            "AT+EPBSEH=\"%08X\",\"%08X\",\"%s\",\"%s\"".format(gsm, umts, hex(lte), hex(bands[BandFamily.NR].orEmpty()))
        } else {
            val words = words(lte)
            "AT+EPBSE=$gsm,$umts," + words.take(if (allWords) words.size else 2).joinToString(",") { it.toUInt().toString() }
        }
    }

    /** How many numbers an `+EPBSE` answer has; 0 without such a line. */
    fun numbersOf(reply: String): Int = numbersAfter(reply, "+EPBSE:")?.size ?: 0

    /**
     * Bands of an `+EPBSEH?` / `+EPBSE?` answer (or of `=?`, the hardware's): quoted hex fields in the extended form,
     * decimals in the old one. Null when neither is present.
     */
    fun bands(reply: String, extended: Boolean): Map<BandFamily, Set<Int>>? {
        val tag = if (extended) "+EPBSEH:" else "+EPBSE:"
        val line = reply.lineSequence().firstOrNull { it.trim().startsWith(tag) }?.substringAfter(tag) ?: return null
        return if (extended) {
            val fields = Regex("\"([0-9A-Fa-f]*)\"").findAll(line).map { it.groupValues[1] }.toList()
            if (fields.size < 3) return null
            buildMap {
                put(BandFamily.GSM, gsmBands(fields[0].toLongOrNull(16) ?: 0))
                put(BandFamily.WCDMA, umtsBands(fields[1].toLongOrNull(16) ?: 0))
                put(BandFamily.LTE, bandsOfHex(fields[2]))
                if (fields.size >= 4) put(BandFamily.NR, bandsOfHex(fields[3]))
            }
        } else {
            val numbers = numbersAfter(reply, tag) ?: return null
            if (numbers.size < 3) return null
            mapOf(
                BandFamily.GSM to gsmBands(numbers[0]),
                BandFamily.WCDMA to umtsBands(numbers[1]),
                BandFamily.LTE to bandsOf(numbers.drop(2).take(8)),
            )
        }
    }

    // ── Cell lock ──

    const val ACT_GSM = 0
    const val ACT_WCDMA = 2
    const val ACT_LTE = 7
    const val ACT_NR = 11

    /** Lock mode (sixth field) that holds in idle and connected; 0 holds in idle only. */
    const val HELD_IN_CONNECTION = 3

    /**
     * A lock to a cell, or with [pci] null to the whole channel. [mode]: the sixth field ([HELD_IN_CONNECTION]), null
     * to omit it; a whole channel is then just the channel, and with a mode its cell is written −1. [second]: the
     * lock's third number, 1 for a GSM channel in the 1900 MHz band (its numbers 512 to 810 are also 1800's), else 0.
     */
    fun lock(act: Int, channel: Int, pci: Int?, mode: Int? = HELD_IN_CONNECTION, second: Int = 0): String =
        "AT+EMMCHLCK=1,$act,$second,$channel" + when {
            mode != null -> ",${pci ?: -1},$mode"
            pci != null -> ",$pci"
            else -> ""
        }

    /**
     * The technologies (act numbers) an `+EMMCHLCK=?` answer allows for the lock: its second list. The field count says
     * nothing about the mode: an MT6899 lists five and accepts a sixth (see the class doc).
     */
    fun lockActs(reply: String): Set<Int>? {
        val line = reply.lineSequence().firstOrNull { it.trim().startsWith("+EMMCHLCK:") }?.substringAfter("+EMMCHLCK:") ?: return null
        val groups = Regex("\\(([^)]*)\\)").findAll(line).map { it.groupValues[1] }.toList()
        if (groups.size < 5) return null
        return groups[1].split(',').flatMap { part ->
            val ends = part.split('-').mapNotNull { it.trim().toIntOrNull() }
            if (ends.size == 2) (ends[0]..ends[1]).toList() else ends
        }.toSet()
    }

    const val UNLOCK = "AT+EMMCHLCK=0"

    /**
     * The lock an `+EMMCHLCK?` answer names: (act, channel, pci or −1); null if none or unreadable. A cell number no
     * cell can have (a whole channel's −1, as a modem may return it) becomes −1.
     */
    fun lockOf(reply: String): Triple<Int, Int, Int>? {
        val numbers = numbersAfter(reply, "+EMMCHLCK:") ?: return null
        if (numbers.firstOrNull() != 1L || numbers.size < 4) return null
        return Triple(numbers[1].toInt(), numbers[3].toInt(), numbers.getOrNull(4)?.toInt()?.takeIf { it in 0..1007 } ?: -1)
    }

    /** The lock mode in an `+EMMCHLCK?` answer (sixth number); null with no lock or where it isn't given. */
    fun lockModeOf(reply: String): Int? {
        val numbers = numbersAfter(reply, "+EMMCHLCK:") ?: return null
        return if (numbers.firstOrNull() == 1L) numbers.getOrNull(5)?.toInt() else null
    }

    // ── NR mode ──

    /**
     * `+E5GOPT: <options>`: the 5G deployments the modem may use, as bits: 1 always set, 2 option 2 (SA), 4 option 3 (NSA).
     * The modem keeps it across restarts, a setting per SIM, and may take it only at the SIM's next registration.
     */
    const val NR_OPTIONS = "AT+E5GOPT?"

    fun nrOptions(mode: NrMode): Int = when (mode) {
        NrMode.SA -> 3
        NrMode.NSA -> 5
        NrMode.BOTH -> 7
    }

    fun nrOptionsCommand(options: Int): String = "AT+E5GOPT=$options"

    /** The options of an `+E5GOPT?` answer; null if unreadable. */
    fun nrOptionsOf(reply: String): Int? = numbersAfter(reply, "+E5GOPT:")?.firstOrNull()?.takeIf { it in 0..7 }?.toInt()

    /** The mode [options] stand for; null with neither SA nor NSA (NR off). */
    fun nrMode(options: Int): NrMode? = when (options and 6) {
        6 -> NrMode.BOTH
        4 -> NrMode.NSA
        2 -> NrMode.SA
        else -> null
    }

    // ── Carrier aggregation ──

    /** The modem's LTE aggregation switch (the engineering menu's "LTE CA"). */
    const val AGGREGATION = "AT+ECASW?"

    fun aggregation(on: Boolean): String = "AT+ECASW=" + if (on) 1 else 0

    /** An `+ECASW?` answer: on or off; null if unreadable. */
    fun aggregationOf(reply: String): Boolean? = when (numbersAfter(reply, "+ECASW:")?.firstOrNull()) {
        0L -> false
        1L -> true
        else -> null
    }

    /** The numbers after [tag] on its line (quotes and brackets ignored); null when the line is not there. */
    private fun numbersAfter(reply: String, tag: String): List<Long>? {
        val line = reply.lineSequence().firstOrNull { it.trim().startsWith(tag) }?.substringAfter(tag) ?: return null
        return Regex("-?\\d+").findAll(line).mapNotNull { it.value.toLongOrNull() }.toList().takeIf { it.isNotEmpty() }
    }
}
