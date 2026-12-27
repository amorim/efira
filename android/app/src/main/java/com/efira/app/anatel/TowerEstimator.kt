package com.efira.app.anatel

import android.util.Log
import com.efira.app.modem.Geo
import com.efira.app.modem.ModemState
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.Rat
import com.efira.app.modem.ResolvedSim
import com.efira.app.modem.Satellite
import com.efira.app.modem.Sight
import com.efira.app.modem.SitePlacer
import com.efira.app.modem.WorkedOutPlace
import com.efira.app.modem.log.ModemSession
import com.efira.app.modem.nrArfcnMhz
import com.efira.app.modem.qc.lteDownlinkMhz
import com.efira.app.modem.qc.wcdmaDownlinkMhz
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Estimates the currently connected Anatel cell site with a clean two-step approach:
 * 1. Unique exact TA match: if live Timing Advance matches (within ±1 TA step) exactly 1 tower
 *    from the same carrier supporting the serving RAT, pick it directly.
 * 2. Verbatim Efira [SitePlacer]: otherwise, feed the node's [Sight]s through Efira's own
 *    [SitePlacer.add] + [SitePlacer.place] verbatim and pick the closest same-carrier Anatel site
 *    to the estimated position (or show an unknown "?" marker if no Anatel site is nearby).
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
        val cellId: Long = 0L,
    )

    /** Extracted radio observation for pure, testable candidate matching. */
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
        val mcc: String? = null,
        val mnc: String? = null,
        val cellId: Long? = null,
        val rawTa: Int? = null,
        val taJustUpdated: Boolean = false,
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
    private val lastRawTaByCell = LinkedHashMap<CellKey, Int>()

    fun clearHistory() {
        synchronized(trackHistory) {
            trackHistory.clear()
            lastRawTaByCell.clear()
        }
    }

    /**
     * Builds an [Observation] from live/replayed Efira [ModemState] for the currently [selectedSim].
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
        val androidNetwork = session?.latest()?.android?.get(sim.sim.slot)?.network
        if (Satellite.serves(primary, androidNetwork)) return null
        val rat = ratToAnatelTech(primary.rat) ?: return null
        val entity = mapPlmnToEntity(primary.mcc, primary.mnc, sim.sim.carrier)

        val (taDistM, taStepM, rawTa) = extractTimingAdvance(sim, rat)
        val carriers = extractCarriers(sim, rat)
        val isNrSa = sim.sim.mode == NetworkMode.NR_SA

        val key = CellKey(sim.sim.slot, rat, primary.mcc, primary.mnc, primary.cellId, primary.pci)
        val taJustUpdated = detectTaUpdate(key, rawTa)
        val spot = SpotSample(loc.lat, loc.lon, taDistM, primary.rsrp, state.takenAt, primary.cellId ?: 0L)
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
            pathlossDb = null,
            carriers = carriers,
            history = history,
            isNrSa = isNrSa,
            mcc = primary.mcc,
            mnc = primary.mnc,
            cellId = primary.cellId,
            rawTa = rawTa,
            taJustUpdated = taJustUpdated,
        )
    }

    /** End-to-end async estimation using exact ±1 TA unique matching + verbatim Efira [SitePlacer]. */
    suspend fun estimate(
        store: AnatelStore,
        state: ModemState?,
        selectedSim: ResolvedSim?,
        session: ModemSession?,
        mode: EstimationMode,
    ): TowerEstimationResult? {
        val baseObs = extractObservation(state, selectedSim, session, mode) ?: return null
        val taDistM = baseObs.taDistanceM
        val taStepM = baseObs.taStepM ?: LTE_TA_STEP_M

        // Load persisted SQLite sights for this node (eNB/gNB) and persist spatially distinct TA readings
        // (separated by SitePlacer's 50 m spot distance) so Efira's SitePlacer builds accurate multi-pass positions.
        val persistedSpots = ArrayList<SpotSample>()
        val mcc = baseObs.mcc
        val mnc = baseObs.mnc
        val cellId = baseObs.cellId
        if (!mcc.isNullOrBlank() && !mnc.isNullOrBlank() && cellId != null && cellId > 0L) {
            val nodeId = nodeIdFor(baseObs.rat, cellId)
            val existing = store.queryTaMeasurements(mcc, mnc, baseObs.rat.code, nodeId)
            for (row in existing) {
                persistedSpots.add(SpotSample(row.lat, row.lon, row.taDistM, row.rsrp, row.recordedAt, row.cellId))
            }
            val gpsOk = baseObs.gpsAccuracyM == null || baseObs.gpsAccuracyM <= MAX_PERSIST_GPS_ACC_M
            if (taDistM != null && gpsOk && isFarFromAll(baseObs.phoneLat, baseObs.phoneLon, persistedSpots, MIN_PERSIST_SEPARATION_M)) {
                val nowMs = state?.takenAt ?: System.currentTimeMillis()
                store.recordTaMeasurement(
                    mcc = mcc,
                    mnc = mnc,
                    rat = baseObs.rat.code,
                    cellId = cellId,
                    nodeId = nodeId,
                    lat = baseObs.phoneLat,
                    lon = baseObs.phoneLon,
                    taDistM = taDistM,
                    taStepM = taStepM,
                    rsrp = baseObs.rsrp,
                    gpsAccM = baseObs.gpsAccuracyM,
                    recordedAt = nowMs,
                )
                persistedSpots.add(SpotSample(baseObs.phoneLat, baseObs.phoneLon, taDistM, baseObs.rsrp, nowMs, cellId))
            }
        }

        val combinedHistory = mergeSpotHistory(persistedSpots, baseObs.history)
        val obs = baseObs.copy(history = combinedHistory)
        val placed = runSitePlacer(obs)

        // If we have neither a live TA nor a usable Efira SitePlacer position, don't guess.
        if (taDistM == null && (placed == null || !placed.usable)) {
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

        // Build a bounding box covering both the ±1 TA ring around the phone and Efira's SitePlacer area.
        var minLat = Double.MAX_VALUE
        var maxLat = -Double.MAX_VALUE
        var minLon = Double.MAX_VALUE
        var maxLon = -Double.MAX_VALUE
        fun expandBox(lat: Double, lon: Double, radiusM: Double) {
            val dLat = radiusM / METRES_PER_DEGREE
            val dLon = dLat / cos(Math.toRadians(lat)).coerceAtLeast(0.2)
            minLat = min(minLat, lat - dLat)
            maxLat = max(maxLat, lat + dLat)
            minLon = min(minLon, lon - dLon)
            maxLon = max(maxLon, lon + dLon)
        }
        if (taDistM != null) {
            expandBox(obs.phoneLat, obs.phoneLon, (taDistM + taStepM + 100.0).coerceIn(400.0, 35_000.0))
        }
        if (placed != null && placed.usable) {
            expandBox(placed.lat, placed.lon, max(placed.radiusM * 1.5, MAX_PLACED_MATCH_MIN_M).coerceAtMost(MAX_PLACED_MATCH_CAP_M) + 100.0)
        }

        val candidates = store.queryCandidates(
            minLat = minLat,
            maxLat = maxLat,
            minLon = minLon,
            maxLon = maxLon,
            entity = obs.entity,
            tech = obs.rat,
        )

        val ranked = scoreCandidates(obs, candidates, precomputedPlace = placed).take(MAX_RESULTS)
        val unknownGuess = if (ranked.isEmpty()) estimateUnknownTower(obs, precomputedPlace = placed) else null

        val topSummary = ranked.take(3).joinToString(" | ") { c ->
            "${c.site.displayId}(${c.site.entity},d=${c.distanceM.toInt()}m,cf=${(c.confidence * 100).toInt()}%,${c.reasons.joinToString(",")})"
        }
        Log.d(
            "AnatelEst",
            "slot=${obs.simSlot} rat=${obs.rat} ent=${obs.entity} ta=${taDistM?.toInt() ?: -1}±${taStepM.toInt()}m " +
                "spots=${obs.history.size} placed=${placed?.let { "${it.radiusM.toInt()}m(usable=${it.usable})" } ?: "none"} " +
                "dbCand=${candidates.size} ranked=${ranked.size} unknown=${unknownGuess != null} top=[$topSummary]",
        )
        return TowerEstimationResult(
            simSlot = obs.simSlot,
            phoneLat = obs.phoneLat,
            phoneLon = obs.phoneLon,
            taDistanceM = taDistM,
            taUncertaintyM = if (taDistM != null) taStepM else placed?.radiusM,
            servingRat = obs.rat,
            servingEntity = obs.entity,
            candidates = ranked,
            sampleCount = obs.history.size,
            unknownTowerGuess = unknownGuess,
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
    ): Triple<Double?, Double?, Int?> {
        val primary = sim.primary?.cell
        val diag = sim.sim.diag

        if (rat == AnatelTech.LTE) {
            val ta = diag?.lteTimingAdvance ?: primary?.timingAdvance
            if (ta != null && ta in 0..1282) {
                return Triple(ta * LTE_TA_STEP_M, LTE_TA_STEP_M, ta)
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
                return Triple(nrTa * step, step, nrTa)
            }
            val taUs = primary?.timingAdvanceUs
            if (taUs != null && taUs in 0..1000) {
                return Triple(taUs * 150.0, 150.0, taUs)
            }
        } else if (rat == AnatelTech.GSM) {
            val ta = primary?.timingAdvance
            if (ta != null && ta in 0..63) {
                return Triple(ta * 553.85, 553.85, ta)
            }
        }
        return Triple(null, null, null)
    }

    private fun detectTaUpdate(key: CellKey, rawTa: Int?): Boolean {
        if (rawTa == null) return false
        synchronized(trackHistory) {
            val prev = lastRawTaByCell[key]
            lastRawTaByCell[key] = rawTa
            while (lastRawTaByCell.size > 32) {
                val oldest = lastRawTaByCell.keys.first()
                lastRawTaByCell.remove(oldest)
            }
            return prev == null || prev != rawTa
        }
    }

    private fun extractCarriers(sim: ResolvedSim, primaryRat: AnatelTech): List<ObservedCarrier> {
        val out = ArrayList<ObservedCarrier>(8)
        val diag = sim.sim.diag

        sim.primary?.cell?.let { c ->
            val dl = downlinkMhz(primaryRat, c.arfcn)
            val bw = c.bandwidthKhz?.let { it / 1000.0 }
            val band = c.band?.toString() ?: dl?.let { AnatelCsvParser.frequencyToBand(primaryRat, it) }
            out.add(ObservedCarrier(primaryRat, band, dl, bw, isPrimary = true))
        }

        if (diag != null) {
            for (c in diag.carriers) {
                val dl = c.earfcn?.let { lteDownlinkMhz(it.toInt()) }
                val band = c.band?.toString() ?: dl?.let { AnatelCsvParser.frequencyToBand(AnatelTech.LTE, it) }
                val bw = c.bandwidthMhz
                val carrier = ObservedCarrier(AnatelTech.LTE, band, dl, bw, isPrimary = c.slot == 0 && primaryRat == AnatelTech.LTE)
                if (out.none { it.tech == carrier.tech && it.band == carrier.band && it.bwMhz == carrier.bwMhz }) {
                    out.add(carrier)
                }
            }
            for (c in diag.nr) {
                val dl = (c.dlArfcn ?: c.arfcn).let { nrArfcnMhz(it.toInt()) }
                val band = c.band?.toString() ?: dl?.let { AnatelCsvParser.frequencyToBand(AnatelTech.NR, it) }
                val bw = c.bandwidthMhz?.toDouble()
                val carrier = ObservedCarrier(AnatelTech.NR, band, dl, bw, isPrimary = (c.pcell == true) && primaryRat == AnatelTech.NR)
                if (out.none { it.tech == carrier.tech && it.band == carrier.band && it.bwMhz == carrier.bwMhz }) {
                    out.add(carrier)
                }
            }
        }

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
        if (nowMs > 0L) {
            list.removeAll { it.atMs > 0L && nowMs - it.atMs > MAX_SPOT_AGE_MS }
        }
        val last = list.lastOrNull()
        if (last == null || Geo.distance(last.lat, last.lon, spot.lat, spot.lon) >= MIN_SPOT_MOVE_M) {
            list.add(spot)
            if (list.size > MAX_SPOTS_PER_CELL) list.removeAt(0)
        } else if (spot.taDistanceM != null) {
            list[list.lastIndex] = spot
        }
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
        private const val MAX_SPOTS_PER_CELL = 24
        private const val MAX_SPOT_AGE_MS = 10 * 60_000L
        private const val MAX_RESULTS = 6
        const val MIN_PERSIST_SEPARATION_M = 50.0
        private const val MAX_PERSIST_GPS_ACC_M = 60.0
        private const val MAX_PLACED_MATCH_MIN_M = 450.0
        private const val MAX_PLACED_MATCH_CAP_M = 1_200.0
        const val MIN_UNKNOWN_SAMPLES = 3
        const val UNKNOWN_MAX_RADIUS_M = 350.0

        /** LTE eNB ID (top 20 bits of ECI) groups all sectors of a physical site; other RATs key by cellId. */
        fun nodeIdFor(rat: AnatelTech, cellId: Long): Long =
            if (rat == AnatelTech.LTE && cellId >= 256L) cellId ushr 8 else cellId

        /** True when `(lat, lon)` is at least [minDistM] away from every sample in [existing]. */
        fun isFarFromAll(lat: Double, lon: Double, existing: List<SpotSample>, minDistM: Double): Boolean =
            existing.all { Geo.distance(lat, lon, it.lat, it.lon) >= minDistM }

        /** Combines persisted SQLite TA circles with recent in-memory TA/RSRP samples without near-duplicates. */
        fun mergeSpotHistory(persisted: List<SpotSample>, recent: List<SpotSample>): List<SpotSample> {
            val out = ArrayList<SpotSample>(persisted.size + recent.size)
            out.addAll(persisted)
            for (sp in recent) {
                if (sp.taDistanceM == null && sp.rsrp == null) continue
                if (isFarFromAll(sp.lat, sp.lon, out, MIN_SPOT_MOVE_M)) {
                    out.add(sp)
                }
            }
            return out
        }

        /**
         * Runs Efira's [SitePlacer] verbatim (`SitePlacer.add` + `SitePlacer.place`) on all collected
         * spots for the serving node (plus the current live reading).
         */
        fun runSitePlacer(obs: Observation): WorkedOutPlace? {
            val defaultCell = obs.cellId ?: 1L
            var sights = emptyList<Sight>()
            for (sp in obs.history) {
                if (sp.taDistanceM == null && sp.rsrp == null) continue
                sights = SitePlacer.add(
                    sights,
                    Sight(
                        cell = if (sp.cellId != 0L) sp.cellId else defaultCell,
                        lat = sp.lat,
                        lon = sp.lon,
                        rsrp = sp.rsrp,
                        distanceM = sp.taDistanceM,
                    ),
                )
            }
            if (obs.taDistanceM != null || obs.rsrp != null) {
                sights = SitePlacer.add(
                    sights,
                    Sight(
                        cell = defaultCell,
                        lat = obs.phoneLat,
                        lon = obs.phoneLon,
                        rsrp = obs.rsrp,
                        distanceM = obs.taDistanceM,
                    ),
                )
            }
            if (sights.isEmpty()) return null
            return SitePlacer.place(sights)
        }

        /**
         * Places a "?" marker using Efira's [SitePlacer] verbatim when no compatible Anatel site is
         * near the converged position. Requires at least [MIN_UNKNOWN_SAMPLES] spatially separated TA
         * readings and a tight credible radius (<= [UNKNOWN_MAX_RADIUS_M]).
         */
        fun estimateUnknownTower(obs: Observation, precomputedPlace: WorkedOutPlace? = null): UnknownTowerGuess? {
            val timed = obs.history.filter { it.taDistanceM != null }
            if (timed.size < MIN_UNKNOWN_SAMPLES) return null

            val distinct = ArrayList<SpotSample>(timed.size)
            for (sp in timed) {
                if (isFarFromAll(sp.lat, sp.lon, distinct, 120.0)) {
                    distinct.add(sp)
                }
            }
            if (distinct.size < MIN_UNKNOWN_SAMPLES) return null

            val placed = precomputedPlace ?: runSitePlacer(obs) ?: return null
            if (!placed.measured || placed.radiusM > UNKNOWN_MAX_RADIUS_M) return null

            return UnknownTowerGuess(
                lat = placed.lat,
                lon = placed.lon,
                radiusM = placed.radiusM,
                sampleCount = distinct.size,
                entity = obs.entity,
                rat = obs.rat,
            )
        }

        /**
         * Two-step serving tower matcher (pure & unit-testable):
         * 1. If live TA matches (within ±1 TA step) **only 1** tower of the same carrier supporting
         *    the serving RAT, return it immediately with 100% confidence.
         * 2. Otherwise, use Efira's [SitePlacer] verbatim (`SitePlacer.add` + `SitePlacer.place`)
         *    and pick the closest same-carrier Anatel site to its estimated coordinates.
         */
        fun scoreCandidates(
            obs: Observation,
            sites: List<AnatelSite>,
            precomputedPlace: WorkedOutPlace? = null,
        ): List<TowerCandidate> {
            if (sites.isEmpty()) return emptyList()

            val eligible = sites.filter { site ->
                (obs.entity == null || site.entity.equals(obs.entity, ignoreCase = true)) &&
                    site.techInfo(obs.rat) != null
            }
            if (eligible.isEmpty()) return emptyList()

            val primaryCarrier = obs.carriers.firstOrNull { it.isPrimary } ?: obs.carriers.firstOrNull()

            // Check if we have >= 2 spatially separated TA spots so SitePlacer actually triangulates
            // (a single short TA ring of e.g. 200 m would otherwise look "usable" centered on the phone).
            val distinctTimed = ArrayList<SpotSample>()
            for (sp in obs.history) {
                if (sp.taDistanceM != null && isFarFromAll(sp.lat, sp.lon, distinctTimed, MIN_PERSIST_SEPARATION_M)) {
                    distinctTimed.add(sp)
                }
            }
            if (obs.taDistanceM != null && isFarFromAll(obs.phoneLat, obs.phoneLon, distinctTimed, MIN_PERSIST_SEPARATION_M)) {
                distinctTimed.add(SpotSample(obs.phoneLat, obs.phoneLon, obs.taDistanceM, obs.rsrp, 0L, obs.cellId ?: 0L))
            }
            val convergedPlace = if (distinctTimed.size >= 2) {
                (precomputedPlace ?: runSitePlacer(obs))?.takeIf { it.usable }
            } else {
                null
            }

            // Step 1: Unique exact TA match (±1 TA step error) with a single tower from the same carrier
            // (used when multi-point SitePlacer has not yet converged on a distinct 2D position).
            val curTa = obs.taDistanceM
            if (curTa != null && convergedPlace == null) {
                val taStep = obs.taStepM ?: LTE_TA_STEP_M
                val exactMatches = eligible.filter { site ->
                    abs(Geo.distance(obs.phoneLat, obs.phoneLon, site.lat, site.lon) - curTa) <= taStep
                }
                if (exactMatches.size == 1) {
                    val site = exactMatches[0]
                    val distM = Geo.distance(obs.phoneLat, obs.phoneLon, site.lat, site.lon)
                    val bearing = bearingDeg(site.lat, site.lon, obs.phoneLat, obs.phoneLon)
                    val techInfo = site.techInfo(obs.rat)
                    val bestSector = techInfo?.sectors?.minByOrNull { s ->
                        angularDiff(bearing, s.azimuthDeg.toDouble())
                    }
                    val matchedBands = matchedObservedBands(obs, site)
                    return listOf(
                        TowerCandidate(
                            site = site,
                            score = 10.0,
                            confidence = 1.0,
                            distanceM = distM,
                            taDistanceM = curTa,
                            bearingFromTowerDeg = bearing,
                            matchedSector = bestSector,
                            matchedBands = matchedBands,
                            reasons = listOf("Unique ±1 TA match (${distM.toInt()} m vs ${curTa.toInt()} m)"),
                        ),
                    )
                }
            }

            // Step 2: Verbatim Efira SitePlacer -> find the closest Anatel match to its estimated position.
            val placed = convergedPlace ?: return emptyList()

            val maxMatchDist = max(placed.radiusM * 1.5, MAX_PLACED_MATCH_MIN_M).coerceAtMost(MAX_PLACED_MATCH_CAP_M)
            data class PlacedMatch(
                val site: AnatelSite,
                val errFromPlacedM: Double,
                val distFromPhoneM: Double,
                val primaryBandMatches: Boolean,
            )

            val nearby = ArrayList<PlacedMatch>()
            for (site in eligible) {
                val errFromPlaced = Geo.distance(site.lat, site.lon, placed.lat, placed.lon)
                if (errFromPlaced > maxMatchDist) continue
                val distFromPhone = Geo.distance(obs.phoneLat, obs.phoneLon, site.lat, site.lon)
                val bandMatch = primaryCarrier?.band != null &&
                    site.techInfo(obs.rat)?.bands?.any { it.band == primaryCarrier.band } == true
                nearby.add(PlacedMatch(site, errFromPlaced, distFromPhone, bandMatch))
            }
            if (nearby.isEmpty()) return emptyList()

            // Closest Anatel tower to Efira's estimated position first (gentle 30 m band tie-breaker for nearly co-located towers).
            nearby.sortBy { it.errFromPlacedM - if (it.primaryBandMatches) 30.0 else 0.0 }

            val scored = nearby.map { m ->
                val effectiveErr = (m.errFromPlacedM - if (m.primaryBandMatches) 30.0 else 0.0).coerceAtLeast(0.0)
                val score = -(effectiveErr / 100.0)
                val bearing = bearingDeg(m.site.lat, m.site.lon, obs.phoneLat, obs.phoneLon)
                val bestSector = m.site.techInfo(obs.rat)?.sectors?.minByOrNull { s ->
                    angularDiff(bearing, s.azimuthDeg.toDouble())
                }
                val reasons = ArrayList<String>(2)
                reasons.add("Efira estimate ${m.errFromPlacedM.toInt()} m away (±${placed.radiusM.toInt()} m)")
                if (m.primaryBandMatches && primaryCarrier?.band != null) {
                    reasons.add("${formatBandTag(obs.rat, primaryCarrier.band)} match")
                }
                TowerCandidate(
                    site = m.site,
                    score = score,
                    confidence = 0.0,
                    distanceM = m.distFromPhoneM,
                    taDistanceM = curTa,
                    bearingFromTowerDeg = bearing,
                    matchedSector = bestSector,
                    matchedBands = matchedObservedBands(obs, m.site),
                    reasons = reasons,
                )
            }

            val top = scored.first().score
            val exps = scored.map { exp((it.score - top).coerceAtLeast(-20.0)) }
            val sumExp = exps.sum().coerceAtLeast(1e-9)
            return scored.mapIndexed { idx, c ->
                c.copy(confidence = (exps[idx] / sumExp).coerceIn(0.0, 1.0))
            }
        }

        private fun matchedObservedBands(obs: Observation, site: AnatelSite): List<String> {
            val out = ArrayList<String>(obs.carriers.size)
            for (c in obs.carriers) {
                val b = c.band ?: continue
                if (site.techInfo(c.tech)?.bands?.any { it.band == b } == true) {
                    out.add(formatBandTag(c.tech, b))
                }
            }
            return out.distinct()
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
