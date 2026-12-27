package com.efira.app.core

import com.efira.app.modem.CellRole
import com.efira.app.modem.FileCellIndex
import com.efira.app.modem.RadioCell
import com.efira.app.modem.Rat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.time.LocalDate

class CellFileMergeTest {
    private val day = LocalDate.of(2026, 12, 16)

    private fun lte(cell: Long, pci: Int, channel: Int, tac: Int = 10, node: Long = 700, mnc: String = "02") =
        RadioCell(Rat.LTE, CellRole.PRIMARY, "262", mnc, tac = tac, cellId = node * 256 + cell, pci = pci, arfcn = channel)

    private fun index(bytes: ByteArray, cells: Collection<CollectedCell> = emptyList()) =
        FileCellIndex.build(listOf(CellFiles.Entry("a", "a.csv", 0, 0, enabled = true, network = null, data = CellFileParser.parse(bytes))), cells)

    /** [file] with what the phone found on [met] written into it; checks that the file then has it all. */
    private fun merged(file: ByteArray, vararg met: RadioCell, changed: Int, added: Int, azimuth: Int = -1): ByteArray {
        val plain = index(file)
        val cells = met.map { (plain.lacking(it, day) as FileCellIndex.Lacking.Cell).cell.let { cell -> if (azimuth >= 0) cell.aimed(azimuth) else cell } }
        val over = index(file, cells).collected
        val out = ByteArrayOutputStream()
        val bands = over.first().site.table
        val result = CellFileMerge.merge(
            { file.inputStream() }, out, null, over.filter { it.was != null }.map { it.cell }, over.filter { it.was == null }.map { it.cell },
            { tech, channel -> (0 until bands.cellCount).firstOrNull { bands.channel(it) == channel && bands.tech(it) == tech }?.let(bands::band) },
        )
        assertEquals(changed to added, result.changed to result.added)
        assertEquals("the file has them as they were found", cells.map { it.key }.toSet(), index(out.toByteArray(), cells).told.map { it.key }.toSet())
        assertEquals(cells.map { it.key }.toSet(), result.cells)
        return out.toByteArray()
    }

    private fun merged(file: String, vararg met: RadioCell, changed: Int, added: Int, azimuth: Int = -1): String =
        merged(file.toByteArray(), *met, changed = changed, added = added, azimuth = azimuth).decodeToString()

    @Test
    fun onlyTheRowsOfTheCellsChange() {
        val file = "# A plan; by hand\n" +
            "tech;mcc;mnc;site;lat;lon;height;node;cell;tac;pci;earfcn;band;azimuth;name;gnb_bits\n" +
            "LTE;262;02;\"Mill; old\";51.270000;6.52;35;700;1;10;11;1300;LTE 1800;0;Mill_1;\n" +
            "\n" +
            "LTE;262;02;\"Mill; old\";51.270000;6.52;35;700;2;10;12;1300;LTE 1800;120;Mill_2;\n" +
            "  # the other end\n" +
            "LTE;262;02;Post;51.28;6.53;;701;1;10;31;6300;LTE 800;0;;\n" +
            "NR;262;02;Mill 5G;51.27;6.52;;46499;211;44;669;156510;n28;0;;22"
        val after = merged(
            file, lte(2, 99, 1300, tac = 12), lte(7, 17, 6300), RadioCell(Rat.NR, CellRole.PRIMARY, "262", "02", tac = 44, cellId = (46_499L shl 14) or 221, pci = 248, arfcn = 372_750),
            changed = 1, added = 2,
        )
        assertEquals(
            file.replace("700;2;10;12;1300", "700;2;12;99;1300")
                .replace("Mill_1;\n", "Mill_1;\nLTE;262;02;\"Mill; old\";51.270000;6.52;;700;7;10;17;6300;LTE 800;;;\n") + "\nNR;262;02;Mill 5G;51.27;6.52;;46499;221;44;248;372750;n3;;;22",
            after,
        )
    }

    @Test
    fun bytesEncodingAndLineEndsStay() {
        val text = "tech,mcc,mnc,site,lat,lon,node,cell,code,channel,area\r\nLTE,262,02,\u041C\u043B\u0438\u043D,51.27,6.52,700,1,11,1300,10\r\nLTE,262,02,\u041F\u043E\u0448\u0442\u0430,51.28,6.53,701,1,31,6300,10\r\n"
        val after = text.replace(",700,1,11,", ",700,1,55,").replace("1300,10\r\n", "1300,10\r\nLTE,262,02,\u041C\u043B\u0438\u043D,51.27,6.52,700,9,19,100,10\r\n")
        for (charset in listOf(Charsets.UTF_8, Charset.forName("windows-1251"))) {
            assertEquals(after, String(merged(text.toByteArray(charset), lte(1, 55, 1300), lte(9, 19, 100), changed = 1, added = 1), charset))
        }
        val marked = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + text.toByteArray()
        assertTrue(merged(marked, lte(1, 55, 1300), changed = 1, added = 0).copyOf(3).contentEquals(marked.copyOf(3)))
    }

    @Test
    fun whatTheFileHasNoColumnForIsAddedAfterItsOwn() {
        assertEquals(
            "enb;cell;mcc;mnc;lat;lon;area;code;channel\n700;1;262;02;51.27;6.52;10;11;1300\n700;2;262;02;51.27;6.52;;;\n701;1;262;02;51.3;6.6;;;\n",
            merged("enb;cell;mcc;mnc;lat;lon\n700;1;262;02;51.27;6.52\n700;2;262;02;51.27;6.52\n701;1;262;02;51.3;6.6\n", lte(1, 11, 1300), changed = 1, added = 0),
        )
    }

    @Test
    fun aWholeIdentityIsWrittenAsTheFileHasIt() {
        val node = 700L * 256
        assertEquals(
            "tech;plmn;eci;lat;lon;pci;earfcn;tac\nLTE;26202;${node + 1};51.27;6.52;11;1300;10\nLTE;26202;${node + 5};51.27;6.52;15;1300;10\n",
            merged("tech;plmn;eci;lat;lon;pci;earfcn;tac\nLTE;26202;${node + 1};51.27;6.52;11;1300;10\n", lte(5, 15, 1300), changed = 0, added = 1),
        )
        // Quoted numbers stay quoted, and a cid column may have the cell alone.
        assertEquals(
            "\"tech\",\"mcc\",\"mnc\",\"lat\",\"lon\",\"enb\",\"cid\",\"pci\",\"earfcn\",\"tac\"\n\"LTE\",\"262\",\"02\",\"51.27\",\"6.52\",\"700\",\"1\",\"11\",\"1300\",\"10\"\n" +
                "\"LTE\",\"262\",\"02\",\"51.27\",\"6.52\",\"700\",\"5\",\"15\",\"1300\",\"10\"\n",
            merged(
                "\"tech\",\"mcc\",\"mnc\",\"lat\",\"lon\",\"enb\",\"cid\",\"pci\",\"earfcn\",\"tac\"\n\"LTE\",\"262\",\"02\",\"51.27\",\"6.52\",\"700\",\"1\",\"11\",\"1300\",\"10\"\n",
                lte(5, 15, 1300), changed = 0, added = 1,
            ),
        )
    }

    /** [file] with the cells of a site it lacks written into it; [exact]: it stands there for certain. */
    private fun withNew(file: String, vararg met: RadioCell, bits: Int = 24, exact: Boolean = true, name: String? = null, azimuth: Int = -1): Pair<String, CellFileMerge.Result> {
        val cells = met.map { CollectedCell.ofItsOwnSite(it, bits, day)!!.placedAt(51.5, 6.75, if (exact) 0 else 80).called(name).aimed(azimuth) }
        val out = ByteArrayOutputStream()
        val result = CellFileMerge.merge({ file.toByteArray().inputStream() }, out, null, emptyList(), cells, { _, _ -> null })
        if (exact) assertEquals(result.cells, index(out.toByteArray(), cells).told.map { it.key }.toSet())
        return out.toString(Charsets.UTF_8.name()) to result
    }

    @Test
    fun aSiteTheFileLacksComesAtItsEnd() {
        val file = "tech;mcc;mnc;operator;site;address;lat;lon;height;node;cell;tac;pci;earfcn;band;azimuth\n" +
            "LTE;262;01;Other;Post;;51.28;6.53;30;701;1;10;31;6300;B20;0\n" +
            "LTE;262;02;Acme;Mill;Main street 1;51.27;6.52;35;700;1;10;11;1300;B3;0"
        val (after, result) = withNew(file, lte(2, 22, 6300, node = 900), lte(1, 21, 1300, node = 900))
        assertEquals("$file\nLTE;262;02;Acme;eNB 900;;51.500000;6.750000;;900;1;10;21;1300;B3;\nLTE;262;02;Acme;eNB 900;;51.500000;6.750000;;900;2;10;22;6300;B20;\n", after)
        assertEquals(0 to 2, result.changed to result.added)
        val (same, none) = withNew(file, lte(1, 21, 1300, node = 900), exact = false)
        assertEquals("not while its place is approximate", file, same)
        assertTrue(none.cells.isEmpty())
        assertEquals("nor one of a network the file has not", file, withNew(file, lte(1, 21, 1300, node = 900, mnc = "03")).first)
    }

    @Test
    fun aNewSiteIsWrittenTheFilesWay() {
        fun nr(node: Long, cell: Long, bits: Int) = RadioCell(Rat.NR, CellRole.PRIMARY, "262", "02", tac = 44, cellId = (node shl 36 - bits) or cell, pci = 248, arfcn = 372_750)
        // The first 5G row of the file, with a decimal comma; without a column for it the gNB has 24 bits.
        val file = "rat;plmn;lat;lon;node;cell;pci;arfcn;tac\nLTE;26202;51,27;6,52;700;1;11;1300;10\n"
        assertEquals(file + "NR;26202;51,500000;6,750000;${46_499 * 4};221;248;372750;44\n", withNew(file, nr(46_499, 221, 22), bits = 22).first)
        val split = "tech;mcc;mnc;lat;lon;node;cell;pci;arfcn;tac;gnb_bits\nNR;262;02;51.27;6.52;46500;1;11;372750;44;22\n"
        assertEquals(split + "NR;262;02;51.500000;6.750000;46499;221;248;372750;44;22\n", withNew(split, nr(46_499, 221, 22), bits = 22).first)
        // A whole identity, quoted.
        val whole = "\"tech\",\"mcc\",\"mnc\",\"lat\",\"lon\",\"eci\",\"pci\",\"earfcn\",\"tac\"\n\"LTE\",\"262\",\"02\",\"51.27\",\"6.52\",\"${700 * 256 + 1}\",\"11\",\"1300\",\"10\"\n"
        assertEquals(whole + "\"LTE\",\"262\",\"02\",\"51.500000\",\"6.750000\",\"${900 * 256 + 1}\",\"21\",\"1300\",\"10\"\n", withNew(whole, lte(1, 21, 1300, node = 900)).first)
        // A file of 4G alone says nowhere what a row is of.
        val four = "enb;cell;mcc;mnc;lat;lon;pci;earfcn;tac\n700;1;262;02;51.27;6.52;11;1300;10\n"
        assertEquals(four, withNew(four, nr(46_499, 221, 22), bits = 22).first)
    }

    @Test
    fun aNewCellGoesToItsOwnMast() {
        val file = "tech;mcc;mnc;site;lat;lon;tac;node;cell;pci;earfcn\nLTE;262;23;A;51.27;6.52;10;700;1;11;350\nLTE;262;23;B;51.28;6.53;10;700;7;21;350\n"
        assertEquals(file + "LTE;262;23;B;51.28;6.53;10;700;12;31;3200\n", merged(file, lte(12, 31, 3200, mnc = "23"), changed = 0, added = 1))
    }

    @Test
    fun theFilesNumberOfTheSameCarrierStays() {
        val file = "tech;mcc;mnc;site;lat;lon;area;node;cell;code;channel\nLTE;262;02;Mill;51.27;6.52;10;700;1;11;37900\n"
        assertEquals(file.replace(";11;", ";12;"), merged(file, lte(1, 12, 40_540), changed = 1, added = 0))
    }

    private fun detail(id: Long, width: Int, ports: Int, tech: CellTech = CellTech.LTE) =
        CellKey(262_002, tech, id).let { it to CellDetails(it, Prevailing(width, 9), if (ports > 0) Prevailing(ports, 9) else null, 120, day) }

    @Test
    fun theWidthAndPortsOfItsCellsAreWritten() {
        val file = "tech;mcc;mnc;site;lat;lon;node;cell;tac;pci;earfcn;azimuth\n" +
            "LTE;262;02;Mill;51.27;6.52;700;1;10;11;1300;\n" +
            "LTE;262;02;Mill;51.27;6.52;700;2;10;12;1300;"
        fun write(text: String, news: List<CollectedCell>, vararg details: Pair<CellKey, CellDetails>): Pair<String, CellFileMerge.Result> {
            val out = ByteArrayOutputStream()
            val result = CellFileMerge.merge({ text.toByteArray().inputStream() }, out, null, emptyList(), news, { _, _ -> null }, mapOf(*details))
            return out.toString(Charsets.UTF_8.name()) to result
        }
        val (after, result) = write(file, emptyList(), detail(700 * 256 + 2, 1_400, 2))
        assertEquals("an estimated azimuth stays out of it", file.replace("azimuth\n", "azimuth;bandwidth;ports\n").replace("11;1300;\n", "11;1300;;;\n") + ";1.4;2", after)
        assertEquals(1 to 0, result.changed to result.added)
        val read = index(after.toByteArray())
        assertTrue("the file has them now", read.lacking(listOf(detail(700 * 256 + 2, 1_400, 2).second)).isEmpty())
        assertEquals(1, read.lacking(listOf(detail(700 * 256 + 2, 20_000, 2).second, detail(701 * 256 + 2, 20_000, 2).second)).values.single().size)
        // The row of a new cell is made of another's: without the other's figures.
        val fresh = (read.lacking(lte(7, 17, 6300), day) as FileCellIndex.Lacking.Cell).cell
        assertTrue(write(after, listOf(fresh)).first.contains("700;7;10;17;6300;;;\n"))
        assertTrue(write(after, listOf(fresh), detail(700 * 256 + 7, 10_000, 4)).first.contains("700;7;10;17;6300;;10;4\n"))
        val comma = "tech;mcc;mnc;site;lat;lon;node;cell;bandwidth\nLTE;262;02;Mill;51,27;6,52;700;1;\n"
        assertTrue("the file's decimal comma", write(comma, emptyList(), detail(700 * 256 + 1, 1_400, 0)).first.endsWith("700;1;1,4\n"))
    }

    @Test
    fun anAzimuthSetByHandIsWritten() {
        val file = "tech;mcc;mnc;site;lat;lon;node;cell;tac;pci;earfcn;azimuth\n" +
            "LTE;262;02;Mill;51.27;6.52;700;1;10;11;1300;\n" +
            "LTE;262;02;Mill;51.27;6.52;700;2;10;12;1300;999\n" +
            "LTE;262;02;Mill;51.27;6.52;700;3;10;13;1300;245.5\n"
        assertEquals(
            "into a changed row and a new one", file.replace("1;10;11;1300;\n", "1;10;21;1300;120\nLTE;262;02;Mill;51.27;6.52;700;7;10;17;6300;120\n").replace("12;1300;999", "22;1300;120"),
            merged(file, lte(1, 21, 1300), lte(2, 22, 1300), lte(7, 17, 6300), changed = 2, added = 1, azimuth = 120),
        )
        assertEquals("the file's own stays", file.replace("13;1300", "23;1300"), merged(file, lte(3, 23, 1300), changed = 1, added = 0, azimuth = 120))
        // The cell is as the file has it, but for the azimuth.
        val cell = lte(1, 11, 1300).let { CollectedCell.ofItsOwnSite(it, 24, day)!!.placedAt(51.27, 6.52, 0).aimed(0) }
        val over = index(file.toByteArray(), listOf(cell)).collected.single()
        val out = ByteArrayOutputStream()
        CellFileMerge.merge({ file.toByteArray().inputStream() }, out, null, listOf(over.cell), emptyList(), { _, _ -> null })
        assertEquals(file.replace("1;10;11;1300;\n", "1;10;11;1300;0\n"), out.toString(Charsets.UTF_8.name()))
        val without = "tech;mcc;mnc;site;lat;lon;node;cell;tac;pci;earfcn\nLTE;262;02;Mill;51.27;6.52;700;1;10;11;1300\n"
        assertEquals(without.replace("earfcn\n", "earfcn;azimuth\n").replace("11;1300\n", "21;1300;120\n"), merged(without, lte(1, 21, 1300), changed = 1, added = 0, azimuth = 120))
    }

    @Test
    fun aNewSiteComesWithItsNameAndAzimuth() {
        val file = "tech;mcc;mnc;site;lat;lon;node;cell;tac;pci;earfcn;azimuth\nLTE;262;02;Post;51.27;6.52;700;1;10;11;1300;0\n"
        val (after, _) = withNew(file, lte(1, 21, 1300, node = 900), name = "Old \"mill\"; north", azimuth = 240)
        assertEquals(file + "LTE;262;02;\"Old \"\"mill\"\"; north\";51.500000;6.750000;900;1;10;21;1300;240\n", after)
        assertEquals("Old \"mill\"; north", CellFileParser.parse(after).sites.last().name)
        val quoted = file.replace("Post", "\"Post\"")
        assertEquals(quoted + "LTE;262;02;\"Mill\";51.500000;6.750000;900;1;10;21;1300;\n", withNew(quoted, lte(1, 21, 1300, node = 900), name = "Mill").first)
    }
}
