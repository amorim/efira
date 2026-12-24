package com.efira.app.anatel

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean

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

    private val dbWriteLock = Any()
    private val downloadCancelled = AtomicBoolean(false)
    private var downloadJob: Job? = null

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

            // Check scheduled auto-update after a short startup delay
            delay(10_000L)
            maybeAutoUpdateCache()
        }
    }

    /** Checks auto-update schedule (Daily / Weekly / Never) and downloads a newer cache if due. */
    private fun maybeAutoUpdateCache() {
        val interval = prefs.autoUpdateInterval.value
        if (interval == AnatelAutoUpdateInterval.NEVER) return
        if (!prefs.enabled.value && _filterOptions.value.totalSites == 0) return
        val now = System.currentTimeMillis()
        val lastCheck = prefs.lastCacheCheckMs
        if (lastCheck > 0L && now - lastCheck < interval.intervalMs) return
        if (!hasValidatedInternet()) return
        downloadPreloadedCache(force = false)
    }

    /**
     * Downloads and imports the preloaded all-Brazil Anatel binary cache from GitHub Releases.
     * When [force] is false (auto-update), skips downloading if the remote cache is not newer.
     */
    fun downloadPreloadedCache(force: Boolean = true) {
        if (downloadJob?.isActive == true) return
        downloadCancelled.set(false)
        downloadJob = scope.launch(Dispatchers.IO) {
            val updater = AnatelCacheUpdater(context)
            try {
                if (force) {
                    _syncProgress.value = AnatelSyncProgress(
                        running = true,
                        phase = "Checking latest Anatel cache…",
                    )
                }
                val manifest = updater.fetchManifest()
                prefs.lastCacheCheckMs = System.currentTimeMillis()

                if (!force &&
                    manifest.generatedAtSec > 0L &&
                    manifest.generatedAtSec <= prefs.lastCacheGeneratedAtSec &&
                    _filterOptions.value.totalSites > 0
                ) {
                    return@launch
                }

                _syncProgress.value = AnatelSyncProgress(
                    running = true,
                    phase = "Downloading Anatel cache…",
                    totalBytes = manifest.size,
                )

                val binFile = updater.downloadVerifiedArchive(
                    manifest = manifest,
                    listener = object : AnatelCacheUpdater.Listener {
                        override fun onPhase(phase: String, downloadedBytes: Long, totalBytes: Long, processedSites: Int) {
                            _syncProgress.value = AnatelSyncProgress(
                                running = true,
                                phase = phase,
                                downloadedBytes = downloadedBytes,
                                totalBytes = totalBytes,
                                processedSites = processedSites,
                            )
                        }

                        override fun isCancelled(): Boolean = downloadCancelled.get()
                    },
                )

                val (header, insertedCount) = try {
                    if (downloadCancelled.get()) throw CancellationException("Cancelled")
                    _syncProgress.value = AnatelSyncProgress(
                        running = true,
                        phase = "Importing ${manifest.siteCount} sites…",
                    )

                    synchronized(dbWriteLock) {
                        var totalExpected = manifest.siteCount
                        val result = db.replaceAllSitesStreaming(
                            catalog = catalog,
                            streamSites = { onSite ->
                                binFile.inputStream().use { input ->
                                    var seen = 0
                                    AnatelBinaryCodec.decodeXzStream(
                                        input = input,
                                        onHeader = { h -> totalExpected = h.siteCount },
                                        onSite = { site ->
                                            seen++
                                            if ((seen and 0xFF) == 0 && downloadCancelled.get()) {
                                                throw CancellationException("Cancelled")
                                            }
                                            onSite(site)
                                        },
                                    )
                                }
                            },
                            onProgress = { done, _ ->
                                val tot = totalExpected.coerceAtLeast(done)
                                _syncProgress.value = AnatelSyncProgress(
                                    running = true,
                                    phase = "Importing $done / $tot sites…",
                                    downloadedBytes = done.toLong(),
                                    totalBytes = tot.toLong(),
                                    processedSites = done,
                                )
                            },
                        )
                        prefs.lastCacheGeneratedAtSec = result.first.generatedAtSec
                        prefs.lastCacheUpdatedMs = System.currentTimeMillis()
                        prefs.indexedEquipmentCount = catalog.size
                        _filterOptions.value = db.queryFilterOptions()
                        pinCache = AnatelPinCache.loadFrom(db)
                        _revision.value = _revision.value + 1L
                        result
                    }
                } finally {
                    binFile.delete()
                }

                _syncProgress.value = AnatelSyncProgress(
                    running = false,
                    processedSites = insertedCount,
                    phase = "Updated ($insertedCount sites)",
                )
            } catch (_: CancellationException) {
                _syncProgress.value = AnatelSyncProgress(
                    running = false,
                    cancelled = true,
                    phase = "Cancelled",
                )
            } catch (t: Throwable) {
                Log.w("AnatelCache", "Preloaded cache update failed", t)
                if (force) {
                    _syncProgress.value = AnatelSyncProgress(
                        running = false,
                        error = t.message ?: t.javaClass.simpleName,
                        phase = "Update failed",
                    )
                } else {
                    _syncProgress.value = AnatelSyncProgress(running = false)
                }
            }
        }
    }

    fun cancelSync() {
        downloadCancelled.set(true)
        downloadJob?.cancel()
    }

    fun clearAll() {
        scope.launch(Dispatchers.IO) {
            synchronized(dbWriteLock) {
                db.clearAll()
                prefs.lastCacheGeneratedAtSec = 0L
                prefs.lastCacheUpdatedMs = 0L
                _filterOptions.value = db.queryFilterOptions()
                pinCache = AnatelPinCache.EMPTY
                _revision.value = _revision.value + 1L
            }
        }
    }

    suspend fun importEquipmentJson(input: InputStream): Int = withContext(Dispatchers.IO) {
        val count = catalog.importJson(input)
        _equipmentCount.value = count
        synchronized(dbWriteLock) {
            db.reindexEquipment(catalog)
            prefs.indexedEquipmentCount = count
            _filterOptions.value = db.queryFilterOptions()
            pinCache = AnatelPinCache.loadFrom(db)
            _revision.value = _revision.value + 1L
        }
        count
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

    suspend fun queryTaMeasurements(
        mcc: String,
        mnc: String,
        rat: String,
        nodeId: Long,
    ): List<AnatelDb.TaMeasurementRow> = withContext(Dispatchers.IO) {
        db.queryTaMeasurements(mcc, mnc, rat, nodeId)
    }

    suspend fun recordTaMeasurement(
        mcc: String,
        mnc: String,
        rat: String,
        cellId: Long,
        nodeId: Long,
        lat: Double,
        lon: Double,
        taDistM: Double,
        taStepM: Double,
        rsrp: Double?,
        gpsAccM: Double?,
        recordedAt: Long,
    ) = withContext(Dispatchers.IO) {
        db.insertTaMeasurement(
            mcc = mcc,
            mnc = mnc,
            rat = rat,
            cellId = cellId,
            nodeId = nodeId,
            lat = lat,
            lon = lon,
            taDistM = taDistM,
            taStepM = taStepM,
            rsrp = rsrp,
            gpsAccM = gpsAccM,
            recordedAt = recordedAt,
        )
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

    private fun hasValidatedInternet(): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }
}
