package com.efira.app.anatel

import android.util.Log
import com.efira.app.modem.Geo
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.Sight
import com.efira.app.modem.SitePlacer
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
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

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
        val cellId: Long = 0L,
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

        val (taDistM, taStepM, rawTa) = extractTimingAdvance(sim, rat)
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
            pathlossDb = pathlossDb,
            carriers = carriers,
            history = history,
            ranVendor = ranVendor,
            massiveMimoCsi = massiveMimoCsi,
            isNrSa = isNrSa,
            mcc = primary.mcc,
            mnc = primary.mnc,
            cellId = primary.cellId,
            rawTa = rawTa,
            taJustUpdated = taJustUpdated,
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
        val baseObs = extractObservation(state, selectedSim, session, mode) ?: return null
        val taDistM = baseObs.taDistanceM
        val marginM = taDistM?.let { taAnnulusMarginM(it, baseObs.taStepM, baseObs.gpsAccuracyM) }

        // Strict TA requirement: without a valid TA we do not guess a connected tower.
        if (taDistM == null || marginM == null) {
            val sim = state?.let { pickSim(it, selectedSim, mode) }
            val p = sim?.primary?.cell
            val d = sim?.sim?.diag
            Log.d(
                "AnatelEst",
                "NO_TA slot=${baseObs.simSlot} rat=${baseObs.rat} ent=${baseObs.entity} " +
                    "plmn=${p?.mcc}/${p?.mnc} carrier=${sim?.sim?.carrier} " +
                    "diagLteTa=${d?.lteTimingAdvance} diagNrTa=${d?.nrTimingAdvance} " +
                    "cellTa=${p?.timingAdvance} cellTaUs=${p?.timingAdvanceUs}",
            )
            return TowerEstimationResult(
                simSlot = baseObs.simSlot,
                phoneLat = baseObs.phoneLat,
                phoneLon = baseObs.phoneLon,
                taDistanceM = null,
                taUncertaintyM = null,
                servingRat = baseObs.rat,
                servingEntity = baseObs.entity,
                candidates = emptyList(),
                sampleCount = baseObs.history.size,
            )
        }

        // Load persisted SQLite TA measurements for this node/cell and save a new one as soon as TA updates
        // and the phone has moved significantly away from all previously saved measurements.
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
            if (baseObs.taJustUpdated && gpsOk && isFarFromAll(baseObs.phoneLat, baseObs.phoneLon, persistedSpots, MIN_PERSIST_SEPARATION_M)) {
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
                    taStepM = baseObs.taStepM ?: LTE_TA_STEP_M,
                    rsrp = baseObs.rsrp,
                    gpsAccM = baseObs.gpsAccuracyM,
                    recordedAt = nowMs,
                )
                persistedSpots.add(SpotSample(baseObs.phoneLat, baseObs.phoneLon, taDistM, baseObs.rsrp, nowMs, cellId))
            }
        }

        val combinedHistory = mergeSpotHistory(persistedSpots, baseObs.history)
        val obs = baseObs.copy(history = combinedHistory)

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

        // When no compatible Anatel tower is found, check if our spatially-separated TA circles
        // have converged with high confidence (using Efira's SitePlacer) to place a "?" marker.
        val unknownGuess = if (ranked.isEmpty()) {
            estimateUnknownTower(obs)
        } else {
            null
        }

        val topSummary = ranked.take(3).joinToString(" | ") { c ->
            "#${c.site.stationId}(${c.site.entity},d=${c.distanceM.toInt()}m,sc=${"%.2f".format(Locale.ROOT, c.score)},cf=${(c.confidence * 100).toInt()}%,${c.reasons.joinToString(",")})"
        }
        Log.d(
            "AnatelEst",
            "slot=${obs.simSlot} rat=${obs.rat} ent=${obs.entity} ta=${taDistM.toInt()}±${marginM.toInt()}m " +
                "spots=${obs.history.size} vendor=${obs.ranVendor} mMimo=${obs.massiveMimoCsi} sa=${obs.isNrSa} " +
                "dbCand=${candidates.size} ranked=${ranked.size} unknown=${unknownGuess != null} top=[$topSummary]",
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
                // Timing advance in microseconds is round-trip propagation delay; one-way = 150 m/µs.
                return Triple(taUs * 150.0, 150.0, taUs)
            }
        } else if (rat == AnatelTech.GSM) {
            val ta = primary?.timingAdvance
            if (ta != null && ta in 0..63) {
                return Triple(ta * 553.85, 553.85, ta)
            }
        }
        // No stale RACH fallback: when live TA goes stale (displays "-"), return null so no guess is shown.
        return Triple(null, null, null)
    }

    /** Returns true when a valid TA reading just appeared or changed for [key]. */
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
                val bw = c.bandwidthMhz
                val carrier = ObservedCarrier(AnatelTech.LTE, band, dl, bw, isPrimary = c.slot == 0 && primaryRat == AnatelTech.LTE)
                if (out.none { it.tech == carrier.tech && it.band == carrier.band && it.bwMhz == carrier.bwMhz }) {
                    out.add(carrier)
                }
            }
            // 3. Diag NR carriers (SA PCell / NSA PSCell + NR SCells)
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
        const val MIN_PERSIST_SEPARATION_M = 150.0
        private const val MAX_PERSIST_GPS_ACC_M = 60.0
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
         * Efira [SitePlacer]-equivalent log-likelihood evaluated at a candidate tower `(lat, lon)`:
         * - Student's t (df = 3, sigma = max(100m, taStep)) on all TA circles (robust to single stale TA)
         * - Bayesian per-cell RSRP log-distance pathloss (30 dB/decade, marginalizing unknown TX power)
         * - Calm factor `max(1, spots.size / 12)` to prevent correlated tracks from drowning radio metadata
         */
        internal fun efiraSpotLogLikelihood(
            siteLat: Double,
            siteLon: Double,
            spots: List<SpotSample>,
            sigmaTaM: Double,
        ): Double {
            if (spots.isEmpty()) return 0.0
            val calm = max(1.0, spots.size / 12.0)

            // Group RSRP stats per cellId (same math as SitePlacer.Field.likely)
            val cellCount = HashMap<Long, Int>(4)
            val cellSum = HashMap<Long, Double>(4)
            val cellSq = HashMap<Long, Double>(4)

            var out = 0.0
            for (sp in spots) {
                val away = Geo.distance(sp.lat, sp.lon, siteLat, siteLon)
                if (sp.taDistanceM != null) {
                    val off = (away - sp.taDistanceM) / sigmaTaM
                    out -= 2.0 * ln(1.0 + off * off / 3.0)
                }
                if (sp.rsrp != null) {
                    val near = sp.rsrp + 10.0 * RSRP_FALL * log10(max(away, RSRP_NEAREST_M) / 1000.0)
                    val cid = sp.cellId
                    cellCount[cid] = (cellCount[cid] ?: 0) + 1
                    cellSum[cid] = (cellSum[cid] ?: 0.0) + near
                    cellSq[cid] = (cellSq[cid] ?: 0.0) + near * near
                }
            }

            for ((cid, count) in cellCount) {
                val sum = cellSum[cid] ?: 0.0
                val sq = cellSq[cid] ?: 0.0
                val sure = count / RSRP_LEVEL_VAR + 1.0 / RSRP_USUAL_VAR
                val level = (sum / RSRP_LEVEL_VAR + RSRP_USUAL_LEVEL / RSRP_USUAL_VAR) / sure
                out -= ((sq - 2.0 * level * sum + count * level * level) / RSRP_LEVEL_VAR +
                    (level - RSRP_USUAL_LEVEL) * (level - RSRP_USUAL_LEVEL) / RSRP_USUAL_VAR) / 2.0 +
                    ln(sqrt(sure))
            }
            return out / calm
        }

        private const val RSRP_FALL = 3.0
        private const val RSRP_NEAREST_M = 30.0
        private const val RSRP_LEVEL_VAR = 8.0 * 8.0
        private const val RSRP_USUAL_LEVEL = -99.0
        private const val RSRP_USUAL_VAR = 14.0 * 14.0

        /**
         * Uses Efira's [SitePlacer] to trilaterate an unmapped/misplaced tower when no compatible
         * Anatel site exists. Requires at least [MIN_UNKNOWN_SAMPLES] spatially separated TA circles
         * and a high-confidence 80% credible radius (<= [UNKNOWN_MAX_RADIUS_M]).
         */
        fun estimateUnknownTower(obs: Observation): UnknownTowerGuess? {
            val timed = obs.history.filter { it.taDistanceM != null }
            if (timed.size < MIN_UNKNOWN_SAMPLES) return null

            // Select spatially well-separated TA spots so close readings cannot inflate confidence
            val distinct = ArrayList<SpotSample>(timed.size)
            for (sp in timed) {
                if (isFarFromAll(sp.lat, sp.lon, distinct, MIN_PERSIST_SEPARATION_M * 0.8)) {
                    distinct.add(sp)
                }
            }
            if (distinct.size < MIN_UNKNOWN_SAMPLES) return null

            val defaultCell = obs.cellId ?: 1L
            val sights = distinct.map { sp ->
                Sight(
                    cell = if (sp.cellId != 0L) sp.cellId else defaultCell,
                    lat = sp.lat,
                    lon = sp.lon,
                    rsrp = sp.rsrp,
                    distanceM = sp.taDistanceM,
                )
            }
            val placed = SitePlacer.place(sights) ?: return null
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

        /** Computes the allowed TA annulus tolerance margin (± metres around TA distance). */
        fun taAnnulusMarginM(taDistanceM: Double, taStepM: Double?, gpsAccuracyM: Double?): Double {
            val stepMargin = max((taStepM ?: LTE_TA_STEP_M) * 2.5, 220.0)
            val gpsMargin = (gpsAccuracyM ?: 0.0).coerceIn(0.0, 200.0)
            val relMargin = taDistanceM * 0.08
            return stepMargin + gpsMargin + relMargin
        }

        /**
         * Hybrid Efira SitePlacer + Anatel radio-fingerprint scoring function (unit-testable).
         * Combines:
         * 1. Efira's Student-t TA ring + Bayesian per-cell RSRP pathloss log-likelihood across all spots
         * 2. Efira's 2D [SitePlacer] posterior gate when multi-point trilateration has converged
         * 3. Anatel PLMN/operator, band/DL/BW, CA/NSA, sector back-lobe veto, SIB vendor, and Massive MIMO
         */
        fun scoreCandidates(obs: Observation, sites: List<AnatelSite>): List<TowerCandidate> {
            val curTa = obs.taDistanceM ?: return emptyList()
            if (sites.isEmpty()) return emptyList()

            val marginM = taAnnulusMarginM(curTa, obs.taStepM, obs.gpsAccuracyM)
            val primaryCarrier = obs.carriers.firstOrNull { it.isPrimary } ?: obs.carriers.firstOrNull()
            val secondaryCarriers = obs.carriers.filter { it !== primaryCarrier }
            val sigmaTa = max(obs.taStepM ?: LTE_TA_STEP_M, obs.gpsAccuracyM ?: 0.0).coerceAtLeast(100.0)

            // Ensure current live reading is included in the spot list evaluated by Efira's likelihood model
            val allSpots = ArrayList<SpotSample>(obs.history.size + 1)
            allSpots.addAll(obs.history)
            val curSpot = SpotSample(obs.phoneLat, obs.phoneLon, curTa, obs.rsrp, 0L, obs.cellId ?: 0L)
            if (allSpots.none { Geo.distance(it.lat, it.lon, curSpot.lat, curSpot.lon) < 15.0 && it.taDistanceM != null }) {
                allSpots.add(curSpot)
            }
            val timedSpots = allSpots.filter { it.taDistanceM != null }

            // Run Efira's 2D SitePlacer when we have >= 2 spatially separated TA circles
            val placed = if (timedSpots.size >= 2) {
                val defaultCell = obs.cellId ?: 1L
                val sights = allSpots.map { sp ->
                    Sight(
                        cell = if (sp.cellId != 0L) sp.cellId else defaultCell,
                        lat = sp.lat,
                        lon = sp.lon,
                        rsrp = sp.rsrp,
                        distanceM = sp.taDistanceM,
                    )
                }
                SitePlacer.place(sights)
            } else {
                null
            }
            val convergedPlace = placed?.takeIf { it.usable }

            val scored = ArrayList<TowerCandidate>(sites.size)
            for (site in sites) {
                val distM = Geo.distance(obs.phoneLat, obs.phoneLon, site.lat, site.lon)
                // Hard TA annulus gate on current live TA (relaxed slightly if SitePlacer already converged tightly)
                val gateMargin = if (convergedPlace != null) marginM * 1.35 else marginM
                if (abs(distM - curTa) > gateMargin) continue

                // If Efira's SitePlacer converged tightly, reject Anatel sites far outside its credible disk
                // so a missing/misplaced tower cleanly falls through to the "?" unknown tower marker.
                if (convergedPlace != null) {
                    val errFromPlaced = Geo.distance(site.lat, site.lon, convergedPlace.lat, convergedPlace.lon)
                    val maxPlacedErr = max(convergedPlace.radiusM * 1.6, 550.0)
                    if (errFromPlaced > maxPlacedErr) continue
                } else if (timedSpots.size >= 2) {
                    // Reject towers wildly inconsistent with multi-point TA track
                    val medianErr = timedSpots.map { sp ->
                        abs(Geo.distance(sp.lat, sp.lon, site.lat, site.lon) - sp.taDistanceM!!)
                    }.sorted().let { it[it.size / 2] }
                    if (medianErr > marginM * 1.35) continue
                }

                // Require operator match when serving operator is known
                if (obs.entity != null && !site.entity.equals(obs.entity, ignoreCase = true)) continue

                val bearingTowerToPhone = bearingDeg(site.lat, site.lon, obs.phoneLat, obs.phoneLon)
                val techInfo = site.techInfo(obs.rat) ?: continue

                var logScore = 0.0
                val reasons = ArrayList<String>(6)
                val matchedBands = ArrayList<String>(4)

                // 1. Efira SitePlacer likelihood (Student-t TA rings + Bayesian per-cell RSRP pathloss)
                logScore += efiraSpotLogLikelihood(site.lat, site.lon, allSpots, sigmaTa)
                if (convergedPlace != null) {
                    val errFromPlaced = Geo.distance(site.lat, site.lon, convergedPlace.lat, convergedPlace.lon)
                    reasons.add("TA+RSRP fit ${errFromPlaced.toInt()} m (${timedSpots.size} pts)")
                } else {
                    reasons.add("TA ~${curTa.toInt()} m (tower ${distM.toInt()} m)")
                }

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
