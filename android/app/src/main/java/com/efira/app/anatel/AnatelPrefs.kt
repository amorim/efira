package com.efira.app.anatel

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Feature-local preferences ("anatel_sites") so we do not touch core/Settings.kt.
 */
class AnatelPrefs(context: Context) {
    private val prefs: SharedPreferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _enabled = MutableStateFlow(prefs.getBoolean(KEY_ENABLED, false))
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val _sectorTech = MutableStateFlow(
        runCatching { SectorTechMode.valueOf(prefs.getString(KEY_SECTOR_TECH, SectorTechMode.AUTO.name) ?: SectorTechMode.AUTO.name) }
            .getOrDefault(SectorTechMode.AUTO),
    )
    val sectorTech: StateFlow<SectorTechMode> = _sectorTech.asStateFlow()

    private val _estimationMode = MutableStateFlow(
        runCatching { EstimationMode.valueOf(prefs.getString(KEY_ESTIMATION, EstimationMode.AUTO.name) ?: EstimationMode.AUTO.name) }
            .getOrDefault(EstimationMode.AUTO),
    )
    val estimationMode: StateFlow<EstimationMode> = _estimationMode.asStateFlow()

    private val _showTaRing = MutableStateFlow(prefs.getBoolean(KEY_TA_RING, true))
    val showTaRing: StateFlow<Boolean> = _showTaRing.asStateFlow()

    private val _showLowAccuracyMatches = MutableStateFlow(prefs.getBoolean(KEY_LOW_ACCURACY, false))
    val showLowAccuracyMatches: StateFlow<Boolean> = _showLowAccuracyMatches.asStateFlow()

    private val _filter = MutableStateFlow(loadFilter())
    val filter: StateFlow<AnatelFilter> = _filter.asStateFlow()

    private val _autoUpdateInterval = MutableStateFlow(
        runCatching {
            AnatelAutoUpdateInterval.valueOf(
                prefs.getString(KEY_AUTO_UPDATE, AnatelAutoUpdateInterval.WEEKLY.name)
                    ?: AnatelAutoUpdateInterval.WEEKLY.name,
            )
        }.getOrDefault(AnatelAutoUpdateInterval.WEEKLY),
    )
    val autoUpdateInterval: StateFlow<AnatelAutoUpdateInterval> = _autoUpdateInterval.asStateFlow()

    fun setEnabled(value: Boolean) {
        _enabled.value = value
        prefs.edit().putBoolean(KEY_ENABLED, value).apply()
    }

    fun setSectorTech(mode: SectorTechMode) {
        _sectorTech.value = mode
        prefs.edit().putString(KEY_SECTOR_TECH, mode.name).apply()
    }

    fun setEstimationMode(mode: EstimationMode) {
        _estimationMode.value = mode
        prefs.edit().putString(KEY_ESTIMATION, mode.name).apply()
    }

    fun setShowTaRing(value: Boolean) {
        _showTaRing.value = value
        prefs.edit().putBoolean(KEY_TA_RING, value).apply()
    }

    fun setShowLowAccuracyMatches(value: Boolean) {
        _showLowAccuracyMatches.value = value
        prefs.edit().putBoolean(KEY_LOW_ACCURACY, value).apply()
    }

    fun setFilter(value: AnatelFilter) {
        _filter.value = value
        prefs.edit().putString(KEY_FILTER, value.toJsonString()).apply()
    }

    fun resetFilter() = setFilter(AnatelFilter())

    fun setAutoUpdateInterval(value: AnatelAutoUpdateInterval) {
        _autoUpdateInterval.value = value
        prefs.edit().putString(KEY_AUTO_UPDATE, value.name).apply()
    }

    var lastCacheGeneratedAtSec: Long
        get() = prefs.getLong(KEY_CACHE_GEN_AT, 0L)
        set(value) = prefs.edit().putLong(KEY_CACHE_GEN_AT, value).apply()

    var lastCacheUpdatedMs: Long
        get() = prefs.getLong(KEY_CACHE_UPDATED_MS, 0L)
        set(value) = prefs.edit().putLong(KEY_CACHE_UPDATED_MS, value).apply()

    var lastCacheCheckMs: Long
        get() = prefs.getLong(KEY_CACHE_CHECK_MS, 0L)
        set(value) = prefs.edit().putLong(KEY_CACHE_CHECK_MS, value).apply()

    var indexedEquipmentCount: Int
        get() = prefs.getInt(KEY_INDEXED_EQ_COUNT, -1)
        set(value) = prefs.edit().putInt(KEY_INDEXED_EQ_COUNT, value).apply()

    private fun loadFilter(): AnatelFilter {
        val raw = prefs.getString(KEY_FILTER, null) ?: return AnatelFilter()
        return runCatching { AnatelFilter.fromJsonString(raw) }.getOrDefault(AnatelFilter())
    }

    companion object {
        private const val PREFS_NAME = "anatel_sites"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_SECTOR_TECH = "sector_tech"
        private const val KEY_ESTIMATION = "estimation_mode"
        private const val KEY_TA_RING = "show_ta_ring"
        private const val KEY_LOW_ACCURACY = "show_low_accuracy"
        private const val KEY_FILTER = "filter_json"
        private const val KEY_INDEXED_EQ_COUNT = "indexed_eq_count"
        private const val KEY_AUTO_UPDATE = "auto_update_interval"
        private const val KEY_CACHE_GEN_AT = "cache_generated_at_sec"
        private const val KEY_CACHE_UPDATED_MS = "cache_updated_ms"
        private const val KEY_CACHE_CHECK_MS = "cache_check_ms"
    }
}
