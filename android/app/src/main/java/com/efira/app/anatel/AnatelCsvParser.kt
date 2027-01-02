package com.efira.app.anatel

import java.text.Normalizer
import java.util.Locale

/** One cleaned row extracted from an Anatel Licenciamento CSV. */
data class ParsedAnatelRow(
    val stationId: Long,
    val entity: String,
    val uf: String,
    val city: String,
    val address: String,
    val tech: AnatelTech,
    val nrMode: String?,
    val band: String,
    val freqTxMhz: Double?,
    val freqRxMhz: Double?,
    val bwMhz: Double?,
    val azimuthDeg: Int?,
    val beamwidthDeg: Double?,
    val heightM: Double?,
    val tiltDeg: Double?,
    val gainDbi: Double?,
    val powerW: Double?,
    val rruCode: String?,
    val antennaCode: String?,
    val licensingDate: String?,
    val lat: Double,
    val lon: Double,
)

/**
 * Streaming line-by-line parser & cleaner for Anatel Licenciamento CSV files.
 * Handles Anatel's known CSV defects (unescaped commas in address/complement,
 * triple-quoted headers, "WDCMA" typo, "5G"->"NR", DMS coordinates, and Roraima
 * northern-hemisphere latitudes).
 */
object AnatelCsvParser {
    private val TECH_PREFILTER = Regex("""(?<![A-Za-z0-9])(NR|LTE|WCDMA|WDCMA|GSM|5G|CDMA)(?![A-Za-z0-9])""")
    private val DIGITS_ONLY = Regex("""\d+""")

    /** Column index map built from the CSV header row. */
    class Header(
        val separator: Char,
        val columnCount: Int,
        val entity: Int,
        val stationId: Int,
        val address: Int,
        val uf: Int,
        val emission: Int,
        val tech: Int,
        val techType: Int,
        val freqTx: Int,
        val freqRx: Int,
        val azimuth: Int,
        val antennaCode: Int,
        val gain: Int,
        val beamwidth: Int,
        val tilt: Int,
        val polarization: Int,
        val height: Int,
        val rruCode: Int,
        val power: Int,
        val lat: Int,
        val lon: Int,
        val licensingDate: Int,
        val city: Int,
    )

    fun parseHeader(rawLine: String): Header? {
        val clean = rawLine.replace("\uFEFF", "").replace("\u0000", "").trim()
        if (clean.isEmpty()) return null
        val sep = if (clean.count { it == '|' } > 5) '|' else ','
        val cols = splitCsv(clean, sep).map { it.replace("\"", "").trim() }
        if (cols.size < 30) return null

        fun idx(vararg names: String): Int =
            cols.indexOfFirst { col -> names.any { col.equals(it, ignoreCase = true) } }

        val stationIdx = idx("NumEstacao")
        val techIdx = idx("Tecnologia")
        val latIdx = idx("Latitude")
        val lonIdx = idx("Longitude")
        if (stationIdx < 0 || techIdx < 0 || latIdx < 0 || lonIdx < 0) return null

        return Header(
            separator = sep,
            columnCount = cols.size,
            entity = idx("NomeEntidade"),
            stationId = stationIdx,
            address = idx("EnderecoEstacao"),
            uf = idx("SiglaUf"),
            emission = idx("DesignacaoEmissao"),
            tech = techIdx,
            techType = idx("tipoTecnologia"),
            freqTx = idx("FreqTxMHz"),
            freqRx = idx("FreqRxMHz"),
            azimuth = idx("Azimute"),
            antennaCode = idx("CodEquipamentoAntena"),
            gain = idx("GanhoAntena"),
            beamwidth = idx("AnguloMeiaPotenciaAntena"),
            tilt = idx("AnguloElevacao"),
            polarization = idx("Polarizacao"),
            height = idx("AlturaAntena"),
            rruCode = idx("CodEquipamentoTransmissor"),
            power = idx("PotenciaTransmissorWatts"),
            lat = latIdx,
            lon = lonIdx,
            licensingDate = idx("DataLicenciamento"),
            city = idx("Municipio.NomeMunicipio", "NomeMunicipio"),
        )
    }

    /** Fast line-level pre-filter before full CSV tokenization. */
    fun mightBeCellularRow(line: String): Boolean = TECH_PREFILTER.containsMatchIn(line)

    /** Parses a single CSV data line into a [ParsedAnatelRow], or null if non-cellular / invalid. */
    fun parseLine(rawLine: String, header: Header, fallbackUf: String): ParsedAnatelRow? {
        if (!mightBeCellularRow(rawLine)) return null
        val clean = rawLine.replace("\u0000", "")
        var fields = splitCsv(clean, header.separator)
        if (fields.size < 30) return null

        // Repair malformed Anatel rows where unescaped commas in EnderecoEstacao / EndComplemento
        // push all subsequent columns to the right.
        if (fields.size > header.columnCount) {
            fields = repairExtraColumns(fields, header) ?: return null
        }

        fun get(index: Int): String = if (index in fields.indices) fields[index].trim() else ""

        val rawTech = AnatelTech.fromCode(get(header.tech)) ?: return null
        val stationId = get(header.stationId).toLongOrNull() ?: return null
        val uf = get(header.uf).uppercase(Locale.ROOT).ifEmpty { fallbackUf }

        val lat = parseCoordinate(get(header.lat), isLat = true, uf = uf) ?: return null
        val lon = parseCoordinate(get(header.lon), isLat = false, uf = uf) ?: return null
        // Sanity check: Brazil bounding box (-34..6 lat, -75..-32 lon)
        if (lat < -35.0 || lat > 6.5 || lon < -75.0 || lon > -31.0) return null

        val freqTx = parseDouble(get(header.freqTx))
        val freqRx = parseDouble(get(header.freqRx))
        val bwMhz = SpectrumAggregator.parseEmissionBwMhz(get(header.emission))
        val band = frequencyToBand(rawTech, freqTx ?: freqRx)
        // Band 78 (3.5 GHz) and 258 (26 GHz) are strictly 5G NR in Brazil; Anatel occasionally mislabels them as LTE.
        val tech = if ((band == "78" || band == "258") && rawTech == AnatelTech.LTE) AnatelTech.NR else rawTech

        val azRaw = parseDouble(get(header.azimuth))
        val azimuth = azRaw?.toInt()?.takeIf { it in 0..360 }?.let { it % 360 }

        val nrMode = get(header.techType).uppercase(Locale.ROOT).takeIf {
            tech == AnatelTech.NR && (it == "SA" || it == "NSA" || it == "SA-NSA")
        }

        return ParsedAnatelRow(
            stationId = stationId,
            entity = normalizeEntity(get(header.entity)),
            uf = uf,
            city = get(header.city),
            address = get(header.address),
            tech = tech,
            nrMode = nrMode,
            band = band,
            freqTxMhz = freqTx,
            freqRxMhz = freqRx,
            bwMhz = bwMhz,
            azimuthDeg = azimuth,
            beamwidthDeg = parseDouble(get(header.beamwidth))?.takeIf { it in 5.0..360.0 },
            heightM = parseDouble(get(header.height))?.takeIf { it > 0.0 && it < 500.0 },
            tiltDeg = parseDouble(get(header.tilt))?.takeIf { it in -45.0..90.0 },
            gainDbi = parseDouble(get(header.gain))?.takeIf { it in 0.0..60.0 },
            powerW = parseDouble(get(header.power))?.takeIf { it > 0.0 && it < 50000.0 },
            rruCode = normalizeEquipmentCode(get(header.rruCode)),
            antennaCode = normalizeEquipmentCode(get(header.antennaCode)),
            licensingDate = get(header.licensingDate).take(10).takeIf { it.length == 10 },
            lat = lat,
            lon = lon,
        )
    }

    /**
     * When unescaped commas inside EnderecoEstacao (col 6) or EndComplemento (col 7) split the line
     * into extra columns, columns 0..5 stay aligned and columns from SiglaUf (col 8) onward are shifted
     * right by `extra = fields.size - header.columnCount`. Merge the overflow back into address.
     */
    private fun repairExtraColumns(fields: List<String>, header: Header): List<String>? {
        val extra = fields.size - header.columnCount
        if (extra <= 0 || header.uf <= header.address) return fields

        // Verify the shifted UF column actually looks like a 2-letter UF and shifted tech looks valid.
        val shiftedUfIdx = header.uf + extra
        val shiftedTechIdx = header.tech + extra
        if (shiftedUfIdx in fields.indices && shiftedTechIdx in fields.indices) {
            val candidateUf = fields[shiftedUfIdx].trim()
            val candidateTech = fields[shiftedTechIdx].trim()
            if (candidateUf.length == 2 && candidateUf.all { it.isLetter() } && AnatelTech.fromCode(candidateTech) != null) {
                val mergedAddress = fields.subList(header.address, header.address + 1 + extra)
                    .joinToString(", ") { it.trim() }
                val repaired = ArrayList<String>(header.columnCount)
                for (i in 0 until header.address) repaired.add(fields[i])
                repaired.add(mergedAddress)
                for (i in (header.address + 1 + extra) until fields.size) repaired.add(fields[i])
                if (repaired.size == header.columnCount) return repaired
            }
        }
        return null
    }

    /** Parses a CSV line supporting quoted fields and doubled quotes. */
    fun splitCsv(line: String, sep: Char): List<String> {
        val out = ArrayList<String>(44)
        val cur = StringBuilder(32)
        var inQuotes = false
        var i = 0
        while (i < line.length) {
            val c = line[i]
            if (c == '"') {
                if (inQuotes && i + 1 < line.length && line[i + 1] == '"') {
                    cur.append('"')
                    i += 2
                    continue
                }
                inQuotes = !inQuotes
            } else if (c == sep && !inQuotes) {
                out.add(cur.toString())
                cur.setLength(0)
            } else {
                cur.append(c)
            }
            i++
        }
        out.add(cur.toString())
        return out
    }

    /**
     * Parses decimal or Anatel DMS coordinates (e.g. "-22.471917", "22S281890", "48W575586").
     * Preserves valid positive northern-hemisphere latitudes (e.g. Roraima, Amapá, Amazonas, Pará).
     */
    fun parseCoordinate(raw: String, isLat: Boolean, uf: String): Double? {
        if (raw.isBlank()) return null
        val s = raw.trim().replace(',', '.')
        val upper = s.uppercase(Locale.ROOT)
        val hemiIdx = upper.indexOfFirst { it == 'S' || it == 'N' || it == 'W' || it == 'E' }
        if (hemiIdx >= 0) {
            val hemi = upper[hemiIdx]
            val deg = upper.substring(0, hemiIdx).toDoubleOrNull() ?: return null
            val rest = upper.substring(hemiIdx + 1).filter { it.isDigit() }
            if (rest.length < 4) return null
            val min = rest.substring(0, 2).toDoubleOrNull() ?: return null
            val secStr = rest.substring(2)
            val sec = if (secStr.length > 2) {
                "${secStr.substring(0, 2)}.${secStr.substring(2)}".toDoubleOrNull()
            } else {
                secStr.toDoubleOrNull()
            } ?: return null
            val sign = if (hemi == 'S' || hemi == 'W') -1.0 else 1.0
            return sign * (deg + min / 60.0 + sec / 3600.0)
        }

        var value = s.toDoubleOrNull() ?: return null
        if (!isLat && value > 0.0) {
            // All of Brazil is in the western hemisphere (negative longitude).
            value = -value
        } else if (isLat && value > 5.5) {
            // Brazil's northernmost point is ~5.27° N (Roraima). Any positive value > 5.5° is a missing minus sign.
            value = -value
        } else if (isLat && value > 0.0 && uf !in NORTHERN_UFS) {
            // States entirely south of the equator with a missing minus sign.
            value = -value
        }
        return value
    }

    private val NORTHERN_UFS = setOf("RR", "AP", "AM", "PA")

    private val ENTITY_ALIASES: List<Pair<Regex, String>> = listOf(
        Regex("""\bTELEFONICA\b""") to "Vivo",
        Regex("""\bVIVO\b""") to "Vivo",
        Regex("""\bGARLIAVA\b""") to "Vivo",
        Regex("""\bCLARO\b""") to "Claro",
        Regex("""\bNEXTEL\b""") to "Claro",
        Regex("""\bJONAVA\b""") to "Claro",
        Regex("""\bTIM\b""") to "TIM",
        Regex("""\bCOZANI\b""") to "TIM",
        Regex("""\bALGAR\b""") to "Algar",
        Regex("""\bCTBC\b""") to "Algar",
        Regex("""\bBRISANET\b""") to "Brisanet",
        Regex("""\bUNIFIQUE\b""") to "Unifique",
        Regex("""\bAMAZONIA\b.*\bTELECOM""") to "Unifique",
        Regex("""\bSERCOMTEL\b""") to "Sercomtel",
        Regex("""\bIEZ\b""") to "Iez! Telecom",
        Regex("""\bCLOUD2U\b""") to "Iez! Telecom",
        Regex("""\bLIGGA\b""") to "Ligga",
        Regex("""\bCOPEL\b""") to "Ligga",
        Regex("""\bGLOBO\b""") to "Globo",
        Regex("""\bWINITY\b""") to "Winity",
        Regex("""\bHIGHLINE\b""") to "Highline",
        Regex("""\bAMERICAN TOWER\b""") to "American Tower",
        Regex("""\bVELOSO\b""") to "Veloso",
        Regex("""\bSKY\b""") to "Sky",
        Regex("""\bOI\s+(?:MOVEL|S\.?A\.?)\b""") to "Oi",
    )

    /** Maps downlink/transmit frequency (MHz) to canonical 3GPP band number (matching Brazilian allocations). */
    fun frequencyToBand(tech: AnatelTech, freqMhz: Double?): String {
        if (freqMhz == null || freqMhz.isNaN() || freqMhz <= 0.0) return "?"
        return when (tech) {
            AnatelTech.CDMA -> when {
                freqMhz in 824.0..894.0 -> "BC0"
                freqMhz in 1850.0..1990.0 -> "BC1"
                else -> "?"
            }
            AnatelTech.GSM -> when {
                freqMhz in 869.0..894.0 -> "5"
                freqMhz in 925.0..960.0 -> "8"
                freqMhz in 1805.0..1880.0 -> "3"
                freqMhz in 1930.0..1990.0 -> "2"
                else -> "?"
            }
            AnatelTech.WCDMA -> when {
                freqMhz in 869.0..894.0 -> "5"
                freqMhz in 925.0..960.0 -> "8"
                freqMhz in 1805.0..1880.0 -> "3"
                freqMhz in 1930.0..1990.0 -> "2"
                freqMhz in 2110.0..2170.0 -> "1"
                else -> "?"
            }
            AnatelTech.LTE, AnatelTech.NR -> when {
                freqMhz in 450.0..470.0 -> "31"
                freqMhz in 758.0..803.0 -> "28"
                freqMhz in 869.0..894.0 -> "5"
                freqMhz in 925.0..960.0 -> "8"
                freqMhz in 1427.0..1518.0 -> "32"
                freqMhz in 1805.0..1880.0 -> "3"
                freqMhz in 1930.0..1990.0 -> "2"
                freqMhz in 2110.0..2170.0 -> "1"
                freqMhz in 2300.0..2400.0 -> "40"
                freqMhz in 2570.0..2620.0 -> "38"
                freqMhz in 2620.0..2690.0 -> "7"
                freqMhz in 3300.0..3800.0 -> "78"
                freqMhz in 24250.0..27500.0 -> "258"
                else -> "?"
            }
        }
    }

    /** Normalizes Brazilian operator legal names using strict word-boundary matching. */
    fun normalizeEntity(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return "Unknown"
        val folded = stripAccents(trimmed).uppercase(Locale.ROOT)
        for ((pattern, canonical) in ENTITY_ALIASES) {
            if (pattern.containsMatchIn(folded)) return canonical
        }
        return toTitleCase(trimmed)
    }

    private fun toTitleCase(input: String): String = buildString(input.length) {
        var newWord = true
        for (c in input) {
            if (c.isLetterOrDigit()) {
                append(if (newWord) c.titlecaseChar() else c.lowercaseChar())
                newWord = false
            } else {
                append(c)
                newWord = true
            }
        }
    }

    /** Extracts digits from an Anatel equipment homologation code and zero-pads to 12 chars. */
    fun normalizeEquipmentCode(raw: String): String? {
        val digits = DIGITS_ONLY.find(raw)?.value ?: return null
        if (digits.isEmpty() || digits.all { it == '0' }) return null
        return digits.padStart(12, '0')
    }

    /** Accent-stripped lowercase string for fast city/entity search. */
    fun stripAccents(input: String): String {
        val norm = Normalizer.normalize(input, Normalizer.Form.NFD)
        return buildString(norm.length) {
            for (c in norm) {
                if (Character.getType(c) != Character.NON_SPACING_MARK.toInt()) append(c)
            }
        }
    }

    private fun parseDouble(raw: String): Double? =
        raw.trim().replace(',', '.').takeIf { it.isNotEmpty() }?.toDoubleOrNull()
}
