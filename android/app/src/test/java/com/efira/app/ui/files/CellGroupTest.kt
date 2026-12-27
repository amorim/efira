package com.efira.app.ui.files

import com.efira.app.core.Prevailing
import com.efira.app.core.CellTech
import com.efira.app.core.CellKey
import com.efira.app.core.CellDetails
import com.efira.app.core.CellFileParser
import com.efira.app.core.FileSite
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CellGroupTest {
    private fun groups(rows: String): List<CellGroup> {
        val sites = CellFileParser.parse("tech;mcc;mnc;site;lat;lon;node;cell;code;channel\n" + rows.trimIndent()).sites
        val mast: List<FileSite> = sites.first().onMast
        return CellGroup.of(mast, mast.associateWith { site -> site.cells.map { CardCell(it, null) } })
    }

    @Test
    fun cellsStandByTheirNode() {
        val alone = groups("NR;262;02;gNB 2215319;50.1;8.7;2215319;202;1;628800\nNR;262;02;gNB 2215319;50.1;8.7;2215319;203;2;628800")
        assertEquals("the card's title has the number", listOf("" to 2), alone.map { it.name to it.cells.size })
        assertNull(alone.single().collected)
        val several = groups(
            """
            GSM;262;02;Mill;50.1;8.7;;11;1;62
            LTE;262;02;Mill;50.1;8.7;700;1;1;1300
            NR;262;02;Mill;50.1;8.7;2215319;202;1;628800
            NR;262;02;Mill;50.1;8.7;2215332;101;2;431070
            """,
        )
        assertEquals(listOf("", "eNB 700", "gNB 2215319", "gNB 2215332"), several.map { it.name })
    }

    @Test
    fun aMastOfSeveralSitesNamesThem() {
        val groups = groups(
            """
            LTE;262;02;Mill 700;50.1;8.7;700;1;1;1300
            NR;262;02;Mill 5G;50.1;8.7;5516;1;1;628800
            """,
        )
        assertEquals(listOf("Mill 700", "Mill 5G · gNB 5516"), groups.map { it.name })
    }

    @Test
    fun cellsHaveTheKeysOfTheirBandsAndCarriers() {
        val rows = "tech;mcc;mnc;site;lat;lon;node;cell;code;channel;band\n" + """
            GSM;262;02;Mill;50.1;8.7;;11;1;62;20
            LTE;262;02;Mill;50.1;8.7;700;1;1;6300;B20
            LTE;262;02;Mill;50.1;8.7;700;2;1;1300;1800
            NR;262;02;Mill;50.1;8.7;700;3;1;636768;
            NR;262;02;Mill;50.1;8.7;700;4;1;;n28
            """.trimIndent()
        val cells = CellFileParser.parse(rows).sites.single().cells.map { CardCell(it, null) }.associateBy { it.cell.cell }
        assertEquals("GSM has no highlights", emptyList<String>() to null, cells.getValue(11).let { it.bandKeys to it.channelKey })
        assertEquals(listOf("B20") to "L6300", cells.getValue(1).let { it.bandKeys to it.channelKey })
        assertEquals("a frequency gives way to the channel's band", listOf("B3") to "L1300", cells.getValue(2).let { it.bandKeys to it.channelKey })
        assertEquals("a channel of two bands", listOf("n77", "n78") to "N636768", cells.getValue(3).let { it.bandKeys to it.channelKey })
        assertEquals(listOf("n28") to null, cells.getValue(4).let { it.bandKeys to it.channelKey })
    }

    @Test
    fun theAreaIsAColumnOnlyWhereANodeHasSeveral() {
        val head = "tech;mcc;mnc;site;lat;lon;node;cell;code;channel;area\n"
        fun of(rows: String): List<CellGroup> {
            val site = CellFileParser.parse(head + rows).sites.single()
            return CellGroup.of(listOf(site), mapOf(site to site.cells.map { CardCell(it, null) }))
        }
        val one = of("LTE;262;02;Mill;50.1;8.7;700;1;1;6300;44082\nLTE;262;02;Mill;50.1;8.7;700;2;2;6300;\nNR;262;02;Mill;50.1;8.7;701;1;1;372750;44375")
        assertEquals("each node its own", listOf(listOf(44082), listOf(44375)), one.map { it.areas })
        assertEquals(listOf(CellColumn.CELL, CellColumn.BAND, CellColumn.CHANNEL, CellColumn.CODE), CellColumn.of(one))
        val two = of("LTE;262;23;Mill;50.1;8.7;700;1;1;6300;2619\nLTE;262;23;Mill;50.1;8.7;700;2;2;6300;2620")
        assertEquals(listOf(2619, 2620), two.single().areas)
        assertEquals(CellColumn.AREA, CellColumn.of(two).last())
        val none = of("LTE;262;02;Mill;50.1;8.7;700;1;1;6300;")
        assertEquals(emptyList<Int>(), none.single().areas)
    }

    @Test
    fun widthPortsAndAnEstimatedAzimuthHaveTheirColumns() {
        val rows = "tech;mcc;mnc;site;lat;lon;node;cell;code;channel;azimuth;bandwidth\n" +
            "LTE;262;02;Mill;50.1;8.7;700;1;1;6300;120;10\nLTE;262;02;Mill;50.1;8.7;700;2;2;6300;;\nNR;262;02;Mill;50.1;8.7;701;1;1;372750;;"
        val site = CellFileParser.parse(rows).sites.single()
        fun details(tech: CellTech, id: Long, width: Int, ports: Int, azimuth: Int) = CellKey(262_002, tech, id).let {
            it to CellDetails(it, Prevailing(width, 9), Prevailing(ports, 9), azimuth, java.time.LocalDate.of(2026, 12, 25))
        }
        fun of(vararg known: Pair<CellKey, CellDetails>) = CellGroup.of(listOf(site), mapOf(site to site.cells.map { CardCell.of(it, null, mapOf(*known)) }))
        val plain = of()
        assertEquals(listOf(CellColumn.CELL, CellColumn.BAND, CellColumn.CHANNEL, CellColumn.WIDTH, CellColumn.CODE, CellColumn.AZIMUTH), CellColumn.of(plain))
        val known = of(details(CellTech.LTE, 700 * 256 + 1, 20_000, 4, 90), details(CellTech.LTE, 700 * 256 + 2, 1_400, 2, 243))
        assertEquals(CellColumn.PORTS, CellColumn.of(known).last())
        fun shown(groups: List<CellGroup>, column: CellColumn) = groups.flatMap { it.cells }.map { column.of(it) }
        assertEquals("what the modem says now", listOf("20", "1.4", null), shown(known, CellColumn.WIDTH))
        assertEquals("the file's azimuth before an estimate", listOf("120°", "~243°", null), shown(known, CellColumn.AZIMUTH))
        assertEquals(listOf("4", "2", null), shown(known, CellColumn.PORTS))
    }
}
