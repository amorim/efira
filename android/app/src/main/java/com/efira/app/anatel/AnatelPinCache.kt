package com.efira.app.anatel

import java.util.Locale
import kotlin.math.floor
import kotlin.math.pow

/**
 * Ultra-compact, primitive Structure-of-Arrays (SoA) in-memory cache of all synced Anatel sites.
 *
 * Holds ~120,000 sites in ~4.5 MB of RAM (loaded on a background thread at app startup) so
 * viewport filtering and spatial-grid clustering run in < 2 ms with zero SQLite latency during
 * map pan/zoom. Full station details (sectors, merged carriers, address) are fetched from SQLite
 * only when the user taps a site.
 */
class AnatelPinCache private constructor(
    val count: Int,
    private val stationIds: LongArray,
    private val lats: FloatArray,
    private val lons: FloatArray,
    private val entityIds: ShortArray,
    private val techMasks: ByteArray,
    private val bandMasks: LongArray,
    private val vendorMasks: LongArray,
    private val flags: ByteArray,
    private val entityNames: Array<String>,
    private val entityIndex: Map<String, Int>,
    private val bandIndex: Map<String, Int>,
    private val vendorIndex: Map<String, Int>,
) {
    /** Output of an in-memory viewport query: either clusters or individual site pins. */
    sealed interface ViewportData {
        data class Clusters(val items: List<AnatelClusterCell>) : ViewportData
        data class Pins(val items: List<AnatelSitePin>) : ViewportData
    }

    /**
     * Queries the visible viewport in < 2 ms.
     * - Below [clusterBelowZoom]: clusters all matching sites in the viewport into spatial grid cells.
     * - At/above [clusterBelowZoom]: returns individual site pins (or falls back to fine clustering if > [maxUnclusteredPins]).
     */
    fun queryViewport(
        minLat: Double,
        maxLat: Double,
        minLon: Double,
        maxLon: Double,
        zoom: Double,
        filter: AnatelFilter,
        clusterBelowZoom: Double = 12.0,
        maxUnclusteredPins: Int = 2_500,
    ): ViewportData {
        if (count == 0) return ViewportData.Pins(emptyList())

        val fMinLat = minLat.toFloat()
        val fMaxLat = maxLat.toFloat()
        val fMinLon = minLon.toFloat()
        val fMaxLon = maxLon.toFloat()

        // Precompute fast filter masks once per query
        val showInactive = filter.showInactive
        val massiveOnly = filter.massiveMimoOnly
        val showSei = filter.showSei
        val seiOnly = filter.seiOnly

        val hasEntityFilter = filter.entities.isNotEmpty()
        val allowedEntities: BooleanArray? = if (hasEntityFilter) {
            BooleanArray(entityNames.size).also { arr ->
                for (e in filter.entities) entityIndex[e]?.let { arr[it] = true }
            }
        } else null

        var reqTechMask = 0
        if (filter.techs.isNotEmpty()) {
            for (t in filter.techs) AnatelTech.fromCode(t)?.let { reqTechMask = reqTechMask or it.bit }
            if (reqTechMask == 0) return ViewportData.Pins(emptyList())
        }

        var reqBandMask = 0L
        if (filter.bands.isNotEmpty()) {
            for (b in filter.bands) {
                val clean = if (b == "7P") "7" else b
                bandIndex[clean]?.let { if (it < 64) reqBandMask = reqBandMask or (1L shl it) }
            }
            if (reqBandMask == 0L) return ViewportData.Pins(emptyList())
        }

        var reqVendorMask = 0L
        if (filter.vendors.isNotEmpty()) {
            for (v in filter.vendors) {
                vendorIndex[v]?.let { if (it < 64) reqVendorMask = reqVendorMask or (1L shl it) }
            }
            if (reqVendorMask == 0L) return ViewportData.Pins(emptyList())
        }

        var reqNrFlag = 0
        if (filter.nrModes.isNotEmpty()) {
            for (m in filter.nrModes) {
                if (m.contains("SA", ignoreCase = true) && !m.equals("NSA", ignoreCase = true)) reqNrFlag = reqNrFlag or FLAG_NR_SA
                if (m.contains("NSA", ignoreCase = true)) reqNrFlag = reqNrFlag or FLAG_NR_NSA
            }
            if (reqNrFlag == 0) return ViewportData.Pins(emptyList())
        }

        fun matches(i: Int): Boolean {
            val lat = lats[i]
            if (lat < fMinLat || lat > fMaxLat) return false
            val lon = lons[i]
            if (lon < fMinLon || lon > fMaxLon) return false

            val fl = flags[i].toInt()
            if (!showInactive && (fl and FLAG_ACTIVE) == 0) return false
            val isSei = (fl and FLAG_SEI) != 0
            val isSeiUpgrade = (fl and FLAG_SEI_UPGRADE) != 0
            if (seiOnly && !isSei) return false
            if (!showSei && isSei && !isSeiUpgrade) return false
            if (massiveOnly && (fl and FLAG_MASSIVE_MIMO) == 0) return false
            if (allowedEntities != null && !allowedEntities[entityIds[i].toInt()]) return false
            if (reqTechMask != 0 && (techMasks[i].toInt() and reqTechMask) == 0) return false
            if (reqBandMask != 0L && (bandMasks[i] and reqBandMask) == 0L) return false
            if (reqVendorMask != 0L && (vendorMasks[i] and reqVendorMask) == 0L) return false
            if (reqNrFlag != 0 && (fl and reqNrFlag) == 0) return false
            return true
        }

        if (zoom >= clusterBelowZoom) {
            val pins = ArrayList<AnatelSitePin>(256)
            for (i in 0 until count) {
                if (!matches(i)) continue
                pins.add(
                    AnatelSitePin(
                        stationId = stationIds[i],
                        entity = entityNames[entityIds[i].toInt()],
                        lat = lats[i].toDouble(),
                        lon = lons[i].toDouble(),
                        active = (flags[i].toInt() and FLAG_ACTIVE) != 0,
                        techMask = techMasks[i].toInt(),
                        isSei = (flags[i].toInt() and FLAG_SEI) != 0,
                    ),
                )
                if (pins.size > maxUnclusteredPins) {
                    // Dense metro viewport even at zoom 12: cluster cleanly instead of choking rendering
                    return clusterMatching(zoom, ::matches)
                }
            }
            return ViewportData.Pins(pins)
        }

        return clusterMatching(zoom, ::matches)
    }

    private class Bucket {
        var sumLat = 0.0
        var sumLon = 0.0
        var minLat = Double.MAX_VALUE
        var maxLat = -Double.MAX_VALUE
        var minLon = Double.MAX_VALUE
        var maxLon = -Double.MAX_VALUE
        var count = 0
        var singleStationId = -1L
        var singleEntityIdx = -1
        var singleActive = true
        var singleIsSei = false
    }

    private inline fun clusterMatching(zoom: Double, matches: (Int) -> Boolean): ViewportData.Clusters {
        // Cell size scales smoothly with zoom so there are ~35..140 well-spaced clusters on screen.
        val cellDeg = (360.0 / (2.0.pow(zoom) * 5.2)).coerceIn(0.008, 7.5)
        val inv = 1.0 / cellDeg

        val buckets = HashMap<Long, Bucket>(256)
        for (i in 0 until count) {
            if (!matches(i)) continue
            val lat = lats[i].toDouble()
            val lon = lons[i].toDouble()
            val gx = floor(lon * inv).toLong()
            val gy = floor(lat * inv).toLong()
            val key = (gx shl 32) xor (gy and 0xFFFFFFFFL)
            val b = buckets.getOrPut(key) { Bucket() }
            b.sumLat += lat
            b.sumLon += lon
            if (lat < b.minLat) b.minLat = lat
            if (lat > b.maxLat) b.maxLat = lat
            if (lon < b.minLon) b.minLon = lon
            if (lon > b.maxLon) b.maxLon = lon
            if (b.count == 0) {
                b.singleStationId = stationIds[i]
                b.singleEntityIdx = entityIds[i].toInt()
                b.singleActive = (flags[i].toInt() and FLAG_ACTIVE) != 0
                b.singleIsSei = (flags[i].toInt() and FLAG_SEI) != 0
            }
            b.count++
        }

        val out = ArrayList<AnatelClusterCell>(buckets.size)
        for (b in buckets.values) {
            out.add(
                AnatelClusterCell(
                    lat = b.sumLat / b.count,
                    lon = b.sumLon / b.count,
                    count = b.count,
                    minLat = b.minLat,
                    maxLat = b.maxLat,
                    minLon = b.minLon,
                    maxLon = b.maxLon,
                    singleStationId = if (b.count == 1) b.singleStationId else null,
                    singleEntity = if (b.count == 1 && b.singleEntityIdx in entityNames.indices) entityNames[b.singleEntityIdx] else null,
                    singleActive = b.singleActive,
                    singleIsSei = b.singleIsSei,
                ),
            )
        }
        return ViewportData.Clusters(out)
    }

    companion object {
        private const val FLAG_ACTIVE = 1 shl 0
        private const val FLAG_MASSIVE_MIMO = 1 shl 1
        private const val FLAG_NR_SA = 1 shl 2
        private const val FLAG_NR_NSA = 1 shl 3
        private const val FLAG_SEI = 1 shl 4
        private const val FLAG_SEI_UPGRADE = 1 shl 5

        val EMPTY = AnatelPinCache(
            count = 0,
            stationIds = LongArray(0),
            lats = FloatArray(0),
            lons = FloatArray(0),
            entityIds = ShortArray(0),
            techMasks = ByteArray(0),
            bandMasks = LongArray(0),
            vendorMasks = LongArray(0),
            flags = ByteArray(0),
            entityNames = emptyArray(),
            entityIndex = emptyMap(),
            bandIndex = emptyMap(),
            vendorIndex = emptyMap(),
        )

        /** Loads all sites and facet bitmasks from SQLite in one fast streaming pass. */
        fun loadFrom(db: AnatelDb): AnatelPinCache = loadWithFilterOptions(db).first

        /**
         * Single-pass streaming loader over `sites` that builds both [AnatelPinCache] and
         * [AnatelFilterOptions] simultaneously (~150 ms for 120k sites, zero `site_facets` join
         * and zero 120k-entry `station_id -> index` HashMap).
         */
        fun loadWithFilterOptions(db: AnatelDb): Pair<AnatelPinCache, AnatelFilterOptions> {
            val readable = db.readableDatabase
            val ufs = ArrayList<UfSyncInfo>(32)
            readable.rawQuery("SELECT uf, synced_at, site_count FROM uf_meta ORDER BY uf ASC", null).use { c ->
                while (c.moveToNext()) {
                    ufs.add(UfSyncInfo(c.getString(0), c.getLong(1), c.getInt(2)))
                }
            }

            var total = 0
            readable.rawQuery("SELECT COUNT(*) FROM sites", null).use { c ->
                if (c.moveToFirst()) total = c.getInt(0)
            }
            if (total == 0) return EMPTY to AnatelFilterOptions(syncedUfs = ufs)

            val stationIds = LongArray(total)
            val lats = FloatArray(total)
            val lons = FloatArray(total)
            val entityIds = ShortArray(total)
            val techMasks = ByteArray(total)
            val bandMasks = LongArray(total)
            val vendorMasks = LongArray(total)
            val flags = ByteArray(total)

            val entityList = ArrayList<String>(64)
            val entityMap = HashMap<String, Int>(64)
            var entityCounts = IntArray(256)
            val bandMap = HashMap<String, Int>(32)
            val bandTechs = HashMap<String, MutableSet<String>>(32)
            val vendorMap = HashMap<String, Int>(64)
            val vendorCounts = HashMap<String, IntArray>(64)
            val nrModesSet = HashSet<String>(8)

            var techMaskUnion = 0
            var anyMassiveMimo = false
            var anyInactive = false
            var activeSeiSites = 0

            var idx = 0
            readable.rawQuery(
                "SELECT station_id, lat, lon, entity, tech_mask, active, has_massive_mimo, is_sei, sei_upgrade, bands_csv, vendors_csv, nr_modes_csv FROM sites",
                null,
            ).use { c ->
                while (c.moveToNext() && idx < total) {
                    stationIds[idx] = c.getLong(0)
                    lats[idx] = c.getDouble(1).toFloat()
                    lons[idx] = c.getDouble(2).toFloat()

                    val ent = c.getString(3)?.trim().takeIf { !it.isNullOrEmpty() } ?: "Unknown"
                    val eIdx = entityMap.getOrPut(ent) {
                        entityList.add(ent)
                        entityList.size - 1
                    }
                    entityIds[idx] = eIdx.toShort()
                    if (eIdx >= entityCounts.size) {
                        entityCounts = entityCounts.copyOf(maxOf(entityCounts.size * 2, eIdx + 1))
                    }
                    entityCounts[eIdx]++

                    val tMask = c.getInt(4)
                    techMasks[idx] = tMask.toByte()
                    techMaskUnion = techMaskUnion or tMask

                    val isActive = c.getInt(5) == 1
                    val isMassive = c.getInt(6) == 1
                    val isSei = c.getInt(7) == 1
                    val isSeiUpgrade = c.getInt(8) == 1

                    var fl = 0
                    if (isActive) {
                        fl = fl or FLAG_ACTIVE
                        if (isSei) activeSeiSites++
                    } else {
                        anyInactive = true
                    }
                    if (isMassive) {
                        fl = fl or FLAG_MASSIVE_MIMO
                        anyMassiveMimo = true
                    }
                    if (isSei) fl = fl or FLAG_SEI
                    if (isSeiUpgrade) fl = fl or FLAG_SEI_UPGRADE

                    // Parse compact bands_csv ("NR:78,LTE:3,LTE:7") without regex or List allocations
                    val bandsCsv = c.getString(9)
                    if (!bandsCsv.isNullOrEmpty()) {
                        var bMask = 0L
                        var start = 0
                        val len = bandsCsv.length
                        while (start < len) {
                            val comma = bandsCsv.indexOf(',', start).let { if (it < 0) len else it }
                            val colon = bandsCsv.indexOf(':', start)
                            if (colon in (start + 1) until comma) {
                                val tech = bandsCsv.substring(start, colon)
                                val rawBand = bandsCsv.substring(colon + 1, comma)
                                if (rawBand.isNotEmpty() && rawBand != "?") {
                                    val cleanBand = if (rawBand == "7P") "7" else rawBand
                                    val bIdx = bandMap.getOrPut(cleanBand) { bandMap.size }
                                    if (bIdx < 64) bMask = bMask or (1L shl bIdx)
                                    bandTechs.getOrPut(cleanBand) { HashSet(4) }.add(tech)
                                }
                            }
                            start = comma + 1
                        }
                        bandMasks[idx] = bMask
                    }

                    // Parse vendors_csv ("Ericsson,Huawei")
                    val vendorsCsv = c.getString(10)
                    if (!vendorsCsv.isNullOrEmpty()) {
                        var vMask = 0L
                        var start = 0
                        val len = vendorsCsv.length
                        while (start < len) {
                            val comma = vendorsCsv.indexOf(',', start).let { if (it < 0) len else it }
                            if (comma > start) {
                                val vendor = vendorsCsv.substring(start, comma).trim()
                                if (vendor.isNotEmpty()) {
                                    val vIdx = vendorMap.getOrPut(vendor) { vendorMap.size }
                                    if (vIdx < 64) vMask = vMask or (1L shl vIdx)
                                    vendorCounts.getOrPut(vendor) { IntArray(1) }[0]++
                                }
                            }
                            start = comma + 1
                        }
                        vendorMasks[idx] = vMask
                    }

                    // Parse nr_modes_csv ("SA-NSA" / "SA,NSA")
                    val nrModesCsv = c.getString(11)
                    if (!nrModesCsv.isNullOrEmpty()) {
                        var start = 0
                        val len = nrModesCsv.length
                        while (start < len) {
                            val comma = nrModesCsv.indexOf(',', start).let { if (it < 0) len else it }
                            if (comma > start) {
                                val mode = nrModesCsv.substring(start, comma).trim()
                                if (mode.isNotEmpty()) {
                                    nrModesSet.add(mode)
                                    if (mode.contains("SA", ignoreCase = true) && !mode.equals("NSA", ignoreCase = true)) {
                                        fl = fl or FLAG_NR_SA
                                    }
                                    if (mode.contains("NSA", ignoreCase = true)) {
                                        fl = fl or FLAG_NR_NSA
                                    }
                                }
                            }
                            start = comma + 1
                        }
                    }

                    flags[idx] = fl.toByte()
                    idx++
                }
            }

            val sortedEntities = entityList.indices
                .sortedWith(
                    compareByDescending<Int> { if (it < entityCounts.size) entityCounts[it] else 0 }
                        .thenBy { entityList[it] },
                )
                .map { entityList[it] }
            val sortedTechs = AnatelTech.entries.filter { (techMaskUnion and it.bit) != 0 }.map { it.code }
            val sortedBands = bandMap.keys.sortedWith(compareBy({ it.toIntOrNull() ?: Int.MAX_VALUE }, { it }))
            val sortedVendors = vendorCounts.entries
                .sortedWith(compareByDescending<Map.Entry<String, IntArray>> { it.value[0] }.thenBy { it.key })
                .map { it.key }
            val sortedNrModes = nrModesSet.sorted()

            val cache = AnatelPinCache(
                count = idx,
                stationIds = stationIds,
                lats = lats,
                lons = lons,
                entityIds = entityIds,
                techMasks = techMasks,
                bandMasks = bandMasks,
                vendorMasks = vendorMasks,
                flags = flags,
                entityNames = entityList.toTypedArray(),
                entityIndex = entityMap,
                bandIndex = bandMap,
                vendorIndex = vendorMap,
            )
            val options = AnatelFilterOptions(
                entities = sortedEntities,
                techs = sortedTechs,
                bands = sortedBands,
                bandTechs = bandTechs,
                vendors = sortedVendors,
                nrModes = sortedNrModes,
                hasMassiveMimo = anyMassiveMimo,
                hasInactive = idx > 0 && anyInactive,
                hasSei = activeSeiSites > 0,
                seiSites = activeSeiSites,
                totalSites = idx,
                syncedUfs = ufs,
            )
            return cache to options
        }
    }
}
