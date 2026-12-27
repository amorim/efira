package com.efira.app.anatel.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.efira.app.anatel.AnatelFilter
import com.efira.app.anatel.AnatelSite
import com.efira.app.anatel.AnatelStore
import com.efira.app.anatel.AnatelTapResult
import com.efira.app.anatel.AnatelTech
import com.efira.app.anatel.EstimationMode
import com.efira.app.anatel.TowerEstimationResult
import com.efira.app.anatel.TowerEstimator
import com.efira.app.map.MapEngine
import com.efira.app.modem.log.ModemSession
import com.efira.app.modem.ModemState
import com.efira.app.modem.ResolvedSim
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Self-contained UI & MapLibre state controller for Anatel towers so `ModemMapPage.kt`
 * only needs minimal 1-line hooks (keeping upstream merges clean).
 */
@Stable
class AnatelMapController(
    val store: AnatelStore,
    private val engine: MapEngine,
) {
    var filterSheetOpen by mutableStateOf(false)
    var syncSheetOpen by mutableStateOf(false)
    var openedSites by mutableStateOf<List<AnatelSite>>(emptyList())
    var openedStationId by mutableStateOf<Long?>(null)
    var selectedTech by mutableStateOf<AnatelTech?>(null)
    var cardCollapsed by mutableStateOf(false)
    var estimation by mutableStateOf<TowerEstimationResult?>(null)

    val hasCardOpen: Boolean get() = openedSites.isNotEmpty()
    val selectedSite: AnatelSite?
        get() = openedSites.firstOrNull { it.stationId == openedStationId } ?: openedSites.firstOrNull()

    fun closeCard() {
        openedSites = emptyList()
        openedStationId = null
        selectedTech = null
        cardCollapsed = false
        engine.setAnatelSelected(null)
    }

    fun selectSite(site: AnatelSite) {
        if (openedSites.none { it.stationId == site.stationId }) {
            openedSites = listOf(site)
        }
        openedStationId = site.stationId
        cardCollapsed = false
        engine.setAnatelSelected(site)
    }

    fun defaultTechFor(site: AnatelSite): AnatelTech? =
        site.greatestTech ?: site.techs.firstOrNull()?.tech?.let(AnatelTech::fromCode)
}

@Composable
fun rememberAnatelMapController(
    store: AnatelStore,
    engine: MapEngine,
    modemState: ModemState?,
    selectedSim: ResolvedSim?,
    modemSession: ModemSession?,
    onSiteOpened: () -> Unit = {},
): AnatelMapController {
    val controller = remember(store, engine) { AnatelMapController(store, engine) }
    val estimator = remember { TowerEstimator() }
    val scope = rememberCoroutineScope()

    val enabled by store.prefs.enabled.collectAsStateWithLifecycle()
    val filter by store.prefs.filter.collectAsStateWithLifecycle()
    val estimationMode by store.prefs.estimationMode.collectAsStateWithLifecycle()
    val showTaRing by store.prefs.showTaRing.collectAsStateWithLifecycle()
    val showLowAccuracy by store.prefs.showLowAccuracyMatches.collectAsStateWithLifecycle()
    val revision by store.revision.collectAsStateWithLifecycle()

    var cameraTick by remember { mutableLongStateOf(0L) }
    val lastQuery = remember { arrayOfNulls<QueryKey>(1) }
    DisposableEffect(engine) {
        var anchorZoom = Double.NaN
        var troughZoom = Double.NaN
        val frameListener: () -> Unit = {
            cameraTick++
            val z = engine.zoom
            engine.onAnatelCameraZoom(z)
            if (anchorZoom.isNaN()) {
                anchorZoom = z
                troughZoom = z
            } else {
                if (z > anchorZoom) anchorZoom = z
                if (z < troughZoom) troughZoom = z
                if (z < anchorZoom - 0.04) {
                    // User just started pinching / zooming out: fade out cluster text & white icons immediately
                    engine.setAnatelZoomingOut(true)
                    troughZoom = z
                } else if (z > troughZoom + 0.04) {
                    // User reversed direction and is zooming in
                    engine.setAnatelZoomingOut(false)
                    anchorZoom = z
                }
            }
        }
        val idleListener: () -> Unit = {
            val z = engine.zoom
            anchorZoom = z
            troughZoom = z
            val curBucket = kotlin.math.floor(z * 2.0).toInt()
            // Only un-hide here if no re-clustering is pending; otherwise setViewportData will un-hide once settled
            if (lastQuery[0]?.zoomBucket == curBucket) {
                engine.setAnatelZoomingOut(false)
            }
        }
        val gestureListener: () -> Unit = {
            if (controller.hasCardOpen && !controller.cardCollapsed) {
                controller.cardCollapsed = true
            }
        }
        engine.addFrameListener(frameListener)
        engine.addIdleListener(idleListener)
        engine.addGestureListener(gestureListener)
        engine.onAnatelTap = { tap ->
            when (tap) {
                is AnatelTapResult.Cluster -> {
                    engine.flyTo(tap.lat, tap.lon, zoom = tap.zoom, durationMs = 520)
                }
                is AnatelTapResult.Site -> {
                    scope.launch {
                        // Load all overlapping/touching dots inside the tap hit-box (ordered closest-first),
                        // plus any exact co-located stations from SQLite.
                        val hitSites = tap.nearbyStationIds.mapNotNull { id -> store.getSite(id) }
                        val nearby = store.getSitesNear(tap.lat, tap.lon, store.prefs.filter.value.showInactive)
                        val combined = LinkedHashMap<Long, AnatelSite>()
                        for (s in hitSites) combined[s.stationId] = s
                        for (s in nearby) combined.putIfAbsent(s.stationId, s)
                        if (tap.stationId !in combined) {
                            store.getSite(tap.stationId)?.let { combined[it.stationId] = it }
                        }
                        val resolved = combined.values.toList()
                        if (resolved.isNotEmpty()) {
                            onSiteOpened()
                            controller.openedSites = resolved
                            controller.openedStationId = tap.stationId
                            controller.cardCollapsed = false
                            val picked = resolved.firstOrNull { it.stationId == tap.stationId } ?: resolved.first()
                            engine.setAnatelSelected(picked)
                        }
                    }
                }
            }
        }
        onDispose {
            engine.removeFrameListener(frameListener)
            engine.removeIdleListener(idleListener)
            engine.removeGestureListener(gestureListener)
            engine.onAnatelTap = null
        }
    }

    // Resolve serving RAT for selected SIM
    val servingRat = remember(selectedSim, modemState) {
        val sim = selectedSim ?: modemState?.sims?.firstOrNull { it.primary != null }
        sim?.primary?.cell?.rat?.let(TowerEstimator::ratToAnatelTech)
    }

    // Reset selected sector tech whenever a different site is opened/switched:
    // always open on the site's best available technology (5G NR > LTE > WCDMA > GSM > CDMA).
    LaunchedEffect(controller.selectedSite?.stationId) {
        val site = controller.selectedSite
        controller.selectedTech = site?.let { controller.defaultTechFor(it) }
    }

    // Instant (< 2 ms) in-memory viewport clustering / pin lookup from AnatelPinCache
    LaunchedEffect(enabled, filter, revision, cameraTick) {
        if (!enabled) {
            lastQuery[0] = null
            engine.clearAnatel()
            controller.closeCard()
            controller.estimation = null
            return@LaunchedEffect
        }
        delay(55)
        val bounds = engine.visibleBounds() ?: return@LaunchedEffect
        val zoom = engine.zoom
        // visibleBounds() returns [west, south, east, north] = [minLon, minLat, maxLon, maxLat]
        val visMinLat = bounds[1]
        val visMaxLat = bounds[3]
        val visMinLon = bounds[0]
        val visMaxLon = bounds[2]
        // Quantize zoom in 0.5-zoom steps so clusters split/merge smoothly as you zoom
        val zoomBucket = kotlin.math.floor(zoom * 2.0).toInt()
        val gridMode = zoom < 12.0

        val prev = lastQuery[0]
        if (prev != null &&
            prev.gridMode == gridMode &&
            prev.zoomBucket == zoomBucket &&
            prev.filter == filter &&
            prev.revision == revision &&
            visMinLat >= prev.minLat && visMaxLat <= prev.maxLat &&
            visMinLon >= prev.minLon && visMaxLon <= prev.maxLon
        ) {
            return@LaunchedEffect
        }

        val latPad = (visMaxLat - visMinLat).coerceAtLeast(0.015) * 0.28
        val lonPad = (visMaxLon - visMinLon).coerceAtLeast(0.015) * 0.28
        val qMinLat = if (zoom < 5.5) -36.0 else (visMinLat - latPad).coerceAtLeast(-36.0)
        val qMaxLat = if (zoom < 5.5) 7.0 else (visMaxLat + latPad).coerceAtMost(7.0)
        val qMinLon = if (zoom < 5.5) -76.0 else (visMinLon - lonPad).coerceAtLeast(-76.0)
        val qMaxLon = if (zoom < 5.5) -30.0 else (visMaxLon + lonPad).coerceAtMost(-30.0)

        val cache = store.pinCache
        val data = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            cache.queryViewport(
                minLat = qMinLat,
                maxLat = qMaxLat,
                minLon = qMinLon,
                maxLon = qMaxLon,
                zoom = if (gridMode) zoomBucket / 2.0 else zoom,
                filter = filter,
            )
        }
        val zoomChanged = prev != null && (prev.zoomBucket != zoomBucket || prev.gridMode != gridMode)
        val zoomingOut = prev != null && zoomBucket < prev.zoomBucket
        lastQuery[0] = QueryKey(qMinLat, qMaxLat, qMinLon, qMaxLon, gridMode, zoomBucket, filter, revision)
        engine.setAnatelViewport(data, zoom, bounds, zoomChanged, zoomingOut)
    }

    // Serving tower estimation loop for the selected SIM (strict live TA annulus + ambiguity gate)
    LaunchedEffect(enabled, estimationMode, showTaRing, showLowAccuracy, revision, selectedSim?.sim?.slot, modemState?.takenAt) {
        if (!enabled || estimationMode == EstimationMode.OFF) {
            controller.estimation = null
            engine.setAnatelEstimation(null, showTaRing, showLowAccuracy)
            return@LaunchedEffect
        }
        val result = estimator.estimate(store, modemState, selectedSim, modemSession, estimationMode)
        controller.estimation = result
        engine.setAnatelEstimation(result, showTaRing, showLowAccuracy)
    }

    // Focused sector petals: only for the user-highlighted site using its active card technology
    LaunchedEffect(enabled, controller.selectedSite, controller.selectedTech) {
        if (!enabled) return@LaunchedEffect
        engine.setAnatelFocusSectors(
            selected = controller.selectedSite,
            selectedTech = controller.selectedTech,
            connected = null,
            connectedTech = null,
        )
    }

    // Pan & zoom selected site into the unobstructed area above AnatelSiteCard (once card updates map padding)
    LaunchedEffect(controller.selectedSite?.stationId) {
        val site = controller.selectedSite ?: return@LaunchedEffect
        delay(120)
        engine.flyTo(site.lat, site.lon, minZoom = 15.0, durationMs = 420)
    }

    return controller
}

/** Hosts the Anatel Filter/Search and Sync modal sheets. */
@Composable
fun AnatelSheets(
    controller: AnatelMapController,
    engine: MapEngine,
    modemState: ModemState?,
) {
    val scope = rememberCoroutineScope()
    AnatelFilterSheet(
        visible = controller.filterSheetOpen,
        store = controller.store,
        onSelectSearchHit = { hit ->
            val targetZoom = if (hit.stationId != null) 15.5 else 12.0
            engine.flyTo(hit.lat, hit.lon, zoom = targetZoom)
            hit.stationId?.let { id ->
                scope.launch {
                    controller.store.getSite(id)?.let { controller.selectSite(it) }
                }
            }
        },
        onDismiss = { controller.filterSheetOpen = false },
    )
    AnatelSyncSheet(
        visible = controller.syncSheetOpen,
        store = controller.store,
        phoneLocation = modemState?.location,
        onDismiss = { controller.syncSheetOpen = false },
    )
}

private data class QueryKey(
    val minLat: Double,
    val maxLat: Double,
    val minLon: Double,
    val maxLon: Double,
    val gridMode: Boolean,
    val zoomBucket: Int,
    val filter: AnatelFilter,
    val revision: Long,
)
