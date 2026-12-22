package com.efira.app.anatel

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Parses ITU emission designators (DesignacaoEmissao) and aggregates contiguous
 * spectrum chunks into logical carriers per (station, technology, band), while
 * deduplicating identical frequencies across sectors.
 */
object SpectrumAggregator {
    /** Tolerance (MHz) for considering two spectrum chunks contiguous (handles rounding). */
    private const val CONTIGUOUS_EPSILON_MHZ = 0.05

    /** Azimuth merge window (degrees) within the same technology on a station. */
    private const val SECTOR_AZIMUTH_MERGE_DEG = 3

    /**
     * Parses ITU-R SM.1138 necessary bandwidth prefix (first 4 characters of DesignacaoEmissao).
     * Examples:
     * - "20M0G7W" -> 20.0 MHz
     * - "2M50G7W" -> 2.5 MHz
     * - "1M40G7W" -> 1.4 MHz
     * - "1M25F9W" -> 1.25 MHz
     * - "100MG7W" -> 100.0 MHz
     * - "200KG7W" -> 0.2 MHz
     * - "5M00G7W" -> 5.0 MHz
     */
    fun parseEmissionBwMhz(raw: String?): Double? {
        if (raw.isNullOrBlank()) return null
        val s = raw.trim().uppercase()
        if (s.length < 2) return null

        // ITU necessary bandwidth occupies up to the first 4 characters containing digits + one unit letter (H, K, M, G).
        val prefix = s.take(4)
        var unitIdx = -1
        var unitChar = ' '
        for (i in prefix.indices) {
            val c = prefix[i]
            if (c == 'H' || c == 'K' || c == 'M' || c == 'G') {
                unitIdx = i
                unitChar = c
                break
            } else if (!c.isDigit()) {
                return null
            }
        }
        if (unitIdx < 0) return null

        val intPart = prefix.substring(0, unitIdx)
        val fracPart = prefix.substring(unitIdx + 1).takeWhile { it.isDigit() }
        if (intPart.isEmpty() && fracPart.isEmpty()) return null

        val numericStr = buildString {
            append(if (intPart.isEmpty()) "0" else intPart)
            if (fracPart.isNotEmpty()) {
                append('.')
                append(fracPart)
            }
        }
        val value = numericStr.toDoubleOrNull() ?: return null
        if (value <= 0.0) return null

        return when (unitChar) {
            'H' -> value / 1_000_000.0
            'K' -> value / 1_000.0
            'M' -> value
            'G' -> value * 1_000.0
            else -> null
        }
    }

    /** Formats a bandwidth in MHz cleanly (e.g. 20 -> "20 MHz", 2.5 -> "2.5 MHz", 0.2 -> "200 kHz"). */
    fun formatBw(bwMhz: Double): String = when {
        bwMhz < 1.0 -> "${(bwMhz * 1000.0).roundToInt()} kHz"
        abs(bwMhz - bwMhz.roundToInt()) < 0.02 -> "${bwMhz.roundToInt()} MHz"
        else -> "${((bwMhz * 10.0).roundToInt() / 10.0)} MHz"
    }

    /** Formats a list of merged carriers for a band, e.g. "2×10 MHz", "10+5 MHz", "100 MHz". */
    fun formatCarriersSummary(carriers: List<MergedCarrier>): String {
        if (carriers.isEmpty()) return "—"
        val sorted = carriers.map { it.bwMhz }.sortedDescending()
        val grouped = LinkedHashMap<String, Int>()
        for (bw in sorted) {
            val label = formatBw(bw).removeSuffix(" MHz")
            grouped[label] = (grouped[label] ?: 0) + 1
        }
        val allMhz = sorted.all { it >= 1.0 }
        val joined = grouped.entries.joinToString(" + ") { (bw, count) ->
            if (count > 1) "${count}×$bw" else bw
        }
        return if (allMhz) "$joined MHz" else joined
    }

    /** One raw licensed frequency chunk for interval merging. */
    data class RawChunk(
        val freqTxMhz: Double,
        val freqRxMhz: Double?,
        val bwMhz: Double,
        val nrMode: String? = null,
    )

    /**
     * Merges overlapping and contiguous spectrum chunks within the same (station, tech, band)
     * into logical carriers using interval union.
     *
     * Identical frequencies across multiple sectors naturally deduplicate via union without
     * multiplying bandwidth. Four contiguous 2.5 MHz chunks + one separate 10 MHz chunk yield
     * two 10 MHz carriers.
     */
    fun mergeChunks(chunks: List<RawChunk>): List<MergedCarrier> {
        if (chunks.isEmpty()) return emptyList()

        data class Interval(
            var low: Double,
            var high: Double,
            var rxOffsetSum: Double,
            var rxCount: Int,
            var nrModes: MutableSet<String>,
        )

        val intervals = chunks
            .filter { it.freqTxMhz > 0.0 && it.bwMhz > 0.0 }
            .map { chunk ->
                val half = chunk.bwMhz / 2.0
                val rxOffset = if (chunk.freqRxMhz != null && chunk.freqRxMhz > 0.0) chunk.freqRxMhz - chunk.freqTxMhz else null
                Interval(
                    low = chunk.freqTxMhz - half,
                    high = chunk.freqTxMhz + half,
                    rxOffsetSum = rxOffset ?: 0.0,
                    rxCount = if (rxOffset != null) 1 else 0,
                    nrModes = mutableSetOf<String>().apply { chunk.nrMode?.takeIf { it.isNotBlank() }?.let(::add) },
                )
            }
            .sortedBy { it.low }

        if (intervals.isEmpty()) return emptyList()

        val merged = ArrayList<Interval>()
        var cur = intervals[0]
        for (i in 1 until intervals.size) {
            val next = intervals[i]
            if (next.low <= cur.high + CONTIGUOUS_EPSILON_MHZ) {
                cur.low = min(cur.low, next.low)
                cur.high = max(cur.high, next.high)
                cur.rxOffsetSum += next.rxOffsetSum
                cur.rxCount += next.rxCount
                cur.nrModes.addAll(next.nrModes)
            } else {
                merged.add(cur)
                cur = next
            }
        }
        merged.add(cur)

        return merged.map { iv ->
            val bw = round3(iv.high - iv.low)
            val center = round3((iv.low + iv.high) / 2.0)
            val rx = if (iv.rxCount > 0) round3(center + iv.rxOffsetSum / iv.rxCount) else null
            val nrMode = combineNrModes(iv.nrModes)
            MergedCarrier(
                centerTxMhz = center,
                bwMhz = bw,
                lowMhz = round3(iv.low),
                highMhz = round3(iv.high),
                rxMhz = rx,
                nrMode = nrMode,
            )
        }
    }

    /** Builds per-technology summaries (merged band carriers + distinct sectors) from raw parsed rows. */
    fun buildTechInfos(rows: List<ParsedAnatelRow>): List<AnatelTechInfo> {
        val byTech = rows.groupBy { it.tech }
        return AnatelTech.entries.mapNotNull { tech ->
            val techRows = byTech[tech] ?: return@mapNotNull null

            val bands = techRows.groupBy { it.band }.entries
                .sortedWith(compareBy({ it.key.toIntOrNull() ?: Int.MAX_VALUE }, { it.key }))
                .map { (band, bandRows) ->
                    val chunks = bandRows.mapNotNull { r ->
                        val tx = r.freqTxMhz ?: r.freqRxMhz ?: return@mapNotNull null
                        val bw = r.bwMhz ?: return@mapNotNull null
                        RawChunk(tx, r.freqRxMhz, bw, r.nrMode)
                    }
                    val carriers = mergeChunks(chunks)
                    val nrMode = combineNrModes(bandRows.mapNotNull { it.nrMode }.toSet())
                    val first = bandRows.first()
                    AnatelBandInfo(
                        band = band,
                        carriers = carriers,
                        powerW = bandRows.mapNotNull { it.powerW }.maxOrNull(),
                        rruCode = bandRows.firstNotNullOfOrNull { it.rruCode },
                        antennaCode = bandRows.firstNotNullOfOrNull { it.antennaCode },
                        licensingDate = bandRows.mapNotNull { it.licensingDate }.maxOrNull() ?: first.licensingDate,
                        nrMode = nrMode,
                    )
                }

            val sectors = buildSectors(techRows)
            AnatelTechInfo(tech = tech.code, bands = bands, sectors = sectors)
        }
    }

    /** Groups rows for one technology into distinct physical sectors by azimuth. */
    private fun buildSectors(rows: List<ParsedAnatelRow>): List<AnatelSector> {
        val withAzimuth = rows.filter { it.azimuthDeg != null }
        if (withAzimuth.isEmpty()) return emptyList()

        data class SectorAcc(
            var azimuthSum: Double,
            var count: Int,
            val beamwidths: MutableList<Double>,
            val heights: MutableList<Double>,
            val tilts: MutableList<Double>,
            val gains: MutableList<Double>,
            val powers: MutableList<Double>,
            var rruCode: String?,
            var antennaCode: String?,
            val bands: MutableSet<String>,
        ) {
            val meanAzimuth: Int get() = (((azimuthSum / count) % 360.0 + 360.0) % 360.0).roundToInt() % 360
        }

        val groups = ArrayList<SectorAcc>()
        for (row in withAzimuth.sortedBy { it.azimuthDeg!! }) {
            val az = ((row.azimuthDeg!! % 360) + 360) % 360
            val existing = groups.firstOrNull { angularDistance(it.meanAzimuth, az) <= SECTOR_AZIMUTH_MERGE_DEG }
            if (existing != null) {
                // Keep circular averaging near 0°/360° wrap
                val ref = existing.azimuthSum / existing.count
                var adjusted = az.toDouble()
                if (adjusted - ref > 180.0) adjusted -= 360.0
                if (ref - adjusted > 180.0) adjusted += 360.0
                existing.azimuthSum += adjusted
                existing.count++
                row.beamwidthDeg?.let(existing.beamwidths::add)
                row.heightM?.let(existing.heights::add)
                row.tiltDeg?.let(existing.tilts::add)
                row.gainDbi?.let(existing.gains::add)
                row.powerW?.let(existing.powers::add)
                if (existing.rruCode == null) existing.rruCode = row.rruCode
                if (existing.antennaCode == null) existing.antennaCode = row.antennaCode
                existing.bands.add(row.band)
            } else {
                groups.add(
                    SectorAcc(
                        azimuthSum = az.toDouble(),
                        count = 1,
                        beamwidths = mutableListOf<Double>().apply { row.beamwidthDeg?.let(::add) },
                        heights = mutableListOf<Double>().apply { row.heightM?.let(::add) },
                        tilts = mutableListOf<Double>().apply { row.tiltDeg?.let(::add) },
                        gains = mutableListOf<Double>().apply { row.gainDbi?.let(::add) },
                        powers = mutableListOf<Double>().apply { row.powerW?.let(::add) },
                        rruCode = row.rruCode,
                        antennaCode = row.antennaCode,
                        bands = mutableSetOf(row.band),
                    ),
                )
            }
        }

        return groups.map { g ->
            AnatelSector(
                azimuthDeg = g.meanAzimuth,
                beamwidthDeg = g.beamwidths.takeIf { it.isNotEmpty() }?.average()?.let(::round1),
                heightM = g.heights.takeIf { it.isNotEmpty() }?.maxOrNull()?.let(::round1),
                tiltDeg = g.tilts.takeIf { it.isNotEmpty() }?.average()?.let(::round1),
                gainDbi = g.gains.takeIf { it.isNotEmpty() }?.maxOrNull()?.let(::round1),
                powerW = g.powers.takeIf { it.isNotEmpty() }?.maxOrNull()?.let(::round1),
                rruCode = g.rruCode,
                antennaCode = g.antennaCode,
                bands = g.bands.sortedWith(compareBy({ it.toIntOrNull() ?: Int.MAX_VALUE }, { it })),
            )
        }.sortedBy { it.azimuthDeg }
    }

    private fun angularDistance(a: Int, b: Int): Int {
        val d = abs(a - b) % 360
        return min(d, 360 - d)
    }

    private fun combineNrModes(modes: Set<String>): String? {
        if (modes.isEmpty()) return null
        val hasSa = modes.any { it.contains("SA", ignoreCase = true) && !it.equals("NSA", ignoreCase = true) }
        val hasNsa = modes.any { it.contains("NSA", ignoreCase = true) }
        return when {
            hasSa && hasNsa -> "SA-NSA"
            hasSa -> "SA"
            hasNsa -> "NSA"
            else -> modes.first()
        }
    }

    private fun round3(v: Double): Double = (v * 1000.0).roundToInt() / 1000.0
    private fun round1(v: Double): Double = (v * 10.0).roundToInt() / 10.0

    /**
     * Low-memory incremental accumulator for one Anatel station during streaming CSV parsing.
     * Deduplicates spectrum chunks and merges sector stats on the fly so large states like SP
     * (~2M rows, ~35k stations) stay under ~20 MB of heap instead of buffering raw rows.
     */
    class StationAccumulator(val stationId: Long) {
        var uf: String = ""
        var city: String = ""
        var address: String = ""
        var entity: String = ""
        var lat: Double = 0.0
        var lon: Double = 0.0

        private class BandAcc(val band: String) {
            // Keyed by rounded (freqTx * 1000, bw * 1000) to deduplicate identical multi-sector chunks immediately.
            val chunks = LinkedHashMap<Long, RawChunk>(4)
            var powerW: Double? = null
            var rruCode: String? = null
            var antennaCode: String? = null
            var licensingDate: String? = null
            val nrModes = LinkedHashSet<String>(2)
        }

        private class SectorAcc(
            var azimuthSum: Double,
            var count: Int,
            var beamwidthSum: Double,
            var beamwidthCount: Int,
            var maxHeight: Double?,
            var tiltSum: Double,
            var tiltCount: Int,
            var maxGain: Double?,
            var maxPower: Double?,
            var rruCode: String?,
            var antennaCode: String?,
            val bands: LinkedHashSet<String>,
        ) {
            val meanAzimuth: Int get() = (((azimuthSum / count) % 360.0 + 360.0) % 360.0).roundToInt() % 360
        }

        private class TechAcc {
            val bands = HashMap<String, BandAcc>(4)
            val sectors = ArrayList<SectorAcc>(4)
        }

        private val techs = HashMap<AnatelTech, TechAcc>(3)

        fun add(row: ParsedAnatelRow, intern: (String) -> String) {
            uf = intern(row.uf)
            if (row.city.isNotEmpty()) city = intern(row.city)
            if (row.address.isNotEmpty()) address = row.address
            entity = intern(row.entity)
            lat = row.lat
            lon = row.lon

            val techAcc = techs.getOrPut(row.tech) { TechAcc() }
            val bandKey = intern(row.band)
            val bandAcc = techAcc.bands.getOrPut(bandKey) { BandAcc(bandKey) }

            val tx = row.freqTxMhz ?: row.freqRxMhz
            val bw = row.bwMhz
            if (tx != null && bw != null && tx > 0.0 && bw > 0.0) {
                val txKey = (tx * 1000.0).roundToInt().toLong()
                val bwKey = (bw * 1000.0).roundToInt().toLong()
                val chunkKey = (txKey shl 24) xor bwKey
                if (!bandAcc.chunks.containsKey(chunkKey)) {
                    bandAcc.chunks[chunkKey] = RawChunk(tx, row.freqRxMhz, bw, row.nrMode?.let(intern))
                }
            }
            if (row.powerW != null && (bandAcc.powerW == null || row.powerW > bandAcc.powerW!!)) {
                bandAcc.powerW = row.powerW
            }
            if (bandAcc.rruCode == null && row.rruCode != null) bandAcc.rruCode = intern(row.rruCode)
            if (bandAcc.antennaCode == null && row.antennaCode != null) bandAcc.antennaCode = intern(row.antennaCode)
            if (row.licensingDate != null && (bandAcc.licensingDate == null || row.licensingDate > bandAcc.licensingDate!!)) {
                bandAcc.licensingDate = intern(row.licensingDate)
            }
            if (row.nrMode != null) bandAcc.nrModes.add(intern(row.nrMode))

            // Sector accumulation
            val azRaw = row.azimuthDeg
            if (azRaw != null) {
                val az = ((azRaw % 360) + 360) % 360
                val existing = techAcc.sectors.firstOrNull { angularDistance(it.meanAzimuth, az) <= SECTOR_AZIMUTH_MERGE_DEG }
                if (existing != null) {
                    val ref = existing.azimuthSum / existing.count
                    var adjusted = az.toDouble()
                    if (adjusted - ref > 180.0) adjusted -= 360.0
                    if (ref - adjusted > 180.0) adjusted += 360.0
                    existing.azimuthSum += adjusted
                    existing.count++
                    row.beamwidthDeg?.let { existing.beamwidthSum += it; existing.beamwidthCount++ }
                    if (row.heightM != null && (existing.maxHeight == null || row.heightM > existing.maxHeight!!)) existing.maxHeight = row.heightM
                    row.tiltDeg?.let { existing.tiltSum += it; existing.tiltCount++ }
                    if (row.gainDbi != null && (existing.maxGain == null || row.gainDbi > existing.maxGain!!)) existing.maxGain = row.gainDbi
                    if (row.powerW != null && (existing.maxPower == null || row.powerW > existing.maxPower!!)) existing.maxPower = row.powerW
                    if (existing.rruCode == null && row.rruCode != null) existing.rruCode = intern(row.rruCode)
                    if (existing.antennaCode == null && row.antennaCode != null) existing.antennaCode = intern(row.antennaCode)
                    existing.bands.add(bandKey)
                } else {
                    techAcc.sectors.add(
                        SectorAcc(
                            azimuthSum = az.toDouble(),
                            count = 1,
                            beamwidthSum = row.beamwidthDeg ?: 0.0,
                            beamwidthCount = if (row.beamwidthDeg != null) 1 else 0,
                            maxHeight = row.heightM,
                            tiltSum = row.tiltDeg ?: 0.0,
                            tiltCount = if (row.tiltDeg != null) 1 else 0,
                            maxGain = row.gainDbi,
                            maxPower = row.powerW,
                            rruCode = row.rruCode?.let(intern),
                            antennaCode = row.antennaCode?.let(intern),
                            bands = LinkedHashSet<String>(4).apply { add(bandKey) },
                        ),
                    )
                }
            }
        }

        fun buildSite(): AnatelSite? {
            if (techs.isEmpty()) return null
            var techMask = 0
            val techInfos = AnatelTech.entries.mapNotNull { tech ->
                val acc = techs[tech] ?: return@mapNotNull null
                techMask = techMask or tech.bit
                val bands = acc.bands.values
                    .sortedWith(compareBy({ it.band.toIntOrNull() ?: Int.MAX_VALUE }, { it.band }))
                    .map { b ->
                        AnatelBandInfo(
                            band = b.band,
                            carriers = mergeChunks(b.chunks.values.toList()),
                            powerW = b.powerW,
                            rruCode = b.rruCode,
                            antennaCode = b.antennaCode,
                            licensingDate = b.licensingDate,
                            nrMode = combineNrModes(b.nrModes),
                        )
                    }
                val sectors = acc.sectors
                    .map { s ->
                        AnatelSector(
                            azimuthDeg = s.meanAzimuth,
                            beamwidthDeg = if (s.beamwidthCount > 0) round1(s.beamwidthSum / s.beamwidthCount) else null,
                            heightM = s.maxHeight?.let(::round1),
                            tiltDeg = if (s.tiltCount > 0) round1(s.tiltSum / s.tiltCount) else null,
                            gainDbi = s.maxGain?.let(::round1),
                            powerW = s.maxPower?.let(::round1),
                            rruCode = s.rruCode,
                            antennaCode = s.antennaCode,
                            bands = s.bands.sortedWith(compareBy({ it.toIntOrNull() ?: Int.MAX_VALUE }, { it })),
                        )
                    }
                    .sortedBy { it.azimuthDeg }
                AnatelTechInfo(tech = tech.code, bands = bands, sectors = sectors)
            }
            if (techInfos.isEmpty()) return null
            return AnatelSite(
                stationId = stationId,
                uf = uf,
                city = city,
                address = address,
                entity = entity,
                lat = lat,
                lon = lon,
                active = true,
                techMask = techMask,
                hasMassiveMimo = false,
                vendors = emptyList(),
                techs = techInfos,
            )
        }
    }
}
