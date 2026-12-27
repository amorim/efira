package com.efira.app.modem.qc

import java.util.Locale

/**
 * Estimates a band combination's DL and UL peak rate in Mbit/s: per carrier, bandwidth × layers × modulation bits,
 * with per-MHz factors for LTE, NR FR1 and NR FR2, and LTE layers scaled as they add up in practice (2 layers give
 * 1.91×, 4 give 3.59×). A TDD carrier gets its frame's share per direction ([TddFrames]: the band's most common
 * operator pattern, or the chosen one); [TddFrame.MAX] counts the whole frame.
 *
 * LTE widths are not in the modem's list, so each carrier counts as 20 MHz (one width table in 0xB826 versions before
 * 8 reads 25, more than LTE has). NR widths come from the list, else the band's widest common one. UL modulation is
 * the modem's where given ([ComboBand.ulQam]). The list never gives DL modulation: 256-QAM, FR2 64-QAM, unless UE
 * Capability Information reports 1024-QAM for the band ([ComboBand.dlQam]). Those carriers count at 1024-QAM as
 * [Qam1024.use] says: always, never, or as far as the phone can process it — LTE ones within the combination's
 * [CaCombo.qam1024Limit] (TS 36.306 4.3.5.31, the set that gains most), NR ones at their 1024-QAM scaling factor where
 * that beats 256-QAM (TS 38.306 4.1.2).
 */
object ComboRate {
    enum class Rat { LTE, FR1, FR2 }

    fun rat(band: ComboBand): Rat = when {
        !band.nr -> Rat.LTE
        band.band >= 257 -> Rat.FR2
        else -> Rat.FR1
    }

    /** Bands counted as TDD (LTE and NR numbers). */
    fun tdd(band: Int): Boolean = band in 34..54 || band in 77..79 || band == 90 || band == 96 || band in 101..104 || band in 256..262

    /**
     * The frame a TDD band is counted with; null for FDD and for LTE band 46 (LAA: downlink only, beside a licensed
     * carrier).
     */
    fun frame(band: ComboBand): TddFrame? = if (tdd(band.band) && !(band.band == 46 && !band.nr)) TddFrames.of(band) else null

    /** DL carrier modulation: the phone's where reported (1024-QAM), else 256-QAM (FR2 64-QAM). */
    fun dlQam(band: ComboBand, carrier: Int): Int =
        band.dlQam.getOrNull(carrier) ?: band.dlQam.lastOrNull() ?: if (rat(band) == Rat.FR2) 64 else 256

    /** UL carrier modulation: the modem's, else 256-QAM (FR2 64-QAM). */
    fun ulQam(band: ComboBand, carrier: Int): Int =
        band.ulQam.getOrNull(carrier) ?: band.ulQam.lastOrNull() ?: if (rat(band) == Rat.FR2) 64 else 256

    fun dlMbps(combo: CaCombo): Double {
        val use = Qam1024.use
        val limit = combo.qam1024Limit.takeIf { use == Qam1024Use.LIMIT }
        var sum = 0.0
        var lteLayers = 0
        // LTE carriers that may switch to 1024-QAM within the limit: (layers, gain over 256-QAM).
        val switchable = ArrayList<Pair<Int, Double>>()
        for (band in combo.downBands) {
            val rat = rat(band)
            val tddFrame = frame(band)
            band.dlLayers.forEachIndexed { index, layers ->
                val mhz = mhz(band, index)
                val qam = dlQam(band, index)
                if (rat == Rat.LTE) lteLayers += layers
                if (qam != 1024) {
                    sum += carrier(rat, true, tddFrame, mhz, layers, qam)
                    return@forEachIndexed
                }
                val plain = carrier(rat, true, tddFrame, mhz, layers, 256)
                val full = carrier(rat, true, tddFrame, mhz, layers, 1024)
                sum += when {
                    use == Qam1024Use.NONE -> plain
                    use == Qam1024Use.ALL -> full
                    rat != Rat.LTE -> maxOf(plain, full * (band.qam1024Scale ?: 1.0))
                    limit == null -> full
                    else -> plain.also { switchable += layers to full - plain }
                }
            }
        }
        if (limit != null && switchable.isNotEmpty()) sum += limit.gain(lteLayers, switchable)
        return sum
    }

    /** UL peak: all UL bands together, or the best one alone where UL switches between them ([CaCombo.ulSwitched]). */
    fun ulMbps(combo: CaCombo): Double = together(combo).maxOfOrNull { bands ->
        bands.sumOf { band ->
            val tddFrame = frame(band)
            band.ulLayers.sumIndexed { index, layers -> carrier(rat(band), false, tddFrame, mhz(band, index), layers, ulQam(band, index)) }
        }
    } ?: 0.0

    /** UL bands that transmit at once: all of them, or one at a time where UL switches between them. */
    private fun together(combo: CaCombo): List<List<ComboBand>> {
        val up = combo.bands.filter { it.ulClass != null }
        return if (combo.ulSwitched) up.map { listOf(it) } else listOf(up)
    }

    /** DL bandwidth summed over layers, MHz: each carrier's width × its layers. */
    fun dlCapacity(combo: CaCombo): Int = combo.downBands.sumOf { band -> band.dlLayers.sumIndexed { index, layers -> (mhz(band, index) * layers).toDouble() }.toInt() }

    fun ulCapacity(combo: CaCombo): Int = together(combo).maxOfOrNull { bands ->
        bands.sumOf { band -> band.ulLayers.sumIndexed { index, layers -> (mhz(band, index) * layers).toDouble() }.toInt() }
    } ?: 0

    /** A rate in short form: "398M", "1.2G". */
    fun short(mbps: Double): String = if (mbps < 999.5) String.format(Locale.US, "%.0fM", mbps) else String.format(Locale.US, "%.1fG", mbps / 1000)

    private inline fun List<Int>.sumIndexed(rate: (Int, Int) -> Double): Double {
        var sum = 0.0
        forEachIndexed { index, layers -> sum += rate(index, layers) }
        return sum
    }

    private fun mhz(band: ComboBand, index: Int): Int {
        band.dlMhz.getOrNull(index)?.let { return it }
        band.dlMhz.firstOrNull()?.let { return it }
        if (!band.nr) return 20
        return when (band.band) {
            77, 78, 79, 41, 48 -> 100
            40 -> 80
            38, 39 -> 40
            in 257..262 -> 100
            else -> 20
        }
    }

    /** One carrier's peak, Mbit/s; [frame] is null for FDD. */
    fun carrier(rat: Rat, down: Boolean, frame: TddFrame?, mhz: Int, layers: Int, qam: Int): Double {
        val perMhz = when (rat) {
            Rat.LTE -> if (down) 2.4660796875 else 2.184242009
            Rat.FR1 -> if (down) 1.968201375 else 1.8276155625
            Rat.FR2 -> if (down) 1.8695754 else 1.4689521
        }
        val bits = when (rat) {
            Rat.LTE -> when (qam) { 16 -> 1.121889; 64 -> 1.682833; 256 -> 2.243787; 1024 -> 2.804734; else -> 1.0 }
            else -> when (qam) { 16 -> 1.440729; 64 -> 2.161094; 256 -> 2.881459; 1024 -> 3.601824; else -> 1.0 }
        }
        val spread = if (rat == Rat.LTE) {
            when (layers) { 1 -> 1.0; 2 -> 1.912679008; 4 -> 3.5925020375; 8 -> 7.185004075; else -> layers.toDouble() }
        } else {
            layers.toDouble()
        }
        val share = when (frame) {
            null -> 1.0
            // Whole frame: no TDD share taken; NR rated by the uplink's overhead (0.92 / 0.86, FR2 0.90 / 0.82).
            TddFrame.MAX -> when (rat) {
                Rat.LTE -> if (down) 1.0 else 0.6285714286
                Rat.FR1 -> 1.0697674419
                Rat.FR2 -> 1.0975609756
            }
            else -> if (down) frame.down else frame.up
        }
        return perMhz * mhz * bits * spread * share
    }

    /** A list's summary: maximum carriers, layers and MHz, the modulations, and the fastest combinations. */
    class Summary(
        val count: Int,
        val dlCarriers: Int,
        val ulCarriers: Int,
        val dlLayers: Int,
        val ulLayers: Int,
        val dlCapacity: Int,
        val ulCapacity: Int,
        /** Modulations, highest first. */
        val dlQam: List<Int>,
        val ulQam: List<Int>,
        val dlPeak: Double,
        val ulPeak: Double,
    )

    fun summary(list: List<CaCombo>): Summary = Summary(
        count = list.size,
        dlCarriers = list.maxOfOrNull { it.dlCarriers } ?: 0,
        ulCarriers = list.maxOfOrNull { it.ulCarriers } ?: 0,
        dlLayers = list.maxOfOrNull { it.dlStreams } ?: 0,
        ulLayers = list.maxOfOrNull { it.ulStreams } ?: 0,
        dlCapacity = list.maxOfOrNull(::dlCapacity) ?: 0,
        ulCapacity = list.maxOfOrNull(::ulCapacity) ?: 0,
        dlQam = list.flatMap { it.downBands }.flatMap { band -> band.dlLayers.indices.map { dlQam(band, it) } }.distinct().sortedDescending(),
        ulQam = list.flatMap { combo -> combo.bands.filter { it.ulClass != null } }
            .flatMap { band -> band.ulLayers.indices.map { ulQam(band, it) } }.distinct().sortedDescending(),
        dlPeak = list.maxOfOrNull(::dlMbps) ?: 0.0,
        ulPeak = list.maxOfOrNull(::ulMbps) ?: 0.0,
    )
}
