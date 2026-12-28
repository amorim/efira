package com.efira.app.modem

import com.efira.app.core.CellFileParser
import com.efira.app.core.CellFiles
import com.efira.app.core.CollectedCell
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FileCellIndexTest {
    private val text = """
        tech;mcc;mnc;site;lat;lon;area;node;cell;code;channel;azimuth;name
        GSM;255;03;G_NEAR;50.4500;30.5200;1203;;12345;35;62;120;G_NEAR_1
        GSM;255;03;G_FAR;50.6000;30.9000;1777;;12345;35;62;240;
        UMTS;255;03;U_ONE;50.4510;30.5210;1203;342;10101;210;10663;30;
        UMTS;255;03;U_TWIN;50.4600;30.5300;1203;343;10102;210;10663;90;
        LTE;255;03;L_ONE;50.4400;30.5100;26768;113931;32;51;1500;130;
        NR;255;03;N_ONE;50.4400;30.5100;26768;113931;801;51;643296;130;
        GSM;255;01;VF_G;50.4505;30.5205;31011;;4021;35;62;10;
    """.trimIndent()

    private val entry = CellFiles.Entry("f1", "test.csv", 0, 0, enabled = true, network = null, data = CellFileParser.parse(text))
    private val index = FileCellIndex.build(listOf(entry))
    private val kyivstar = 255_003
    private val phone = LatLon(50.4502, 30.5202)

    @Test
    fun aCdmaCellIsNoCellOfTheFiles() {
        // The numbers of a GSM cell in the file, as a CDMA (SID, NID, BID) or 1xEV cell: not that cell, and not kept.
        for (rat in listOf(Rat.CDMA, Rat.EVDO)) {
            val cell = RadioCell(rat, CellRole.PRIMARY, "255", "03", tac = 1203, cellId = 12345, pci = 35, arfcn = 62)
            assertNull(FileCellIndex.techOf(rat))
            assertNull(index.resolve(cell, null, phone))
            assertNull(com.efira.app.core.CollectedCells.keyOf(cell))
            assertTrue(index.lacking(cell, java.time.LocalDate.of(2026, 12, 20)) == FileCellIndex.Lacking.Unclear)
        }
    }

    @Test
    fun aServingGsmCellByItsLacAndCi() {
        // The same CI in two LACs: the reported LAC decides.
        val near = index.resolve(RadioCell(Rat.GSM, CellRole.PRIMARY, "255", "03", tac = 1203, cellId = 12345, pci = 35, arfcn = 62), null, phone)
        assertEquals("G_NEAR", near?.site?.name)
        assertTrue(near!!.exact)
        val far = index.resolve(RadioCell(Rat.GSM, CellRole.PRIMARY, "255", "03", tac = 1777, cellId = 12345), null, phone)
        assertEquals("G_FAR", far?.site?.name)
        assertEquals(120, near.cell.azimuth)
        assertEquals("f1", near.fileId)
    }

    @Test
    fun umtsByTheWholeCellIdAndByItsLac() {
        val whole = index.resolve(RadioCell(Rat.WCDMA, CellRole.PRIMARY, "255", "03", tac = 1203, cellId = 342L * 65_536 + 10101), null, phone)
        assertEquals("U_ONE", whole?.site?.name)
        // A modem reporting only the C-Id: matched within its LAC.
        val local = index.resolve(RadioCell(Rat.WCDMA, CellRole.PRIMARY, "255", "03", tac = 1203, cellId = 10102), null, phone)
        assertEquals("U_TWIN", local?.site?.name)
    }

    @Test
    fun lteAndNrByTheirIdentity() {
        assertEquals("L_ONE", index.resolve(RadioCell(Rat.LTE, CellRole.PRIMARY, "255", "03", cellId = 113931L * 256 + 32), null, phone)?.site?.name)
        assertEquals("N_ONE", index.resolve(RadioCell(Rat.NR, CellRole.PRIMARY, "255", "03", cellId = (113931L shl 12) or 801), null, phone)?.site?.name)
    }

    @Test
    fun neighboursByChannelAndCodeNearThePhone() {
        // PSC 210 on 10663 at two sites 1.3 km apart: the nearer one, marked ambiguous.
        val psc = index.resolve(RadioCell(Rat.WCDMA, CellRole.NEIGHBOUR, pci = 210, arfcn = 10663), kyivstar, phone)
        assertEquals("U_ONE", psc?.site?.name)
        assertTrue(psc!!.ambiguous)
        assertFalse(psc.exact)
        // BSIC 35 on ARFCN 62 for Kyivstar: Vodafone's cell 30 m away belongs to another network.
        val bsic = index.resolve(RadioCell(Rat.GSM, CellRole.NEIGHBOUR, pci = 35, arfcn = 62), kyivstar, phone)
        assertEquals("G_NEAR", bsic?.site?.name)
        assertFalse(bsic!!.ambiguous)
        // The same lookup for Vodafone finds its own cell.
        assertEquals("VF_G", index.resolve(RadioCell(Rat.GSM, CellRole.NEIGHBOUR, pci = 35, arfcn = 62), 255_001, phone)?.site?.name)
    }

    /** A town of [sites] on one channel, a street apart, and two far sites with the codes 100 and 101, [farKm] from it. */
    private fun town(sites: Int, farKm: Double): FileCellIndex {
        val lines = StringBuilder("tech;mcc;mnc;site;lat;lon;node;cell;code;channel\n")
        for (at in 0 until sites) lines.append("LTE;262;02;T$at;${52.5 + (at / 10) * 0.005};${13.4 + (at % 10) * 0.008};${1000 + at};1;${at % 90};1300\n")
        lines.append("LTE;262;02;FAR;${52.5 + farKm / 111.2};13.4;5000;1;100;1300\n")
        lines.append("LTE;262;02;OTHER;${52.5 + farKm / 111.2};13.4;5001;1;101;1801\n")
        // Another network's sites do not count.
        for (at in 0 until 200) lines.append("LTE;262;01;N$at;${52.5 + at * 0.0001};13.4;${9000 + at};1;3;1300\n")
        return FileCellIndex.build(listOf(CellFiles.Entry("t", "town.csv", 0, 0, enabled = true, network = null, data = CellFileParser.parse(lines.toString()))))
    }

    @Test
    fun aCellBehindDozensOfNearerSitesIsAnotherOne() {
        val here = LatLon(52.5, 13.4)
        fun FileCellIndex.far(code: Int, channel: Int) = resolve(RadioCell(Rat.LTE, CellRole.NEIGHBOUR, pci = code, arfcn = channel), 262_002, here)
        assertFalse("a few sites nearer, as in the country", town(20, 12.0).far(100, 1300)!!.ambiguous)
        assertTrue("more than a phone hears", town(60, 12.0).far(100, 1300)!!.ambiguous)
        assertNull("its own site is not in the file", town(180, 28.0).far(100, 1300))
        assertFalse("none of the near ones has the channel", town(180, 28.0).far(101, 1801)!!.ambiguous)
        // By its identity it is what it is, however far.
        assertEquals("FAR", town(180, 28.0).resolve(RadioCell(Rat.LTE, CellRole.PRIMARY, "262", "02", cellId = 5000L * 256 + 1), null, here)?.site?.name)
    }

    /** A file of few sites along a road: the serving one, and others with the codes 1 to 4, 3, 7, 12 and 25 km from it. */
    private val road = LatLon(50.5, 10.5).let { mill ->
        val lines = StringBuilder("tech;mcc;mnc;site;lat;lon;node;cell;code;channel\n")
        lines.append("NR;262;02;MILL;${mill.lat};${mill.lon};9067;212;880;156510\nNR;262;02;MILL;${mill.lat};${mill.lon};9067;222;914;372750\n")
        listOf(3.0, 7.0, 12.0, 25.0).forEachIndexed { at, km -> lines.append("NR;262;02;S$at;${mill.lat - km / 111.2};${mill.lon};${100 + at};221;${at + 1};372750\n") }
        mill to FileCellIndex.build(listOf(CellFiles.Entry("r", "road.csv", 0, 0, enabled = true, network = null, data = CellFileParser.parse(lines.toString()))))
    }

    @Test
    fun aCarrierIsOfASiteNearTheServingOne() {
        val (mill, files) = road
        val phone = LatLon(mill.lat - 2 / 111.2, mill.lon)
        fun carrier(code: Int, serving: LatLon? = mill, from: LatLon? = phone) =
            files.resolveCarrier(RadioCell(Rat.NR, CellRole.SECONDARY, pci = code, arfcn = 372750), 262_002, from, serving)
        assertEquals("MILL", carrier(914)?.site?.name)
        assertEquals("the distance is the phone's", 2_000.0, carrier(914)!!.distanceM!!, 5.0)
        assertEquals("S0", carrier(1)?.site?.name)
        assertFalse(carrier(1)!!.ambiguous)
        assertEquals("S1", carrier(2)?.site?.name)
        assertTrue("7 km from the serving site, though 5 from the phone", carrier(2)!!.ambiguous)
        assertNull("12 km from the serving site, though 10 from the phone", carrier(3))
        assertNull(carrier(4))
        // As a neighbour the phone may hear it.
        assertEquals("S3", files.resolve(RadioCell(Rat.NR, CellRole.NEIGHBOUR, pci = 4, arfcn = 372750), 262_002, phone)?.site?.name)
        // The serving site is not known: from the phone. Without a place too: from the serving site alone.
        assertEquals("S0", carrier(1, serving = null)?.site?.name)
        assertNull(carrier(4, serving = null))
        assertNull(carrier(4, from = null))
        assertNull("nothing says how far", carrier(1, from = null)!!.distanceM)
        // By its identity it is what it is, however far.
        assertTrue(files.resolveCarrier(RadioCell(Rat.NR, CellRole.SECONDARY, "262", "02", cellId = (103L shl 12) or 221, pci = 4, arfcn = 372750), null, phone, mill)!!.exact)
    }

    /** A serving cell that says who it is and is not in the file is not its namesake there. */
    @Test
    fun aCellOfAnotherIdentityIsNotTheOne() {
        fun files(text: String) = FileCellIndex.build(listOf(CellFiles.Entry("i", "i.csv", 0, 0, enabled = true, network = null, data = CellFileParser.parse(text.trimIndent()))))
        val here = LatLon(51.27, 6.52)
        fun FileCellIndex.name(rat: Rat, id: Long?, pci: Int, channel: Int) = resolve(RadioCell(rat, CellRole.PRIMARY, "262", "02", cellId = id, pci = pci, arfcn = channel), null, here)?.site?.name
        val full = files(
            """
            tech;mcc;mnc;site;lat;lon;node;cell;code;channel
            GSM;262;02;G;51.27;6.52;;500;35;62
            UMTS;262;02;U;51.27;6.52;342;101;210;10663
            LTE;262;02;L;51.27;6.52;700;1;11;1300
            NR;262;02;N;51.27;6.52;9067;212;880;156510
            LTE;262;02;Unnumbered;51.27;6.53;;;12;1300
            """,
        )
        assertNull(full.name(Rat.GSM, 501, 35, 62))
        assertNull(full.name(Rat.WCDMA, 342L * 65_536 + 102, 210, 10663))
        assertNull(full.name(Rat.WCDMA, 343L * 65_536 + 101, 210, 10663))
        assertNull(full.name(Rat.LTE, 701L * 256 + 1, 11, 1300))
        assertNull(full.name(Rat.NR, (9068L shl 14) or 212, 880, 156510))
        // Without an identity the channel and code are all there is; so they are where the file has no number.
        for ((rat, pci, channel) in listOf(Triple(Rat.GSM, 35, 62), Triple(Rat.WCDMA, 210, 10663), Triple(Rat.LTE, 11, 1300), Triple(Rat.NR, 880, 156510))) assertTrue(full.name(rat, null, pci, channel) != null)
        assertEquals("Unnumbered", full.name(Rat.LTE, 701L * 256 + 2, 12, 1300))
        // The same eNB with its cells numbered otherwise, a C-Id without the RNC, a gNB of 22 bits in a file that does not say so.
        assertEquals("L", full.name(Rat.LTE, 700L * 256 + 21, 11, 1300))
        assertEquals("U", full.name(Rat.WCDMA, 101, 210, 10663))
        assertEquals("N", full.name(Rat.NR, (9067L shl 14) or 212, 880, 156510))
    }

    @Test
    fun withoutAPlaceOnlyOneCandidateIsAnAnswer() {
        assertNull(index.resolve(RadioCell(Rat.WCDMA, CellRole.NEIGHBOUR, pci = 210, arfcn = 10663), kyivstar, null))
        assertEquals("L_ONE", index.resolve(RadioCell(Rat.LTE, CellRole.NEIGHBOUR, pci = 51, arfcn = 1500), kyivstar, null)?.site?.name)
    }

    @Test
    fun aFileTurnedOffNamesNothing() {
        val off = FileCellIndex.build(listOf(CellFiles.Entry("f1", "test.csv", 0, 0, enabled = false, network = null, data = entry.data)))
        assertTrue(off.isEmpty)
        assertNull(off.resolve(RadioCell(Rat.LTE, CellRole.PRIMARY, "255", "03", cellId = 113931L * 256 + 32), null, phone))
    }

    @Test
    fun aFileWithoutANetworkIsAnyNetworks() {
        val bare = CellFileParser.parse("tech;lat;lon;lac;cid\nGSM;52.52;13.40;1498;777")
        val any = FileCellIndex.build(listOf(CellFiles.Entry("f2", "berlin.csv", 0, 0, enabled = true, network = null, data = bare)))
        assertEquals(1, bare.sites.size)
        val found = any.resolve(RadioCell(Rat.GSM, CellRole.PRIMARY, "262", "01", tac = 1498, cellId = 777), null, null)
        assertTrue(found != null && found.exact)
    }

    /** LTE eNB 700 on one mast, 701 at two ends of a town; a gNB of 28 bits. */
    private val plan = CellFiles.Entry(
        "p", "plan.csv", 0, 0, enabled = true, network = null,
        data = CellFileParser.parse(
            """
            tech;mcc;mnc;operator;site;address;lat;lon;area;node;cell;code;channel;azimuth;gnb_bits
            LTE;262;02;Acme;Mill;Main street 1;51.27;6.52;10;700;1;11;1300;0;
            LTE;262;02;Acme;Mill;Main street 1;51.27;6.52;10;700;2;12;1300;120;
            LTE;262;02;Acme;East;;51.30;6.60;10;701;1;21;1300;0;
            LTE;262;02;Acme;West;;51.20;6.40;10;701;2;22;1300;0;
            NR;262;02;Acme;Mill 5G;;51.27;6.52;10;83005142;1;553;431070;77;28
            LTE;262;01;Other;Post;;51.28;6.53;20;700;1;31;1300;0;
            """.trimIndent(),
        ),
    )
    private val day = java.time.LocalDate.of(2026, 12, 16)

    private fun air(node: Long, cell: Long, pci: Int, channel: Int = 1300, tac: Int? = 10, mnc: String = "02", rat: Rat = Rat.LTE, bits: Int = 8) =
        RadioCell(rat, CellRole.PRIMARY, "262", mnc, tac = tac, cellId = (node shl bits) or cell, pci = pci, arfcn = channel)

    private fun FileCellIndex.kept(cell: RadioCell) = (lacking(cell, day) as? FileCellIndex.Lacking.Cell)?.cell

    /** A file may have a shared cell under the base station's network alone. */
    @Test
    fun aSharedCellIsFoundUnderItsOtherNetwork() {
        val index = FileCellIndex.build(listOf(plan))
        val near = LatLon(51.27, 6.52)
        fun name(cell: RadioCell) = index.resolve(cell, null, near)?.takeIf { it.exact }?.site?.name
        assertEquals("the SIM's own network goes first", "Mill", name(air(700, 1, 11).copy(networks = "262-01,262-02")))
        assertEquals("listed by its SIB1", "Post", name(air(700, 1, 99, mnc = "03").copy(networks = "262-01,262-03")))
        assertNull("not known to be shared, with another code", name(air(700, 1, 99, mnc = "03")))
        assertEquals("the same identity, channel and code", "Post", name(air(700, 1, 31, mnc = "03")))
        assertNull("on another channel", name(air(700, 1, 31, channel = 1849, mnc = "03")))
        assertNull("of another country", name(air(700, 1, 31).copy(mcc = "232")))
        assertEquals("Mill 5G", name(air(83_005_142, 1, 553, channel = 431_070, mnc = "01", rat = Rat.NR)))
    }

    @Test
    fun whatTheFilesLackOfACell() {
        val index = FileCellIndex.build(listOf(plan))
        assertEquals(FileCellIndex.Lacking.Nothing, index.lacking(air(700, 1, 11), day))
        assertEquals("a modem without the TAC", FileCellIndex.Lacking.Nothing, index.lacking(air(700, 1, 11, tac = null), day))
        val changed = index.kept(air(700, 2, 99))!!
        assertEquals(listOf("Mill", "Main street 1", "Acme"), listOf(changed.site, changed.address, changed.operator))
        assertEquals("what it does not say stays", listOf(99, 1300, 10, 120), listOf(changed.code, changed.channel, changed.area, changed.azimuth))
        val fresh = index.kept(air(700, 7, 17, channel = 6300))!!
        assertEquals(listOf("Mill", 17, 6300, -1), listOf(fresh.site, fresh.code, fresh.channel, fresh.azimuth))
        assertEquals(51.27, fresh.lat, 1e-9)
        val nr = index.kept(air(83_005_142, 2, 517, channel = 154_570, rat = Rat.NR, bits = 8))!!
        assertEquals("the gNB split as its other cells'", listOf("Mill 5G", 28, 83_005_142L, 2L), listOf(nr.site, nr.gnbBits, nr.node, nr.cell))
        assertEquals("an eNB at two ends of a town", FileCellIndex.Lacking.Unclear, index.lacking(air(701, 3, 23), day))
        assertEquals("no such eNB", FileCellIndex.Lacking.Site, index.lacking(air(900, 1, 1), day))
        assertEquals("another network's eNB of that number", FileCellIndex.Lacking.Site, index.lacking(air(700, 4, 11, mnc = "03"), day))
        assertEquals("another network's cell, shared", FileCellIndex.Lacking.Nothing, index.lacking(air(700, 1, 11, mnc = "03"), day))
        assertEquals("without any file", FileCellIndex.Lacking.Site, FileCellIndex.EMPTY.lacking(air(700, 1, 11), day))
    }

    @Test
    fun collectedCellsLieOverTheFile() {
        val plain = FileCellIndex.build(listOf(plan))
        val cells = listOf(plain.kept(air(700, 2, 99))!!, plain.kept(air(700, 7, 17, channel = 6300))!!)
        val index = FileCellIndex.build(listOf(plan), cells)
        assertEquals(listOf(12, null), index.collected.map { it.was?.code })
        val near = LatLon(51.271, 6.521)
        val served = index.resolve(air(700, 7, 17, channel = 6300), null, near)!!
        assertEquals("Mill", served.site.name)
        assertTrue(served.exact && !served.ambiguous)
        assertEquals(7L, served.cell.cell)
        fun neighbour(pci: Int, channel: Int = 1300) = index.resolve(RadioCell(Rat.LTE, CellRole.NEIGHBOUR, pci = pci, arfcn = channel), 262_002, near)
        assertEquals("by its PCI of now", 2L, neighbour(99)?.cell?.cell)
        assertNull("not by the one it had", neighbour(12))
        assertEquals("the new cell too", 7L, neighbour(17, 6300)?.cell?.cell)
        assertEquals("the others as before", 1L, neighbour(11)?.cell?.cell)
        assertNull("only of its network", index.resolve(RadioCell(Rat.LTE, CellRole.NEIGHBOUR, pci = 99, arfcn = 1300), 262_001, near))
        // A newer file that has them: nothing is left over it.
        val newer = CellFiles.Entry(
            "n", "newer.csv", 0, 0, enabled = true, network = null,
            data = CellFileParser.parse("tech;mcc;mnc;site;lat;lon;area;node;cell;code;channel\nLTE;262;02;Mill;51.27;6.52;10;700;2;99;1300\nLTE;262;02;Mill;51.27;6.52;10;700;7;17;6300"),
        )
        val told = FileCellIndex.build(listOf(newer), cells)
        assertEquals(cells, told.told)
        assertTrue(told.collected.isEmpty())
    }

    private fun own(node: Long, cell: Long, pci: Int, lat: Double = Double.NaN, lon: Double = Double.NaN, accuracyM: Int = 0, rat: Rat = Rat.LTE) =
        CollectedCell.ofItsOwnSite(air(node, cell, pci, rat = rat, bits = if (rat == Rat.NR) 12 else 8), 24, day)!!.placedAt(lat, lon, accuracyM)

    @Test
    fun sitesNoFileHasAreAFileOfTheirOwn() {
        val cells = listOf(own(900, 1, 41, 51.25, 6.50, 120), own(900, 2, 42, 51.25, 6.50, 120), own(901, 1, 43), own(46_499, 213, 44, 51.26, 6.51, rat = Rat.NR))
        val index = FileCellIndex.build(listOf(plan), cells)
        val file = index.own!!
        assertEquals(listOf("eNB 900" to 120, "gNB 46499" to 0), file.data!!.sites.map { it.name to it.accuracyM })
        assertEquals(listOf(true, false), file.data!!.sites.map { it.approximate })
        assertEquals("one that stands nowhere yet is in no file", listOf(1L, 2L, 213L), index.collected.map { it.cell.cell })
        assertTrue(index.collected.all { it.fileId == FileCellIndex.OWN && it.was == null && it.now in it.site.cells })
        val here = LatLon(51.251, 6.501)
        val served = index.resolve(air(900, 2, 42), null, here)!!
        assertEquals(listOf("eNB 900", FileCellIndex.OWN), listOf(served.site.name, served.fileId))
        assertTrue(served.exact)
        assertEquals("a neighbour by its PCI", "eNB 900", index.resolve(RadioCell(Rat.LTE, CellRole.NEIGHBOUR, pci = 41, arfcn = 1300), 262_002, here)?.site?.name)
        assertEquals("the files still lack it", FileCellIndex.Lacking.Site, index.lacking(air(900, 1, 41), day))
        // Turned off, they name nothing, but can be turned on again.
        val off = FileCellIndex.build(listOf(plan), FileCellIndex.Collecting(cells, shown = false))
        assertEquals(false, off.own!!.enabled)
        assertNull(off.resolve(air(900, 2, 42), null, here))
        assertEquals("without any file too", "eNB 900", FileCellIndex.build(emptyList(), cells).resolve(air(900, 1, 41), null, here)?.site?.name)
    }

    @Test
    fun theyStayTheSameFileUntilOneOfThemChanges() {
        val cells = listOf(own(900, 1, 41, 51.25, 6.50, 120), own(901, 1, 43))
        val first = FileCellIndex.build(listOf(plan), FileCellIndex.Collecting(cells))
        val again = FileCellIndex.build(listOf(plan), FileCellIndex.Collecting(cells.map { it.at(last = day.plusDays(3)) }), first)
        assertTrue(first.own === again.own)
        val off = FileCellIndex.build(listOf(plan), FileCellIndex.Collecting(cells, shown = false), again)
        assertTrue(first.own!!.data === off.own!!.data)
        assertTrue(first.own!!.data !== FileCellIndex.build(listOf(plan), FileCellIndex.Collecting(listOf(cells[0].placedAt(51.251, 6.50, 60))), first).own!!.data)
    }

    @Test
    fun aFileThatHasTheSiteTakesTheCell() {
        // Collected before the file was there, with a place of its own working out.
        val cells = listOf(own(700, 8, 18, 51.2705, 6.5205, 80), own(700, 9, 19), own(701, 3, 23, 51.21, 6.41, 90))
        val index = FileCellIndex.build(listOf(plan), cells)
        assertEquals(listOf("Mill" to "p", "Mill" to "p", "eNB 701" to FileCellIndex.OWN), index.collected.map { it.site.name to it.fileId })
        assertTrue(index.hasSiteOf(cells[0].key))
        assertFalse(index.hasSiteOf(cells[2].key))
        val there = index.collected[0].let { it.cell.on(it.site) }
        assertEquals(listOf("Mill", "Main street 1", "Acme"), listOf(there.site, there.address, there.operator))
        assertTrue(there.exact)
        assertEquals(51.27, there.lat, 1e-9)
    }

    @Test
    fun theMastsOfOneNumberAreToldApart() {
        val file = CellFiles.Entry(
            "m", "masts.csv", 0, 0, enabled = true, network = null,
            data = CellFileParser.parse("tech;mcc;mnc;site;lat;lon;area;node;cell;code;channel\nLTE;262;23;A;51.270;6.520;10;218088;1;11;350\nLTE;262;23;A;51.270;6.520;10;218088;3;13;350\nLTE;262;23;B;51.280;6.530;10;218088;7;21;350"),
        )
        val index = FileCellIndex.build(listOf(file))
        assertEquals(listOf("A", "B"), listOf(5L, 12L).map { index.kept(air(218_088, it, 99, channel = 3200, mnc = "23"))?.site })
        assertEquals("a mast the file has not", FileCellIndex.Lacking.Site, index.lacking(air(218_088, 13, 99, mnc = "23"), day))
        val over = FileCellIndex.build(listOf(file), listOf(5L, 12L).map { index.kept(air(218_088, it, 99, channel = 3200, mnc = "23"))!! })
        assertEquals("each where it was put", listOf("A", "B"), over.collected.map { it.site.name })
    }

    @Test
    fun whereAgNbIsIsToldByTheRowsOwnLength() {
        val index = FileCellIndex.build(listOf(plan), listOf(CollectedCell.ofItsOwnSite(air(83_005_142, 5, 600, rat = Rat.NR, bits = 8), 24, day)!!))
        assertEquals("split at 28 bits as the file says, not at 24", "Mill 5G", index.collected.single().site.name)
    }

    @Test
    fun aCellOfASiteWithoutANameIsShownByItsOwn() {
        val rows = (1..3).joinToString("\n") { "${700 * 256 + it},[S$it] 12 Mill Lane,6.52,51.27,${335 + it},375,${(it - 1) * 120}" }
        val file = CellFiles.Entry("c", "cells.csv", 0, 0, enabled = true, network = null, data = CellFileParser.parse("eci,cellname,longitude,latitude,pci,earfcn,azimuth\n$rows"))
        val index = FileCellIndex.build(listOf(file))
        val here = LatLon(51.271, 6.521)
        val serving = index.resolve(RadioCell(Rat.LTE, CellRole.PRIMARY, "262", "02", cellId = 700L * 256 + 3, pci = 338, arfcn = 375), null, here)!!
        assertTrue(serving.exact)
        assertEquals(listOf("[S3] 12 Mill Lane", "12 Mill Lane"), listOf(serving.title, serving.site.name))
        val neighbour = index.resolve(RadioCell(Rat.LTE, CellRole.NEIGHBOUR, pci = 337, arfcn = 375), 262_002, here)!!
        assertEquals("[S2] 12 Mill Lane", neighbour.title)
        // A site with a name of its own stays what a cell is shown by.
        val named = this.index.resolve(RadioCell(Rat.GSM, CellRole.PRIMARY, "255", "03", tac = 1203, cellId = 12345), null, phone)!!
        assertEquals(listOf("G_NEAR", "G_NEAR_1"), listOf(named.title, named.cell.name))
    }
}
