package com.efira.app.modem.mtk

import com.efira.app.modem.BandFamily
import com.efira.app.modem.Rat
import java.io.IOException

/**
 * Band masks of the MediaTek modem in Pixel 11 (T900), in the format seen on a Pixel 11 Pro XL (Android 17; NOT TESTED
 * on a phone). Specifics:
 * - 2G, 3G and LTE use `+EPBSE` (ten decimal numbers: GSM, UMTS, eight LTE words); NR uses `+EPBSEH` (four quoted hex
 *   fields, the first three written back unchanged). NR has as many words as needed, so n257 and up work too; eight
 *   words end at band 256.
 * - `+EPBSEH?` may return a fifth field, a second NR mask (SA or NSA, unknown). A five-field command is refused; four
 *   fields set both.
 * - `=?` lists more than the phone uses, so releasing a lock does not restore "everything listed": the masks found
 *   before the first change are kept (a restore point per SIM) and written back.
 * Every change is read back; one the modem did not apply as asked is undone.
 */
class TensorBands(
    private val at: (String) -> String,
    /** Storage for the masks found before the first change, per [scope]; null removes them. */
    private val kept: Kept,
    /** The SIM the masks belong to. */
    private val scope: () -> String,
    private val pause: (Long) -> Unit = { Thread.sleep(it) },
) {
    interface Kept {
        operator fun get(key: String): String?
        operator fun set(key: String, value: String?)
    }

    /** One band command's fields as the modem gives them; [nr] means `+EPBSEH`, else `+EPBSE`. */
    class Masks private constructor(val nr: Boolean, val fields: List<String>) {
        /** Bands of a family in this command; null if the command doesn't cover the family. */
        fun bands(family: BandFamily): Set<Int>? = when {
            nr -> if (family == BandFamily.NR) MediatekAt.bandsOfHex(fields[NR].trim('"')) else null
            family == BandFamily.GSM -> MediatekAt.gsmBands(fields[0].toLong())
            family == BandFamily.WCDMA -> MediatekAt.umtsBands(fields[1].toLong())
            family == BandFamily.LTE -> MediatekAt.bandsOf(fields.drop(LTE).map { it.toLong() })
            else -> null
        }

        /** The second NR mask, if the answer has one. */
        val second: Set<Int>? get() = fields.getOrNull(NR + 1)?.takeIf { nr }?.let { MediatekAt.bandsOfHex(it.trim('"')) }

        /** These masks with one family set to [bands], everything else unchanged. */
        fun with(family: BandFamily, bands: Set<Int>): Masks {
            val next = fields.toMutableList()
            when {
                nr && family == BandFamily.NR -> next[NR] = quoted(bands, (fields[NR].length - 2) / WORD)
                !nr && family == BandFamily.GSM -> {
                    val own = MediatekAt.GSM_BITS.values.sum().toLong()
                    next[0] = ((fields[0].toLong() and own.inv()) or MediatekAt.gsmMask(bands).toLong()).toString()
                }
                !nr && family == BandFamily.WCDMA -> next[1] = MediatekAt.umtsMask(bands).toUInt().toString()
                !nr && family == BandFamily.LTE -> MediatekAt.words(bands, LTE_WORDS).forEachIndexed { k, word -> next[LTE + k] = word.toUInt().toString() }
                else -> throw IOException("no ${family.title} in ${tag(nr)}")
            }
            return Masks(nr, next)
        }

        /** These masks with a family's fields copied from [other]. */
        fun from(other: Masks, family: BandFamily): Masks {
            val next = fields.toMutableList()
            for (k in indices(family)) next[k] = other.fields[k]
            return Masks(nr, next)
        }

        /** Whether a family's masks match, including the second NR mask. */
        fun same(other: Masks, family: BandFamily): Boolean = bands(family) == other.bands(family) && (family != BandFamily.NR || (second ?: bands(family)) == (other.second ?: other.bands(family)))

        private fun indices(family: BandFamily) = when (family) {
            BandFamily.GSM -> listOf(0)
            BandFamily.WCDMA -> listOf(1)
            BandFamily.LTE -> (LTE until LTE + LTE_WORDS).toList()
            else -> listOf(NR)
        }

        /** The set command: four fields for NR, however many the answer had. */
        val command: String get() = "AT${tag(nr)}=" + (if (nr) fields.take(NR + 1) else fields).joinToString(",")

        override fun toString(): String = fields.joinToString(",")

        companion object {
            private const val LTE = 2
            private const val LTE_WORDS = 8
            private const val NR = 3
            private const val WORD = 8

            fun tag(nr: Boolean) = if (nr) "+EPBSEH" else "+EPBSE"

            private fun quoted(bands: Set<Int>, atLeast: Int) = "\"" + MediatekAt.words(bands, maxOf(atLeast, ((bands.maxOrNull() ?: 1) + 31) / 32)).joinToString("") { "%08X".format(it) } + "\""

            /** Parses an answer line, or [toString] output; null if the format is unknown. */
            fun parse(text: String, nr: Boolean): Masks? {
                val line = text.lineSequence().map { it.trim() }.firstOrNull { it.startsWith(tag(nr) + ":") }?.substringAfter(':') ?: text.takeIf { '+' !in it } ?: return null
                val fields = line.split(',').map { it.trim() }
                val known = if (nr) {
                    fields.size in 4..5 && fields.all { field -> Regex("\"([0-9A-Fa-f]{8}){1,32}\"").matches(field) } && fields[0].length == WORD + 2 && fields[1].length == WORD + 2
                } else {
                    fields.size == LTE + LTE_WORDS && fields.all { field -> Regex("\\d{1,10}").matches(field) && field.toLong() <= 0xFFFFFFFFL }
                }
                return if (known) Masks(nr, fields) else null
            }
        }
    }

    /** The RATs found before the app first changed them; null while unchanged. */
    var technologiesBefore: Set<Rat>?
        get() = kept["${scope()}.rat"]?.split(',')?.mapNotNull { name -> Rat.entries.firstOrNull { it.name == name } }?.toSet()?.takeIf { it.isNotEmpty() }
        set(value) {
            kept["${scope()}.rat"] = value?.joinToString(",") { it.name }
        }

    private fun ofNr(family: BandFamily) = family == BandFamily.NR || family == BandFamily.NR_SA || family == BandFamily.NR_NSA

    /** Current masks. An answer right after a write may be empty (seen on a Helio), so it retries. */
    private fun read(nr: Boolean): Masks {
        var failure: Exception? = null
        for (attempt in 0 until 3) {
            if (attempt > 0) pause(300)
            val answer = try {
                at("AT${Masks.tag(nr)}?")
            } catch (caught: IOException) {
                failure = caught
                continue
            }
            Masks.parse(answer, nr)?.let { return it }
            failure = IOException("${Masks.tag(nr)}: an answer of another form: ${answer.take(120)}")
        }
        throw failure ?: IOException("${Masks.tag(nr)}: no answer")
    }

    private val lists = HashMap<Boolean, Masks>()

    /** Everything the modem lists; asked once. */
    private fun listed(nr: Boolean): Masks? = lists[nr] ?: runCatching { Masks.parse(at("AT${Masks.tag(nr)}=?"), nr) }.getOrNull()?.also { lists[nr] = it }

    private fun key(nr: Boolean) = "${scope()}.${if (nr) "nr" else "lte"}"

    /** The masks found before the app's first change; null while nothing is changed. */
    private fun before(nr: Boolean): Masks? = kept[key(nr)]?.let { Masks.parse(it, nr) }

    /** Bands per family: currently set, the phone's own without a lock, and listed by the modem. */
    class Reading(val now: Map<BandFamily, Set<Int>>, val own: Map<BandFamily, Set<Int>>, val listed: Map<BandFamily, Set<Int>>)

    fun read(): Reading {
        val now = LinkedHashMap<BandFamily, Set<Int>>()
        val own = LinkedHashMap<BandFamily, Set<Int>>()
        val all = LinkedHashMap<BandFamily, Set<Int>>()
        for (nr in listOf(false, true)) {
            // A modem that answers only one of the two commands is controlled by that one.
            val masks = try {
                read(nr)
            } catch (failure: IOException) {
                if (nr && now.isNotEmpty()) continue else throw failure
            }
            val before = before(nr)
            val listed = listed(nr)
            for (family in if (nr) listOf(BandFamily.NR) else FAMILIES) {
                val on = masks.bands(family).orEmpty()
                now[family] = on
                own[family] = before?.bands(family) ?: on
                all[family] = listed?.bands(family).orEmpty() + on + own.getValue(family)
            }
        }
        return Reading(now, own, all)
    }

    /** Locks a family to [bands]; empty releases it. */
    fun set(family: BandFamily, bands: Set<Int>) {
        val nr = ofNr(family)
        val one = if (nr) BandFamily.NR else family
        val start = read(nr)
        val before = before(nr)
        val own = (before ?: start).bands(one).orEmpty()
        // Releasing writes back the original field, not a newly built one.
        val release = bands.isEmpty() || bands == own
        val target = if (release) before?.let { start.from(it, one) } ?: return else start.with(one, bands)
        if (before == null) kept[key(nr)] = start.toString()
        write(start, target, one, lock = !release)
        settle(nr, read(nr))
    }

    /** Restores every family to what was found before the first change; sends nothing if nothing changed. */
    fun restore() {
        for (nr in listOf(false, true)) {
            val before = before(nr) ?: continue
            val families = if (nr) listOf(BandFamily.NR) else FAMILIES
            val start = read(nr)
            if (families.all { start.same(before, it) }) {
                kept[key(nr)] = null
                continue
            }
            val target = families.fold(start) { masks, family -> masks.from(before, family) }
            at(target.command)
            val held = settled { masks -> families.all { masks.same(before, it) } }(nr)
            if (families.any { !held.same(before, it) }) throw IOException("the modem did not take its own masks back: ${Masks.tag(nr)} $held, was $before")
            kept[key(nr)] = null
        }
    }

    /** Drops the restore point once the modem is back to all of it. */
    private fun settle(nr: Boolean, now: Masks) {
        val before = before(nr) ?: return
        if ((if (nr) listOf(BandFamily.NR) else FAMILIES).all { now.same(before, it) }) kept[key(nr)] = null
    }

    /** [lock]: the second NR mask must also stay within the bands (on release it gets its own bands back). */
    private fun write(start: Masks, target: Masks, family: BandFamily, lock: Boolean) {
        val wanted = target.bands(family).orEmpty()
        val taken = { masks: Masks -> masks.bands(family) == wanted && (!lock || wanted.containsAll(masks.second.orEmpty())) }
        val problem = try {
            at(target.command)
            val held = settled(taken)(target.nr)
            if (taken(held)) return
            "the modem holds ${names(family, held.bands(family).orEmpty() + held.second.orEmpty())} after ${names(family, wanted)}"
        } catch (failure: IOException) {
            failure.message ?: "the modem did not answer"
        }
        val undone = runCatching {
            if (!read(target.nr).same(start, family)) {
                at(start.command)
                settled { it.same(start, family) }(target.nr).same(start, family)
            } else true
        }.getOrDefault(false)
        if (undone) settle(target.nr, read(target.nr))
        throw IOException(problem + if (undone) "; put back as it was" else "; not put back, «Clear all» puts back what was found at first")
    }

    /** Reads the masks until they match, or gives the last read after a while (a write can take the modem seconds). */
    private fun settled(expected: (Masks) -> Boolean): (Boolean) -> Masks = { nr ->
        var masks = read(nr)
        var left = READ_BACKS
        while (!expected(masks) && left-- > 0) {
            pause(READ_BACK_MS)
            masks = read(nr)
        }
        masks
    }

    private fun names(family: BandFamily, bands: Set<Int>) = bands.sorted().joinToString(", ") { family.prefix + it }.ifEmpty { "nothing" }

    private companion object {
        val FAMILIES = listOf(BandFamily.GSM, BandFamily.WCDMA, BandFamily.LTE)
        const val READ_BACKS = 24
        const val READ_BACK_MS = 250L
    }
}
