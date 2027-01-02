package com.efira.app.anatel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AnatelUnitTest {
    private val standardHeaderLine =
        """"state","NomeEntidade","NumFistel","NumServico","NumAto","NumEstacao","EnderecoEstacao","EndComplemento","SiglaUf","CodMunicipio","DesignacaoEmissao","Tecnologia","tipoTecnologia","meioAcesso","FreqTxMHz","FreqRxMHz","Azimute","CodTipoClasseEstacao","ClassInfraFisica","CompartilhamentoInfraFisica","CodTipoAntena","CodEquipamentoAntena","GanhoAntena","FrenteCostaAntena","AnguloMeiaPotenciaAntena","AnguloElevacao","Polarizacao","AlturaAntena","CodEquipamentoTransmissor","PotenciaTransmissorWatts","Latitude","Longitude","CodDebitoTFI","DataLicenciamento","DataPrimeiroLicenciamento","NumRede","_id","DataValidade","NumFistelAssociado","NomeEntidadeAssociado","Municipio.NomeMunicipio""""

    @Test
    fun parseEmissionBwMhz_handlesFractionalAndUnitDesignators() {
        assertEquals(20.0, SpectrumAggregator.parseEmissionBwMhz("20M0G7W")!!, 0.001)
        assertEquals(2.5, SpectrumAggregator.parseEmissionBwMhz("2M50G7W")!!, 0.001)
        assertEquals(1.4, SpectrumAggregator.parseEmissionBwMhz("1M40G7W")!!, 0.001)
        assertEquals(1.25, SpectrumAggregator.parseEmissionBwMhz("1M25F9W")!!, 0.001)
        assertEquals(100.0, SpectrumAggregator.parseEmissionBwMhz("100MG7W")!!, 0.001)
        assertEquals(0.2, SpectrumAggregator.parseEmissionBwMhz("200KG7W")!!, 0.001)
        assertEquals(5.0, SpectrumAggregator.parseEmissionBwMhz("5M00G7W")!!, 0.001)
        assertNull(SpectrumAggregator.parseEmissionBwMhz(""))
    }

    @Test
    fun mergeChunks_combinesContiguousChunksAndDeduplicatesSectors() {
        // 4 contiguous 2.5 MHz chunks [1805..1815] (repeated across 3 sectors!) + 1 separate 10 MHz chunk [1820..1830]
        val chunks = mutableListOf<SpectrumAggregator.RawChunk>()
        repeat(3) { // 3 sectors with identical frequencies
            chunks.add(SpectrumAggregator.RawChunk(1806.25, 1711.25, 2.5))
            chunks.add(SpectrumAggregator.RawChunk(1808.75, 1713.75, 2.5))
            chunks.add(SpectrumAggregator.RawChunk(1811.25, 1716.25, 2.5))
            chunks.add(SpectrumAggregator.RawChunk(1813.75, 1718.75, 2.5))
            chunks.add(SpectrumAggregator.RawChunk(1825.0, 1730.0, 10.0))
        }

        val merged = SpectrumAggregator.mergeChunks(chunks)
        assertEquals(2, merged.size)
        assertEquals(10.0, merged[0].bwMhz, 0.01)
        assertEquals(1810.0, merged[0].centerTxMhz, 0.01)
        assertEquals(10.0, merged[1].bwMhz, 0.01)
        assertEquals(1825.0, merged[1].centerTxMhz, 0.01)
        assertEquals("2×10 MHz", SpectrumAggregator.formatCarriersSummary(merged))
    }

    @Test
    fun csvParser_parsesStandardAndMalformedAnatelRows() {
        val header = AnatelCsvParser.parseHeader(standardHeaderLine)
        assertNotNull(header)

        val lteLine =
            """"LIC-LIC-01","TELEFONICA BRASIL S.A.","50409146447","010","59072012","8486","AVENIDA BELGRADO","RBR-SIM","SP","3500709","20M0G7W","LTE","","","2680","2560","20","FB","","NA","760","024731703257","16.7","25","60","2.0","X","60","058221803257","40","-22.471917","-48.965517","G","2023-09-26","2000-09-27","","4d5c019f58abd","2027-10-18","","","Agudos""""
        val lte = AnatelCsvParser.parseLine(lteLine, header!!, "SP")
        assertNotNull(lte)
        assertEquals(8486L, lte!!.stationId)
        assertEquals("Vivo", lte.entity)
        assertEquals(AnatelTech.LTE, lte.tech)
        assertEquals("7", lte.band)
        assertEquals(20.0, lte.bwMhz!!, 0.01)
        assertEquals(20, lte.azimuthDeg)
        assertEquals("Agudos", lte.city)

        // Malformed NR row with unescaped comma splitting EndComplemento into 42 fields
        val nrMalformed =
            """"LIC-LIC-01","TIM S A","50409428698","010","105812021","325129169","Travessa Sao Carlos","Rua Por Trás Da Loja Maceió Móveis-Av. Menino Marcelo"," 2 Quadra B","AL","2704302","100MG7W","NR","SA-NSA","","3550","3550","50","FB","Greenfield","não","760","116672103257","25","25","65","0","X","40","116672103257","200","-9.603056","-35.723083","G","2025-11-24","1999-10-29","","4d5c019f716e3","2041-12-08","","","Maceió""""
        val nr = AnatelCsvParser.parseLine(nrMalformed, header, "AL")
        assertNotNull(nr)
        assertEquals(325129169L, nr!!.stationId)
        assertEquals("TIM", nr.entity)
        assertEquals(AnatelTech.NR, nr.tech)
        assertEquals("SA-NSA", nr.nrMode)
        assertEquals("78", nr.band)
        assertEquals(100.0, nr.bwMhz!!, 0.01)
        assertEquals(50, nr.azimuthDeg)
        assertEquals("Maceió", nr.city)
    }

    @Test
    fun csvParser_preservesRoraimaNorthernLatitudeAndFixesSouthernSign() {
        val boaVistaLat = AnatelCsvParser.parseCoordinate("2.8235", isLat = true, uf = "RR")
        assertEquals(2.8235, boaVistaLat!!, 0.0001)

        val spMissingMinus = AnatelCsvParser.parseCoordinate("23.5505", isLat = true, uf = "SP")
        assertEquals(-23.5505, spMissingMinus!!, 0.0001)

        val dms = AnatelCsvParser.parseCoordinate("22S281890", isLat = true, uf = "SP")
        assertNotNull(dms)
        assertTrue(dms!! < -22.4 && dms > -22.5)
    }

    @Test
    fun equipmentCatalog_parsesDjangoDumpdataAndFlatJson() {
        val djangoJson = """
            [{"model": "cells.equipment", "pk": 1, "fields": {"anatel_id": "58221803257", "names": "[\"AAU5613\", \"AAU5614\"]", "vendor": "Huawei Technologies Co. Ltd", "mimo": "64T64R", "massive_mimo": true}}]
        """.trimIndent()
        val parsed = EquipmentCatalog.parseJson(djangoJson.byteInputStream())
        val eq = parsed["058221803257"]
        assertNotNull(eq)
        assertEquals("Huawei", EquipmentCatalog.normalizeVendorName(eq!!.vendor))
        assertTrue(eq.massiveMimo)
        assertEquals("64T64R", eq.mimo)
        assertEquals(listOf("AAU5613", "AAU5614"), eq.names)
    }

    @Test
    fun towerEstimator_uniqueExactTaMatchesDirectlyAndFallsBackWhenAmbiguous() {
        val phoneLat = -23.5500
        val phoneLon = -46.6330

        // Tower A (Vivo): ~600m north of phone (within ±1 TA step of 600 m)
        val towerA = AnatelSite(
            stationId = 1001L, uf = "SP", city = "São Paulo", address = "Av A", entity = "Vivo",
            lat = -23.5446, lon = -46.6330, active = true,
            techMask = AnatelTech.LTE.bit or AnatelTech.NR.bit,
            hasMassiveMimo = true, vendors = listOf("Huawei"),
            techs = listOf(
                AnatelTechInfo(
                    tech = "LTE",
                    bands = listOf(
                        AnatelBandInfo("3", listOf(MergedCarrier(1820.0, 20.0, 1810.0, 1830.0))),
                        AnatelBandInfo("7", listOf(MergedCarrier(2660.0, 20.0, 2650.0, 2670.0))),
                    ),
                    sectors = listOf(
                        AnatelSector(0, 65.0, bands = listOf("3", "7")),
                        AnatelSector(180, 65.0, bands = listOf("3", "7")),
                    ),
                ),
                AnatelTechInfo(
                    tech = "NR",
                    bands = listOf(AnatelBandInfo("78", listOf(MergedCarrier(3550.0, 100.0, 3500.0, 3600.0)))),
                    sectors = listOf(AnatelSector(180, 65.0, bands = listOf("78"))),
                ),
            ),
        )

        // Other carrier (Claro) also at ~600m: must be ignored for Vivo observation
        val otherCarrier = towerA.copy(stationId = 1099L, entity = "Claro", lat = -23.5554)

        // Second Vivo tower also ~600m south (creates ±1 TA ambiguity with 1 spot)
        val towerB = towerA.copy(stationId = 1002L, address = "Av B", lat = -23.5554)

        // Far Vivo tower (~2500m): outside ±1 TA
        val towerC = towerA.copy(stationId = 1003L, lat = -23.5275)

        val obs = TowerEstimator.Observation(
            simSlot = 0,
            phoneLat = phoneLat,
            phoneLon = phoneLon,
            gpsAccuracyM = 10.0,
            entity = "Vivo",
            rat = AnatelTech.LTE,
            taDistanceM = 600.0,
            taStepM = 78.12,
            rsrp = -92.0,
            pathlossDb = null,
            carriers = listOf(
                TowerEstimator.ObservedCarrier(AnatelTech.LTE, "3", 1820.0, 20.0, isPrimary = true),
            ),
            history = listOf(TowerEstimator.SpotSample(phoneLat, phoneLon, 600.0, -92.0)),
        )

        // Rule 1: Only 1 Vivo tower within ±1 TA -> picked directly with 100% confidence (Claro & far Vivo ignored)
        val unique = TowerEstimator.scoreCandidates(obs, listOf(towerC, otherCarrier, towerA))
        assertEquals(1, unique.size)
        assertEquals(1001L, unique[0].site.stationId)
        assertEquals(1.0, unique[0].confidence, 0.001)
        assertEquals(180, unique[0].matchedSector?.azimuthDeg)
        assertFalse(unique[0].reasons.isEmpty())

        // With 2 Vivo towers both inside ±1 TA and only 1 spot (SitePlacer cannot converge yet), do NOT guess
        assertTrue(TowerEstimator.scoreCandidates(obs, listOf(towerA, towerB)).isEmpty())

        // If only Tower C (outside ±1 TA) is present with 1 spot, do NOT guess
        assertTrue(TowerEstimator.scoreCandidates(obs, listOf(towerC)).isEmpty())

        // If TA is unavailable and no converged history, do NOT guess
        assertTrue(TowerEstimator.scoreCandidates(obs.copy(taDistanceM = null, history = emptyList()), listOf(towerA)).isEmpty())

        // Satellite connections (e.g. Vivo Starlink 724-35 or NTN band 256) must disable site estimation
        val satCell = com.efira.app.modem.RadioCell(
            rat = com.efira.app.modem.Rat.LTE,
            role = com.efira.app.modem.CellRole.PRIMARY,
            mcc = "724",
            mnc = "35",
            cellId = 11542L shl 8,
            band = 7,
            timingAdvance = 10,
            rsrp = -110.0,
        )
        assertTrue(com.efira.app.modem.Satellite.serves(satCell, null))
        val satSim = com.efira.app.modem.ResolvedSim(
            sim = com.efira.app.modem.SimRadio(
                subscriptionId = 1,
                slot = 0,
                carrier = "Vivo",
                mode = com.efira.app.modem.NetworkMode.LTE,
                cells = listOf(satCell),
            ),
            operator = null,
            primary = com.efira.app.modem.ResolvedCell(cell = satCell, azimuth = null, file = null),
            secondary = emptyList(),
            neighbours = emptyList(),
        )
        val satState = com.efira.app.modem.ModemState(
            waiting = false,
            takenAt = 1000L,
            source = com.efira.app.modem.SourceKind.ANDROID,
            sims = listOf(satSim),
            location = com.efira.app.modem.LatLon(phoneLat, phoneLon, 10f),
        )
        assertNull(TowerEstimator().extractObservation(satState, satSim, null, EstimationMode.ALWAYS))
    }

    @Test
    fun bandLabels_formatNrSharedLegacyAndCdmaCorrectly() {
        assertEquals("n78", com.efira.app.anatel.ui.formatFilterBandLabel("78", setOf("NR")))
        assertEquals("n258", com.efira.app.anatel.ui.formatFilterBandLabel("258", setOf("NR")))
        assertEquals("B1/n1", com.efira.app.anatel.ui.formatFilterBandLabel("1", setOf("LTE", "NR", "WCDMA")))
        assertEquals("B7", com.efira.app.anatel.ui.formatFilterBandLabel("7P", setOf("LTE")))
        assertEquals("BC0", com.efira.app.anatel.ui.formatFilterBandLabel("BC0", setOf("CDMA")))
        assertEquals("7", AnatelCsvParser.frequencyToBand(AnatelTech.LTE, 2625.0))
    }

    @Test
    fun binaryCodec_xzRoundTripPreservesAllSiteFields() {
        val site1 = AnatelSite(
            stationId = 8486L,
            uf = "SP",
            city = "São Paulo",
            address = "Av. Paulista, 1000",
            entity = "Vivo",
            lat = -23.561414,
            lon = -46.655881,
            active = true,
            techMask = AnatelTech.LTE.bit or AnatelTech.NR.bit,
            hasMassiveMimo = false,
            vendors = emptyList(),
            techs = listOf(
                AnatelTechInfo(
                    tech = "NR",
                    bands = listOf(
                        AnatelBandInfo(
                            band = "78",
                            carriers = listOf(MergedCarrier(3550.0, 100.0, 3500.0, 3600.0, 3550.0, "SA-NSA")),
                            powerW = 200.0,
                            rruCode = "116672103257",
                            antennaCode = "116672103257",
                            licensingDate = "2025-11-24",
                            nrMode = "SA-NSA",
                        ),
                    ),
                    sectors = listOf(
                        AnatelSector(
                            azimuthDeg = 120,
                            beamwidthDeg = 65.0,
                            heightM = 42.5,
                            tiltDeg = -4.5,
                            gainDbi = 24.5,
                            powerW = 200.0,
                            rruCode = "116672103257",
                            antennaCode = "116672103257",
                            bands = listOf("78"),
                        ),
                    ),
                ),
                AnatelTechInfo(
                    tech = "LTE",
                    bands = listOf(
                        AnatelBandInfo(
                            band = "7",
                            carriers = listOf(MergedCarrier(2660.0, 20.0, 2650.0, 2670.0, 2540.0)),
                            powerW = 40.0,
                            rruCode = "058221803257",
                            licensingDate = "2023-09-26",
                        ),
                    ),
                    sectors = listOf(AnatelSector(azimuthDeg = 0, bands = listOf("7"))),
                ),
            ),
        )
        val site2 = site1.copy(stationId = 325129169L, uf = "AL", city = "Maceió", entity = "TIM", lat = -9.603056, lon = -35.723083)

        val eq = EquipmentInfo(
            anatelId = "116672103257",
            names = listOf("AAU5613", "AAU5614"),
            vendor = "Huawei",
            mimo = "64T64R",
            massiveMimo = true,
        )
        val baos = java.io.ByteArrayOutputStream()
        AnatelBinaryCodec.encodeXz(listOf(site2, site1), generatedAtSec = 1766500000L, out = baos, equipments = listOf(eq))
        val decoded = AnatelBinaryCodec.decodeXz(baos.toByteArray().inputStream())

        assertEquals(2, decoded.header.version)
        assertEquals(1766500000L, decoded.header.generatedAtSec)
        assertEquals(2, decoded.header.siteCount)
        assertEquals(1, decoded.equipments.size)
        assertEquals(eq, decoded.equipments[0])
        assertEquals(listOf(8486L, 325129169L), decoded.sites.map { it.stationId })

        val out1 = decoded.sites[0]
        assertEquals("SP", out1.uf)
        assertEquals("São Paulo", out1.city)
        assertEquals("Av. Paulista, 1000", out1.address)
        assertEquals("Vivo", out1.entity)
        assertEquals(-23.561414, out1.lat, 1e-6)
        assertEquals(-46.655881, out1.lon, 1e-6)
        assertEquals(-4.5, out1.techs[0].sectors[0].tiltDeg!!, 0.01)
        assertEquals("SA-NSA", out1.techs[0].bands[0].nrMode)
        assertEquals(100.0, out1.techs[0].bands[0].carriers[0].bwMhz, 0.001)
    }

    @Test
    fun towerEstimator_persistedTaCirclesTrilaterateUnknownTower() {
        // True unmapped tower at (-23.5500, -46.6330)
        val trueLat = -23.5500
        val trueLon = -46.6330
        val spots = listOf(
            // 4 spatially well-separated TA measurements around the true tower (north, east, south, west)
            TowerEstimator.SpotSample(-23.5446, -46.6330, 600.0, -88.0),
            TowerEstimator.SpotSample(-23.5500, -46.6252, 800.0, -92.0),
            TowerEstimator.SpotSample(-23.5563, -46.6330, 700.0, -90.0),
            TowerEstimator.SpotSample(-23.5500, -46.6389, 600.0, -89.0),
        )

        val obs = TowerEstimator.Observation(
            simSlot = 0,
            phoneLat = spots[0].lat,
            phoneLon = spots[0].lon,
            gpsAccuracyM = 10.0,
            entity = "Claro",
            rat = AnatelTech.LTE,
            taDistanceM = 600.0,
            taStepM = 78.12,
            rsrp = -88.0,
            pathlossDb = null,
            carriers = emptyList(),
            history = spots,
            mcc = "724",
            mnc = "05",
            cellId = 123456L,
        )

        val guess = TowerEstimator.estimateUnknownTower(obs)
        assertNotNull("Expected high-confidence unknown tower guess from 4 separated TA circles", guess)
        val errM = com.efira.app.modem.Geo.distance(trueLat, trueLon, guess!!.lat, guess.lon)
        assertTrue("Expected trilateration error < 120 m, got ${errM.toInt()} m", errM < 120.0)
        assertTrue("Expected tight radius <= 350 m, got ${guess.radiusM}", guess.radiusM <= 350.0)
        assertEquals(4, guess.sampleCount)

        // Closely clustered measurements (< 150m apart) must NOT produce a high-confidence unknown guess
        val closeSpots = listOf(
            TowerEstimator.SpotSample(-23.5446, -46.6330, 600.0, -88.0),
            TowerEstimator.SpotSample(-23.5447, -46.6330, 600.0, -88.0),
            TowerEstimator.SpotSample(-23.5448, -46.6330, 600.0, -88.0),
        )
        assertNull(TowerEstimator.estimateUnknownTower(obs.copy(history = closeSpots)))

        // LTE nodeId groups sectors of same eNB
        assertEquals(12345L, TowerEstimator.nodeIdFor(AnatelTech.LTE, (12345L shl 8) or 1L))
        assertEquals(12345L, TowerEstimator.nodeIdFor(AnatelTech.LTE, (12345L shl 8) or 2L))
        assertTrue(TowerEstimator.isFarFromAll(-23.5500, -46.6330, listOf(spots[0]), 150.0))
        assertFalse(TowerEstimator.isFarFromAll(-23.5447, -46.6330, listOf(spots[0]), 150.0))
    }

    @Test
    fun towerEstimator_hybridEfiraSitePlacerResolvesAmbiguityAndRejectsWrongAnatelSite() {
        // True tower is at (-23.5500, -46.6330); mirror/wrong tower is at (-23.5392, -46.6330) (~1.2 km north)
        val trueSite = AnatelSite(
            stationId = 2001L, uf = "SP", city = "São Paulo", address = "True Site", entity = "TIM",
            lat = -23.5500, lon = -46.6330, active = true,
            techMask = AnatelTech.LTE.bit, hasMassiveMimo = false, vendors = emptyList(),
            techs = listOf(
                AnatelTechInfo(
                    tech = "LTE",
                    bands = listOf(AnatelBandInfo("3", listOf(MergedCarrier(1820.0, 20.0, 1810.0, 1830.0)))),
                    sectors = emptyList(),
                ),
            ),
        )
        // Mirror site is also ~600m from the first phone spot (-23.5446, -46.6330), identical bands
        val mirrorSite = trueSite.copy(stationId = 2002L, address = "Mirror Site", lat = -23.5392)

        val spots = listOf(
            TowerEstimator.SpotSample(-23.5446, -46.6330, 600.0, -90.0, cellId = 5001L),
            TowerEstimator.SpotSample(-23.5500, -46.6252, 800.0, -94.0, cellId = 5001L),
            TowerEstimator.SpotSample(-23.5563, -46.6330, 700.0, -92.0, cellId = 5001L),
            TowerEstimator.SpotSample(-23.5500, -46.6389, 600.0, -89.0, cellId = 5001L),
        )
        val obs = TowerEstimator.Observation(
            simSlot = 0,
            phoneLat = spots[0].lat,
            phoneLon = spots[0].lon,
            gpsAccuracyM = 10.0,
            entity = "TIM",
            rat = AnatelTech.LTE,
            taDistanceM = 600.0,
            taStepM = 78.12,
            rsrp = -90.0,
            pathlossDb = null,
            carriers = listOf(TowerEstimator.ObservedCarrier(AnatelTech.LTE, "3", 1820.0, 20.0, isPrimary = true)),
            history = spots,
            mcc = "724",
            mnc = "02",
            cellId = 5001L,
        )

        // With both sites present, hybrid SitePlacer rejects the mirror site and selects trueSite with high confidence
        val ranked = TowerEstimator.scoreCandidates(obs, listOf(mirrorSite, trueSite))
        assertEquals(1, ranked.size)
        assertEquals(2001L, ranked[0].site.stationId)

        // If trueSite is missing from Anatel DB, mirrorSite (outside converged SitePlacer disk) is rejected -> empty -> "?" marker
        assertTrue(TowerEstimator.scoreCandidates(obs, listOf(mirrorSite)).isEmpty())
    }

    @Test
    fun binaryCodec_seiTrailerRoundTripAndBackwardsCompatibility() {
        val licensed = AnatelSite(
            stationId = 8486L,
            uf = "SP",
            city = "São Paulo",
            address = "Av. Paulista, 1000",
            entity = "Vivo",
            lat = -23.561414,
            lon = -46.655881,
            active = true,
            techMask = AnatelTech.LTE.bit,
            hasMassiveMimo = false,
            vendors = emptyList(),
            techs = listOf(
                AnatelTechInfo(
                    tech = "LTE",
                    bands = listOf(AnatelBandInfo("7", listOf(MergedCarrier(2660.0, 20.0, 2650.0, 2670.0)))),
                    sectors = listOf(AnatelSector(azimuthDeg = 0, bands = listOf("7"))),
                ),
            ),
        )
        val seiSite = licensed.copy(
            stationId = AnatelSite.SEI_SYNTHETIC_ID_BASE + 42L,
            uf = "CE",
            city = "Crateús",
            entity = "TIM",
            lat = -5.186758,
            lon = -40.828901,
            isSei = true,
            indicativeName = "PRIOR_0225",
            seiProtocol = "53500.170203/2026-35",
        )

        val seiUpgradeSite = licensed.copy(
            stationId = 9001L,
            isSei = true,
            isSeiUpgrade = true,
            seiUpgradedBands = setOf("NR:78", "LTE:3"),
            indicativeName = "SP_UP_01",
            seiProtocol = "53500.170999/2026-44",
        )

        val baos = java.io.ByteArrayOutputStream()
        AnatelBinaryCodec.encodeXz(listOf(seiSite, seiUpgradeSite, licensed), generatedAtSec = 1798340000L, out = baos)
        val encoded = baos.toByteArray()

        // New decoder reads licensed, SEI upgrade, and new SEI sites with full SEI metadata, keeping format version 2
        val decoded = AnatelBinaryCodec.decodeXz(encoded.inputStream())
        assertEquals(2, decoded.header.version)
        assertEquals(3, decoded.sites.size)

        val outLic = decoded.sites[0]
        assertFalse(outLic.isSei)
        assertFalse(outLic.isSeiUpgrade)
        assertNull(outLic.indicativeName)
        assertEquals("#8486", outLic.displayId)

        val outUpgrade = decoded.sites[1]
        assertTrue(outUpgrade.isSei)
        assertTrue(outUpgrade.isSeiUpgrade)
        assertEquals(setOf("NR:78", "LTE:3"), outUpgrade.seiUpgradedBands)
        assertEquals("SP_UP_01", outUpgrade.indicativeName)
        assertEquals("53500.170999/2026-44", outUpgrade.seiProtocol)
        assertEquals("#9001", outUpgrade.displayId)

        val outSei = decoded.sites[2]
        assertTrue(outSei.isSei)
        assertFalse(outSei.isSeiUpgrade)
        assertTrue(outSei.seiUpgradedBands.isEmpty())
        assertEquals("PRIOR_0225", outSei.indicativeName)
        assertEquals("53500.170203/2026-35", outSei.seiProtocol)
        assertEquals("PRIOR_0225", outSei.displayId)

        // Filter JSON backwards compatibility (legacy JSON without showSei/seiOnly defaults to showSei=true, seiOnly=false)
        val legacyFilter = AnatelFilter.fromJsonString("""{"entities":["Vivo"],"massiveMimoOnly":false}""")
        assertTrue(legacyFilter.showSei)
        assertFalse(legacyFilter.seiOnly)
        assertEquals(1, legacyFilter.activeCount)

        val seiOnlyFilter = AnatelFilter.fromJsonString(AnatelFilter(seiOnly = true).toJsonString())
        assertTrue(seiOnlyFilter.showSei)
        assertTrue(seiOnlyFilter.seiOnly)
        assertEquals(1, seiOnlyFilter.activeCount)
    }

    @Test
    fun sitePayload_streamingJsonSerializerMatchesParserExactly() {
        val payload = AnatelSitePayload(
            techs = listOf(
                AnatelTechInfo(
                    tech = "NR",
                    bands = listOf(
                        AnatelBandInfo(
                            band = "78",
                            carriers = listOf(
                                MergedCarrier(3550.0, 100.0, 3500.0, 3600.0, rxMhz = 3550.0, nrMode = "SA-NSA"),
                                MergedCarrier(3450.0, 40.0, 3430.0, 3470.0, rxMhz = null, nrMode = null),
                            ),
                            powerW = 200.5,
                            rruCode = "116672103257",
                            antennaCode = "024731703257",
                            licensingDate = "2025-11-24",
                            nrMode = "SA-NSA",
                        ),
                    ),
                    sectors = listOf(
                        AnatelSector(
                            azimuthDeg = 120,
                            beamwidthDeg = 65.0,
                            heightM = 42.5,
                            tiltDeg = -4.5,
                            gainDbi = 24.5,
                            powerW = 200.0,
                            rruCode = "116672103257",
                            antennaCode = "024731703257",
                            bands = listOf("78", "3"),
                        ),
                        AnatelSector(azimuthDeg = 240),
                    ),
                ),
                AnatelTechInfo(
                    tech = "LTE",
                    bands = listOf(
                        AnatelBandInfo(
                            band = "3",
                            carriers = listOf(MergedCarrier(1820.0, 20.0, 1810.0, 1830.0)),
                            rruCode = "quote\"and\\slash\nctrl",
                        ),
                    ),
                    sectors = emptyList(),
                ),
            ),
        )
        val sb = StringBuilder(256)
        val json = AnatelSitePayload.toJsonString(sb, payload.techs)
        val parsed = AnatelSitePayload.fromJsonString(json)
        assertEquals(payload, parsed)
    }

    @Test
    fun binaryCodec_bufferedReaderHandlesMultiBufferStreamBoundary() {
        // Generate > 150 KB raw stream (> 2x 64 KB Reader buffer) to test refill across every field type + SEIX1 trailer
        val sites = (1..2_000).map { i ->
            AnatelSite(
                stationId = 10_000L + i * 7L,
                uf = if (i % 2 == 0) "SP" else "RJ",
                city = "City $i",
                address = "Avenida Brasil Numero $i Bloco ${(i % 5) + 1} Complemento Teste",
                entity = if (i % 3 == 0) "Vivo" else "Claro",
                lat = -23.5 + i * 0.0001,
                lon = -46.6 + i * 0.0001,
                active = true,
                techMask = AnatelTech.LTE.bit,
                hasMassiveMimo = false,
                vendors = emptyList(),
                techs = listOf(
                    AnatelTechInfo(
                        tech = "LTE",
                        bands = listOf(
                            AnatelBandInfo(
                                band = "7",
                                carriers = listOf(MergedCarrier(2660.0, 20.0, 2650.0, 2670.0, rxMhz = 2540.0)),
                                powerW = 40.0,
                                rruCode = "058221803257",
                                licensingDate = "2024-01-01",
                            ),
                        ),
                        sectors = listOf(AnatelSector(azimuthDeg = (i * 30) % 360, tiltDeg = -2.5, bands = listOf("7"))),
                    ),
                ),
                isSei = (i % 50 == 0),
                isSeiUpgrade = (i % 100 == 0),
                seiUpgradedBands = if (i % 100 == 0) setOf("NR:78") else emptySet(),
                indicativeName = if (i % 50 == 0) "SITE_$i" else null,
                seiProtocol = if (i % 50 == 0) "53500.$i/2026-01" else null,
            )
        }
        val baos = java.io.ByteArrayOutputStream()
        AnatelBinaryCodec.encodeXz(sites, generatedAtSec = 1798340000L, out = baos, preset = 1)
        val decoded = AnatelBinaryCodec.decodeXz(baos.toByteArray().inputStream())
        assertEquals(2_000, decoded.sites.size)
        assertEquals(10_007L, decoded.sites.first().stationId)
        assertEquals(10_000L + 2_000L * 7L, decoded.sites.last().stationId)
        val seiUp = decoded.sites.last()
        assertTrue(seiUp.isSei)
        assertTrue(seiUp.isSeiUpgrade)
        assertEquals(setOf("NR:78"), seiUp.seiUpgradedBands)
        assertEquals("SITE_2000", seiUp.indicativeName)
    }

    @Test
    fun csvParser_strictWordBoundaryEntitiesAndNrBandCoercion() {
        assertEquals("Tecsoil Engenharia Ltda", AnatelCsvParser.normalizeEntity("TECSOIL ENGENHARIA LTDA"))
        assertEquals("Prefeitura De Montes Claros", AnatelCsvParser.normalizeEntity("PREFEITURA DE MONTES CLAROS"))
        assertEquals("Unifique", AnatelCsvParser.normalizeEntity("AMAZONIA SERVICOS DIGITAIS E TELECOMUNICACOES S.A."))
        assertEquals("Claro", AnatelCsvParser.normalizeEntity("NEXTEL TELECOMUNICACOES LTDA"))
        assertEquals("Iez! Telecom", AnatelCsvParser.normalizeEntity("CLOUD2U INDUSTRIA E COMERCIO"))
        assertEquals("Ligga", AnatelCsvParser.normalizeEntity("COPEL TELECOMUNICACOES S.A."))
        assertEquals("Algar", AnatelCsvParser.normalizeEntity("CTBC CELULAR S.A."))
        assertEquals("Oi", AnatelCsvParser.normalizeEntity("OI MOVEL S.A."))
        assertEquals("Highline", AnatelCsvParser.normalizeEntity("HIGHLINE DO BRASIL II"))
        assertEquals("American Tower", AnatelCsvParser.normalizeEntity("AMERICAN TOWER DO BRASIL"))

        assertEquals("2", AnatelCsvParser.frequencyToBand(AnatelTech.LTE, 1950.0))
        assertEquals("32", AnatelCsvParser.frequencyToBand(AnatelTech.LTE, 1450.0))
        assertEquals("?", AnatelCsvParser.frequencyToBand(AnatelTech.LTE, 10000.0))

        // Band 78 mislabeled as LTE must be coerced to NR
        val header = AnatelCsvParser.parseHeader(standardHeaderLine)!!
        val mislabeledN78 =
            """"LIC-LIC-01","AMAZONIA TELECOM","50409146447","010","59072012","9999","AV A","","SC","4209102","100MG7W","LTE","","","3550","3550","20","FB","","NA","760","024731703257","24","25","65","2.0","X","30","116672103257","200","-26.30","-48.84","G","2025-01-01","2025-01-01","","abc","2030-01-01","","","Joinville""""
        val parsed = AnatelCsvParser.parseLine(mislabeledN78, header, "SC")
        assertNotNull(parsed)
        assertEquals("Unifique", parsed!!.entity)
        assertEquals(AnatelTech.NR, parsed.tech)
        assertEquals("78", parsed.band)
    }
}
