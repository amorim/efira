package com.efira.app.anatel

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.InputStream

/**
 * Central long-lived facade for the Anatel cell site feature (held by EfiraApp.Services).
 */
class AnatelStore(
    private val context: Context,
    private val scope: CoroutineScope,
) {
    val prefs = AnatelPrefs(context)
    val db = AnatelDb(context)
    val catalog = EquipmentCatalog(context)

    private val _filterOptions = MutableStateFlow(AnatelFilterOptions())
    val filterOptions: StateFlow<AnatelFilterOptions> = _filterOptions.asStateFlow()

    private val _syncProgress = MutableStateFlow(AnatelSyncProgress())
    val syncProgress: StateFlow<AnatelSyncProgress> = _syncProgress.asStateFlow()

    private val _revision = MutableStateFlow(0L)
    val revision: StateFlow<Long> = _revision.asStateFlow()

    private val _equipmentCount = MutableStateFlow(0)
    val equipmentCount: StateFlow<Int> = _equipmentCount.asStateFlow()

    @Volatile
    var pinCache: AnatelPinCache = AnatelPinCache.EMPTY
        private set

    init {
        scope.launch(Dispatchers.IO) {
            catalog.load()
            _equipmentCount.value = catalog.size
            // If bundled equipments.json was updated since last run, re-index existing sites automatically
            if (catalog.size > 0 && prefs.indexedEquipmentCount != catalog.size) {
                val optsBefore = db.queryFilterOptions()
                if (optsBefore.totalSites > 0) {
                    db.reindexEquipment(catalog)
                }
                prefs.indexedEquipmentCount = catalog.size
            }
            _filterOptions.value = db.queryFilterOptions()
            pinCache = AnatelPinCache.loadFrom(db)
            _revision.value = _revision.value + 1L
        }
    }

    fun startSync(ufs: List<String>) {
        if (ufs.isEmpty()) return
        AnatelSyncService.start(context, ufs)
    }

    fun cancelSync() {
        AnatelSyncService.cancel(context)
    }

    internal fun updateSyncProgress(progress: AnatelSyncProgress) {
        _syncProgress.value = progress
    }

    private val dbWriteLock = Any()

    internal fun saveUfSites(uf: String, sites: List<AnatelSite>, refreshCache: Boolean = true) {
        synchronized(dbWriteLock) {
            db.replaceUfSites(uf, sites, catalog)
            _filterOptions.value = db.queryFilterOptions()
            if (refreshCache) {
                pinCache = AnatelPinCache.loadFrom(db)
                _revision.value = _revision.value + 1L
            }
        }
    }

    internal fun refreshPinCache() {
        synchronized(dbWriteLock) {
            _filterOptions.value = db.queryFilterOptions()
            pinCache = AnatelPinCache.loadFrom(db)
            _revision.value = _revision.value + 1L
        }
    }

    fun deleteUf(uf: String) {
        scope.launch(Dispatchers.IO) {
            db.deleteUf(uf)
            _filterOptions.value = db.queryFilterOptions()
            pinCache = AnatelPinCache.loadFrom(db)
            _revision.value = _revision.value + 1L
        }
    }

    fun clearAll() {
        scope.launch(Dispatchers.IO) {
            db.clearAll()
            _filterOptions.value = db.queryFilterOptions()
            pinCache = AnatelPinCache.EMPTY
            _revision.value = _revision.value + 1L
        }
    }

    suspend fun importEquipmentJson(input: InputStream): Int = withContext(Dispatchers.IO) {
        val count = catalog.importJson(input)
        _equipmentCount.value = count
        db.reindexEquipment(catalog)
        _filterOptions.value = db.queryFilterOptions()
        pinCache = AnatelPinCache.loadFrom(db)
        _revision.value = _revision.value + 1L
        count
    }

    suspend fun queryPins(
        minLat: Double,
        maxLat: Double,
        minLon: Double,
        maxLon: Double,
        filter: AnatelFilter,
        sectorTech: AnatelTech?,
    ): List<AnatelSitePin> = withContext(Dispatchers.IO) {
        db.queryPinsInBounds(minLat, maxLat, minLon, maxLon, filter, sectorTech)
    }

    suspend fun queryClusters(
        minLat: Double,
        maxLat: Double,
        minLon: Double,
        maxLon: Double,
        filter: AnatelFilter,
        cellDeg: Double,
    ): List<AnatelClusterCell> = withContext(Dispatchers.IO) {
        db.queryClustersInBounds(minLat, maxLat, minLon, maxLon, filter, cellDeg)
    }

    suspend fun queryCandidates(
        minLat: Double,
        maxLat: Double,
        minLon: Double,
        maxLon: Double,
        entity: String?,
        tech: AnatelTech?,
    ): List<AnatelSite> = withContext(Dispatchers.IO) {
        db.queryCandidatesInBounds(minLat, maxLat, minLon, maxLon, entity, tech)
    }

    suspend fun getSite(stationId: Long): AnatelSite? = withContext(Dispatchers.IO) {
        db.getSite(stationId)
    }

    suspend fun getSitesNear(lat: Double, lon: Double, showInactive: Boolean): List<AnatelSite> = withContext(Dispatchers.IO) {
        db.getSitesNear(lat, lon, showInactive = showInactive)
    }

    suspend fun search(query: String): List<AnatelSearchHit> = withContext(Dispatchers.IO) {
        db.search(query)
    }
}
