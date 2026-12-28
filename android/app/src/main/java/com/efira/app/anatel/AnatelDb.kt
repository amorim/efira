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
                payload_json TEXT NOT NULL,
                is_sei INTEGER NOT NULL DEFAULT 0,
                sei_upgrade INTEGER NOT NULL DEFAULT 0,
                sei_upgraded_bands TEXT NOT NULL DEFAULT '',
                indicative_name TEXT NOT NULL DEFAULT '',
                indicative_norm TEXT NOT NULL DEFAULT '',
                sei_protocol TEXT NOT NULL DEFAULT ''
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX idx_sites_geo ON sites(lat, lon)")
        db.execSQL("CREATE INDEX idx_sites_uf ON sites(uf)")
        db.execSQL("CREATE INDEX idx_sites_city_norm ON sites(city_norm)")
        db.execSQL("CREATE INDEX idx_sites_entity ON sites(entity)")
        db.execSQL("CREATE INDEX idx_sites_indicative_norm ON sites(indicative_norm)")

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

        createTaMeasurementsTable(db)
        createEquipmentsTable(db)
    }

    private fun createEquipmentsTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS equipments (
                anatel_id TEXT PRIMARY KEY,
                vendor TEXT NOT NULL,
                mimo TEXT,
                massive_mimo INTEGER NOT NULL DEFAULT 0,
                names_json TEXT NOT NULL
            )
            """.trimIndent(),
        )
    }

    private fun createTaMeasurementsTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS ta_measurements (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                mcc TEXT NOT NULL,
                mnc TEXT NOT NULL,
                rat TEXT NOT NULL,
                cell_id INTEGER NOT NULL,
                node_id INTEGER NOT NULL,
                lat REAL NOT NULL,
                lon REAL NOT NULL,
                ta_dist_m REAL NOT NULL,
                ta_step_m REAL NOT NULL,
                rsrp REAL,
                gps_acc_m REAL,
                recorded_at INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_ta_node ON ta_measurements(mcc, mnc, rat, node_id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_ta_cell ON ta_measurements(mcc, mnc, rat, cell_id)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            createTaMeasurementsTable(db)
        }
        if (oldVersion < 3) {
            createEquipmentsTable(db)
        }
        if (oldVersion < 4) {
            db.execSQL("ALTER TABLE sites ADD COLUMN is_sei INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE sites ADD COLUMN indicative_name TEXT NOT NULL DEFAULT ''")
            db.execSQL("ALTER TABLE sites ADD COLUMN indicative_norm TEXT NOT NULL DEFAULT ''")
            db.execSQL("ALTER TABLE sites ADD COLUMN sei_protocol TEXT NOT NULL DEFAULT ''")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_sites_indicative_norm ON sites(indicative_norm)")
        }
        if (oldVersion < 5) {
            db.execSQL("ALTER TABLE sites ADD COLUMN sei_upgrade INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE sites ADD COLUMN sei_upgraded_bands TEXT NOT NULL DEFAULT ''")
        }
    }

    fun queryAllEquipments(): List<EquipmentInfo> {
        val out = ArrayList<EquipmentInfo>()
        readableDatabase.rawQuery(
            "SELECT anatel_id, vendor, mimo, massive_mimo, names_json FROM equipments",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                val arr = runCatching { org.json.JSONArray(c.getString(4)) }.getOrNull()
                val names = if (arr == null) emptyList() else List(arr.length()) { arr.optString(it) }.filter { it.isNotEmpty() }
                out.add(
                    EquipmentInfo(
                        anatelId = c.getString(0),
                        names = names,
                        vendor = c.getString(1),
                        mimo = if (c.isNull(2)) null else c.getString(2),
                        massiveMimo = c.getInt(3) == 1,
                    ),
                )
            }
        }
        return out
    }

    /**
     * Atomically replaces all active sites by streaming directly from a decoded binary cache into SQLite
     * one site at a time (constant ~O(1) RAM instead of buffering ~118k site objects in heap).
     * Previously synced stations absent from the new cache are marked inactive (`active = 0`).
     * Never touches `ta_measurements` so collected TA circles persist across daily DB updates.
     */
    fun replaceAllSitesStreaming(
        catalog: EquipmentCatalog,
        streamArchive: (
            onEquipment: (List<EquipmentInfo>) -> Unit,
            onSite: (AnatelSite) -> Unit,
            onSeiMeta: (List<AnatelBinaryCodec.SeiSiteMeta>) -> Unit,
        ) -> AnatelBinaryCodec.Header,
        onProgress: ((Int, Int) -> Unit)? = null,
    ): Pair<AnatelBinaryCodec.Header, Int> {
        val db = writableDatabase
        val ufCounts = HashMap<String, Int>(32)
        var inserted = 0
        var header: AnatelBinaryCodec.Header? = null
        db.beginTransaction()
        try {
            // Remove old brand-new pending SEI rows so graduated/superseded SEI sites never linger as ghost inactive rows.
            // Keep licensed sites that had a pending SEI upgrade (sei_upgrade = 1) so their inactive history is preserved.
            db.execSQL("DELETE FROM site_facets WHERE station_id IN (SELECT station_id FROM sites WHERE is_sei = 1 AND sei_upgrade = 0)")
            db.execSQL("DELETE FROM sites WHERE is_sei = 1 AND sei_upgrade = 0")
            db.execSQL("UPDATE sites SET active = 0")
            db.execSQL("UPDATE site_facets SET active = 0")

            val siteStmt = db.compileStatement(
                """
                INSERT OR REPLACE INTO sites
                (station_id, uf, city, city_norm, address, entity, lat, lon, active, tech_mask, has_massive_mimo, vendors_csv, payload_json, is_sei, sei_upgrade, sei_upgraded_bands, indicative_name, indicative_norm, sei_protocol)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, 1, ?, ?, ?, ?, 0, 0, '', '', '', '')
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

            val vendors = LinkedHashSet<String>(4)
            header = streamArchive(
                { eqList ->
                    if (eqList.isNotEmpty()) {
                        db.delete("equipments", null, null)
                        val eqStmt = db.compileStatement(
                            "INSERT OR REPLACE INTO equipments (anatel_id, vendor, mimo, massive_mimo, names_json) VALUES (?, ?, ?, ?, ?)",
                        )
                        for (eq in eqList) {
                            eqStmt.clearBindings()
                            eqStmt.bindString(1, eq.anatelId)
                            eqStmt.bindString(2, eq.vendor)
                            if (eq.mimo != null) eqStmt.bindString(3, eq.mimo) else eqStmt.bindNull(3)
                            eqStmt.bindLong(4, if (eq.massiveMimo) 1L else 0L)
                            eqStmt.bindString(5, org.json.JSONArray(eq.names).toString())
                            eqStmt.executeInsert()
                        }
                        catalog.replaceAll(eqList)
                    }
                },
                { site ->
                ufCounts[site.uf] = (ufCounts[site.uf] ?: 0) + 1

                vendors.clear()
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

                inserted++
                if (onProgress != null && (inserted and 0x3FF) == 0) {
                    onProgress(inserted, header?.siteCount ?: 0)
                }
                },
                { seiList ->
                    if (seiList.isNotEmpty()) {
                        val seiStmt = db.compileStatement(
                            "UPDATE sites SET is_sei = 1, sei_upgrade = ?, sei_upgraded_bands = ?, indicative_name = ?, indicative_norm = ?, sei_protocol = ? WHERE station_id = ?",
                        )
                        for (meta in seiList) {
                            val indNorm = AnatelCsvParser.stripAccents(meta.indicativeName).lowercase(Locale.ROOT)
                            seiStmt.clearBindings()
                            seiStmt.bindLong(1, if (meta.isUpgrade) 1L else 0L)
                            seiStmt.bindString(2, meta.upgradedBandsCsv)
                            seiStmt.bindString(3, meta.indicativeName)
                            seiStmt.bindString(4, indNorm)
                            seiStmt.bindString(5, meta.seiProtocol)
                            seiStmt.bindLong(6, meta.stationId)
                            seiStmt.executeUpdateDelete()
                        }
                    }
                },
            )

            val resolvedHeader = header!!
            val generatedAtMs = if (resolvedHeader.generatedAtSec > 0L) resolvedHeader.generatedAtSec * 1000L else System.currentTimeMillis()
            db.delete("uf_meta", null, null)
            for ((uf, count) in ufCounts) {
                val meta = ContentValues().apply {
                    put("uf", uf)
                    put("synced_at", generatedAtMs)
                    put("site_count", count)
                }
                db.insertWithOnConflict("uf_meta", null, meta, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return header!! to inserted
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
            db.delete("equipments", null, null)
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
        var seiSites = 0
        db.rawQuery(
            "SELECT COUNT(*), MAX(has_massive_mimo), MIN(active), SUM(CASE WHEN is_sei = 1 AND active = 1 THEN 1 ELSE 0 END) FROM sites",
            null,
        ).use { c ->
            if (c.moveToFirst()) {
                totalSites = c.getInt(0)
                hasMassive = c.getInt(1) == 1
                hasInactive = totalSites > 0 && c.getInt(2) == 0
                seiSites = if (c.isNull(3)) 0 else c.getInt(3)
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
            hasSei = seiSites > 0,
            seiSites = seiSites,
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
        if (filter.seiOnly) {
            where.append(" AND s.is_sei = 1")
        } else if (!filter.showSei) {
            where.append(" AND (s.is_sei = 0 OR s.sei_upgrade = 1)")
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
            "s.station_id, s.entity, s.lat, s.lon, s.active, s.tech_mask, s.is_sei, s.payload_json"
        } else {
            "s.station_id, s.entity, s.lat, s.lon, s.active, s.tech_mask, s.is_sei"
        }
        val sql = "SELECT $cols FROM sites s WHERE $where LIMIT $limit"

        val out = ArrayList<AnatelSitePin>(256)
        db.rawQuery(sql, args.toTypedArray()).use { c ->
            while (c.moveToNext()) {
                val techMask = c.getInt(5)
                val isSei = c.getInt(6) == 1
                val sectors = if (sectorTech != null && (techMask and sectorTech.bit) != 0) {
                    runCatching { AnatelSitePayload.fromJsonString(c.getString(7)) }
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
                        isSei = isSei,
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
        val sql = "SELECT station_id, uf, city, address, entity, lat, lon, active, tech_mask, has_massive_mimo, vendors_csv, payload_json, is_sei, indicative_name, sei_protocol, sei_upgrade, sei_upgraded_bands FROM sites WHERE $where LIMIT $limit"
        return readSites(sql, args.toTypedArray())
    }

    fun getSite(stationId: Long): AnatelSite? =
        readSites(
            "SELECT station_id, uf, city, address, entity, lat, lon, active, tech_mask, has_massive_mimo, vendors_csv, payload_json, is_sei, indicative_name, sei_protocol, sei_upgrade, sei_upgraded_bands FROM sites WHERE station_id = ?",
            arrayOf(stationId.toString()),
        ).firstOrNull()

    /** Finds all stations co-located at (or very near) the given coordinates for multi-station disambiguation. */
    fun getSitesNear(lat: Double, lon: Double, radiusDeg: Double = 0.00018, showInactive: Boolean = false): List<AnatelSite> {
        val activeClause = if (showInactive) "" else "AND active = 1"
        return readSites(
            """
            SELECT station_id, uf, city, address, entity, lat, lon, active, tech_mask, has_massive_mimo, vendors_csv, payload_json, is_sei, indicative_name, sei_protocol, sei_upgrade, sei_upgraded_bands
            FROM sites
            WHERE lat BETWEEN ? AND ? AND lon BETWEEN ? AND ? $activeClause
            ORDER BY entity ASC, is_sei ASC, station_id ASC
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

    /** Accent-insensitive search across cities, station IDs, and SEI NomeIndicativo names. */
    fun search(rawQuery: String, limit: Int = 20): List<AnatelSearchHit> {
        val q = rawQuery.trim()
        if (q.isEmpty()) return emptyList()
        val db = readableDatabase
        val out = ArrayList<AnatelSearchHit>(limit)

        // 1. Exact station ID match if numeric.
        val asId = q.toLongOrNull()
        if (asId != null) {
            db.rawQuery(
                "SELECT station_id, entity, city, uf, lat, lon, is_sei, indicative_name FROM sites WHERE station_id = ? LIMIT 5",
                arrayOf(asId.toString()),
            ).use { c ->
                while (c.moveToNext()) {
                    val isSei = c.getInt(6) == 1
                    val indName = c.getString(7)?.trim().orEmpty()
                    val label = if (isSei && indName.isNotEmpty()) "$indName (SEI)" else "#${c.getLong(0)}"
                    out.add(
                        AnatelSearchHit(
                            title = "${c.getString(1)} · $label",
                            subtitle = "${c.getString(2)} / ${c.getString(3)}",
                            lat = c.getDouble(4),
                            lon = c.getDouble(5),
                            stationId = c.getLong(0),
                        ),
                    )
                }
            }
        }

        // 2. SEI NomeIndicativo match (when query has >= 2 chars).
        val norm = AnatelCsvParser.stripAccents(q).lowercase(Locale.ROOT)
        if (norm.length >= 2 && out.size < limit) {
            val seiLimit = (limit - out.size).coerceAtMost(8)
            db.rawQuery(
                """
                SELECT station_id, entity, indicative_name, city, uf, lat, lon
                FROM sites
                WHERE active = 1 AND is_sei = 1 AND indicative_norm LIKE ?
                LIMIT ?
                """.trimIndent(),
                arrayOf("%$norm%", seiLimit.toString()),
            ).use { c ->
                while (c.moveToNext() && out.size < limit) {
                    val sid = c.getLong(0)
                    if (out.any { it.stationId == sid }) continue
                    out.add(
                        AnatelSearchHit(
                            title = "${c.getString(1)} · ${c.getString(2)} (SEI)",
                            subtitle = "${c.getString(3)} / ${c.getString(4)}",
                            lat = c.getDouble(5),
                            lon = c.getDouble(6),
                            stationId = sid,
                        ),
                    )
                }
            }
        }

        // 3. City search (grouped with average lat/lon and tower count).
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
                val upgradedRaw = c.getString(16).orEmpty()
                val upgradedBands = if (upgradedRaw.isBlank()) emptySet() else upgradedRaw.split(',').filter { it.isNotBlank() }.toSet()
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
                        isSei = c.getInt(12) == 1,
                        isSeiUpgrade = c.getInt(15) == 1,
                        seiUpgradedBands = upgradedBands,
                        indicativeName = c.getString(13)?.takeIf { it.isNotBlank() },
                        seiProtocol = c.getString(14)?.takeIf { it.isNotBlank() },
                    ),
                )
            }
        }
        return out
    }

    /** One persisted TA measurement stored in `ta_measurements`. */
    data class TaMeasurementRow(
        val id: Long,
        val cellId: Long,
        val nodeId: Long,
        val lat: Double,
        val lon: Double,
        val taDistM: Double,
        val taStepM: Double,
        val rsrp: Double?,
        val gpsAccM: Double?,
        val recordedAt: Long,
    )

    /** Queries persisted TA measurements for a node (eNB/gNB) or specific cell. */
    fun queryTaMeasurements(
        mcc: String,
        mnc: String,
        rat: String,
        nodeId: Long,
        limit: Int = 40,
    ): List<TaMeasurementRow> {
        val out = ArrayList<TaMeasurementRow>()
        readableDatabase.rawQuery(
            """
            SELECT id, cell_id, node_id, lat, lon, ta_dist_m, ta_step_m, rsrp, gps_acc_m, recorded_at
            FROM ta_measurements
            WHERE mcc = ? AND mnc = ? AND rat = ? AND node_id = ?
            ORDER BY recorded_at DESC
            LIMIT ?
            """.trimIndent(),
            arrayOf(mcc, mnc, rat, nodeId.toString(), limit.toString()),
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    TaMeasurementRow(
                        id = c.getLong(0),
                        cellId = c.getLong(1),
                        nodeId = c.getLong(2),
                        lat = c.getDouble(3),
                        lon = c.getDouble(4),
                        taDistM = c.getDouble(5),
                        taStepM = c.getDouble(6),
                        rsrp = if (c.isNull(7)) null else c.getDouble(7),
                        gpsAccM = if (c.isNull(8)) null else c.getDouble(8),
                        recordedAt = c.getLong(9),
                    ),
                )
            }
        }
        return out
    }

    /** Inserts a new spatially-distinct TA measurement and prunes oldest excess rows for the node. */
    fun insertTaMeasurement(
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
        maxPerNode: Int = 36,
    ) {
        val db = writableDatabase
        val cv = ContentValues().apply {
            put("mcc", mcc)
            put("mnc", mnc)
            put("rat", rat)
            put("cell_id", cellId)
            put("node_id", nodeId)
            put("lat", lat)
            put("lon", lon)
            put("ta_dist_m", taDistM)
            put("ta_step_m", taStepM)
            if (rsrp != null) put("rsrp", rsrp) else putNull("rsrp")
            if (gpsAccM != null) put("gps_acc_m", gpsAccM) else putNull("gps_acc_m")
            put("recorded_at", recordedAt)
        }
        db.insert("ta_measurements", null, cv)
        // Keep bounded per node (delete oldest beyond maxPerNode)
        db.execSQL(
            """
            DELETE FROM ta_measurements
            WHERE id IN (
                SELECT id FROM ta_measurements
                WHERE mcc = ? AND mnc = ? AND rat = ? AND node_id = ?
                ORDER BY recorded_at DESC
                LIMIT -1 OFFSET ?
            )
            """.trimIndent(),
            arrayOf(mcc, mnc, rat, nodeId.toString(), maxPerNode.toString()),
        )
    }

    fun clearTaMeasurements() {
        writableDatabase.delete("ta_measurements", null, null)
    }

    private fun placeholders(count: Int): String = Array(count) { "?" }.joinToString(",")

    companion object {
        private const val DB_NAME = "anatel_sites.db"
        private const val DB_VERSION = 5
    }
}
