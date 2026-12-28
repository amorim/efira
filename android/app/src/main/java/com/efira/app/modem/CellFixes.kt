package com.efira.app.modem

/**
 * The cells of a reading put right where Android or a MediaTek modem gives them wrong ([mediatek]: a phone with one).
 * Done as a session takes a reading, live or from a log, so that logs written before read right too.
 */
internal fun RadioSnapshot.corrected(mediatek: Boolean): RadioSnapshot {
    val fixed = sims.map { sim -> sim.oneCellAChannel().let { if (mediatek) it.withCarrierRssi() else it } }
    return if (fixed.indices.all { fixed[it] === sims[it] }) this else copy(sims = fixed)
}

/**
 * One cell in use on a channel: carriers aggregated with each other never share one. Android's cells and the radio's
 * list of carriers can be a second or two apart: as the PSCell or the PCell changes, one names the old cell and the
 * other the new one, for a single carrier. The primary cell stays, else the one the modem measures, else the first
 * (the cell list's own); another with levels is a neighbour, one without is only the carrier told twice.
 */
private fun SimRadio.oneCellAChannel(): SimRadio {
    if (cells.none { it.role == CellRole.SECONDARY }) return this
    val shared = cells.filter { it.role != CellRole.NEIGHBOUR && it.arfcn != null }.groupBy { it.rat to it.arfcn }.values.filter { it.size > 1 }
    if (shared.isEmpty()) return this
    val gone = java.util.IdentityHashMap<RadioCell, RadioCell>()
    for (same in shared) {
        val kept = same.firstOrNull { it.role == CellRole.PRIMARY } ?: same.firstOrNull { measured(it) } ?: same.first()
        for (cell in same) if (cell !== kept && cell.role == CellRole.SECONDARY) gone[cell] = kept
    }
    val left = cells.mapNotNull { cell ->
        val kept = gone[cell] ?: return@mapNotNull cell
        if (cell.pci == kept.pci || cell.rsrp == null) null else cell.copy(role = CellRole.NEIGHBOUR, bandwidthKhz = null)
    }
    val aggregated = left.any { it.role == CellRole.SECONDARY && it.rat == Rat.LTE }
    return copy(mode = if (mode == NetworkMode.LTE_CA && !aggregated) NetworkMode.LTE else mode, cells = left.ordered())
}

private fun SimRadio.measured(cell: RadioCell): Boolean = when (cell.rat) {
    Rat.NR -> diag?.nr.orEmpty().any { it.pci == cell.pci && it.arfcn == cell.arfcn?.toLong() }
    Rat.LTE -> diag?.carriers.orEmpty().any { it.pci == cell.pci && it.earfcn == cell.arfcn?.toLong() }
    else -> false
}

/**
 * LTE RSSI over the whole carrier (TS 36.214, [rssiOf]). On MediaTek both Android's value and the modem's records have
 * it per resource block: RSRP − RSRQ within about 2 dB (LR12A to NR17), so 17 to 20 dB below the
 * carrier's at 10 to 20 MHz.
 */
private fun SimRadio.withCarrierRssi(): SimRadio {
    if (cells.none { it.rat == Rat.LTE && it.rssi != null }) return this
    return copy(cells = cells.map { cell ->
        if (cell.rat != Rat.LTE || cell.rssi == null) cell else cell.copy(rssi = rssiOf(cell.rsrp, cell.rsrq, cell.bandwidthKhz?.let { it / 1000.0 }))
    })
}
