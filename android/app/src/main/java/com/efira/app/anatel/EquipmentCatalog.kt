package com.efira.app.anatel

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.util.Locale

/**
 * Resolves 12-digit Anatel homologation codes (RRU / Antenna) to model names,
 * vendor, MIMO configuration, and Massive MIMO flag.
 *
 * Loads the bundled assets/anatel/equipments.json by default and prefers a user-imported
 * override at filesDir/anatel/equipments.json when present.
 */
class EquipmentCatalog(private val context: Context) {
    @Volatile
    private var byId: Map<String, EquipmentInfo> = emptyMap()

    val size: Int get() = byId.size

    fun load() {
        val overrideFile = overrideFile()
        val parsed = runCatching {
            if (overrideFile.exists()) {
                overrideFile.inputStream().use(::parseJson)
            } else {
                context.assets.open(ASSET_PATH).use(::parseJson)
            }
        }.getOrDefault(emptyMap())
        byId = parsed
    }

    /** Saves a user-imported equipments.json and reloads the catalog. Returns loaded entry count. */
    fun importJson(input: InputStream): Int {
        val bytes = input.readBytes()
        val parsed = parseJson(bytes.inputStream())
        if (parsed.isEmpty()) throw IllegalArgumentException("No valid equipment entries found in JSON")
        val target = overrideFile()
        target.parentFile?.mkdirs()
        target.writeBytes(bytes)
        byId = parsed
        return parsed.size
    }

    fun lookup(anatelId: String?): EquipmentInfo? {
        if (anatelId.isNullOrBlank()) return null
        return byId[anatelId] ?: byId[anatelId.padStart(12, '0')]
    }

    /** Short normalized vendor name for dynamic filtering (e.g. "Ericsson", "Huawei", "Nokia", "ZTE"). */
    fun normalizedVendor(anatelId: String?): String? {
        val raw = lookup(anatelId)?.vendor?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return normalizeVendorName(raw)
    }

    private fun overrideFile(): File = File(File(context.filesDir, "anatel"), "equipments.json")

    companion object {
        private const val ASSET_PATH = "anatel/equipments.json"

        /**
         * Parses both Django dumpdata format:
         * `[{"model": "cells.equipment", "pk": 1, "fields": {"anatel_id": "...", "names": "[...]", "vendor": "...", "mimo": "...", "massive_mimo": true}}]`
         * and flat JSON array format:
         * `[{"anatel_id": "...", "names": [...], "vendor": "...", "mimo": "...", "massive_mimo": true}]`
         */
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
                val id = rawId.padStart(12, '0')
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
                lower.contains("nokia") || lower.contains("alcatel-lucent") -> "Nokia"
                lower.contains("zte") -> "ZTE"
                lower.contains("samsung") -> "Samsung"
                lower.contains("nec ") || lower == "nec" -> "NEC"
                lower.contains("commscope") || lower.contains("andrew") -> "CommScope"
                lower.contains("kathrein") -> "Kathrein"
                lower.contains("comba") -> "Comba"
                lower.contains("rfs") || lower.contains("radio frequency systems") -> "RFS"
                lower.contains("motorola") -> "Motorola"
                lower.contains("siemens") -> "Siemens"
                else -> raw.take(28)
            }
        }
    }
}
