package com.efira.app.anatel

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.util.Arrays
import java.util.Locale

/**
 * Local SQLite store for processed Anatel cell sites ("anatel_sites.db").
 * Uses Android's built-in SQLiteOpenHelper (zero extra Gradle dependencies) for
 * fast bulk import, city/station search, and TA tower matching.
 *
 * Viewport rendering and filtering run in RAM via [AnatelPinCache], backed by compact
 * summary columns (`bands_csv`, `vendors_csv`, `nr_modes_csv`) directly on `sites` so
 * daily imports write a single row per station without maintaining a ~450k-row facets table.
 */
class AnatelDb(context: Context) : SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {

    init {
        setWriteAheadLoggingEnabled(true)
    }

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
                bands_csv TEXT NOT NULL DEFAULT '',
                nr_modes_csv TEXT NOT NULL DEFAULT '',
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
        createSiteIndexes(db)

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

    private fun createSiteIndexes(db: SQLiteDatabase) {
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_sites_geo ON sites(lat, lon)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_sites_sei ON sites(indicative_norm) WHERE is_sei = 1")
    }

    private fun dropSiteIndexes(db: SQLiteDatabase) {
        db.execSQL("DROP INDEX IF EXISTS idx_sites_geo")
        db.execSQL("DROP INDEX IF EXISTS idx_sites_sei")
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
        if (oldVersion < 6) {
            db.execSQL("ALTER TABLE sites ADD COLUMN bands_csv TEXT NOT NULL DEFAULT ''")
            db.execSQL("ALTER TABLE sites ADD COLUMN nr_modes_csv TEXT NOT NULL DEFAULT ''")
            // Backfill per-site band and NR mode summaries from legacy site_facets before dropping it.
            val hasFacets = db.rawQuery(
                "SELECT 1 FROM sqlite_master WHERE type='table' AND name='site_facets'",
                null,
            ).use { it.moveToFirst() }
            if (hasFacets) {
                val updStmt = db.compileStatement("UPDATE sites SET bands_csv = ?, nr_modes_csv = ? WHERE station_id = ?")
                db.rawQuery(
                    """
                    SELECT station_id,
                           COALESCE(GROUP_CONCAT(DISTINCT CASE WHEN band != '?' AND band != '' THEN tech || ':' || CASE WHEN band = '7P' THEN '7' ELSE band END END), ''),
                           COALESCE(GROUP_CONCAT(DISTINCT CASE WHEN nr_mode != '' THEN nr_mode END), '')
                    FROM site_facets
                    GROUP BY station_id
                    """.trimIndent(),
                    null,
                ).use { c ->
                    while (c.moveToNext()) {
                        updStmt.clearBindings()
                        updStmt.bindString(1, c.getString(1).orEmpty())
                        updStmt.bindString(2, c.getString(2).orEmpty())
                        updStmt.bindLong(3, c.getLong(0))
                        updStmt.executeUpdateDelete()
                    }
                }
                db.execSQL("DROP TABLE IF EXISTS site_facets")
            }
            db.execSQL("DROP INDEX IF EXISTS idx_sites_uf")
            db.execSQL("DROP INDEX IF EXISTS idx_sites_city_norm")
            db.execSQL("DROP INDEX IF EXISTS idx_sites_entity")
            db.execSQL("DROP INDEX IF EXISTS idx_sites_indicative_norm")
            createSiteIndexes(db)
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
     *
     * Fast bulk-import design:
     * - Drops secondary indexes before the 120k sorted primary-key inserts and recreates them via
     *   SQLite's merge-sort index build at the end of the transaction.
     * - Diffs existing active station IDs in memory instead of rewriting every row twice (`UPDATE active = 0`),
     *   so only truly decommissioned stations are marked inactive (`active = 0`).
     * - Writes compact per-site summary columns (`bands_csv`, `vendors_csv`, `nr_modes_csv`) directly on
     *   `sites` instead of maintaining a ~450k-row `site_facets` table.
     * - Never touches `ta_measurements` so collected TA circles persist across daily DB updates.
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
        runCatching {
            db.rawQuery("PRAGMA temp_store = MEMORY", null).use { it.moveToFirst() }
            db.rawQuery("PRAGMA cache_size = -16384", null).use { it.moveToFirst() }
        }

        val ufCounts = HashMap<String, Int>(32)
        var inserted = 0
        var header: AnatelBinaryCodec.Header? = null
        db.beginTransaction()
        try {
            // Snapshot currently active non-new-SEI station IDs in ascending PK order so we can mark
            // absent stations inactive at the end without rewriting all 120k existing rows twice.
            val prevActiveCount = db.rawQuery(
                "SELECT COUNT(*) FROM sites WHERE active = 1 AND NOT (is_sei = 1 AND sei_upgrade = 0)",
                null,
            ).use { if (it.moveToFirst()) it.getInt(0) else 0 }
            val oldActiveIds = LongArray(prevActiveCount)
            if (prevActiveCount > 0) {
                var i = 0
                db.rawQuery(
                    "SELECT station_id FROM sites WHERE active = 1 AND NOT (is_sei = 1 AND sei_upgrade = 0) ORDER BY station_id ASC",
                    null,
                ).use { c ->
                    while (c.moveToNext() && i < prevActiveCount) {
                        oldActiveIds[i++] = c.getLong(0)
                    }
                }
            }
            val seenOld = BooleanArray(oldActiveIds.size)
            var oldIdx = 0
            var prevIncomingId = Long.MIN_VALUE

            // Remove old brand-new pending SEI rows so graduated/superseded SEI sites never linger as ghost inactive rows.
            // Keep licensed sites that had a pending SEI upgrade (sei_upgrade = 1) so their inactive history is preserved.
            db.execSQL("DELETE FROM sites WHERE is_sei = 1 AND sei_upgrade = 0")

            // Drop secondary indexes during bulk upsert; recreating them after the loop uses fast merge-sort.
            dropSiteIndexes(db)

            val siteStmt = db.compileStatement(
                """
                INSERT OR REPLACE INTO sites
                (station_id, uf, city, city_norm, address, entity, lat, lon, active, tech_mask, has_massive_mimo, vendors_csv, bands_csv, nr_modes_csv, payload_json, is_sei, sei_upgrade, sei_upgraded_bands, indicative_name, indicative_norm, sei_protocol)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, 1, ?, ?, ?, ?, ?, ?, 0, 0, '', '', '', '')
                """.trimIndent(),
            )

            val vendors = LinkedHashSet<String>(4)
            val nrModes = LinkedHashSet<String>(4)
            val seenBands = HashSet<String>(16)
            val bandsSb = StringBuilder(64)
            val jsonSb = StringBuilder(2048)
            val cityNormCache = HashMap<String, String>(6144)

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

                    if (oldActiveIds.isNotEmpty()) {
                        val sid = site.stationId
                        if (sid >= prevIncomingId) {
                            prevIncomingId = sid
                            while (oldIdx < oldActiveIds.size && oldActiveIds[oldIdx] < sid) oldIdx++
                            if (oldIdx < oldActiveIds.size && oldActiveIds[oldIdx] == sid) {
                                seenOld[oldIdx] = true
                                oldIdx++
                            }
                        } else {
                            val pos = Arrays.binarySearch(oldActiveIds, sid)
                            if (pos >= 0) seenOld[pos] = true
                        }
                    }

                    vendors.clear()
                    nrModes.clear()
                    seenBands.clear()
                    bandsSb.setLength(0)
                    var hasMassive = false
                    val techs = site.techs
                    for (ti in techs.indices) {
                        val tech = techs[ti]
                        val bands = tech.bands
                        for (bi in bands.indices) {
                            val band = bands[bi]
                            val rru = band.rruCode
                            if (rru != null) {
                                val eq = catalog.lookup(rru)
                                if (eq != null) {
                                    if (eq.massiveMimo) hasMassive = true
                                    catalog.normalizedVendor(rru)?.let(vendors::add)
                                }
                            }
                            val rawBand = band.band
                            if (rawBand.isNotEmpty() && rawBand != "?") {
                                val cleanBand = if (rawBand == "7P") "7" else rawBand
                                val tag = "${tech.tech}:$cleanBand"
                                if (seenBands.add(tag)) {
                                    if (bandsSb.isNotEmpty()) bandsSb.append(',')
                                    bandsSb.append(tag)
                                }
                            }
                            val nm = band.nrMode
                            if (!nm.isNullOrEmpty()) nrModes.add(nm)
                        }
                    }

                    val cityNorm = cityNormCache.getOrPut(site.city) {
                        AnatelCsvParser.stripAccents(site.city).lowercase(Locale.ROOT)
                    }
                    val payload = AnatelSitePayload.toJsonString(jsonSb, techs)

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
                    siteStmt.bindString(11, if (vendors.isEmpty()) "" else vendors.joinToString(","))
                    siteStmt.bindString(12, bandsSb.toString())
                    siteStmt.bindString(13, if (nrModes.isEmpty()) "" else nrModes.joinToString(","))
                    siteStmt.bindString(14, payload)
                    siteStmt.executeInsert()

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

            // Mark only genuinely absent stations inactive (preserves historical inactive sites without double-writing active ones).
            if (oldActiveIds.isNotEmpty()) {
                val deactivateStmt = db.compileStatement("UPDATE sites SET active = 0 WHERE station_id = ?")
                for (i in oldActiveIds.indices) {
                    if (!seenOld[i]) {
                        deactivateStmt.clearBindings()
                        deactivateStmt.bindLong(1, oldActiveIds[i])
                        deactivateStmt.executeUpdateDelete()
                    }
                }
            }

            createSiteIndexes(db)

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

    fun clearAll() {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("sites", null, null)
            db.delete("uf_meta", null, null)
            db.delete("equipments", null, null)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** Dynamically computes all available filter options from the synced local database. */
    fun queryFilterOptions(): AnatelFilterOptions = AnatelPinCache.loadWithFilterOptions(this).second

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

    companion object {
        private const val DB_NAME = "anatel_sites.db"
        private const val DB_VERSION = 6
    }
}
