package com.efira.app.anatel

import android.util.Log
import com.efira.app.modem.Geo
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.VendorTracker
import com.efira.app.modem.log.ModemSession
import com.efira.app.modem.ModemState
import com.efira.app.modem.Rat
import com.efira.app.modem.ResolvedSim
import com.efira.app.modem.nrArfcnMhz
import com.efira.app.modem.qc.lteDownlinkMhz
import com.efira.app.modem.qc.wcdmaDownlinkMhz
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Estimates the currently connected Anatel cell site using all available Efira modem data:
 * - Timing Advance (LTE TA, SCS-aware NR Diag TA, Android NR TA µs, RACH Msg2 fallback)
 * - PLMN (Brazil MCC 724 MNC -> Anatel entity) & serving RAT
 * - Serving Band, exact DL frequency (within merged spectrum intervals), and Bandwidth
 * - Root/Diag Carrier Aggregation (CA SCells) & 5G NSA NR anchor/secondary legs
 * - Sector azimuth & half-power beamwidth alignment (tower -> phone bearing)
 * - Qualcomm Diag DL pathloss / RSRP distance sanity
 * - Movement-based multi-point TA ring intersection on the same serving cell
 */
class TowerEstimator {
    /** Observed carrier (serving PCell, CA SCell, or 5G NSA leg). */
    data class ObservedCarrier(
        val tech: AnatelTech,
        val band: String?,
        val dlMhz: Double?,
        val bwMhz: Double?,
        val isPrimary: Boolean,
    )

    /** One geographic observation while camped on a specific serving cell. */
    data class SpotSample(
        val lat: Double,
        val lon: Double,
        val taDistanceM: Double?,
        val rsrp: Double?,
        val atMs: Long = 0L,
    )

    /** Extracted radio observation for pure, testable candidate scoring. */
    data class Observation(
        val simSlot: Int,
        val phoneLat: Double,
        val phoneLon: Double,
        val gpsAccuracyM: Double?,
        val entity: String?,
        val rat: AnatelTech,
        val taDistanceM: Double?,
        val taStepM: Double?,
        val rsrp: Double?,
        val pathlossDb: Double?,
        val carriers: List<ObservedCarrier>,
        val history: List<SpotSample>,
        val ranVendor: String? = null,
        val massiveMimoCsi: Boolean = false,
        val isNrSa: Boolean = false,
    )

    private data class CellKey(
        val slot: Int,
        val rat: AnatelTech,
        val mcc: String?,
        val mnc: String?,
        val cellId: Long?,
        val pci: Int?,
    )

    private val trackHistory = LinkedHashMap<CellKey, MutableList<SpotSample>>()

    fun clearHistory() {
        synchronized(trackHistory) { trackHistory.clear() }
    }

    /**
     * Builds an [Observation] from live/replayed Efira [ModemState] for the currently [selectedSim]
     * (and optional [ModemSession] for RACH TA).
     * Returns null if there is no GPS fix, no serving cell, or [mode] suppresses estimation.
     */
    fun extractObservation(
        state: ModemState?,
        selectedSim: ResolvedSim?,
        session: ModemSession?,
        mode: EstimationMode,
    ): Observation? {
        if (mode == EstimationMode.OFF || state == null) return null
        val loc = state.location ?: return null
        val sim = pickSim(state, selectedSim, mode) ?: return null
        val primary = sim.primary?.cell ?: return null
        val rat = ratToAnatelTech(primary.rat) ?: return null
        val entity = mapPlmnToEntity(primary.mcc, primary.mnc, sim.sim.carrier)

        val (taDistM, taStepM) = extractTimingAdvance(sim, rat)
        val carriers = extractCarriers(sim, rat)
        val pathlossDb = sim.sim.diag?.carriers?.firstOrNull { it.slot == 0 }?.pathloss?.takeIf { it in 40.0..180.0 }

        // Signaling clues already decoded by Efira: RAN vendor (SIB1/2/3) and NR CSI-RS antenna ports (RRC)
        val sessionView = session?.latest()
        val ranVendor = sessionView?.let { view ->
            VendorTracker.keyOf(primary)?.let { k -> view.vendors[k]?.vendor?.title }
        }
        val maxCsiPorts = sim.sim.diag?.nr?.mapNotNull { c ->
            c.csiPorts ?: sessionView?.csiPorts?.of(sim.sim.slot, c.pci, c.arfcn, c.pcell != false, false)
        }?.maxOrNull() ?: 0
        val massiveMimoCsi = maxCsiPorts >= 16
        val isNrSa = sim.sim.mode == NetworkMode.NR_SA

        val key = CellKey(sim.sim.slot, rat, primary.mcc, primary.mnc, primary.cellId, primary.pci)
        val spot = SpotSample(loc.lat, loc.lon, taDistM, primary.rsrp, state.takenAt)
        val history = recordSpot(key, spot, state.takenAt)

        return Observation(
            simSlot = sim.sim.slot,
            phoneLat = loc.lat,
            phoneLon = loc.lon,
            gpsAccuracyM = loc.accuracyM?.toDouble(),
            entity = entity,
            rat = rat,
            taDistanceM = taDistM,
            taStepM = taStepM,
            rsrp = primary.rsrp,
            pathlossDb = pathlossDb,
            carriers = carriers,
            history = history,
            ranVendor = ranVendor,
            massiveMimoCsi = massiveMimoCsi,
            isNrSa = isNrSa,
        )
    }

    /** End-to-end async estimation querying [store] and ranking candidates inside the TA annulus. */
    suspend fun estimate(
        store: AnatelStore,
        state: ModemState?,
        selectedSim: ResolvedSim?,
        session: ModemSession?,
        mode: EstimationMode,
    ): TowerEstimationResult? {
        val obs = extractObservation(state, selectedSim, session, mode) ?: return null
        val taDistM = obs.taDistanceM
        val marginM = taDistM?.let { taAnnulusMarginM(it, obs.taStepM, obs.gpsAccuracyM) }

        // Strict TA requirement: without a valid TA we do not guess a connected tower.
        if (taDistM == null || marginM == null) {
            val sim = state?.let { pickSim(it, selectedSim, mode) }
            val p = sim?.primary?.cell
            val d = sim?.sim?.diag
            Log.d(
                "AnatelEst",
                "NO_TA slot=${obs.simSlot} rat=${obs.rat} ent=${obs.entity} " +
                    "plmn=${p?.mcc}/${p?.mnc} carrier=${sim?.sim?.carrier} " +
                    "diagLteTa=${d?.lteTimingAdvance} diagNrTa=${d?.nrTimingAdvance} " +
                    "cellTa=${p?.timingAdvance} cellTaUs=${p?.timingAdvanceUs}",
            )
            return TowerEstimationResult(
                simSlot = obs.simSlot,
                phoneLat = obs.phoneLat,
                phoneLon = obs.phoneLon,
                taDistanceM = null,
                taUncertaintyM = null,
                servingRat = obs.rat,
                servingEntity = obs.entity,
                candidates = emptyList(),
                sampleCount = obs.history.size,
            )
        }

        val searchRadiusM = (taDistM + marginM + 100.0).coerceIn(500.0, 35_000.0)
        val dLat = searchRadiusM / METRES_PER_DEGREE
        val dLon = dLat / cos(Math.toRadians(obs.phoneLat)).coerceAtLeast(0.2)

        val candidates = store.queryCandidates(
            minLat = obs.phoneLat - dLat,
            maxLat = obs.phoneLat + dLat,
            minLon = obs.phoneLon - dLon,
            maxLon = obs.phoneLon + dLon,
            entity = obs.entity,
            tech = obs.rat,
        )

        val ranked = scoreCandidates(obs, candidates).take(MAX_RESULTS)
        val topSummary = ranked.take(3).joinToString(" | ") { c ->
            "#${c.site.stationId}(${c.site.entity},d=${c.distanceM.toInt()}m,sc=${"%.2f".format(Locale.ROOT, c.score)},cf=${(c.confidence * 100).toInt()}%,${c.reasons.joinToString(",")})"
        }
        Log.d(
            "AnatelEst",
            "slot=${obs.simSlot} rat=${obs.rat} ent=${obs.entity} ta=${taDistM.toInt()}±${marginM.toInt()}m " +
                "vendor=${obs.ranVendor} mMimo=${obs.massiveMimoCsi} sa=${obs.isNrSa} " +
                "carriers=${obs.carriers.map { "${it.tech}:${it.band}@${it.bwMhz}" }} " +
                "dbCand=${candidates.size} ranked=${ranked.size} top=[$topSummary]",
        )
        return TowerEstimationResult(
            simSlot = obs.simSlot,
            phoneLat = obs.phoneLat,
            phoneLon = obs.phoneLon,
            taDistanceM = taDistM,
            taUncertaintyM = marginM,
            servingRat = obs.rat,
            servingEntity = obs.entity,
            candidates = ranked,
            sampleCount = obs.history.size,
        )
    }

    private fun pickSim(state: ModemState, selectedSim: ResolvedSim?, mode: EstimationMode): ResolvedSim? {
        val target = selectedSim ?: state.sims.firstOrNull { it.primary != null } ?: return null
        val primary = target.primary ?: return null
        if (mode == EstimationMode.AUTO && primary.file != null) return null
        return if (ratToAnatelTech(primary.cell.rat) != null) target else null
    }

    private fun extractTimingAdvance(
        sim: ResolvedSim,
        rat: AnatelTech,
    ): Pair<Double?, Double?> {
        val primary = sim.primary?.cell
        val diag = sim.sim.diag

        if (rat == AnatelTech.LTE) {
            val ta = diag?.lteTimingAdvance ?: primary?.timingAdvance
            if (ta != null && ta in 0..1282) {
                return (ta * LTE_TA_STEP_M) to LTE_TA_STEP_M
            }
        } else if (rat == AnatelTech.NR) {
            val nrTa = diag?.nrTimingAdvance ?: primary?.timingAdvance
            if (nrTa != null && nrTa in 0..3846) {
                val scs = diag?.nr?.firstOrNull { it.pcell == true }?.scsKhz ?: diag?.nr?.firstOrNull()?.scsKhz ?: 30
                val step = when {
                    scs <= 15 -> 78.12
                    scs <= 30 -> 39.06
                    else -> 19.53
                }
                return (nrTa * step) to step
            }
            val taUs = primary?.timingAdvanceUs
            if (taUs != null && taUs in 0..1000) {
                // Timing advance in microseconds is round-trip propagation delay; one-way = 150 m/µs.
                return (taUs * 150.0) to 150.0
            }
        } else if (rat == AnatelTech.GSM) {
            val ta = primary?.timingAdvance
            if (ta != null && ta in 0..63) {
                return (ta * 553.85) to 553.85
            }
        }
        // No stale RACH fallback: when live TA goes stale (displays "-"), return null so no guess is shown.
        return null to null
    }

    private fun extractCarriers(sim: ResolvedSim, primaryRat: AnatelTech): List<ObservedCarrier> {
        val out = ArrayList<ObservedCarrier>(8)
        val diag = sim.sim.diag

        // 1. Primary cell from RadioCell
        sim.primary?.cell?.let { c ->
            val dl = downlinkMhz(primaryRat, c.arfcn)
            val bw = c.bandwidthKhz?.let { it / 1000.0 }
            val band = c.band?.toString() ?: dl?.let { AnatelCsvParser.frequencyToBand(primaryRat, it) }
            out.add(ObservedCarrier(primaryRat, band, dl, bw, isPrimary = true))
        }

        // 2. Diag LTE carriers (PCell + configured/active SCells)
        if (diag != null) {
            for (c in diag.carriers) {
                val dl = c.earfcn?.let { lteDownlinkMhz(it.toInt()) }
                val band = c.band?.toString() ?: dl?.let { AnatelCsvParser.frequencyToBand(AnatelTech.LTE, it) }
                val bw = c.bandwidthMhz?.toDouble()
                val carrier = ObservedCarrier(AnatelTech.LTE, band, dl, bw, isPrimary = c.slot == 0 && primaryRat == AnatelTech.LTE)
                if (out.none { it.tech == carrier.tech && it.band == carrier.band && it.bwMhz == carrier.bwMhz }) {
                    out.add(carrier)
                }
            }
            // 3. Diag NR carriers (SA PCell / NSA PSCell + NR SCells)
            for (c in diag.nr) {
                val dl = (c.dlArfcn ?: c.arfcn)?.let { nrArfcnMhz(it.toInt()) }
                val band = c.band?.toString() ?: dl?.let { AnatelCsvParser.frequencyToBand(AnatelTech.NR, it) }
                val bw = c.bandwidthMhz?.toDouble()
                val carrier = ObservedCarrier(AnatelTech.NR, band, dl, bw, isPrimary = (c.pcell == true) && primaryRat == AnatelTech.NR)
                if (out.none { it.tech == carrier.tech && it.band == carrier.band && it.bwMhz == carrier.bwMhz }) {
                    out.add(carrier)
                }
            }
        }

        // 4. Secondary cells from Android / NetMonster
        for (sec in sim.secondary) {
            val c = sec.cell
            val tech = ratToAnatelTech(c.rat) ?: continue
            val dl = downlinkMhz(tech, c.arfcn)
            val bw = c.bandwidthKhz?.let { it / 1000.0 }
            val band = c.band?.toString() ?: dl?.let { AnatelCsvParser.frequencyToBand(tech, it) }
            if (out.none { it.tech == tech && it.band == band }) {
                out.add(ObservedCarrier(tech, band, dl, bw, isPrimary = false))
            }
        }
        return out
    }

    private fun recordSpot(key: CellKey, spot: SpotSample, nowMs: Long): List<SpotSample> = synchronized(trackHistory) {
        val list = trackHistory.getOrPut(key) { ArrayList(16) }
        // Expire stale spots so old TA/GPS readings from earlier in a drive never invert current scores
        if (nowMs > 0L) {
            list.removeAll { it.atMs > 0L && nowMs - it.atMs > MAX_SPOT_AGE_MS }
        }
        val last = list.lastOrNull()
        if (last == null || Geo.distance(last.lat, last.lon, spot.lat, spot.lon) >= MIN_SPOT_MOVE_M) {
            list.add(spot)
            if (list.size > MAX_SPOTS_PER_CELL) list.removeAt(0)
        } else if (spot.taDistanceM != null) {
            // Always refresh the stationary spot with the latest live TA & GPS fix
            list[list.lastIndex] = spot
        }
        // Keep history bounded to recent 24 cells.
        while (trackHistory.size > 24) {
            val oldest = trackHistory.keys.first()
            trackHistory.remove(oldest)
        }
        list.toList()
    }

    companion object {
        private const val LTE_TA_STEP_M = 78.12
        private const val METRES_PER_DEGREE = 111_195.0
        private const val MIN_SPOT_MOVE_M = 40.0
        private const val MAX_SPOTS_PER_CELL = 12
        private const val MAX_SPOT_AGE_MS = 5 * 60_000L
        private const val MAX_RESULTS = 6

        /** Computes the allowed TA annulus tolerance margin (± metres around TA distance). */
        fun taAnnulusMarginM(taDistanceM: Double, taStepM: Double?, gpsAccuracyM: Double?): Double {
            val stepMargin = max((taStepM ?: LTE_TA_STEP_M) * 2.5, 220.0)
            val gpsMargin = (gpsAccuracyM ?: 0.0).coerceIn(0.0, 200.0)
            val relMargin = taDistanceM * 0.08
            return stepMargin + gpsMargin + relMargin
        }

        /**
         * Pure candidate scoring function (unit-testable without Android/SQLite).
         * Enforces a strict TA annulus gate: if TA is unavailable or no tower lies within
         * `±taAnnulusMarginM`, returns empty instead of guessing.
         */
        fun scoreCandidates(obs: Observation, sites: List<AnatelSite>): List<TowerCandidate> {
            val curTa = obs.taDistanceM ?: return emptyList()
            if (sites.isEmpty()) return emptyList()

            val marginM = taAnnulusMarginM(curTa, obs.taStepM, obs.gpsAccuracyM)
            val primaryCarrier = obs.carriers.firstOrNull { it.isPrimary } ?: obs.carriers.firstOrNull()
            val secondaryCarriers = obs.carriers.filter { it !== primaryCarrier }
            val timedSpots = obs.history.filter { it.taDistanceM != null }
            val sigmaTa = max(obs.taStepM ?: LTE_TA_STEP_M, obs.gpsAccuracyM ?: 0.0).coerceAtLeast(100.0)

            val scored = ArrayList<TowerCandidate>(sites.size)
            for (site in sites) {
                val distM = Geo.distance(obs.phoneLat, obs.phoneLon, site.lat, site.lon)
                // Hard TA annulus gate: reject towers outside [ta - margin, ta + margin]
                if (abs(distM - curTa) > marginM) continue

                // If we have multiple movement samples on the same cell, reject towers inconsistent with the track
                if (timedSpots.size >= 2) {
                    val meanErr = timedSpots.sumOf { sp ->
                        abs(Geo.distance(sp.lat, sp.lon, site.lat, site.lon) - sp.taDistanceM!!)
                    } / timedSpots.size
                    if (meanErr > marginM * 1.25) continue
                }

                // Require operator match when serving operator is known
                if (obs.entity != null && !site.entity.equals(obs.entity, ignoreCase = true)) continue

                val bearingTowerToPhone = bearingDeg(site.lat, site.lon, obs.phoneLat, obs.phoneLon)
                val techInfo = site.techInfo(obs.rat) ?: continue

                var logScore = 0.0
                val reasons = ArrayList<String>(6)
                val matchedBands = ArrayList<String>(4)

                // 1. Timing Advance ring precision: always score against current live TA,
                // plus bounded contribution from recent distinct movement samples.
                val curZ = abs(distM - curTa) / sigmaTa
                logScore -= 0.5 * min(curZ * curZ, 9.0) * 1.6
                if (timedSpots.size >= 2) {
                    var histSq = 0.0
                    for (sp in timedSpots) {
                        val d = Geo.distance(sp.lat, sp.lon, site.lat, site.lon)
                        val z = abs(d - sp.taDistanceM!!) / sigmaTa
                        histSq += min(z * z, 9.0)
                    }
                    val histWeight = 0.8 * kotlin.math.sqrt(timedSpots.size.toDouble().coerceAtMost(6.0))
                    logScore -= 0.5 * (histSq / timedSpots.size) * histWeight
                }
                reasons.add("TA ~${curTa.toInt()} m (tower ${distM.toInt()} m)")

                // 2. Primary band, exact DL frequency interval, and bandwidth match
                if (primaryCarrier?.band != null) {
                    val bandInfo = techInfo.bands.firstOrNull { it.band == primaryCarrier.band }
                    if (bandInfo != null) {
                        logScore += 3.5
                        matchedBands.add(formatBandTag(obs.rat, bandInfo.band))
                        val dl = primaryCarrier.dlMhz
                        val bw = primaryCarrier.bwMhz
                        var addedBandReason = false
                        if (dl != null) {
                            val hitCarrier = bandInfo.carriers.firstOrNull { dl in (it.lowMhz - 0.5)..(it.highMhz + 0.5) }
                            if (hitCarrier != null) {
                                logScore += 1.5
                                if (bw != null && abs(hitCarrier.bwMhz - bw) <= 1.0) {
                                    logScore += 1.5
                                    reasons.add("${formatBandTag(obs.rat, bandInfo.band)} ${SpectrumAggregator.formatBw(bw)} match")
                                    addedBandReason = true
                                }
                            }
                        } else if (bw != null && bandInfo.carriers.any { abs(it.bwMhz - bw) <= 1.0 }) {
                            logScore += 1.0
                        }
                        if (!addedBandReason) {
                            reasons.add("${formatBandTag(obs.rat, bandInfo.band)} match")
                        }
                    } else {
                        logScore -= 6.5
                    }
                }

                // 3. Carrier Aggregation (CA SCells) & 5G NSA leg match
                if (secondaryCarriers.isNotEmpty()) {
                    var secMatched = 0
                    for (sc in secondaryCarriers) {
                        val scTech = site.techInfo(sc.tech) ?: continue
                        val scBand = sc.band?.let { b -> scTech.bands.firstOrNull { it.band == b } } ?: continue
                        secMatched++
                        matchedBands.add(formatBandTag(sc.tech, scBand.band))
                        val bwMatch = sc.bwMhz != null && scBand.carriers.any { abs(it.bwMhz - sc.bwMhz) <= 1.0 }
                        logScore += if (bwMatch) 2.2 else 1.4
                    }
                    if (secMatched > 0) {
                        reasons.add("CA/NSA $secMatched/${secondaryCarriers.size} bands match")
                    }
                }

                // 4. Sector azimuth: flat inside normal coverage (0° vs 30° shouldn't bias matching);
                // only penalize when EVERY sector on the site is clearly facing away (back-lobe veto).
                val bestSector = techInfo.sectors.minByOrNull { sector ->
                    val ang = angularDiff(bearingTowerToPhone, sector.azimuthDeg.toDouble())
                    val bandPenalty = if (primaryCarrier?.band != null && primaryCarrier.band !in sector.bands) 15.0 else 0.0
                    ang + bandPenalty
                }
                if (bestSector != null) {
                    val angDiff = angularDiff(bearingTowerToPhone, bestSector.azimuthDeg.toDouble())
                    if (angDiff > 110.0) {
                        // Back-lobe penalty: stronger at larger distances and on 1–2 sector directional sites
                        val nearFactor = (distM / 300.0).coerceIn(0.25, 1.0)
                        val severity = ((angDiff - 110.0) / 70.0).coerceIn(0.0, 1.0)
                        logScore -= (1.5 + 2.5 * severity) * nearFactor
                    }
                }

                // 5. Signaling-derived RAN vendor match (SIB1/SIB2/SIB3 vs Anatel homologated RRUs)
                if (obs.ranVendor != null && site.vendors.isNotEmpty()) {
                    if (site.vendors.any { it.equals(obs.ranVendor, ignoreCase = true) }) {
                        logScore += 3.5
                        reasons.add("Vendor ${obs.ranVendor} match (SIB)")
                    } else {
                        logScore -= 3.0
                    }
                }

                // 6. NR CSI-RS Massive MIMO & 5G SA signaling clues
                if (obs.massiveMimoCsi) {
                    if (site.hasMassiveMimo) {
                        logScore += 2.5
                        reasons.add("Massive MIMO match (CSI-RS)")
                    } else {
                        logScore -= 1.5
                    }
                }
                if (obs.isNrSa && techInfo.bands.any { it.nrMode == "SA" || it.nrMode == "SA/NSA" }) {
                    logScore += 1.2
                    reasons.add("5G SA licensed")
                }

                // 7. RF Pathloss / RSRP distance sanity check
                val freqMhz = primaryCarrier?.dlMhz ?: 1800.0
                if (obs.pathlossDb != null && distM > 20.0) {
                    val expectedPl = 32.4 + 20.0 * log10(freqMhz) + 32.0 * log10(distM / 1000.0) + 12.0
                    val plErr = abs(obs.pathlossDb - expectedPl)
                    logScore -= (plErr / 22.0).coerceAtMost(3.0)
                } else if (obs.rsrp != null && distM > 20.0) {
                    if (obs.rsrp > -78.0 && distM > 3000.0) logScore -= 2.5
                    if (obs.rsrp < -112.0 && distM < 120.0) logScore -= 1.2
                }

                scored.add(
                    TowerCandidate(
                        site = site,
                        score = logScore,
                        confidence = 0.0,
                        distanceM = distM,
                        taDistanceM = curTa,
                        bearingFromTowerDeg = bearingTowerToPhone,
                        matchedSector = bestSector,
                        matchedBands = matchedBands.distinct(),
                        reasons = reasons,
                    ),
                )
            }

            if (scored.isEmpty()) return emptyList()
            scored.sortByDescending { it.score }

            val top = scored.first().score
            val exps = scored.map { exp((it.score - top).coerceAtLeast(-20.0)) }
            val sumExp = exps.sum().coerceAtLeast(1e-9)
            return scored.mapIndexed { idx, c ->
                c.copy(confidence = (exps[idx] / sumExp).coerceIn(0.0, 1.0))
            }
        }

        /** Maps Brazilian MCC 724 MNCs (and carrier name fallback) to normalized Anatel entity names. */
        fun mapPlmnToEntity(mcc: String?, mnc: String?, carrierName: String?): String? {
            if (mcc == "724" && !mnc.isNullOrBlank()) {
                val m = mnc.trim().padStart(2, '0')
                when (m) {
                    "02", "03", "04" -> return "TIM"
                    "05", "38" -> return "Claro"
                    "06", "10", "11", "23" -> return "Vivo"
                    "15" -> return "Sercomtel"
                    "16", "24", "31" -> return "Oi"
                    "21" -> return "Ligga"
                    "32", "33", "34" -> return "Algar"
                    "54" -> return "Unifique"
                }
            }
            if (!carrierName.isNullOrBlank()) {
                val norm = AnatelCsvParser.normalizeEntity(carrierName)
                if (norm != "Unknown") return norm
            }
            return null
        }

        fun ratToAnatelTech(rat: Rat): AnatelTech? = when (rat) {
            Rat.NR -> AnatelTech.NR
            Rat.LTE -> AnatelTech.LTE
            Rat.WCDMA -> AnatelTech.WCDMA
            Rat.GSM -> AnatelTech.GSM
            Rat.CDMA, Rat.EVDO -> AnatelTech.CDMA
        }

        fun downlinkMhz(tech: AnatelTech, arfcn: Int?): Double? {
            if (arfcn == null || arfcn < 0) return null
            return when (tech) {
                AnatelTech.LTE -> lteDownlinkMhz(arfcn)
                AnatelTech.NR -> nrArfcnMhz(arfcn)
                AnatelTech.WCDMA -> wcdmaDownlinkMhz(arfcn)
                AnatelTech.GSM -> com.efira.app.modem.qc.gsmBandForArfcn(arfcn)?.toDouble()
                AnatelTech.CDMA -> null
            }
        }

        /** Initial great-circle bearing in degrees (0..360) from (lat1, lon1) to (lat2, lon2). */
        fun bearingDeg(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
            val phi1 = Math.toRadians(lat1)
            val phi2 = Math.toRadians(lat2)
            val dLam = Math.toRadians(lon2 - lon1)
            val y = sin(dLam) * cos(phi2)
            val x = cos(phi1) * sin(phi2) - sin(phi1) * cos(phi2) * cos(dLam)
            return (Math.toDegrees(atan2(y, x)) + 360.0) % 360.0
        }

        fun angularDiff(a: Double, b: Double): Double {
            val d = abs(a - b) % 360.0
            return min(d, 360.0 - d)
        }

        private fun formatBandTag(tech: AnatelTech, band: String): String =
            if (tech == AnatelTech.NR) "n$band" else "B$band"
    }
}
