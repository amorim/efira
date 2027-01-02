package com.efira.app.anatel

import org.json.JSONArray
import org.json.JSONObject

/** Supported cellular technologies from Anatel Licenciamento. */
enum class AnatelTech(val code: String, val label: String, val bit: Int) {
    NR("NR", "5G NR", 1 shl 0),
    LTE("LTE", "4G LTE", 1 shl 1),
    WCDMA("WCDMA", "3G WCDMA", 1 shl 2),
    GSM("GSM", "2G GSM", 1 shl 3),
    CDMA("CDMA", "CDMA", 1 shl 4);

    companion object {
        fun fromCode(raw: String): AnatelTech? = when (raw.trim().uppercase()) {
            "NR", "5G" -> NR
            "LTE", "4G" -> LTE
            "WCDMA", "WDCMA", "UMTS", "3G" -> WCDMA
            "GSM", "2G" -> GSM
            "CDMA" -> CDMA
            else -> null
        }

        fun fromBitmask(mask: Int): List<AnatelTech> = entries.filter { (mask and it.bit) != 0 }
    }
}

/** Which technology's sector petals to draw on the map. */
enum class SectorTechMode(val label: String) {
    OFF("Off"),
    AUTO("Auto (serving)"),
    NR("5G NR"),
    LTE("4G LTE"),
    WCDMA("3G WCDMA"),
    GSM("2G GSM"),
    CDMA("CDMA");

    fun toTech(): AnatelTech? = when (this) {
        NR -> AnatelTech.NR
        LTE -> AnatelTech.LTE
        WCDMA -> AnatelTech.WCDMA
        GSM -> AnatelTech.GSM
        CDMA -> AnatelTech.CDMA
        OFF, AUTO -> null
    }
}

/** When to show the estimated serving tower overlay from Anatel data. */
enum class EstimationMode(val label: String) {
    AUTO("When no cell file matches"),
    ALWAYS("Always"),
    OFF("Off"),
}

/** How often to automatically check and download the preloaded Anatel cache from GitHub. */
enum class AnatelAutoUpdateInterval(val label: String, val intervalMs: Long) {
    DAILY("Daily", 24L * 3600_000L),
    WEEKLY("Weekly", 7L * 24L * 3600_000L),
    NEVER("Never", Long.MAX_VALUE),
}

/** A contiguous carrier block after merging adjacent spectrum chunks in the same (station, tech, band). */
data class MergedCarrier(
    val centerTxMhz: Double,
    val bwMhz: Double,
    val lowMhz: Double,
    val highMhz: Double,
    val rxMhz: Double? = null,
    val nrMode: String? = null,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("tx", centerTxMhz)
        put("bw", bwMhz)
        put("lo", lowMhz)
        put("hi", highMhz)
        if (rxMhz != null) put("rx", rxMhz)
        if (nrMode != null) put("nm", nrMode)
    }

    companion object {
        fun fromJson(o: JSONObject): MergedCarrier = MergedCarrier(
            centerTxMhz = o.optDouble("tx", 0.0),
            bwMhz = o.optDouble("bw", 0.0),
            lowMhz = o.optDouble("lo", 0.0),
            highMhz = o.optDouble("hi", 0.0),
            rxMhz = if (o.has("rx") && !o.isNull("rx")) o.optDouble("rx") else null,
            nrMode = o.optString("nm", "").takeIf { it.isNotEmpty() },
        )
    }
}

/** Per-band summary for one technology on a station. */
data class AnatelBandInfo(
    val band: String,
    val carriers: List<MergedCarrier>,
    val powerW: Double? = null,
    val rruCode: String? = null,
    val antennaCode: String? = null,
    val licensingDate: String? = null,
    val nrMode: String? = null,
) {
    val totalBwMhz: Double get() = carriers.sumOf { it.bwMhz }

    fun toJson(): JSONObject = JSONObject().apply {
        put("b", band)
        put("c", JSONArray().apply { carriers.forEach { put(it.toJson()) } })
        if (powerW != null) put("p", powerW)
        if (rruCode != null) put("r", rruCode)
        if (antennaCode != null) put("a", antennaCode)
        if (licensingDate != null) put("d", licensingDate)
        if (nrMode != null) put("nm", nrMode)
    }

    companion object {
        fun fromJson(o: JSONObject): AnatelBandInfo {
            val arr = o.optJSONArray("c")
            val carriers = if (arr == null) emptyList() else List(arr.length()) { MergedCarrier.fromJson(arr.getJSONObject(it)) }
            return AnatelBandInfo(
                band = o.optString("b", "?"),
                carriers = carriers,
                powerW = if (o.has("p") && !o.isNull("p")) o.optDouble("p") else null,
                rruCode = o.optString("r", "").takeIf { it.isNotEmpty() },
                antennaCode = o.optString("a", "").takeIf { it.isNotEmpty() },
                licensingDate = o.optString("d", "").takeIf { it.isNotEmpty() },
                nrMode = o.optString("nm", "").takeIf { it.isNotEmpty() },
            )
        }
    }
}

/** One physical antenna sector for a specific technology on a station. */
data class AnatelSector(
    val azimuthDeg: Int,
    val beamwidthDeg: Double? = null,
    val heightM: Double? = null,
    val tiltDeg: Double? = null,
    val gainDbi: Double? = null,
    val powerW: Double? = null,
    val rruCode: String? = null,
    val antennaCode: String? = null,
    val bands: List<String> = emptyList(),
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("az", azimuthDeg)
        if (beamwidthDeg != null) put("bw", beamwidthDeg)
        if (heightM != null) put("h", heightM)
        if (tiltDeg != null) put("t", tiltDeg)
        if (gainDbi != null) put("g", gainDbi)
        if (powerW != null) put("p", powerW)
        if (rruCode != null) put("r", rruCode)
        if (antennaCode != null) put("a", antennaCode)
        if (bands.isNotEmpty()) put("b", JSONArray(bands))
    }

    companion object {
        fun fromJson(o: JSONObject): AnatelSector {
            val bArr = o.optJSONArray("b")
            val bands = if (bArr == null) emptyList() else List(bArr.length()) { bArr.optString(it) }.filter { it.isNotEmpty() }
            return AnatelSector(
                azimuthDeg = o.optInt("az", 0),
                beamwidthDeg = if (o.has("bw") && !o.isNull("bw")) o.optDouble("bw") else null,
                heightM = if (o.has("h") && !o.isNull("h")) o.optDouble("h") else null,
                tiltDeg = if (o.has("t") && !o.isNull("t")) o.optDouble("t") else null,
                gainDbi = if (o.has("g") && !o.isNull("g")) o.optDouble("g") else null,
                powerW = if (o.has("p") && !o.isNull("p")) o.optDouble("p") else null,
                rruCode = o.optString("r", "").takeIf { it.isNotEmpty() },
                antennaCode = o.optString("a", "").takeIf { it.isNotEmpty() },
                bands = bands,
            )
        }
    }
}

/** All carriers and sectors for a single technology on a station. */
data class AnatelTechInfo(
    val tech: String,
    val bands: List<AnatelBandInfo>,
    val sectors: List<AnatelSector>,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("t", tech)
        put("b", JSONArray().apply { bands.forEach { put(it.toJson()) } })
        put("s", JSONArray().apply { sectors.forEach { put(it.toJson()) } })
    }

    companion object {
        fun fromJson(o: JSONObject): AnatelTechInfo {
            val bArr = o.optJSONArray("b")
            val sArr = o.optJSONArray("s")
            val bands = if (bArr == null) emptyList() else List(bArr.length()) { AnatelBandInfo.fromJson(bArr.getJSONObject(it)) }
            val sectors = if (sArr == null) emptyList() else List(sArr.length()) { AnatelSector.fromJson(sArr.getJSONObject(it)) }
            return AnatelTechInfo(
                tech = o.optString("t", ""),
                bands = bands,
                sectors = sectors,
            )
        }
    }
}

/** Full serialized payload stored in SQLite for a station. */
data class AnatelSitePayload(
    val techs: List<AnatelTechInfo>,
) {
    fun toJsonString(): String = toJsonString(StringBuilder(512), techs)

    companion object {
        /**
         * Fast streaming JSON serializer using a reusable [StringBuilder] instead of allocating
         * ~20-30 `JSONObject`/`JSONArray`/`LinkedHashMap` instances per site (~3M objects over 120k sites).
         */
        fun toJsonString(sb: StringBuilder, techs: List<AnatelTechInfo>): String {
            sb.setLength(0)
            sb.append("{\"techs\":[")
            for (ti in techs.indices) {
                if (ti > 0) sb.append(',')
                val t = techs[ti]
                sb.append("{\"t\":")
                appendJsonString(sb, t.tech)
                sb.append(",\"b\":[")
                for (bi in t.bands.indices) {
                    if (bi > 0) sb.append(',')
                    val b = t.bands[bi]
                    sb.append("{\"b\":")
                    appendJsonString(sb, b.band)
                    sb.append(",\"c\":[")
                    for (ci in b.carriers.indices) {
                        if (ci > 0) sb.append(',')
                        val c = b.carriers[ci]
                        sb.append("{\"tx\":").append(c.centerTxMhz)
                        sb.append(",\"bw\":").append(c.bwMhz)
                        sb.append(",\"lo\":").append(c.lowMhz)
                        sb.append(",\"hi\":").append(c.highMhz)
                        if (c.rxMhz != null) sb.append(",\"rx\":").append(c.rxMhz)
                        if (c.nrMode != null) {
                            sb.append(",\"nm\":")
                            appendJsonString(sb, c.nrMode)
                        }
                        sb.append('}')
                    }
                    sb.append(']')
                    if (b.powerW != null) sb.append(",\"p\":").append(b.powerW)
                    if (b.rruCode != null) {
                        sb.append(",\"r\":")
                        appendJsonString(sb, b.rruCode)
                    }
                    if (b.antennaCode != null) {
                        sb.append(",\"a\":")
                        appendJsonString(sb, b.antennaCode)
                    }
                    if (b.licensingDate != null) {
                        sb.append(",\"d\":")
                        appendJsonString(sb, b.licensingDate)
                    }
                    if (b.nrMode != null) {
                        sb.append(",\"nm\":")
                        appendJsonString(sb, b.nrMode)
                    }
                    sb.append('}')
                }
                sb.append("],\"s\":[")
                for (si in t.sectors.indices) {
                    if (si > 0) sb.append(',')
                    val s = t.sectors[si]
                    sb.append("{\"az\":").append(s.azimuthDeg)
                    if (s.beamwidthDeg != null) sb.append(",\"bw\":").append(s.beamwidthDeg)
                    if (s.heightM != null) sb.append(",\"h\":").append(s.heightM)
                    if (s.tiltDeg != null) sb.append(",\"t\":").append(s.tiltDeg)
                    if (s.gainDbi != null) sb.append(",\"g\":").append(s.gainDbi)
                    if (s.powerW != null) sb.append(",\"p\":").append(s.powerW)
                    if (s.rruCode != null) {
                        sb.append(",\"r\":")
                        appendJsonString(sb, s.rruCode)
                    }
                    if (s.antennaCode != null) {
                        sb.append(",\"a\":")
                        appendJsonString(sb, s.antennaCode)
                    }
                    if (s.bands.isNotEmpty()) {
                        sb.append(",\"b\":[")
                        for (sbi in s.bands.indices) {
                            if (sbi > 0) sb.append(',')
                            appendJsonString(sb, s.bands[sbi])
                        }
                        sb.append(']')
                    }
                    sb.append('}')
                }
                sb.append("]}")
            }
            sb.append("]}")
            return sb.toString()
        }

        private fun appendJsonString(sb: StringBuilder, s: String) {
            sb.append('"')
            for (i in 0 until s.length) {
                when (val c = s[i]) {
                    '"' -> sb.append("\\\"")
                    '\\' -> sb.append("\\\\")
                    '\b' -> sb.append("\\b")
                    '\u000C' -> sb.append("\\f")
                    '\n' -> sb.append("\\n")
                    '\r' -> sb.append("\\r")
                    '\t' -> sb.append("\\t")
                    else -> if (c.code < 0x20) {
                        sb.append("\\u00")
                        val hex = c.code
                        sb.append("0123456789abcdef"[hex ushr 4])
                        sb.append("0123456789abcdef"[hex and 0xF])
                    } else {
                        sb.append(c)
                    }
                }
            }
            sb.append('"')
        }

        fun fromJsonString(raw: String): AnatelSitePayload {
            val o = JSONObject(raw)
            val arr = o.optJSONArray("techs")
            val techs = if (arr == null) emptyList() else List(arr.length()) { AnatelTechInfo.fromJson(arr.getJSONObject(it)) }
            return AnatelSitePayload(techs)
        }
    }
}

/** Full Anatel cell site record (from Licenciamento or pending SEI filing). */
data class AnatelSite(
    val stationId: Long,
    val uf: String,
    val city: String,
    val address: String,
    val entity: String,
    val lat: Double,
    val lon: Double,
    val active: Boolean,
    val techMask: Int,
    val hasMassiveMimo: Boolean,
    val vendors: List<String>,
    val techs: List<AnatelTechInfo>,
    val isSei: Boolean = false,
    val isSeiUpgrade: Boolean = false,
    val seiUpgradedBands: Set<String> = emptySet(),
    val indicativeName: String? = null,
    val seiProtocol: String? = null,
) {
    fun techInfo(tech: AnatelTech): AnatelTechInfo? = techs.firstOrNull { it.tech == tech.code }

    val greatestTech: AnatelTech?
        get() = AnatelTech.entries.firstOrNull { (techMask and it.bit) != 0 }

    /** Display identifier: NomeIndicativo for new SEI sites without station ID, #stationId for licensed/upgraded sites. */
    val displayId: String
        get() = if (isSei && !isSeiUpgrade) {
            indicativeName?.takeIf { it.isNotBlank() }
                ?: seiProtocol?.takeIf { it.isNotBlank() }
                ?: if (stationId >= SEI_SYNTHETIC_ID_BASE) "SEI" else "#$stationId"
        } else {
            "#$stationId"
        }

    companion object {
        const val SEI_SYNTHETIC_ID_BASE = 9_000_000_000L
    }
}

/** Lightweight site record for map rendering and clustering. */
data class AnatelSitePin(
    val stationId: Long,
    val entity: String,
    val lat: Double,
    val lon: Double,
    val active: Boolean,
    val techMask: Int,
    val sectorsForTech: List<AnatelSector> = emptyList(),
    val isSei: Boolean = false,
)

/** Spatial-grid cluster for fast rendering across all 27 states (single-site cells carry pin metadata). */
data class AnatelClusterCell(
    val lat: Double,
    val lon: Double,
    val count: Int,
    val minLat: Double,
    val maxLat: Double,
    val minLon: Double,
    val maxLon: Double,
    val singleStationId: Long? = null,
    val singleEntity: String? = null,
    val singleActive: Boolean = true,
    val singleIsSei: Boolean = false,
)

/** Equipment metadata loaded from equipments.json. */
data class EquipmentInfo(
    val anatelId: String,
    val names: List<String>,
    val vendor: String,
    val mimo: String? = null,
    val massiveMimo: Boolean = false,
)

/** Active filter criteria for displaying Anatel sites. Empty sets mean "all". */
data class AnatelFilter(
    val entities: Set<String> = emptySet(),
    val techs: Set<String> = emptySet(),
    val bands: Set<String> = emptySet(),
    val vendors: Set<String> = emptySet(),
    val nrModes: Set<String> = emptySet(),
    val massiveMimoOnly: Boolean = false,
    val showInactive: Boolean = false,
    val showSei: Boolean = true,
    val seiOnly: Boolean = false,
) {
    val activeCount: Int
        get() = entities.size + techs.size + bands.size + vendors.size + nrModes.size +
            (if (massiveMimoOnly) 1 else 0) + (if (showInactive) 1 else 0) +
            (if (!showSei) 1 else 0) + (if (seiOnly) 1 else 0)

    fun toJsonString(): String = JSONObject().apply {
        put("entities", JSONArray(entities.toList()))
        put("techs", JSONArray(techs.toList()))
        put("bands", JSONArray(bands.toList()))
        put("vendors", JSONArray(vendors.toList()))
        put("nrModes", JSONArray(nrModes.toList()))
        put("massiveMimoOnly", massiveMimoOnly)
        put("showInactive", showInactive)
        put("showSei", showSei)
        put("seiOnly", seiOnly)
    }.toString()

    companion object {
        fun fromJsonString(raw: String): AnatelFilter {
            val o = JSONObject(raw)
            fun strSet(key: String): Set<String> {
                val arr = o.optJSONArray(key) ?: return emptySet()
                return LinkedHashSet<String>(arr.length()).apply {
                    for (i in 0 until arr.length()) {
                        val s = arr.optString(i, "")
                        if (s.isNotEmpty()) add(s)
                    }
                }
            }
            return AnatelFilter(
                entities = strSet("entities"),
                techs = strSet("techs"),
                bands = strSet("bands"),
                vendors = strSet("vendors"),
                nrModes = strSet("nrModes"),
                massiveMimoOnly = o.optBoolean("massiveMimoOnly", false),
                showInactive = o.optBoolean("showInactive", false),
                showSei = o.optBoolean("showSei", true),
                seiOnly = o.optBoolean("seiOnly", false),
            )
        }
    }
}

/** Dynamic filter options extracted from the locally synced SQLite database. */
data class AnatelFilterOptions(
    val entities: List<String> = emptyList(),
    val techs: List<String> = emptyList(),
    val bands: List<String> = emptyList(),
    val bandTechs: Map<String, Set<String>> = emptyMap(),
    val vendors: List<String> = emptyList(),
    val nrModes: List<String> = emptyList(),
    val hasMassiveMimo: Boolean = false,
    val hasInactive: Boolean = false,
    val hasSei: Boolean = false,
    val seiSites: Int = 0,
    val totalSites: Int = 0,
    val syncedUfs: List<UfSyncInfo> = emptyList(),
)

/** Metadata for one synced Brazilian state (UF). */
data class UfSyncInfo(
    val uf: String,
    val syncedAtMs: Long,
    val siteCount: Int,
)

/** Live progress reported by AnatelSyncService. */
data class AnatelSyncProgress(
    val running: Boolean = false,
    val ufsTotal: Int = 0,
    val ufsDone: Int = 0,
    val currentUf: String? = null,
    val phase: String = "",
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = -1L,
    val processedSites: Int = 0,
    val error: String? = null,
    val cancelled: Boolean = false,
)

/** Search hit for city or station lookup. */
data class AnatelSearchHit(
    val title: String,
    val subtitle: String,
    val lat: Double,
    val lon: Double,
    val stationId: Long? = null,
)

/** Estimated serving tower candidate and scoring breakdown. */
data class TowerCandidate(
    val site: AnatelSite,
    val score: Double,
    val confidence: Double,
    val distanceM: Double,
    val taDistanceM: Double?,
    val bearingFromTowerDeg: Double,
    val matchedSector: AnatelSector?,
    val matchedBands: List<String>,
    val reasons: List<String>,
)

/** High-confidence trilaterated position when no matching Anatel tower exists in the database. */
data class UnknownTowerGuess(
    val lat: Double,
    val lon: Double,
    val radiusM: Double,
    val sampleCount: Int,
    val entity: String?,
    val rat: AnatelTech,
)

/** Full estimation output for the active serving cell. */
data class TowerEstimationResult(
    val simSlot: Int,
    val phoneLat: Double,
    val phoneLon: Double,
    val taDistanceM: Double?,
    val taUncertaintyM: Double?,
    val servingRat: AnatelTech?,
    val servingEntity: String?,
    val candidates: List<TowerCandidate>,
    val sampleCount: Int,
    val unknownTowerGuess: UnknownTowerGuess? = null,
) {
    val best: TowerCandidate? get() = candidates.firstOrNull()

    /** True when multiple candidates are close in score and no single tower clearly wins. */
    val isAmbiguous: Boolean
        get() {
            val first = candidates.firstOrNull() ?: return false
            val second = candidates.getOrNull(1) ?: return false
            return first.confidence < 0.72 || (first.score - second.score) < 1.5
        }

    /** The winning candidate ONLY when unambiguous; null when multiple towers are plausible. */
    val confidentBest: TowerCandidate?
        get() = if (!isAmbiguous) best else null

    /** All plausible candidates (e.g. tied towers on the same TA ring) for low-accuracy display. */
    val plausibleCandidates: List<TowerCandidate>
        get() {
            val first = candidates.firstOrNull() ?: return emptyList()
            return candidates.filter { first.score - it.score <= 2.2 && it.confidence >= 0.12 }.take(4)
        }
}

/** Brazilian states with approximate bounding boxes for GPS auto-suggestion. */
data class BrazilianUf(
    val code: String,
    val name: String,
    val minLat: Double,
    val maxLat: Double,
    val minLon: Double,
    val maxLon: Double,
)

object BrazilianStates {
    val ALL: List<BrazilianUf> = listOf(
        BrazilianUf("AC", "Acre", -11.15, -7.11, -73.99, -66.62),
        BrazilianUf("AL", "Alagoas", -10.50, -8.81, -38.24, -35.15),
        BrazilianUf("AM", "Amazonas", -9.82, 2.25, -73.80, -56.10),
        BrazilianUf("AP", "Amapá", -1.24, 4.44, -54.87, -49.87),
        BrazilianUf("BA", "Bahia", -18.35, -8.53, -46.62, -37.34),
        BrazilianUf("CE", "Ceará", -7.86, -2.78, -41.42, -37.25),
        BrazilianUf("DF", "Distrito Federal", -16.05, -15.50, -48.29, -47.31),
        BrazilianUf("ES", "Espírito Santo", -21.30, -17.89, -41.88, -39.68),
        BrazilianUf("GO", "Goiás", -19.50, -12.39, -53.25, -45.91),
        BrazilianUf("MA", "Maranhão", -10.26, -1.04, -48.76, -41.79),
        BrazilianUf("MG", "Minas Gerais", -22.92, -14.23, -51.05, -39.86),
        BrazilianUf("MS", "Mato Grosso do Sul", -24.07, -17.17, -58.17, -50.92),
        BrazilianUf("MT", "Mato Grosso", -18.04, -7.35, -61.63, -50.22),
        BrazilianUf("PA", "Pará", -9.84, 2.59, -58.90, -46.06),
        BrazilianUf("PB", "Paraíba", -8.30, -6.02, -38.77, -34.79),
        BrazilianUf("PE", "Pernambuco", -9.48, -7.15, -41.36, -34.81),
        BrazilianUf("PI", "Piauí", -10.93, -2.74, -45.99, -40.37),
        BrazilianUf("PR", "Paraná", -26.72, -22.52, -54.62, -48.02),
        BrazilianUf("RJ", "Rio de Janeiro", -23.37, -20.76, -44.89, -40.96),
        BrazilianUf("RN", "Rio Grande do Norte", -6.98, -4.83, -38.58, -34.97),
        BrazilianUf("RO", "Rondônia", -13.69, -7.97, -66.81, -59.77),
        BrazilianUf("RR", "Roraima", -1.58, 5.27, -64.83, -58.89),
        BrazilianUf("RS", "Rio Grande do Sul", -33.75, -27.08, -57.65, -49.69),
        BrazilianUf("SC", "Santa Catarina", -29.35, -25.96, -53.84, -48.35),
        BrazilianUf("SE", "Sergipe", -11.57, -9.51, -38.25, -36.39),
        BrazilianUf("SP", "São Paulo", -25.31, -19.78, -53.11, -44.16),
        BrazilianUf("TO", "Tocantins", -13.47, -5.17, -50.74, -45.70),
    )

    val CODES: List<String> = ALL.map { it.code }

    /** Best-guess UF for a GPS position (prefers smallest matching bounding box, e.g. DF over GO). */
    fun guessUf(lat: Double, lon: Double): BrazilianUf? = ALL
        .filter { lat in it.minLat..it.maxLat && lon in it.minLon..it.maxLon }
        .minByOrNull { (it.maxLat - it.minLat) * (it.maxLon - it.minLon) }
}
