package com.efira.app.modem

/**
 * The SIM's reading filled in from what its session knew beside it then: what the modem does not report, or not in this
 * window. Every reading on the pages goes through this, the one kept of a SIM without service too.
 *
 * [held]: link state as last seen, and zero amounts, for windows without a grant. [ports]: CSI-RS ports, BWPs, CSI reports
 * and SRS switching from RRC; [readAt]: when the reading was taken. [rach]: the LTE timing advance of the last random access.
 * [frames]: bands for channels two bands share, carrier widths, SCell uplinks, SSB beams and the network's power limits from
 * RRC. [bands]: the phone's maximum power by NR band from its UE Capability, for the power headroom.
 */
fun ResolvedSim.filledIn(
    held: LinkHeld?, ports: CsiPorts?, readAt: Long?, rach: Map<Int, List<RachAccess>>?, frames: Map<Int, NrFrame>?, bands: Map<Int, CapabilityBands>?,
): ResolvedSim {
    val frame = frames?.get(sim.slot)
    return withHeld(held).withPorts(ports, readAt).withAccessTa(rach).withNrBands(frame).withPscell(frame).withLteBands(frame).withNrWidths(frame)
        .withNrBeams(frame).withNrUplinks(frame).withNrMaxPower(bands?.get(sim.slot)).withNrPowerLimit(frame)
}
