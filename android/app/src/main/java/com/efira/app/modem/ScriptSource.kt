package com.efira.app.modem

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.File

/**
 * Synthetic readings for debug builds, since the emulator has no real network. Plays `modem_script.json` from the
 * app's files directory frame by frame, in a loop:
 *
 * `{"intervalMs": 1500, "frames": [{"sims": [{"slot": 0, "carrier": "Vodafone", "mode": "LTE_CA", "cells": [
 *   {"rat": "LTE", "role": "PRIMARY", "mcc": "262", "mnc": "02", "cellId": 28595743, "pci": 97, "arfcn": 1500, "band": 3,
 *    "bandwidthKhz": 20000, "rsrp": -95, "rsrq": -11, "rssi": -67, "sinr": 12.5, "cqi": 11, "timingAdvance": 7}]}]}]}`
 *
 * A frame without SIMs is read as a restarting modem ([Blocked.NO_SIM]). A SIM may carry `"diag"` with the root helper's
 * statistics as sent (DiagStats.parse). Diagnostics-fed data appears only for root sources, so a top-level
 * `"as": "SHANNON"` (or "QUALCOMM") marks the readings as coming from one.
 */
class ScriptSource(private val file: File) {
    fun readings(): Flow<Reading> = flow {
        val root = runCatching { Json.parseToJsonElement(file.readText()).jsonObject }.getOrNull()
        val frames = root?.get("frames")?.jsonArray.orEmpty().map { it.jsonObject }
        if (frames.isEmpty()) {
            emit(Reading.Stopped(Blocked.NO_SIM))
            return@flow
        }
        val interval = root?.get("intervalMs")?.jsonPrimitive?.longOrNull ?: 1_500L
        val kind = root?.text("as")?.let { name -> SourceKind.entries.firstOrNull { it.name == name } } ?: SourceKind.SCRIPT
        var at = 0
        while (true) {
            val sims = frames[at % frames.size].sims()
            emit(if (sims.isEmpty()) Reading.Stopped(Blocked.NO_SIM) else Reading.Cells(RadioSnapshot(kind, System.currentTimeMillis(), sims)))
            at++
            delay(interval)
        }
    }.flowOn(Dispatchers.IO)

    private fun JsonObject.sims(): List<SimRadio> = get("sims")?.jsonArray.orEmpty().mapIndexed { index, raw ->
        val sim = raw.jsonObject
        SimRadio(
            subscriptionId = sim.int("subscriptionId") ?: (index + 1),
            slot = sim.int("slot") ?: index,
            carrier = sim.text("carrier").orEmpty(),
            mode = sim.text("mode")?.let { name -> NetworkMode.entries.firstOrNull { it.name == name } } ?: NetworkMode.LTE,
            cells = sim["cells"]?.jsonArray.orEmpty().mapNotNull { it.jsonObject.cell() }.ordered(),
            diag = sim["diag"]?.let { runCatching { com.efira.app.modem.qc.DiagStats.parse(org.json.JSONObject(it.toString())) }.getOrNull() },
        )
    }

    private fun JsonObject.cell(): RadioCell? {
        val rat = text("rat")?.let { name -> Rat.entries.firstOrNull { it.name == name } } ?: return null
        val role = text("role")?.let { name -> CellRole.entries.firstOrNull { it.name == name } } ?: CellRole.NEIGHBOUR
        return RadioCell(
            rat = rat, role = role, mcc = text("mcc"), mnc = text("mnc"), tac = int("tac"),
            cellId = get("cellId")?.jsonPrimitive?.longOrNull, pci = int("pci"), arfcn = int("arfcn"), band = int("band"),
            bandwidthKhz = int("bandwidthKhz"), rsrp = number("rsrp"), rsrq = number("rsrq"), rssi = number("rssi"),
            sinr = number("sinr"), cqi = int("cqi"), timingAdvance = int("timingAdvance"), beam = int("beam"),
        )
    }

    private fun JsonObject.text(key: String): String? = get(key)?.jsonPrimitive?.takeIf { it.isString }?.content
    private fun JsonObject.int(key: String): Int? = get(key)?.jsonPrimitive?.intOrNull
    private fun JsonObject.number(key: String): Double? = get(key)?.jsonPrimitive?.doubleOrNull

    companion object {
        const val FILE = "modem_script.json"
    }
}
