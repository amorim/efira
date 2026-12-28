package com.efira.app.map

import com.efira.app.core.CellDetails
import com.efira.app.core.CellFileParser
import com.efira.app.core.CellFiles
import com.efira.app.core.CellKey
import com.efira.app.core.CellTech
import com.efira.app.core.SiteLink
import com.efira.app.map.Sectors.Reach
import com.efira.app.modem.Azimuth
import com.efira.app.modem.CellRole
import com.efira.app.modem.FileCellIndex
import com.efira.app.modem.Geo
import com.efira.app.modem.LatLon
import com.efira.app.modem.ModemState
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RadioCell
import com.efira.app.modem.Rat
import com.efira.app.modem.ResolvedCell
import com.efira.app.modem.ResolvedSim
import com.efira.app.modem.SimRadio
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.roundToInt

class SectorsTest {
    private fun directions(vararg azimuths: Int) = Sectors.of(azimuths, List(azimuths.size) { Reach.MHZ_1800 }).map { it.azimuth.roundToInt() }

    @Test
    fun closeAzimuthsAreOneDirection() {
        assertEquals(listOf(0, 120, 240), directions(0, 120, 240, 120, 0))
        assertEquals("six sectors stay six", listOf(0, 60, 120, 180, 240, 300), directions(0, 60, 120, 180, 240, 300))
        assertEquals("worked out cell by cell", listOf(145, 341), directions(123, 135, 136, 149, 151, 155, 169, 340, 341))
        assertEquals("over north", listOf(0), directions(350, 10))
        assertEquals(listOf(355), directions(340, 10))
        assertEquals("opposite ways", listOf(0, 180), directions(0, 180))
        assertEquals("360 is north too; an unknown one is none", listOf(0), directions(360, 0, -1))
        assertTrue(directions(-1).isEmpty())
    }

    @Test
    fun allRoundIsNoDirection() {
        val round = com.efira.app.core.FileCell.ALL_ROUND
        val sectors = Sectors.of(intArrayOf(round, 100, round, round), listOf(Reach.MHZ_3500, Reach.MHZ_700, Reach.MHZ_700, Reach.MHZ_3500))
        assertEquals(listOf(true, false), sectors.map { it.azimuth.isNaN() })
        assertEquals(listOf(Reach.MHZ_700, Reach.MHZ_3500), sectors[0].reaches)
        assertEquals(listOf(true, false, false, true), listOf(sectors[0] to sectors[0], sectors[0] to sectors[1], sectors[1] to sectors[0], sectors[1] to sectors[1]).map { (a, b) -> a.near(b) })
    }

    @Test
    fun aCircleIsLitWithoutAnAzimuth() {
        val file = CellFileParser.parse("tech;mcc;mnc;site;lat;lon;node;cell;code;channel;azimuth\nLTE;001;01;Mill;52.5;13.4;1;1;10;1300;omni\nLTE;001;01;Mill;52.5;13.4;1;2;11;1300;120")
        val index = FileCellIndex.build(listOf(CellFiles.Entry("a", "a.csv", 0, 0, enabled = true, network = null, data = file)))
        fun lit(number: Long): String {
            val met = RadioCell(Rat.LTE, CellRole.PRIMARY, "001", "01", cellId = 256 + number)
            val cell = index.resolve(met, null, null).let { ResolvedCell(met, Azimuth.of(it, null, emptyMap()), it) }
            val sim = ResolvedSim(SimRadio(1, 0, "v", NetworkMode.LTE, listOf(met)), null, cell, emptyList(), emptyList())
            return Sectors.lit(ModemState(waiting = false, sims = listOf(sim), location = LatLon(52.49, 13.4)), null).json
        }
        val circle = org.json.JSONObject(lit(1)).getJSONArray("features")
        assertEquals("no text beside it", 1, circle.length())
        val ring = circle.getJSONObject(0).getJSONObject("geometry").getJSONArray("coordinates").getJSONArray(0)
        assertEquals("closed", ring.getJSONArray(0).toString(), ring.getJSONArray(ring.length() - 1).toString())
        assertFalse(lit(1).contains("NaN"))
        assertTrue("\"t\":\"120°\"" in lit(2))
    }

    @Test
    fun aSectorHasItsBandsTheFarthestReachingFirst() {
        val sector = Sectors.of(intArrayOf(100, 110, 104, 250), listOf(Reach.MHZ_3500, Reach.MHZ_700, Reach.MHZ_3500, Reach.MHZ_1800))
        assertEquals(listOf(listOf(Reach.MHZ_700, Reach.MHZ_3500), listOf(Reach.MHZ_1800)), sector.map { it.reaches })
    }

    @Test
    fun theLowerTheBandTheFarther() {
        assertEquals(Reach.MHZ_900, Reach.of(CellTech.GSM, 62))
        assertEquals("1800 or 1900", Reach.MHZ_1800, Reach.of(CellTech.GSM, 700))
        assertEquals(Reach.MHZ_2100, Reach.of(CellTech.UMTS, 10663))
        assertEquals(listOf(Reach.MHZ_700, Reach.MHZ_900, Reach.MHZ_1800, Reach.MHZ_2100, Reach.MHZ_2600), listOf(9300, 3749, 1300, 100, 2850).map { Reach.of(CellTech.LTE, it) })
        assertEquals("B20 starts at 791 MHz", Reach.MHZ_700, Reach.of(CellTech.LTE, 6200))
        assertEquals(listOf(Reach.MHZ_700, Reach.MHZ_3500, Reach.MMWAVE), listOf(154570, 641760, 2070833).map { Reach.of(CellTech.NR, it) })
        assertEquals("without a channel", Reach.MHZ_2100, Reach.of(CellTech.LTE, -1))
    }

    @Test
    fun theSectorsThePhoneIsOnAreLit() {
        val file = CellFileParser.parse(
            """
            tech;mcc;mnc;operator;site;lat;lon;node;cell;code;channel;azimuth
            LTE;262;02;Acme;Mill;52.5;13.4;1;1;10;1300;118
            LTE;262;02;Acme;Mill;52.5;13.4;1;2;11;6300;126
            LTE;262;02;Acme;Mill;52.5;13.4;1;3;12;1300;300
            LTE;262;02;Acme;Pole;52.51;13.4;2;1;13;1300;
            """.trimIndent(),
        )
        val index = FileCellIndex.build(listOf(CellFiles.Entry("a", "a.csv", 0, 0, enabled = true, network = null, data = file)))
        var details = emptyMap<CellKey, CellDetails>()
        fun cell(node: Long, number: Long) = RadioCell(Rat.LTE, CellRole.PRIMARY, "262", "02", cellId = node * 256 + number).let { cell -> index.resolve(cell, null, null).let { ResolvedCell(cell, Azimuth.of(it, null, details), it) } }
        fun lit(primary: ResolvedCell, vararg carriers: ResolvedCell): String {
            val sim = ResolvedSim(SimRadio(1, 0, "v", NetworkMode.LTE, listOf(primary.cell)), null, primary, carriers.toList(), emptyList())
            return Sectors.lit(ModemState(waiting = false, sims = listOf(sim), location = LatLon(52.49, 13.4)), null).json
        }
        fun texts(json: String) = Regex("\"t\":\"([^\"]*)\",\"an\":\"([^\"]*)\"").findAll(json).map { it.groupValues[1] to it.groupValues[2] }.toList()
        assertEquals("the cell's own azimuth, beside the wedge", listOf("118°" to "top-left"), texts(lit(cell(1, 1))))
        val both = lit(cell(1, 1), cell(1, 2))
        assertEquals("a carrier the same way shares the wedge", listOf("118°" to "top-left"), texts(both))
        assertTrue("as long as the farther reaching one", both.length != lit(cell(1, 1)).length || both != lit(cell(1, 1)))
        val apart = lit(cell(1, 1), cell(1, 3))
        assertEquals("the serving cell's over the carrier's", listOf("300°" to "bottom-right", "118°" to "top-left"), texts(apart))
        assertEquals(listOf("0.36", "0.6"), Regex("\"f\":\"rgba\\([0-9]+,[0-9]+,[0-9]+,([0-9.]+)").findAll(apart).map { it.groupValues[1] }.toList())
        assertEquals("no azimuth in the file", MapEngine.EMPTY, lit(cell(2, 1)))
        assertEquals(MapEngine.EMPTY, Sectors.lit(null, null).json)
        fun estimate(id: Long, azimuth: Int) = CellKey(262_002, CellTech.LTE, id).let { it to CellDetails(it, azimuth = azimuth, last = java.time.LocalDate.of(2026, 12, 25)) }
        details = mapOf(estimate(2 * 256 + 1, 90), estimate(1 * 256 + 1, 10))
        val guessed = lit(cell(2, 1))
        assertEquals("but one worked out", listOf("~90°" to "left"), texts(guessed))
        assertTrue("paler", "0.36)" in guessed)
        assertEquals("the file's is taken first", listOf("118°" to "top-left"), texts(lit(cell(1, 1))))
        org.json.JSONObject(apart)
        assertFalse(apart.contains("NaN"))
    }

    /** The Mill's cells look to 120° and all round; the phone is at [lat], [lon]. */
    private fun atMill(lat: Double, lon: Double, number: Long = 1): ModemState {
        val file = CellFileParser.parse("tech;mcc;mnc;site;lat;lon;node;cell;code;channel;azimuth\nLTE;001;01;Mill;52.5;13.4;1;1;10;1300;120\nLTE;001;01;Mill;52.5;13.4;1;2;11;1300;omni")
        val index = FileCellIndex.build(listOf(CellFiles.Entry("a", "a.csv", 0, 0, enabled = true, network = null, data = file)))
        val met = RadioCell(Rat.LTE, CellRole.PRIMARY, "001", "01", cellId = 256 + number)
        val cell = index.resolve(met, null, null).let { ResolvedCell(met, Azimuth.of(it, null, emptyMap()), it) }
        val sim = ResolvedSim(SimRadio(1, 0, "v", NetworkMode.LTE, listOf(met)), null, cell, emptyList(), emptyList())
        return ModemState(waiting = false, sims = listOf(sim), location = LatLon(lat, lon))
    }

    private fun features(json: String) = org.json.JSONObject(json).getJSONArray("features").let { all -> (0 until all.length()).map(all::getJSONObject) }

    /** How far from the mast a beam's fill reaches, metres. */
    private fun length(json: String): Double = features(json).filter { it.getJSONObject("geometry").getString("type") == "Polygon" }.maxOf { ring ->
        val corners = ring.getJSONObject("geometry").getJSONArray("coordinates").getJSONArray(0)
        (0 until corners.length()).maxOf { Geo.distance(52.5, 13.4, corners.getJSONArray(it).getDouble(1), corners.getJSONArray(it).getDouble(0)) }
    }

    private fun phoneAt(bearing: Double, metres: Double) = Geo.towards(52.5, 13.4, bearing, metres)

    @Test
    fun aBeamReachesPastThePhone() {
        fun beam(bearing: Double, metres: Double) = phoneAt(bearing, metres).let { Sectors.lit(atMill(it.lat, it.lon), null, SiteLink.BEAM) }
        val far = beam(125.0, 1000.0)
        assertEquals(1250.0, length(far.json), 5.0)
        assertEquals("no shorter than the petal", Reach.MHZ_1800.metres, length(beam(120.0, 20.0).json), 1.0)
        assertEquals("nor behind the antenna", Reach.MHZ_1800.metres, length(beam(300.0, 1000.0).json), 1.0)
        assertTrue("shorter the farther outside", length(beam(170.0, 1000.0).json) in 1000.0..1240.0)
        val inks = Regex("\"f\":\"rgba\\([0-9]+,[0-9]+,[0-9]+,([0-9.]+)").findAll(far.json).map { it.groupValues[1].toDouble() }.toList()
        assertEquals("the petal is over the beam, as strong as without one", 0.6, inks.last(), 0.0)
        val beyond = inks.dropLast(1)
        assertTrue("paler to nothing", beyond == beyond.sortedDescending() && beyond.first() in 0.3..0.4 && beyond.last() < 0.02)
        for (ring in features(far.json).filter { it.getJSONObject("geometry").getString("type") == "Polygon" }) {
            val corners = ring.getJSONObject("geometry").getJSONArray("coordinates").getJSONArray(0)
            assertEquals("closed", corners.getJSONArray(0).toString(), corners.getJSONArray(corners.length() - 1).toString())
        }
        assertEquals("the same sector, only longer", far.key, beam(125.0, 1100.0).key)
        assertTrue(far.json != beam(125.0, 1100.0).json)
        assertFalse("another look", far.key == phoneAt(125.0, 1000.0).let { Sectors.lit(atMill(it.lat, it.lon), null) }.key)
    }

    @Test
    fun aBeamIsThereWithoutPetals() {
        val state = phoneAt(120.0, 1000.0).let { atMill(it.lat, it.lon) }
        assertEquals(MapEngine.EMPTY, Sectors.lit(state, null, SiteLink.LINE, petals = false).json)
        val beam = Sectors.lit(state, null, SiteLink.BEAM, petals = false).json
        assertEquals(1250.0, length(beam), 5.0)
        assertFalse("without the azimuth", "\"t\"" in beam)
        val nowhere = ModemState(waiting = false, sims = state.sims, location = null)
        assertEquals("a petal until the place is known", Sectors.lit(state, null).json, Sectors.lit(nowhere, null, SiteLink.BEAM).json)
    }

    @Test
    fun theLineIsThereOutsideTheBeam() {
        fun line(bearing: Double, number: Long = 1, link: SiteLink = SiteLink.BEAM) = phoneAt(bearing, 1000.0).let { ModemLinks.build(atMill(it.lat, it.lon, number), null, link) }
        assertEquals("within", MapEngine.EMPTY, line(120.0))
        assertEquals("the petal's half is 28 degrees", MapEngine.EMPTY, line(144.0))
        val some = line(149.4)
        assertTrue("coming in with the angle", "\"e\":\"rgba(255,255,255,0.5" in some)
        assertEquals(1, features(some).size)
        assertEquals("whole", line(200.0, link = SiteLink.LINE), line(200.0))
        assertEquals("a circle has no beam", line(120.0, number = 2, link = SiteLink.LINE), line(120.0, number = 2))
    }

    @Test
    fun estimatedDirectionsHavePetalsWhereTheFilesHaveNone() {
        val file = CellFileParser.parse(
            "tech;mcc;mnc;operator;site;lat;lon;node;cell;pci;earfcn;azimuth\n" +
                "LTE;262;02;Acme;Mill;52.5;13.4;1;1;10;1300;120\nLTE;262;02;Acme;Mill;52.5;13.4;1;2;11;1300;\nLTE;262;02;Acme;Mill;52.5;13.4;1;3;12;1300;\nLTE;262;02;Acme;Mill;52.5;13.4;1;4;12;6300;",
        )
        val index = FileCellIndex.build(listOf(CellFiles.Entry("a", "a.csv", 0, 0, enabled = true, network = null, data = file)))
        fun petals(vararg azimuths: Pair<Long, Int>, techs: Int = CellTech.ALL, hidden: Set<String> = emptySet()): Int {
            val details = azimuths.map { (cell, azimuth) -> CellDetails(CellKey(262_002, CellTech.LTE, 256 + cell), azimuth = azimuth, last = java.time.LocalDate.of(2026, 12, 25)) }
            val json = Sectors.estimated(index, details, techs, hidden)
            return if (json == MapEngine.EMPTY) 0 else org.json.JSONObject(json).getJSONArray("features").length()
        }
        assertEquals("the file has that direction", 0, petals(1L to 118, 2L to 130))
        assertEquals("one for each reach of one direction", 2, petals(3L to 240, 4L to 250))
        assertEquals(0, petals(3L to 240, techs = CellTech.NR.bit))
        assertEquals(0, petals(3L to 240, hidden = setOf(index.entries[0].data!!.sites[0].network.key)))
        assertEquals("a cell of no site", 0, petals(300L to 240))
    }

    @Test
    fun directionsSetByHandAreOnTheFilesSitesToo() {
        val file = CellFileParser.parse("tech;mcc;mnc;operator;site;lat;lon;node;cell;pci;earfcn;tac;azimuth\nLTE;262;02;Acme;Mill;52.5;13.4;1;1;10;1300;7;120\nLTE;262;02;Acme;Mill;52.5;13.4;1;2;11;1300;7;")
        val day = java.time.LocalDate.of(2026, 12, 26)
        val plain = CellFiles.Entry("a", "a.csv", 0, 0, enabled = true, network = null, data = file)
        val met = RadioCell(Rat.LTE, CellRole.PRIMARY, "262", "02", tac = 7, cellId = 258, pci = 11, arfcn = 1300)
        fun index(azimuth: Int) = FileCellIndex.build(listOf(plain), listOf(com.efira.app.core.CollectedCell.ofItsOwnSite(met, 24, day)!!.placedAt(52.5, 13.4, 0).aimed(azimuth)))
        val estimate = listOf(CellDetails(CellKey(262_002, CellTech.LTE, 258), azimuth = 250, last = day))
        fun marks(json: String) = if (json == MapEngine.EMPTY) emptyList() else org.json.JSONObject(json).getJSONArray("features").let { all -> (0 until all.length()).map { all.getJSONObject(it).getJSONObject("properties").has("h") } }
        assertEquals("instead of the one worked out", listOf(true), marks(Sectors.estimated(index(300), estimate, CellTech.ALL, emptySet())))
        assertEquals("the file has that direction", emptyList<Boolean>(), marks(Sectors.estimated(index(110), estimate, CellTech.ALL, emptySet())))
        val cell = index(300).resolve(met, null, null).let { ResolvedCell(met, Azimuth.of(it, null, emptyMap()), it) }
        val sim = ResolvedSim(SimRadio(1, 0, "v", NetworkMode.LTE, listOf(met)), null, cell, emptyList(), emptyList())
        val lit = Sectors.lit(ModemState(waiting = false, sims = listOf(sim), location = LatLon(52.49, 13.4)), null).json
        assertTrue("its own way, not the file's sector's", "\"t\":\"300°\",\"an\":\"bottom-right\"" in lit)
    }
}
