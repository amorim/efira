package com.efira.app.modem.qc

import com.efira.app.core.Operator
import com.efira.app.modem.CellRole
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.Rat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Hand-built QMI replies (no phone data) through the round that turns them into cells. */
class QmiRoundTest {
    /** A technology's service status as system info encodes it. */
    private val NO_SERVICE = 0
    private val LIMITED = 1
    private val IN_SERVICE = 2
    private val LIMITED_REGIONAL = 3

    private fun tlv(tag: Int, vararg value: Int) =
        byteArrayOf(tag.toByte(), (value.size and 0xFF).toByte(), (value.size shr 8).toByte()) + ByteArray(value.size) { value[it].toByte() }

    /** A reply to one of the round's requests ([QmiReads]) with these values and the result. */
    private fun frame(request: String, vararg tlvs: ByteArray, result: Int = 0, error: Int = 0): QmiReply {
        val msg = request.toInt(16)
        val body = tlv(0x02, result and 0xFF, result shr 8, error and 0xFF, error shr 8) + tlvs.fold(ByteArray(0)) { a, b -> a + b }
        return QmiReply.parse(byteArrayOf(2, 1, 0, (msg and 0xFF).toByte(), (msg shr 8).toByte(), (body.size and 0xFF).toByte(), (body.size shr 8).toByte()) + body)
    }

    private fun le16(v: Int) = intArrayOf(v and 0xFF, (v shr 8) and 0xFF)
    private fun le32(v: Int) = intArrayOf(v and 0xFF, (v shr 8) and 0xFF, (v shr 16) and 0xFF, (v ushr 24) and 0xFF)

    /** PCI, then RSRQ, RSRP and RSSI in 0.1 dB, then the cell selection level. */
    private fun measured(pci: Int, rsrq: Int, rsrp: Int, rssi: Int) = intArrayOf(*le16(pci), *le16(rsrq), *le16(rsrp), *le16(rssi), *le16(0))

    /** 255-03 as the modem packs it. */
    private val kyivstar = intArrayOf(0x52, 0xF5, 0x30)

    private val lteInService = tlv(0x14, IN_SERVICE, IN_SERVICE)

    /** eNB 113931 cell 32 as the modem encodes a cell ID. */
    private val ownCell = 113931 * 256 + 32

    /** eNB 113931 cell 32 on 1500 (B3) with PCI 51; one more cell on the channel and two on 3025 (B7). */
    private fun location(
        timingAdvanceUs: Int? = null, plmn: IntArray = kyivstar, tac: Int = 26768, eci: Int = ownCell, earfcn: Int = 1500, pci: Int = 51,
    ): QmiReply {
        val serving = tlv(
            0x13, 0, *plmn, *le16(tac), *le32(eci), *le16(earfcn), *le16(pci), 0, 0, 0, 0, 2,
            *measured(pci, -95, -883, -612), *measured(360, -130, -1004, -700),
        )
        val others = tlv(0x14, 0, 1, *le16(3025), 0, 0, 0, 2, *measured(51, -110, -931, -640), *measured(48, -120, -1020, -710))
        val parts = listOfNotNull(serving, others, timingAdvanceUs?.let { tlv(0x1E, *le32(it)) })
        return frame(QmiReads.LOC, *parts.toTypedArray())
    }

    private val signal = frame(QmiReads.SIG, tlv(0x14, -61 and 0xFF, -10 and 0xFF, *le16(-88), *le16(142)))

    /** PCell on B3 (band 122) 20 MHz; one active SCell on 3025, B7 (band 126), and one deconfigured. */
    private val aggregation = frame(
        QmiReads.CA,
        tlv(0x13, *le16(51), *le16(1500), *le32(5), *le16(122)),
        tlv(0x19, 2, *le16(51), *le32(3025), *le32(5), *le16(126), *le32(2), 1, 0, *le16(77), *le32(3575), *le32(2), *le16(127), *le32(0), 2, 0),
    )

    @Test
    fun lteWithAnAggregation() {
        val round = QmiRound(
            mapOf(
                QmiReads.SYS to frame(QmiReads.SYS, lteInService),
                QmiReads.SIG to signal,
                QmiReads.LOC to location(timingAdvanceUs = 3),
                QmiReads.CA to aggregation,
            ),
        )
        assertTrue(round.answered)
        assertEquals(NetworkMode.LTE_CA, round.mode)
        val sim = round.sim(subscriptionId = 1, slot = 0, carrier = "Kyivstar")

        val primary = sim.primary!!
        assertEquals(Operator.KYIVSTAR, primary.operator)
        assertEquals("03", primary.mnc)
        assertEquals(113931, primary.enb)
        assertEquals(32, primary.localCell)
        assertEquals(26768, primary.tac)
        assertEquals(51, primary.pci)
        assertEquals(1500, primary.arfcn)
        assertEquals(3, primary.band)
        assertEquals(20_000, primary.bandwidthKhz)
        // 0.1 dB, from the serving channel's own measurements rather than the rounded signal info.
        assertEquals(-88.3, primary.rsrp!!, 1e-9)
        assertEquals(-9.5, primary.rsrq!!, 1e-9)
        assertEquals(14.2, primary.sinr!!, 1e-9)
        // A 3 µs round trip is six steps of 0.52 µs, about 470 m.
        assertEquals(6, primary.timingAdvance)

        // The active carrier, with the levels measured on its channel; the unused one is left out.
        val carrier = sim.secondary.single()
        assertEquals(51, carrier.pci)
        assertEquals(3025, carrier.arfcn)
        assertEquals(7, carrier.band)
        assertEquals(-93.1, carrier.rsrp!!, 1e-9)

        // The serving channel's other cell and 3025's other cell; the carrier isn't listed twice.
        val neighbours = sim.neighbours
        assertEquals(listOf(360 to 1500, 48 to 3025), neighbours.map { it.pci to it.arfcn })
        assertEquals(listOf(3, 7), neighbours.map { it.band })
        assertTrue(neighbours.all { it.cellId == null && it.role == CellRole.NEIGHBOUR })
    }

    @Test
    fun plainLteWithoutCarriersAtWork() {
        val idleCarriers = frame(QmiReads.CA, tlv(0x13, *le16(51), *le16(1500), *le32(3), *le16(122)))
        val round = QmiRound(mapOf(QmiReads.SYS to frame(QmiReads.SYS, lteInService), QmiReads.LOC to location(), QmiReads.CA to idleCarriers))
        assertEquals(NetworkMode.LTE, round.mode)
        val primary = round.cells().first()
        assertEquals(10_000, primary.bandwidthKhz)
        assertNull(primary.timingAdvance)
        assertNull(primary.sinr)
    }

    /** The CA info of a modem on no cell: −1 / 0 (X52), 0 / 0 and 0 / 65535 (older firmware), as recorded. */
    @Test
    fun anUnfilledPcellIsNoCell() {
        fun unfilled(pci: Int, short: Int, wide: Int) = frame(QmiReads.CA, tlv(0x13, *le16(pci), *le16(short), *le32(0xFF), *le16(120)), tlv(0x16, *le32(wide)))
        val band = frame(QmiReads.RF, tlv(0x01, 1, NasRadioBand.LTE, *le16(122), *le16(1500)))
        for (ca in listOf(unfilled(0, 0xFFFF, -1), unfilled(0, 0, 0), unfilled(0xFFFF, 0, 0))) {
            assertNull(NasAggregation.of(ca).primary)
            val round = QmiRound(
                mapOf(
                    QmiReads.SYS to frame(QmiReads.SYS, lteInService), QmiReads.SIG to signal, QmiReads.RF to band,
                    QmiReads.LOC to frame(QmiReads.LOC, result = 1, error = 0x0D), QmiReads.CA to ca,
                ),
            )
            val primary = round.cells().single()
            assertNull(primary.arfcn)
            assertNull(primary.pci)
            assertEquals(3, primary.band)
            assertEquals(-88.0, primary.rsrp!!, 1e-9)
        }
        // A channel past the 16-bit field is in the 32-bit one.
        val far = NasAggregation.of(frame(QmiReads.CA, tlv(0x13, *le16(51), *le16(0xFFFF), *le32(5), *le16(122)), tlv(0x16, *le32(66486))))
        assertEquals(66486, far.primary?.earfcn)
    }

    @Test
    fun aRefusedReadLeavesTheRestStanding() {
        // Cell location refused (as some firmware does during a call): the serving cell is still built from the CA
        // and signal info, without its identity.
        val round = QmiRound(
            mapOf(
                QmiReads.SYS to frame(QmiReads.SYS, lteInService),
                QmiReads.SIG to signal,
                QmiReads.LOC to frame(QmiReads.LOC, result = 1, error = 3),
                QmiReads.CA to aggregation,
            ),
        )
        val primary = round.cells().first()
        assertEquals(CellRole.PRIMARY, primary.role)
        assertNull(primary.cellId)
        assertEquals(51, primary.pci)
        assertEquals(1500, primary.arfcn)
        assertEquals(-88.0, primary.rsrp!!, 1e-9)
        assertEquals(1, round.cells().count { it.role == CellRole.SECONDARY })
    }

    @Test
    fun nrBesideLteOnlyWhileItIsMeasured() {
        val withNr = frame(QmiReads.SYS, lteInService, tlv(0x54, *le16(469)), tlv(0x60, *le32(636000)))
        val nrLevels = frame(QmiReads.SIG, tlv(0x14, -61 and 0xFF, -10 and 0xFF, *le16(-88), *le16(142)), tlv(0x17, *le16(-92), *le16(165)), tlv(0x18, *le16(-11)))
        val listed = frame(QmiReads.ARFCN, tlv(0x1C, 1, *le32(636000)))

        val up = QmiRound(mapOf(QmiReads.SYS to withNr, QmiReads.SIG to nrLevels, QmiReads.LOC to location(), QmiReads.ARFCN to listed))
        assertEquals(NetworkMode.NR_NSA, up.mode)
        val leg = up.cells().single { it.rat == Rat.NR }
        assertEquals(CellRole.SECONDARY, leg.role)
        assertEquals(469, leg.pci)
        assertEquals(636000, leg.arfcn)
        assertEquals(-92.0, leg.rsrp!!, 1e-9)
        assertEquals(16.5, leg.sinr!!, 1e-9)
        assertEquals(Rat.LTE, up.cells().first().rat)

        // The modem still names an NR PCI and channel after the leg is gone, with no NR level.
        val gone = QmiRound(mapOf(QmiReads.SYS to withNr, QmiReads.SIG to signal, QmiReads.LOC to location(), QmiReads.ARFCN to listed))
        assertEquals(NetworkMode.LTE, gone.mode)
        assertTrue(gone.cells().none { it.rat == Rat.NR })
    }

    @Test
    fun limitedServiceStillShowsTheCampedCell() {
        // Locked to a network that rejects the SIM: LTE limited (regional) service, cell and neighbours named.
        val round = QmiRound(
            mapOf(
                QmiReads.SYS to frame(QmiReads.SYS, tlv(0x14, LIMITED_REGIONAL, NO_SERVICE, 0)),
                QmiReads.SIG to signal,
                QmiReads.LOC to location(),
            ),
        )
        assertEquals(NetworkMode.LTE, round.mode)
        assertTrue(round.limited)
        val sim = round.sim(1, 0, "")
        assertTrue(sim.limited)
        assertEquals(51, sim.primary!!.pci)
        assertEquals(3, sim.neighbours.size)
        // In service is not limited.
        assertFalse(QmiRound(mapOf(QmiReads.SYS to frame(QmiReads.SYS, lteInService), QmiReads.LOC to location())).limited)
    }

    /** LTE in service with the common block naming the camped cell (network 255-03, TAC 26768). */
    private fun campedOn(eci: Int) = frame(
        QmiReads.SYS, lteInService,
        tlv(
            0x19, 1, 3, 1, 3, 1, 0, 1, 0, 0, 0, 0, 1, *le32(eci), 0, 0, 0,
            1, '2'.code, '5'.code, '5'.code, '0'.code, '3'.code, 0xFF, 1, *le16(26768),
        ),
    )

    /** A cell shared by two networks: the cell location has the first one it lists, the system info the SIM's. */
    @Test
    fun aSharedCellIsNamedByTheSimsNetwork() {
        val first = intArrayOf(0x52, 0xF5, 0x10)
        val cell = QmiRound(mapOf(QmiReads.SYS to campedOn(ownCell), QmiReads.LOC to location(plmn = first))).cells().first()
        assertEquals(listOf("255", "03", 26768, ownCell.toLong(), 51), listOf(cell.mcc, cell.mnc, cell.tac, cell.cellId, cell.pci))
        // Without the system info's word on the cell the location's stands.
        val bare = QmiRound(mapOf(QmiReads.SYS to frame(QmiReads.SYS, lteInService), QmiReads.LOC to location(plmn = first))).cells().first()
        assertEquals(listOf("255", "01"), listOf(bare.mcc, bare.mnc))
    }

    @Test
    fun aSharedNrCellIsNamedByTheSimsNetwork() {
        // 262 01 first, with a TAC of its own.
        val shared = QmiRound(mapOf(QmiReads.SYS to nrSystem(44375), QmiReads.LOC to nrLocation(intArrayOf(0x62, 0xF2, 0x10), intArrayOf(0, 0x10, 0)))).cells().single()
        assertEquals(listOf("262", "02", 44375, 76_480_734L, 598), listOf(shared.mcc, shared.mnc, shared.tac, shared.cellId, shared.pci))
    }

    @Test
    fun anotherSimsCellIsDropped() {
        // Two SIMs on one radio (Snapdragon 8+ Gen 1): SIM 1's cell location sometimes names SIM 2's cell, whole or
        // mixed with SIM 1's, while SIM 1's system info names its own. Values made up, shapes as seen.
        val otherNetwork = intArrayOf(0x52, 0xF5, 0x10)
        val answers = listOf(
            location(plmn = otherNetwork, tac = 9000, eci = 520000 * 256 + 11, earfcn = 1700, pci = 323),
            location(plmn = otherNetwork, tac = 9000, eci = 520000 * 256 + 11),
            location(plmn = intArrayOf(0, 0, 0), tac = 0, eci = 0, earfcn = 1700, pci = 323),
        )
        for (answer in answers) {
            val round = QmiRound(mapOf(QmiReads.SYS to campedOn(ownCell), QmiReads.SIG to signal, QmiReads.LOC to answer, QmiReads.CA to aggregation))
            assertEquals(NetworkMode.LTE_CA, round.mode)
            val sim = round.sim(1, 0, "")
            val primary = sim.primary!!
            // The serving cell from system info and CA; nothing of the other SIM's cell.
            assertEquals(113931, primary.enb)
            assertEquals("03", primary.mnc)
            assertEquals(26768, primary.tac)
            assertEquals(51, primary.pci)
            assertEquals(1500, primary.arfcn)
            assertNull(primary.timingAdvance)
            assertTrue(sim.neighbours.isEmpty())
        }
    }

    @Test
    fun theSimsOwnCellStays() {
        val own = QmiRound(mapOf(QmiReads.SYS to campedOn(ownCell), QmiReads.LOC to location())).sim(1, 0, "")
        assertEquals(113931, own.primary!!.enb)
        assertEquals(3, own.neighbours.size)
        // A cell shared by operators may list another network first: the same cell ID keeps the reply.
        val shared = QmiRound(mapOf(QmiReads.SYS to campedOn(ownCell), QmiReads.LOC to location(plmn = intArrayOf(0x52, 0xF5, 0x60)))).sim(1, 0, "")
        assertEquals(3, shared.neighbours.size)
        assertEquals(51, shared.primary!!.pci)
    }

    /** LTE limited service (locked to a network that rejects the SIM) on cell [eci] of 262-23, TAC 4321. */
    private fun limitedOn(eci: Int) = frame(
        QmiReads.SYS, tlv(0x14, LIMITED, LIMITED_REGIONAL, 0),
        tlv(
            0x19, 1, 0, 1, 2, 1, 1, 1, 0, 0, 0xFF, 0xFF, 1, *le32(eci), 0, 0, 0,
            1, '2'.code, '6'.code, '2'.code, '2'.code, '3'.code, 0xFF, 1, *le16(4321),
        ),
    )

    /** A Snapdragon 750G's replies for SIM 1 in limited service: no cell location, SIM 2's CA, a stale RF band. */
    private val refusedLocation = frame(QmiReads.LOC, result = 1, error = 13)
    private val otherSimsAggregation = frame(
        QmiReads.CA,
        tlv(0x13, *le16(429), *le16(1300), *le32(5), *le16(122)),
        tlv(0x19, 1, *le16(77), *le32(3025), *le32(5), *le16(126), *le32(2), 1, 0),
    )
    private val bandBeforeTheLock = frame(QmiReads.RF, tlv(0x01, 1, NasRadioBand.LTE, *le16(126), *le16(3200)))

    /** A SIB1 as 0xB0C0 v27 logs it: [pci], [earfcn] in the header; network 262-23, [tac], [cell] in the message. */
    private fun sib1(pci: Int, earfcn: Int, cell: Int, tac: Int = 4321): ByteArray {
        val bits = StringBuilder()
        fun put(value: Long, count: Int) { for (i in count - 1 downTo 0) bits.append(if ((value shr i) and 1L == 1L) '1' else '0') }
        put(0b01, 2) // c1, systemInformationBlockType1
        put(0b101, 3) // p-Max, no tdd-Config, nonCriticalExtension
        put(0, 1) // no csg-Identity
        put(0, 3) // one network
        put(1, 1); for (digit in intArrayOf(2, 6, 2)) put(digit.toLong(), 4)
        put(0, 1); for (digit in intArrayOf(2, 3)) put(digit.toLong(), 4)
        put(1, 1) // notReserved
        put(tac.toLong(), 16)
        put(cell.toLong(), 28)
        while (bits.length % 8 != 0 || bits.length < 18 * 8) bits.append('0')
        val pdu = ByteArray(bits.length / 8) { bits.substring(it * 8, it * 8 + 8).toInt(2).toByte() }
        val head = intArrayOf(27, 0x10, 0x10, 0x0F, 0x90, 0, *le16(pci), *le32(earfcn), 0x65, 0x7C, 3, 2, 0, 0, 0, *le16(pdu.size))
        return ByteArray(head.size) { head[it].toByte() } + pdu
    }

    /** A MIB as 0xB0C1 version 2 logs it, [prbs] wide. */
    private fun mib(pci: Int, earfcn: Int, prbs: Int): ByteArray {
        val all = intArrayOf(2, *le16(pci), *le32(earfcn), 0xB8, 3, 4, prbs)
        return ByteArray(all.size) { all[it].toByte() }
    }

    private val lockedCell = 650001 * 256 + 1

    @Test
    fun limitedServiceTakesTheCampedCellFromItsSib1() {
        val log = sib1(pci = 180, earfcn = 350, cell = lockedCell)
        assertTrue(HeardCell.isSib1(log))
        val heard = HeardCell.of(log, mib(180, 350, 50))!!
        assertEquals(lockedCell.toLong(), heard.cellId)
        assertEquals(4321, heard.tac)
        assertEquals(NasPlmn("262", "23"), heard.network)

        val round = QmiRound(
            mapOf(
                QmiReads.SYS to limitedOn(lockedCell), QmiReads.SIG to signal, QmiReads.LOC to refusedLocation,
                QmiReads.CA to otherSimsAggregation, QmiReads.RF to bandBeforeTheLock,
            ),
            heard,
        )
        assertTrue(round.limited)
        assertEquals(NetworkMode.LTE, round.mode)
        val sim = round.sim(1, 0, "")
        val primary = sim.primary!!
        assertEquals("23", primary.mnc)
        assertEquals(650001, primary.enb)
        assertEquals(4321, primary.tac)
        assertEquals(180, primary.pci)
        assertEquals(350, primary.arfcn)
        assertEquals(1, primary.band)
        assertEquals(10_000, primary.bandwidthKhz)
        assertEquals(-88.0, primary.rsrp!!, 1e-9)
        // Nothing of the other SIM's CA.
        assertEquals(1, round.cells().size)

        // System info without the tracking area (seen in limited service): the SIB1's.
        val noTac = frame(
            QmiReads.SYS, tlv(0x14, LIMITED, LIMITED_REGIONAL, 0),
            tlv(0x19, 1, 0, 1, 2, 1, 1, 1, 0, 0, 0xFF, 0xFF, 1, *le32(lockedCell), 0, 0, 0, 1, '2'.code, '6'.code, '2'.code, '2'.code, '3'.code, 0xFF, 0, 0, 0),
        )
        val withoutTac = QmiRound(mapOf(QmiReads.SYS to noTac, QmiReads.LOC to refusedLocation), HeardCell.of(sib1(180, 350, lockedCell, tac = 1234), null))
        assertEquals(1234, withoutTac.cells().first().tac)
    }

    @Test
    fun limitedServiceShowsNoOtherSimsCell() {
        // Without a SIB1 of the camped cell (an earlier cell's, or none): the location stays unknown, but never
        // takes the other SIM's PCell, its carriers or the SIM's previous band.
        for (heard in listOf(null, HeardCell.of(sib1(pci = 207, earfcn = 350, cell = lockedCell + 6), null))) {
            val round = QmiRound(
                mapOf(
                    QmiReads.SYS to limitedOn(lockedCell), QmiReads.SIG to signal, QmiReads.LOC to refusedLocation,
                    QmiReads.CA to otherSimsAggregation, QmiReads.RF to bandBeforeTheLock,
                ),
                heard,
            )
            val primary = round.sim(1, 0, "").primary!!
            assertEquals(650001, primary.enb)
            assertNull(primary.pci)
            assertNull(primary.arfcn)
            assertNull(primary.band)
            assertNull(primary.bandwidthKhz)
            assertEquals(1, round.cells().size)
        }
    }

    @Test
    fun anIdleSimDoesNotTakeTheOtherSimsAggregation() {
        // In service on its own cell (B3 1500, PCI 51) while the CA info names the other SIM's PCell.
        val round = QmiRound(mapOf(QmiReads.SYS to campedOn(ownCell), QmiReads.LOC to location(), QmiReads.CA to otherSimsAggregation, QmiReads.RF to bandBeforeTheLock))
        assertEquals(NetworkMode.LTE, round.mode)
        val primary = round.cells().first()
        assertEquals(51, primary.pci)
        assertEquals(1500, primary.arfcn)
        assertEquals(3, primary.band)
        assertNull(primary.bandwidthKhz)
        assertTrue(round.cells().none { it.role == CellRole.SECONDARY })
    }

    @Test
    fun onlyAWholeSib1IsHeard() {
        val log = sib1(pci = 180, earfcn = 350, cell = lockedCell)
        // The same message logged on another channel (PDU 6 is MCCH in version 27) isn't a SIB1.
        assertFalse(HeardCell.isSib1(log.copyOf().also { it[14] = 6 }))
        assertNull(HeardCell.of(log.copyOf(log.size - 1), null))
        // Another cell's MIB gives no bandwidth.
        assertNull(HeardCell.of(log, mib(181, 350, 50))!!.bandwidthMhz)
        // The same carrier under B66's number is the same cell's; another carrier is not.
        assertEquals(10.0, HeardCell.of(log, mib(180, 66436 + 350, 50))!!.bandwidthMhz!!, 0.0)
        assertNull(HeardCell.of(log, mib(180, 66436 + 351, 50))!!.bandwidthMhz)
    }

    /** NR SA on cell 76480734 (gNB 4668, cell 222), PCI 598 on 372750; system info names 262-02 and [tac]. */
    private fun nrSystem(tac: Int?) = frame(
        QmiReads.SYS,
        tlv(0x4A, IN_SERVICE, IN_SERVICE),
        tlv(0x4B, 1, 3, 1, 3, 1, 0, 1, 0, 0, 0, 0, 0, *le32(0), 0, 0, 0, 1, '2'.code, '6'.code, '2'.code, '0'.code, '2'.code, 0xFF),
        *listOfNotNull(tac?.let { tlv(0x50, (it shr 16) and 0xFF, (it shr 8) and 0xFF, it and 0xFF) }).toTypedArray(),
        tlv(0x54, *le16(598)), tlv(0x5E, *le32(76_480_734), 0, 0, 0, 0), tlv(0x60, *le32(372_750)),
    )

    /** That cell's location: network as three bytes ([plmn]) and TAC as three ([tac]). */
    private fun nrLocation(plmn: IntArray, tac: IntArray) = frame(
        QmiReads.LOC,
        tlv(0x2F, *plmn, *tac, *le32(76_480_734), 0, 0, 0, 0, *le16(598), *le16(-109 and 0xFFFF), *le16(-1010 and 0xFFFF), *le16(112)),
    )

    @Test
    fun anNrCellNotYetFilledInTakesTheSystemInfosNetworkAndArea() {
        val vodafone = intArrayOf(0x62, 0xF2, 0x20)
        val whole = QmiRound(mapOf(QmiReads.SYS to nrSystem(44375), QmiReads.LOC to nrLocation(vodafone, intArrayOf(0x00, 0xAD, 0x57)))).cells().single()
        assertEquals(listOf("262", "02", 44375), listOf(whole.mcc, whole.mnc, whole.tac))
        // Around a handover (seen on an SM8850): an all-zero network and only the TAC's low byte, which would
        // read as 000 / 000 and TAC 87. The system info's values replace them; the cell is still the one named.
        val torn = QmiRound(mapOf(QmiReads.SYS to nrSystem(44375), QmiReads.LOC to nrLocation(intArrayOf(0, 0, 0), intArrayOf(0, 0, 0x57)))).cells().single()
        assertEquals(CellRole.PRIMARY, torn.role)
        assertEquals(listOf("262", "02", 44375), listOf(torn.mcc, torn.mnc, torn.tac))
        assertEquals(76_480_734L, torn.cellId)
        assertEquals(598, torn.pci)
        // No TAC in system info either: none, rather than the half one.
        val bare = QmiRound(mapOf(QmiReads.SYS to nrSystem(null), QmiReads.LOC to nrLocation(intArrayOf(0, 0, 0), intArrayOf(0, 0, 0x57)))).cells().single()
        assertEquals("262", bare.mcc)
        assertNull(bare.tac)
    }

    @Test
    fun nothingWithoutTheSystemInfo() {
        val silent = QmiRound(mapOf(QmiReads.LOC to location(), QmiReads.SIG to signal))
        assertFalse(silent.answered)
        assertEquals(NetworkMode.NONE, silent.mode)
        assertTrue(silent.cells().isEmpty())

        val searching = QmiRound(mapOf(QmiReads.SYS to frame(QmiReads.SYS, tlv(0x14, NO_SERVICE, NO_SERVICE))))
        assertTrue(searching.answered)
        assertEquals(NetworkMode.NONE, searching.mode)
        assertTrue(searching.cells().isEmpty())
    }
}
