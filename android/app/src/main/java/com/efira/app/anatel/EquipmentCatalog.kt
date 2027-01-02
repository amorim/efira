package com.efira.app.anatel

import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.util.Locale

/**
 * In-memory lookup for 12-digit Anatel homologation codes (RRU / Antenna),
 * populated from the `equipments` table bundled inside the downloaded Anatel cache database.
 */
class EquipmentCatalog {
    @Volatile
    private var byId: Map<String, EquipmentInfo> = emptyMap()

    @Volatile
    private var normalizedVendorById: Map<String, String> = emptyMap()

    val size: Int get() = byId.size

    fun replaceAll(items: List<EquipmentInfo>) {
        val cap = items.size * 4 / 3 + 16
        val map = HashMap<String, EquipmentInfo>(cap)
        val vendorMap = HashMap<String, String>(cap)
        for (eq in items) {
            val id = normalizeAnatelId(eq.anatelId)
            map[id] = eq
            val rawVendor = eq.vendor.trim()
            if (rawVendor.isNotEmpty()) {
                vendorMap[id] = normalizeVendorName(rawVendor)
            }
        }
        byId = map
        normalizedVendorById = vendorMap
    }

    fun clear() {
        byId = emptyMap()
        normalizedVendorById = emptyMap()
    }

    fun lookup(anatelId: String?): EquipmentInfo? {
        if (anatelId.isNullOrBlank()) return null
        val direct = byId[anatelId]
        if (direct != null) return direct
        val norm = normalizeAnatelId(anatelId)
        return if (norm !== anatelId) byId[norm] else null
    }

    /** Short normalized vendor name for dynamic filtering (e.g. "Ericsson", "Huawei", "Nokia", "ZTE"). */
    fun normalizedVendor(anatelId: String?): String? {
        if (anatelId.isNullOrBlank()) return null
        val direct = normalizedVendorById[anatelId]
        if (direct != null) return direct
        val norm = normalizeAnatelId(anatelId)
        return if (norm !== anatelId) normalizedVendorById[norm] else null
    }

    companion object {
        private fun normalizeAnatelId(raw: String): String {
            if (raw.length >= 12) return raw
            for (i in 0 until raw.length) {
                if (!raw[i].isDigit()) return raw
            }
            return raw.padStart(12, '0')
        }

        fun parseJson(input: InputStream): Map<String, EquipmentInfo> {
            val text = input.bufferedReader(Charsets.UTF_8).readText().trim()
            if (text.isEmpty()) return emptyMap()
            val arr = JSONArray(text)
            val result = HashMap<String, EquipmentInfo>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val fields = obj.optJSONObject("fields") ?: obj
                val rawId = fields.optString("anatel_id", "").trim()
                if (rawId.isEmpty()) continue
                val id = normalizeAnatelId(rawId)
                val vendor = fields.optString("vendor", "").replace("&amp;", "&").trim()
                val names = parseNames(fields)
                val mimo = fields.optString("mimo", "").trim().takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
                val massiveMimo = fields.optBoolean("massive_mimo", false)
                result[id] = EquipmentInfo(
                    anatelId = id,
                    names = names,
                    vendor = vendor,
                    mimo = mimo,
                    massiveMimo = massiveMimo,
                )
            }
            return result
        }

        private fun parseNames(fields: JSONObject): List<String> {
            val raw = fields.opt("names") ?: return emptyList()
            val arr = when (raw) {
                is JSONArray -> raw
                is String -> runCatching { JSONArray(raw) }.getOrNull()
                else -> null
            } ?: return emptyList()
            val out = ArrayList<String>(arr.length())
            for (i in 0 until arr.length()) {
                val s = arr.optString(i, "").trim()
                if (s.isNotEmpty() && s !in out) out.add(s)
            }
            return out
        }

        fun normalizeVendorName(raw: String): String {
            val lower = raw.lowercase(Locale.ROOT)
            return when {
                lower.contains("ericsson") -> "Ericsson"
                lower.contains("huawei") -> "Huawei"
                lower.contains("nokia") || lower.contains("alcatel") || lower.contains("siemens") -> "Nokia"
                lower.contains("zte") -> "ZTE"
                lower.contains("samsung") -> "Samsung"
                lower.contains("nec ") || lower == "nec" -> "NEC"
                lower.contains("commscope") || lower.contains("andrew") -> "CommScope"
                lower.contains("kathrein") -> "Kathrein"
                lower.contains("comba") -> "Comba"
                lower.contains("rfs") || lower.contains("radio frequency systems") -> "RFS"
                lower.contains("datang") -> "Datang"
                lower.contains("fiberhome") -> "FiberHome"
                lower.contains("motorola") -> "Motorola"
                lower.contains("baicells") -> "Baicells"
                lower.contains("cict") -> "CICT Mobile"
                lower.contains("airspan") -> "Airspan"
                lower.contains("sercomm") -> "Sercomm"
                lower.contains("casa systems") -> "Casa Systems"
                else -> raw.take(28)
            }
        }
    }
}
