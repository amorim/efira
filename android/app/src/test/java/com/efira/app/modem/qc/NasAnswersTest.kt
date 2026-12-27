package com.efira.app.modem.qc

import com.efira.app.modem.Rat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** NAS replies built by hand (no phone data), parsed into what the round uses. */
class NasAnswersTest {
    private fun value(type: Int, vararg bytes: Int) = intArrayOf(type, bytes.size and 0xFF, bytes.size shr 8, *bytes)

    private fun reply(vararg values: IntArray): QmiReply {
        val body = intArrayOf(0x02, 4, 0, 0, 0, 0, 0) + values.fold(IntArray(0)) { all, one -> all + one }
        return QmiReply.parse((intArrayOf(2, 1, 0, 0x4D, 0, body.size and 0xFF, body.size shr 8) + body).map { it.toByte() }.toByteArray())
    }

    private fun le16(v: Int) = intArrayOf(v and 0xFF, (v shr 8) and 0xFF)
    private fun le32(v: Long) = IntArray(4) { ((v shr (8 * it)) and 0xFF).toInt() }
    private fun text(digits: String) = IntArray(3) { digits.getOrNull(it)?.code ?: 0xFF }

    /** The fields every technology's cell has; [held] is the byte before each. */
    private fun camp(domain: Int, cellId: Long, mcc: String, mnc: String, held: Int = 1) = intArrayOf(
        held, domain, 1, 3, 1, 0, 1, 0, held, *le16(0x1234), held, *le32(cellId), 0, 0, 0, held, *text(mcc), *text(mnc),
    )

    @Test
    fun whereEveryTechnologyIsCamped() {
        val system = NasSystem.of(
            reply(
                value(0x12, 0, 0, 0), value(0x14, 2, 2, 1), value(0x4A, 1, 1, 0), value(0x13, 3, 3, 0),
                value(0x19, *camp(3, 29_166_368, "262", "01"), 1, *le16(26768)),
                value(0x17, *camp(1, 4711, "255", "03"), 1, 1, 1, 0),
                value(0x4B, *camp(2, 99, "310", "260")),
            ),
        )
        assertTrue(system.inService(Rat.LTE))
        assertFalse(system.limited(Rat.LTE))
        assertFalse(system.inService(Rat.GSM))
        assertFalse(system.limited(Rat.GSM))
        assertTrue(system.limited(Rat.NR))
        assertTrue(system.limited(Rat.WCDMA))

        val lte = system.camp(Rat.LTE)!!
        assertEquals(NasPlmn("262", "01"), lte.network)
        assertEquals(29_166_368L, lte.cellId)
        assertEquals(26768, lte.tac)
        assertEquals(3, lte.domain)
        assertNull(lte.egprs)

        val gsm = system.camp(Rat.GSM)!!
        assertEquals(true, gsm.egprs)
        assertNull(gsm.tac)
        assertEquals(NasPlmn("255", "03"), gsm.network)

        // NR's cell identity doesn't fit the common field: the modem has a separate value for it.
        val nr = system.camp(Rat.NR)!!
        assertNull(nr.cellId)
        assertEquals(NasPlmn("310", "260"), nr.network)
        assertNull(system.camp(Rat.WCDMA))
    }

    @Test
    fun anEmptyGsmCellIsNone() {
        // An X52 on its way from GSM to LTE: 19 bytes with nothing in them.
        val empty = intArrayOf(0xFF, 0xFF, 0xFF, 0xFF, 0, 0, 0, 0, 0, 0, 0, 0, 0xFF, 0xFF, 0xFF, 0xFF, 0, 0, 0)
        assertNull(NasLocation.of(reply(value(0x10, *empty))).gsm)
        // On the real channel 0 the cell has its network.
        val real = intArrayOf(0xFF, 0xFF, 0xFF, 0xFF, 0x62, 0xF2, 0x30, 0, 0, 0, 0, 0x1F, 0xFF, 0xFF, 0xFF, 0xFF, 0x1F, 0, 0)
        assertEquals(0, NasLocation.of(reply(value(0x10, *real))).gsm?.cell?.arfcn)
    }

    @Test
    fun aFieldTheModemMarksEmptyIsNotKnown() {
        val camp = NasSystem.of(reply(value(0x19, *camp(3, 29_166_368, "262", "01", held = 0), 0, *le16(26768)))).camp(Rat.LTE)!!
        assertNull(camp.domain)
        assertNull(camp.cellId)
        assertNull(camp.network)
        assertNull(camp.tac)
    }

    @Test
    fun theNrCellOfTheSystemInfo() {
        val system = NasSystem.of(
            reply(
                value(0x54, *le16(469)), value(0x60, *le32(636_000)), value(0x50, 0x01, 0x02, 0x03),
                value(0x5E, 0x10, 0x32, 0x54, 0x76, 0x08, 0, 0, 0), value(0x5F, 1, *text("262"), *text("01")),
            ),
        )
        assertEquals(469, system.nrPci)
        assertEquals(636_000L, system.nrArfcn)
        assertEquals(0x010203, system.nrTac)
        assertEquals(0x0876543210L, system.nrCellId)
        assertEquals(NasPlmn("262", "01"), system.network)
        // A tracking area of another length is invalid.
        assertNull(NasSystem.of(reply(value(0x50, 1, 2))).nrTac)
        assertNull(NasSystem.of(reply(value(0x50, 1, 2, 3, 4))).nrTac)
    }

    @Test
    fun aCellCutShortLeavesTheOthers() {
        val system = NasSystem.of(reply(value(0x14, 2, 2, 0), value(0x19, 1, 3, 1), value(0x17, *camp(1, 4711, "255", "03"))))
        assertTrue(system.inService(Rat.LTE))
        assertNull(system.camp(Rat.LTE))
        assertEquals(4711L, system.camp(Rat.GSM)!!.cellId)
    }

    @Test
    fun levelsAndTheModemsNotMeasured() {
        val notMeasured = le16(0x8000)
        val signal = NasSignal.of(
            reply(
                value(0x12, -71 and 0xFF),
                value(0x14, -61 and 0xFF, -10 and 0xFF, *le16(-95 and 0xFFFF), *notMeasured),
                value(0x17, *notMeasured, *le16(125)), value(0x18, *notMeasured),
            ),
        )
        assertEquals(-71, signal.gsmRssi)
        assertEquals(-61, signal.lteRssi)
        assertEquals(-10, signal.lteRsrq)
        assertEquals(-95, signal.lteRsrp)
        assertNull(signal.lteSnr)
        assertNull(signal.nrRsrp)
        assertNull(signal.nrRsrq)
        assertEquals(12.5, signal.nrSnr!!, 1e-9)

        val measured = NasSignal.of(reply(value(0x14, 0, 0, *le16(0), *le16(-35 and 0xFFFF)), value(0x17, *le16(-92 and 0xFFFF), *le16(165)), value(0x18, *le16(-11 and 0xFFFF))))
        assertEquals(-3.5, measured.lteSnr!!, 1e-9)
        assertEquals(-92, measured.nrRsrp)
        assertEquals(-11, measured.nrRsrq)
        assertEquals(16.5, measured.nrSnr!!, 1e-9)
    }

    /** PCI, then RSRQ, RSRP and RSSI in 0.1 dB, then the cell selection level. */
    private fun lteCell(pci: Int, rsrq: Int, rsrp: Int, rssi: Int) = intArrayOf(*le16(pci), *le16(rsrq and 0xFFFF), *le16(rsrp and 0xFFFF), *le16(rssi and 0xFFFF), 7, 0)

    /** 262-01 and 255-03 as the cell location packs a network. */
    private val telekom = intArrayOf(0x62, 0xF2, 0x10)
    private val plmn = intArrayOf(0x52, 0xF5, 0x30)

    private fun lteServing(earfcn: Int, vararg cells: IntArray) = value(
        0x13, 0, *telekom, *le16(26768), *le32(29_166_368), *le16(earfcn), *le16(51), 1, 2, 3, 4, cells.size,
        *cells.fold(IntArray(0)) { all, one -> all + one },
    )

    @Test
    fun theLteCellWithItsChannelsCells() {
        val location = NasLocation.of(
            reply(
                lteServing(1500, lteCell(51, -95, -883, -612), lteCell(360, -130, -1004, -700)),
                value(0x14, 0, 2, *le16(3025), 1, 2, 3, 1, *lteCell(48, -120, -1020, -710), *le16(6300), 1, 2, 3, 0),
                value(0x1E, *le32(52)),
            ),
        )
        val lte = location.lte!!
        assertEquals(NasPlmn("262", "01"), lte.network)
        assertEquals(26768, lte.tac)
        assertEquals(29_166_368L, lte.cellId)
        assertEquals(1500, lte.earfcn)
        assertEquals(51, lte.pci)
        assertEquals(listOf(51, 360), lte.cells.map { it.pci })
        assertEquals(-9.5, lte.cells[0].rsrq, 1e-9)
        assertEquals(-88.3, lte.cells[0].rsrp, 1e-9)
        assertEquals(-61.2, lte.cells[0].rssi, 1e-9)
        assertEquals(listOf(3025, 6300), location.lteElsewhere.map { it.earfcn })
        assertEquals(listOf(48), location.lteElsewhere[0].cells.map { it.pci })
        assertTrue(location.lteElsewhere[1].cells.isEmpty())
        assertEquals(52, location.lteTimingAdvanceUs)
        assertNull(NasLocation.of(reply(value(0x1E, 0xFF, 0xFF, 0xFF, 0xFF))).lteTimingAdvanceUs)
    }

    @Test
    fun channelsThatDoNotFitSixteenBits() {
        val location = NasLocation.of(
            reply(
                lteServing(0xFFFF, lteCell(51, -95, -883, -612)), value(0x27, *le32(68_661)),
                value(0x14, 0, 1, *le16(0xFFFF), 1, 2, 3, 0), value(0x28, 1, *le32(66_786)),
            ),
        )
        assertEquals(68_661, location.lte!!.earfcn)
        assertEquals(listOf(66_786), location.lteElsewhere.map { it.earfcn })
        // The two lists of other channels must have equal length.
        val uneven = NasLocation.of(reply(value(0x14, 0, 1, *le16(3025), 1, 2, 3, 0), value(0x28, 2, *le32(3025), *le32(6300))))
        assertTrue(uneven.lteElsewhere.isEmpty())
    }

    @Test
    fun oneValueLaidOutOtherwiseLeavesTheRest() {
        // The serving cell announces two cells but one follows; the other channels are fine.
        val broken = value(0x13, 0, *telekom, *le16(26768), *le32(29_166_368), *le16(1500), *le16(51), 1, 2, 3, 4, 2, *lteCell(51, -95, -883, -612))
        val location = NasLocation.of(reply(broken, value(0x14, 0, 1, *le16(3025), 1, 2, 3, 1, *lteCell(48, -120, -1020, -710))))
        assertNull(location.lte)
        assertEquals(listOf(3025), location.lteElsewhere.map { it.earfcn })
        // Bytes after the last cell also mean another layout.
        assertNull(NasLocation.of(reply(lteServing(1500, lteCell(51, -95, -883, -612)).let { it + 0 }.also { it[1]++ })).lte)
    }

    @Test
    fun theNrCellAlone() {
        val location = NasLocation.of(
            reply(
                value(0x2E, *le32(636_000)),
                value(0x2F, *telekom, 0x01, 0x02, 0x03, 0x10, 0x32, 0x54, 0x76, 0x08, 0, 0, 0, *le16(469), *le16(-105 and 0xFFFF), *le16(-921 and 0xFFFF), *le16(183)),
            ),
        )
        assertEquals(636_000L, location.nrArfcn)
        val nr = location.nr!!
        assertEquals(NasPlmn("262", "01"), nr.network)
        assertEquals(0x010203, nr.tac)
        assertEquals(0x0876543210L, nr.cellId)
        assertEquals(469, nr.pci)
        assertEquals(-10.5, nr.rsrq, 1e-9)
        assertEquals(-92.1, nr.rsrp, 1e-9)
        assertEquals(18.3, nr.snr, 1e-9)
    }

    @Test
    fun anNrCellNotYetFilledIn() {
        // Around a handover (seen on an SM8850): the new cell's ID and PCI, an all-zero network, and only the
        // low byte of its TAC (44375, 0x00AD57). Neither network nor TAC belongs to the cell.
        val nr = NasLocation.of(
            reply(value(0x2F, 0, 0, 0, 0, 0, 0x57, 0xDE, 0x00, 0x8F, 0x04, 0, 0, 0, 0, *le16(598), *le16(-109 and 0xFFFF), *le16(-1010 and 0xFFFF), *le16(112))),
        ).nr!!
        assertNull(nr.network)
        assertNull(nr.tac)
        assertEquals(76_480_734L, nr.cellId)
        assertEquals(598, nr.pci)
        assertEquals(-101.0, nr.rsrp, 1e-9)
        // The same rule for the LTE cell.
        val lte = NasLocation.of(reply(value(0x13, 0, 0, 0, 0, *le16(26768), *le32(29_166_368), *le16(1500), *le16(51), 1, 2, 3, 4, 0))).lte!!
        assertNull(lte.network)
        assertNull(lte.tac)
        assertEquals(29_166_368L, lte.cellId)
    }

    @Test
    fun theWcdmaCellAndItsNeighbours() {
        val cells = value(
            0x11, *le16(0x1234), *plmn, *le16(4000), *le16(10687), *le16(133), *le16(-87 and 0xFFFF), *le16(-9 and 0xFFFF),
            1, *le16(10712), *le16(64), *le16(-95 and 0xFFFF), *le16(-14 and 0xFFFF),
            1, 1, 2, 3, 4, 5, 6,
        )
        val short = NasLocation.of(reply(cells)).wcdma!!
        assertEquals(0x1234L, short.cellId)
        assertEquals(NasPlmn("255", "03"), short.network)
        assertEquals(4000, short.lac)
        assertEquals(10687, short.cell.uarfcn)
        assertEquals(133, short.cell.psc)
        assertEquals(-87, short.cell.rscp)
        assertEquals(-9, short.cell.ecio)
        assertEquals(listOf(64), short.neighbours.map { it.psc })
        assertEquals(-95, short.neighbours[0].rscp)
        assertEquals(-14, short.neighbours[0].ecio)
        // The full cell identity (with the RNC number) comes as a separate value.
        assertEquals(0x00651234L, NasLocation.of(reply(cells, value(0x17, *le32(0x00651234)))).wcdma!!.cellId)
    }

    @Test
    fun gsmCellsAndWhatTheyLack() {
        val nothing = intArrayOf(0xFF, 0xFF, 0xFF, 0xFF)
        val location = NasLocation.of(
            reply(
                value(
                    0x10, *le32(4711), *plmn, *le16(4000), *le16(37), 0x2B, *nothing, *le16(40),
                    3,
                    *nothing, 0xFF, 0xFF, 0xFF, *le16(123), *le16(41), 0xFF, *le16(63),
                    *le32(4712), *plmn, *le16(4001), *le16(45), 0x11, *le16(0),
                    *nothing, 0xFF, 0xFF, 0xFF, *le16(0), *le16(52), 0x0A, *le16(62),
                ),
            ),
        )
        val serving = location.gsm!!.cell
        assertEquals(4711L, serving.cellId)
        assertEquals(NasPlmn("255", "03"), serving.network)
        assertEquals(4000, serving.lac)
        assertEquals(37, serving.arfcn)
        assertEquals(0x2B, serving.bsic)
        assertEquals(-70.0, serving.rssi!!, 1e-9)

        val (unnamed, named, last) = location.gsm!!.neighbours
        // No identity: the area that came with it is void too, and the scale's top means "above", not a level.
        assertNull(unnamed.cellId)
        assertNull(unnamed.lac)
        assertNull(unnamed.network)
        assertNull(unnamed.bsic)
        assertNull(unnamed.rssi)
        assertEquals(41, unnamed.arfcn)
        assertEquals(4712L, named.cellId)
        assertEquals(4001, named.lac)
        assertNull(named.rssi)
        assertEquals(-48.0, last.rssi!!, 1e-9)
    }

    @Test
    fun aNetworkInHalfBytes() {
        assertEquals(NasPlmn("262", "01"), bcdPlmn(byteArrayOf(0x62, 0xF2.toByte(), 0x10)))
        assertEquals(NasPlmn("310", "260"), bcdPlmn(byteArrayOf(0x13, 0x00, 0x62)))
        assertNull(bcdPlmn(byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte())))
        assertNull(bcdPlmn(byteArrayOf(0x62, 0xF2.toByte())))
        // Country 000 is none: the modem left the field empty.
        assertNull(bcdPlmn(byteArrayOf(0, 0, 0)))
    }

    @Test
    fun theBandTheRadioIsOn() {
        val narrow = NasRadioBand.of(reply(value(0x01, 2, 8, *le16(122), *le16(1500), 12, *le16(259), *le16(1234)), value(0x12, 2, 8, *le32(5), 12, *le32(17))))
        assertEquals(listOf(8, 12), narrow.map { it.radio })
        assertEquals(122, narrow[0].band)
        assertEquals(1500L, narrow[0].channel)
        assertEquals(20_000, narrow[0].widthKhz)
        assertEquals(100_000, narrow[1].widthKhz)
        // 32-bit channel numbers take precedence, and a width not in the table is unknown.
        val wide = NasRadioBand.of(reply(value(0x01, 1, 8, *le16(122), *le16(1500)), value(0x11, 1, 12, *le16(259), *le32(636_000)), value(0x12, 1, 12, *le32(21))))
        assertEquals(listOf(636_000L), wide.map { it.channel })
        assertNull(wide[0].widthKhz)
        assertTrue(NasRadioBand.of(reply()).isEmpty())
    }

    @Test
    fun whatTheChannelListSaysOfNr() {
        val channels = NasChannels.of(reply(value(0x1B, *le32(1)), value(0x1C, 2, *le32(636_000), *le32(155_050))))
        assertEquals(1, channels.nrState)
        assertEquals(listOf(636_000L, 155_050L), channels.nrServing)
        val silent = NasChannels.of(reply())
        assertNull(silent.nrState)
        assertNull(silent.nrServing)
    }

    @Test
    fun theCarriersOfAnAggregation() {
        fun secondary(pci: Int, earfcn: Long, width: Long, band: Int, state: Long, index: Int = 1) =
            intArrayOf(*le16(pci), *le32(earfcn), *le32(width), *le16(band), *le32(state), index, 0)
        val aggregation = NasAggregation.of(
            reply(
                value(0x13, *le16(51), *le16(1500), *le32(5), *le16(122)),
                value(0x19, 3, *secondary(52, 3025, 4, 126, 2), *secondary(53, 6300, 3, 145, 1), *secondary(54, 9360, 9, 158, 0)),
            ),
        )
        val primary = aggregation.primary!!
        assertEquals(51, primary.pci)
        assertEquals(1500, primary.earfcn)
        assertEquals(3, primary.band)
        assertEquals(20_000, primary.widthKhz)
        assertEquals(listOf(7, 20, 28), aggregation.secondary.map { it.band })
        assertEquals(listOf(15_000, 10_000, null), aggregation.secondary.map { it.widthKhz })
        assertEquals(listOf(true, true, false), aggregation.secondary.map { it.configured })
        assertEquals(listOf(true, false, false), aggregation.secondary.map { it.active })
        // Listed out of SCell index order: by index.
        val shuffled = NasAggregation.of(
            reply(value(0x19, 3, *secondary(52, 9460, 3, 158, 1, index = 3), *secondary(53, 1801, 5, 122, 1, index = 1), *secondary(54, 6300, 3, 145, 1, index = 2))),
        )
        assertEquals(listOf(1801, 6300, 9460), shuffled.secondary.map { it.earfcn })
        // The primary's channel beyond 16 bits.
        assertEquals(68_661, NasAggregation.of(reply(value(0x13, *le16(51), *le16(0xFFFF), *le32(2), *le16(166)), value(0x16, *le32(68_661)))).primary!!.earfcn)
    }

    @Test
    fun lteBandsAsTheServiceNumbersThem() {
        assertEquals(1, nasLteBand(120))
        assertEquals(17, nasLteBand(134))
        assertEquals(33, nasLteBand(135))
        assertEquals(20, nasLteBand(145))
        assertEquals(28, nasLteBand(158))
        assertEquals(71, nasLteBand(166))
        assertEquals(86, nasLteBand(175))
        assertNull(nasLteBand(119))
        assertNull(nasLteBand(176))
        // NR numbers start at 250.
        assertNull(nasLteBand(250))
    }
}
