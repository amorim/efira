package com.efira.app.remotemodem

import com.efira.app.remotemtk.RemoteMtkStatus
import com.efira.app.speedtest.LocalNetwork
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Supported remote modem protocols. */
enum class RemoteDeviceType(
    val key: String,
    val label: String,
    val defaultPort: Int,
) {
    QUALCOMM("qualcomm", "Qualcomm", 43555),
    MEDIATEK("mediatek", "MediaTek", 10001);

    companion object {
        fun fromKey(key: String?): RemoteDeviceType =
            entries.firstOrNull { it.key.equals(key, ignoreCase = true) } ?: QUALCOMM
    }
}

/** A user-configured wireless/TCP remote modem device. */
data class RemoteDevice(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val type: RemoteDeviceType,
    val host: String,
    val port: Int = type.defaultPort,
) {
    val endpoint: String get() = "$host:$port"

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("type", type.key)
        .put("host", host)
        .put("port", port)

    companion object {
        fun fromJson(obj: JSONObject): RemoteDevice? {
            val id = obj.optString("id").trim().ifEmpty { return null }
            val name = obj.optString("name").trim().ifEmpty { return null }
            val type = RemoteDeviceType.fromKey(obj.optString("type"))
            val host = obj.optString("host").trim().ifEmpty { return null }
            val port = obj.optInt("port", -1)
            if (port !in 1..65535) return null
            return RemoteDevice(id = id, name = name, type = type, host = host, port = port)
        }

        fun encodeList(devices: List<RemoteDevice>): String =
            JSONArray().apply { devices.forEach { put(it.toJson()) } }.toString()

        fun decodeList(raw: String?): List<RemoteDevice> {
            if (raw.isNullOrBlank()) return emptyList()
            return runCatching {
                val array = JSONArray(raw)
                buildList(array.length()) {
                    for (i in 0 until array.length()) {
                        array.optJSONObject(i)?.let(::fromJson)?.let(::add)
                    }
                }
            }.getOrDefault(emptyList())
        }

        /** Basic host validation (IPv4, IPv6 without brackets, or hostname; no whitespace or port). */
        fun validHost(raw: String): Boolean {
            val host = raw.trim()
            if (host.isEmpty() || host.length > 253) return false
            return host.none { it.isWhitespace() || it == '/' || it == '@' }
        }

        fun parsePort(raw: String): Int? = raw.trim().toIntOrNull()?.takeIf { it in 1..65535 }

        /** Parses a legacy "host:port" string into host and port, if valid. */
        fun parseHostPort(endpoint: String): Pair<String, Int>? {
            val cleaned = endpoint.trim()
            val colon = cleaned.lastIndexOf(':')
            if (colon <= 0 || colon == cleaned.lastIndex) return null
            val host = cleaned.substring(0, colon).trim()
            val port = parsePort(cleaned.substring(colon + 1)) ?: return null
            if (!validHost(host)) return null
            return host to port
        }
    }
}

/** Unified live connection status for either a Qualcomm or MediaTek remote modem. */
data class RemoteModemStatus(
    val active: Boolean = false,
    val connecting: Boolean = false,
    val connected: Boolean = false,
    val endpoint: String = "",
    val detail: String = "",
    val rateBps: Long = 0,
    val count: Long = 0,
    val countLabel: String = "logs",
    val extraCount: Long = 0,
    val extraLabel: String = "",
    val error: String = "",
    val hostName: String = "",
    val kernel: String = "",
    val hardware: String = "",
) {
    val localNetworkBlocked: Boolean get() = error == LocalNetwork.BLOCKED
    fun formatRate(): String = when {
        rateBps >= 1_048_576L -> "%.1f MB/s".format(rateBps / 1_048_576.0)
        rateBps >= 1_024L -> "%.1f KB/s".format(rateBps / 1_024.0)
        else -> "$rateBps B/s"
    }

    fun statusLine(fallback: String): String {
        if (connected) {
            return listOfNotNull(
                detail.ifEmpty { endpoint }.ifEmpty { null },
                formatRate(),
                if (count > 0) "$count $countLabel" else null,
                if (extraCount > 0 && extraLabel.isNotEmpty()) "$extraCount $extraLabel" else null,
            ).joinToString(" · ")
        }
        if (error.isNotEmpty()) return error
        if (connecting) return "Connecting to $endpoint…"
        return fallback
    }

    companion object {
        fun fromMtk(status: RemoteMtkStatus): RemoteModemStatus = RemoteModemStatus(
            active = status.active,
            connecting = status.connecting,
            connected = status.connected,
            endpoint = status.endpoint,
            detail = listOf(status.hardware, status.software).filter { it.isNotEmpty() }.joinToString(" · "),
            rateBps = status.rateBps,
            count = status.records,
            countLabel = "rec",
            extraCount = status.otaCount,
            extraLabel = "OTA",
            error = status.error,
        )
    }
}
