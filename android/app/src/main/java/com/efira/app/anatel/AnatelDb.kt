package com.efira.app.anatel

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.util.Locale

/**
 * Local SQLite store for processed Anatel cell sites ("anatel_sites.db").
 * Uses Android's built-in SQLiteOpenHelper (zero extra Gradle dependencies) for
 * fast viewport queries, dynamic filter facets, city/station search, and TA tower matching.
 */
class AnatelDb(context: Context) : SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE sites (
                station_id INTEGER PRIMARY KEY,
                uf TEXT NOT NULL,
                city TEXT NOT NULL,
                city_norm TEXT NOT NULL,
                address TEXT NOT NULL,
                entity TEXT NOT NULL,
                lat REAL NOT NULL,
                lon REAL NOT NULL,
                active INTEGER NOT NULL DEFAULT 1,
                tech_mask INTEGER NOT NULL DEFAULT 0,
                has_massive_mimo INTEGER NOT NULL DEFAULT 0,
                vendors_csv TEXT NOT NULL DEFAULT '',
                payload_json TEXT NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX idx_sites_geo ON sites(lat, lon)")
        db.execSQL("CREATE INDEX idx_sites_uf ON sites(uf)")
        db.execSQL("CREATE INDEX idx_sites_city_norm ON sites(city_norm)")
        db.execSQL("CREATE INDEX idx_sites_entity ON sites(entity)")

        db.execSQL(
            """
            CREATE TABLE site_facets (
                station_id INTEGER NOT NULL,
                uf TEXT NOT NULL,
                entity TEXT NOT NULL,
                tech TEXT NOT NULL,
                band TEXT NOT NULL,
                nr_mode TEXT NOT NULL DEFAULT '',
                vendor TEXT NOT NULL DEFAULT '',
                massive_mimo INTEGER NOT NULL DEFAULT 0,
                active INTEGER NOT NULL DEFAULT 1
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX idx_facets_station ON site_facets(station_id)")
        db.execSQL("CREATE INDEX idx_facets_uf ON site_facets(uf)")
        db.execSQL("CREATE INDEX idx_facets_filter ON site_facets(tech, band, entity)")

        db.execSQL(
            """
            CREATE TABLE uf_meta (
                uf TEXT PRIMARY KEY,
                synced_at INTEGER NOT NULL,
                site_count INTEGER NOT NULL
            )
            """.trimIndent(),
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE IF EXISTS site_facets")
        db.execSQL("DROP TABLE IF EXISTS sites")
        db.execSQL("DROP TABLE IF EXISTS uf_meta")
        onCreate(db)
    }

    /**
     * Atomically replaces all active sites for a UF. Previously existing sites in this UF that
     * no longer appear in the new CSV are marked inactive (`active = 0`) instead of deleted.
     */
    fun replaceUfSites(uf: String, sites: List<AnatelSite>, catalog: EquipmentCatalog) {
        val db = writableDatabase
        val now = System.currentTimeMillis()
        db.beginTransaction()
        try {
            // Mark existing stations in this UF as inactive first; active ones will be flipped back to 1.
            db.execSQL("UPDATE sites SET active = 0 WHERE uf = ?", arrayOf(uf))
            db.execSQL("UPDATE site_facets SET active = 0 WHERE uf = ?", arrayOf(uf))

            val siteStmt = db.compileStatement(
                """
                INSERT OR REPLACE INTO sites
                (station_id, uf, city, city_norm, address, entity, lat, lon, active, tech_mask, has_massive_mimo, vendors_csv, payload_json)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, 1, ?, ?, ?, ?)
                """.trimIndent(),
            )
            val delFacetStmt = db.compileStatement("DELETE FROM site_facets WHERE station_id = ?")
            val facetStmt = db.compileStatement(
                """
                INSERT INTO site_facets
                (station_id, uf, entity, tech, band, nr_mode, vendor, massive_mimo, active)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, 1)
                """.trimIndent(),
            )

            for (site in sites) {
                val vendors = LinkedHashSet<String>()
                var hasMassive = false
                for (tech in site.techs) {
                    for (band in tech.bands) {
                        val eq = catalog.lookup(band.rruCode)
                        if (eq != null) {
                            if (eq.massiveMimo) hasMassive = true
                            catalog.normalizedVendor(band.rruCode)?.let(vendors::add)
                        }
                    }
                }
                val cityNorm = AnatelCsvParser.stripAccents(site.city).lowercase(Locale.ROOT)
                val payload = AnatelSitePayload(site.techs).toJsonString()

                siteStmt.clearBindings()
                siteStmt.bindLong(1, site.stationId)
                siteStmt.bindString(2, site.uf)
                siteStmt.bindString(3, site.city)
                siteStmt.bindString(4, cityNorm)
                siteStmt.bindString(5, site.address)
                siteStmt.bindString(6, site.entity)
                siteStmt.bindDouble(7, site.lat)
                siteStmt.bindDouble(8, site.lon)
                siteStmt.bindLong(9, site.techMask.toLong())
                siteStmt.bindLong(10, if (hasMassive) 1L else 0L)
                siteStmt.bindString(11, vendors.joinToString(","))
                siteStmt.bindString(12, payload)
                siteStmt.executeInsert()

                delFacetStmt.clearBindings()
                delFacetStmt.bindLong(1, site.stationId)
                delFacetStmt.executeUpdateDelete()

                for (tech in site.techs) {
                    for (band in tech.bands) {
                        val eq = catalog.lookup(band.rruCode)
                        val vendor = catalog.normalizedVendor(band.rruCode).orEmpty()
                        val massive = if (eq?.massiveMimo == true) 1L else 0L
                        facetStmt.clearBindings()
                        facetStmt.bindLong(1, site.stationId)
                        facetStmt.bindString(2, site.uf)
                        facetStmt.bindString(3, site.entity)
                        facetStmt.bindString(4, tech.tech)
                        facetStmt.bindString(5, band.band)
                        facetStmt.bindString(6, band.nrMode.orEmpty())
                        facetStmt.bindString(7, vendor)
                        facetStmt.bindLong(8, massive)
                        facetStmt.executeInsert()
                    }
                }
            }

            val meta = ContentValues().apply {
                put("uf", uf)
                put("synced_at", now)
                put("site_count", sites.size)
            }
            db.insertWithOnConflict("uf_meta", null, meta, SQLiteDatabase.CONFLICT_REPLACE)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** Rebuilds vendor and Massive MIMO metadata across all stored sites after importing a new equipments.json. */
    fun reindexEquipment(catalog: EquipmentCatalog) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val updateSite = db.compileStatement("UPDATE sites SET has_massive_mimo = ?, vendors_csv = ? WHERE station_id = ?")
            val delFacet = db.compileStatement("DELETE FROM site_facets WHERE station_id = ?")
            val insFacet = db.compileStatement(
                """
                INSERT INTO site_facets
                (station_id, uf, entity, tech, band, nr_mode, vendor, massive_mimo, active)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """.trimIndent(),
            )

            db.rawQuery("SELECT station_id, uf, entity, active, payload_json FROM sites", null).use { c ->
                while (c.moveToNext()) {
                    val stationId = c.getLong(0)
                    val uf = c.getString(1)
                    val entity = c.getString(2)
                    val active = c.getLong(3)
                    val payload = runCatching { AnatelSitePayload.fromJsonString(c.getString(4)) }.getOrNull() ?: continue

                    val vendors = LinkedHashSet<String>()
                    var hasMassive = false
                    delFacet.clearBindings()
                    delFacet.bindLong(1, stationId)
                    delFacet.executeUpdateDelete()

                    for (tech in payload.techs) {
                        for (band in tech.bands) {
                            val eq = catalog.lookup(band.rruCode)
                            val vendor = catalog.normalizedVendor(band.rruCode).orEmpty()
                            if (vendor.isNotEmpty()) vendors.add(vendor)
                            val massive = if (eq?.massiveMimo == true) 1L else 0L
                            if (massive == 1L) hasMassive = true

                            insFacet.clearBindings()
                            insFacet.bindLong(1, stationId)
                            insFacet.bindString(2, uf)
                            insFacet.bindString(3, entity)
                            insFacet.bindString(4, tech.tech)
                            insFacet.bindString(5, band.band)
                            insFacet.bindString(6, band.nrMode.orEmpty())
                            insFacet.bindString(7, vendor)
                            insFacet.bindLong(8, massive)
                            insFacet.bindLong(9, active)
                            insFacet.executeInsert()
                        }
                    }
                    updateSite.clearBindings()
                    updateSite.bindLong(1, if (hasMassive) 1L else 0L)
                    updateSite.bindString(2, vendors.joinToString(","))
                    updateSite.bindLong(3, stationId)
                    updateSite.executeUpdateDelete()
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun deleteUf(uf: String) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("site_facets", "uf = ?", arrayOf(uf))
            db.delete("sites", "uf = ?", arrayOf(uf))
            db.delete("uf_meta", "uf = ?", arrayOf(uf))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun clearAll() {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("site_facets", null, null)
            db.delete("sites", null, null)
            db.delete("uf_meta", null, null)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** Dynamically computes all available filter options from the synced local database. */
    fun queryFilterOptions(): AnatelFilterOptions {
        val db = readableDatabase
        fun distinctStrings(sql: String): List<String> {
            val out = ArrayList<String>()
            db.rawQuery(sql, null).use { c ->
                while (c.moveToNext()) {
                    val v = c.getString(0)?.trim().orEmpty()
                    if (v.isNotEmpty()) out.add(v)
                }
            }
            return out
        }

        val entities = distinctStrings("SELECT entity FROM sites GROUP BY entity ORDER BY COUNT(*) DESC, entity ASC")
        val techOrder = AnatelTech.entries.map { it.code }
        val techs = distinctStrings("SELECT DISTINCT tech FROM site_facets")
            .sortedBy { techOrder.indexOf(it).let { idx -> if (idx < 0) Int.MAX_VALUE else idx } }
        val bands = distinctStrings("SELECT DISTINCT CASE WHEN band = '7P' THEN '7' ELSE band END FROM site_facets WHERE band != '?'")
            .sortedWith(compareBy({ it.toIntOrNull() ?: Int.MAX_VALUE }, { it }))
        val bandTechs = HashMap<String, MutableSet<String>>()
        db.rawQuery("SELECT DISTINCT CASE WHEN band = '7P' THEN '7' ELSE band END, tech FROM site_facets WHERE band != '?'", null).use { c ->
            while (c.moveToNext()) {
                val b = c.getString(0)?.trim().orEmpty()
                val t = c.getString(1)?.trim().orEmpty()
                if (b.isNotEmpty() && t.isNotEmpty()) {
                    bandTechs.getOrPut(b) { HashSet() }.add(t)
                }
            }
        }
        val vendors = distinctStrings("SELECT vendor FROM site_facets WHERE vendor != '' GROUP BY vendor ORDER BY COUNT(*) DESC, vendor ASC")
        val nrModes = distinctStrings("SELECT DISTINCT nr_mode FROM site_facets WHERE nr_mode != '' ORDER BY nr_mode ASC")

        var totalSites = 0
        var hasMassive = false
        var hasInactive = false
        db.rawQuery("SELECT COUNT(*), MAX(has_massive_mimo), MIN(active) FROM sites", null).use { c ->
            if (c.moveToFirst()) {
                totalSites = c.getInt(0)
                hasMassive = c.getInt(1) == 1
                hasInactive = totalSites > 0 && c.getInt(2) == 0
            }
        }

        val ufs = ArrayList<UfSyncInfo>()
        db.rawQuery("SELECT uf, synced_at, site_count FROM uf_meta ORDER BY uf ASC", null).use { c ->
            while (c.moveToNext()) {
                ufs.add(UfSyncInfo(c.getString(0), c.getLong(1), c.getInt(2)))
            }
        }

        return AnatelFilterOptions(
            entities = entities,
            techs = techs,
            bands = bands,
            bandTechs = bandTechs,
            vendors = vendors,
            nrModes = nrModes,
            hasMassiveMimo = hasMassive,
            hasInactive = hasInactive,
            totalSites = totalSites,
            syncedUfs = ufs,
        )
    }

    /**
     * Spatial-grid SQLite aggregation for low-zoom rendering across all 27 states without
     * hitting row limits (so clusters never disappear for any state).
     */
    fun queryClustersInBounds(
        minLat: Double,
        maxLat: Double,
        minLon: Double,
        maxLon: Double,
        filter: AnatelFilter,
        cellDeg: Double,
    ): List<AnatelClusterCell> {
        val db = readableDatabase
        val args = ArrayList<String>()
        val where = buildFilterWhere(minLat, maxLat, minLon, maxLon, filter, args)
        val inv = (1.0 / cellDeg.coerceAtLeast(0.02))
        val sql = """
            SELECT AVG(s.lat), AVG(s.lon), COUNT(*), MIN(s.lat), MAX(s.lat), MIN(s.lon), MAX(s.lon)
            FROM sites s
            WHERE $where
            GROUP BY CAST(ROUND(s.lat * $inv) AS INTEGER), CAST(ROUND(s.lon * $inv) AS INTEGER)
        """.trimIndent()
        val out = ArrayList<AnatelClusterCell>(256)
        db.rawQuery(sql, args.toTypedArray()).use { c ->
            while (c.moveToNext()) {
                out.add(
                    AnatelClusterCell(
                        lat = c.getDouble(0),
                        lon = c.getDouble(1),
                        count = c.getInt(2),
                        minLat = c.getDouble(3),
                        maxLat = c.getDouble(4),
                        minLon = c.getDouble(5),
                        maxLon = c.getDouble(6),
                    ),
                )
            }
        }
        return out
    }

    private fun buildFilterWhere(
        minLat: Double,
        maxLat: Double,
        minLon: Double,
        maxLon: Double,
        filter: AnatelFilter,
        args: MutableList<String>,
    ): String {
        val where = StringBuilder("s.lat BETWEEN ? AND ? AND s.lon BETWEEN ? AND ?")
        args.add(minLat.toString())
        args.add(maxLat.toString())
        args.add(minLon.toString())
        args.add(maxLon.toString())

        if (!filter.showInactive) {
            where.append(" AND s.active = 1")
        }
        if (filter.entities.isNotEmpty()) {
            where.append(" AND s.entity IN (${placeholders(filter.entities.size)})")
            args.addAll(filter.entities)
        }
        if (filter.massiveMimoOnly) {
            where.append(" AND s.has_massive_mimo = 1")
        }

        val needsFacetJoin = filter.techs.isNotEmpty() || filter.bands.isNotEmpty() ||
            filter.vendors.isNotEmpty() || filter.nrModes.isNotEmpty()
        if (needsFacetJoin) {
            where.append(" AND EXISTS (SELECT 1 FROM site_facets f WHERE f.station_id = s.station_id")
            if (filter.techs.isNotEmpty()) {
                where.append(" AND f.tech IN (${placeholders(filter.techs.size)})")
                args.addAll(filter.techs)
            }
            if (filter.bands.isNotEmpty()) {
                // Match legacy 7P rows transparently when filtering for band 7
                val expandedBands = if ("7" in filter.bands) filter.bands + "7P" else filter.bands
                where.append(" AND f.band IN (${placeholders(expandedBands.size)})")
                args.addAll(expandedBands)
            }
            if (filter.vendors.isNotEmpty()) {
                where.append(" AND f.vendor IN (${placeholders(filter.vendors.size)})")
                args.addAll(filter.vendors)
            }
            if (filter.nrModes.isNotEmpty()) {
                where.append(" AND f.nr_mode IN (${placeholders(filter.nrModes.size)})")
                args.addAll(filter.nrModes)
            }
            where.append(")")
        }
        return where.toString()
    }

    /**
     * Queries map pins within a geographic bounding box matching [filter].
     * When [sectorTech] is non-null, decodes sectors only for that technology.
     */
    fun queryPinsInBounds(
        minLat: Double,
        maxLat: Double,
        minLon: Double,
        maxLon: Double,
        filter: AnatelFilter,
        sectorTech: AnatelTech?,
        limit: Int = 40_000,
    ): List<AnatelSitePin> {
        val db = readableDatabase
        val args = ArrayList<String>()
        val where = buildFilterWhere(minLat, maxLat, minLon, maxLon, filter, args)

        val cols = if (sectorTech != null) {
            "s.station_id, s.entity, s.lat, s.lon, s.active, s.tech_mask, s.payload_json"
        } else {
            "s.station_id, s.entity, s.lat, s.lon, s.active, s.tech_mask"
        }
        val sql = "SELECT $cols FROM sites s WHERE $where LIMIT $limit"

        val out = ArrayList<AnatelSitePin>(256)
        db.rawQuery(sql, args.toTypedArray()).use { c ->
            while (c.moveToNext()) {
                val techMask = c.getInt(5)
                val sectors = if (sectorTech != null && (techMask and sectorTech.bit) != 0) {
                    runCatching { AnatelSitePayload.fromJsonString(c.getString(6)) }
                        .getOrNull()
                        ?.techs
                        ?.firstOrNull { it.tech == sectorTech.code }
                        ?.sectors
                        .orEmpty()
                } else {
                    emptyList()
                }
                out.add(
                    AnatelSitePin(
                        stationId = c.getLong(0),
                        entity = c.getString(1),
                        lat = c.getDouble(2),
                        lon = c.getDouble(3),
                        active = c.getInt(4) == 1,
                        techMask = techMask,
                        sectorsForTech = sectors,
                    ),
                )
            }
        }
        return out
    }

    /** Queries full site records within a bounding box for serving-tower estimation. */
    fun queryCandidatesInBounds(
        minLat: Double,
        maxLat: Double,
        minLon: Double,
        maxLon: Double,
        entity: String?,
        tech: AnatelTech?,
        limit: Int = 600,
    ): List<AnatelSite> {
        val db = readableDatabase
        val args = ArrayList<String>()
        val where = StringBuilder("active = 1 AND lat BETWEEN ? AND ? AND lon BETWEEN ? AND ?")
        args.add(minLat.toString())
        args.add(maxLat.toString())
        args.add(minLon.toString())
        args.add(maxLon.toString())
        if (!entity.isNullOrBlank()) {
            where.append(" AND entity = ?")
            args.add(entity)
        }
        if (tech != null) {
            where.append(" AND (tech_mask & ?) != 0")
            args.add(tech.bit.toString())
        }
        val sql = "SELECT station_id, uf, city, address, entity, lat, lon, active, tech_mask, has_massive_mimo, vendors_csv, payload_json FROM sites WHERE $where LIMIT $limit"
        return readSites(sql, args.toTypedArray())
    }

    fun getSite(stationId: Long): AnatelSite? =
        readSites(
            "SELECT station_id, uf, city, address, entity, lat, lon, active, tech_mask, has_massive_mimo, vendors_csv, payload_json FROM sites WHERE station_id = ?",
            arrayOf(stationId.toString()),
        ).firstOrNull()

    /** Finds all stations co-located at (or very near) the given coordinates for multi-station disambiguation. */
    fun getSitesNear(lat: Double, lon: Double, radiusDeg: Double = 0.00018, showInactive: Boolean = false): List<AnatelSite> {
        val activeClause = if (showInactive) "" else "AND active = 1"
        return readSites(
            """
            SELECT station_id, uf, city, address, entity, lat, lon, active, tech_mask, has_massive_mimo, vendors_csv, payload_json
            FROM sites
            WHERE lat BETWEEN ? AND ? AND lon BETWEEN ? AND ? $activeClause
            ORDER BY entity ASC, station_id ASC
            LIMIT 25
            """.trimIndent(),
            arrayOf(
                (lat - radiusDeg).toString(),
                (lat + radiusDeg).toString(),
                (lon - radiusDeg).toString(),
                (lon + radiusDeg).toString(),
            ),
        )
    }

    /** Accent-insensitive search across cities, station IDs, and addresses. */
    fun search(rawQuery: String, limit: Int = 20): List<AnatelSearchHit> {
        val q = rawQuery.trim()
        if (q.isEmpty()) return emptyList()
        val db = readableDatabase
        val out = ArrayList<AnatelSearchHit>(limit)

        // 1. Exact or prefix station ID match if numeric.
        val asId = q.toLongOrNull()
        if (asId != null) {
            db.rawQuery(
                "SELECT station_id, entity, city, uf, lat, lon FROM sites WHERE station_id = ? LIMIT 5",
                arrayOf(asId.toString()),
            ).use { c ->
                while (c.moveToNext()) {
                    out.add(
                        AnatelSearchHit(
                            title = "${c.getString(1)} · #${c.getLong(0)}",
                            subtitle = "${c.getString(2)} / ${c.getString(3)}",
                            lat = c.getDouble(4),
                            lon = c.getDouble(5),
                            stationId = c.getLong(0),
                        ),
                    )
                }
            }
        }

        // 2. City search (grouped with average lat/lon and tower count).
        val norm = AnatelCsvParser.stripAccents(q).lowercase(Locale.ROOT)
        db.rawQuery(
            """
            SELECT city, uf, AVG(lat), AVG(lon), COUNT(*)
            FROM sites
            WHERE active = 1 AND city_norm LIKE ?
            GROUP BY city, uf
            ORDER BY COUNT(*) DESC
            LIMIT ?
            """.trimIndent(),
            arrayOf("%$norm%", (limit - out.size).coerceAtLeast(1).toString()),
        ).use { c ->
            while (c.moveToNext() && out.size < limit) {
                val count = c.getInt(4)
                out.add(
                    AnatelSearchHit(
                        title = "${c.getString(0)} / ${c.getString(1)}",
                        subtitle = "$count sites",
                        lat = c.getDouble(2),
                        lon = c.getDouble(3),
                        stationId = null,
                    ),
                )
            }
        }
        return out
    }

    private fun readSites(sql: String, args: Array<String>): List<AnatelSite> {
        val out = ArrayList<AnatelSite>()
        readableDatabase.rawQuery(sql, args).use { c ->
            while (c.moveToNext()) {
                val payload = runCatching { AnatelSitePayload.fromJsonString(c.getString(11)) }
                    .getOrDefault(AnatelSitePayload(emptyList()))
                val vendorsRaw = c.getString(10)
                val vendors = if (vendorsRaw.isBlank()) emptyList() else vendorsRaw.split(',')
                out.add(
                    AnatelSite(
                        stationId = c.getLong(0),
                        uf = c.getString(1),
                        city = c.getString(2),
                        address = c.getString(3),
                        entity = c.getString(4),
                        lat = c.getDouble(5),
                        lon = c.getDouble(6),
                        active = c.getInt(7) == 1,
                        techMask = c.getInt(8),
                        hasMassiveMimo = c.getInt(9) == 1,
                        vendors = vendors,
                        techs = payload.techs,
                    ),
                )
            }
        }
        return out
    }

    private fun placeholders(count: Int): String = Array(count) { "?" }.joinToString(",")

    companion object {
        private const val DB_NAME = "anatel_sites.db"
        private const val DB_VERSION = 1
    }
}
