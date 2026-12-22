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
    fun towerEstimator_ranksByTaRingSectorBearingAndCaFootprint() {
        val phoneLat = -23.5500
        val phoneLon = -46.6330

        // Tower A: ~600m north of phone (bearing from tower to phone = 180°), has sector 180° + B3 (20MHz) + B7 (20MHz) + n78 (100MHz)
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

        // Tower B: same ~600m south of phone (bearing from tower to phone = 0°), but sector points 180° (back-lobe) and only has B3
        val towerB = AnatelSite(
            stationId = 1002L, uf = "SP", city = "São Paulo", address = "Av B", entity = "Vivo",
            lat = -23.5554, lon = -46.6330, active = true,
            techMask = AnatelTech.LTE.bit,
            hasMassiveMimo = false, vendors = emptyList(),
            techs = listOf(
                AnatelTechInfo(
                    tech = "LTE",
                    bands = listOf(AnatelBandInfo("3", listOf(MergedCarrier(1820.0, 10.0, 1815.0, 1825.0)))),
                    sectors = listOf(AnatelSector(180, 65.0, bands = listOf("3"))),
                ),
            ),
        )

        // Tower C: far away (~2500m), fails TA ring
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
                TowerEstimator.ObservedCarrier(AnatelTech.LTE, "7", 2660.0, 20.0, isPrimary = false),
                TowerEstimator.ObservedCarrier(AnatelTech.NR, "78", 3550.0, 100.0, isPrimary = false),
            ),
            history = listOf(TowerEstimator.SpotSample(phoneLat, phoneLon, 600.0, -92.0)),
        )

        val ranked = TowerEstimator.scoreCandidates(obs, listOf(towerC, towerB, towerA))
        // Tower C (2500m) is strictly excluded by the TA annulus gate; only A and B (~600m) qualify
        assertEquals(2, ranked.size)
        assertEquals(1001L, ranked[0].site.stationId)
        assertTrue("Expected high confidence for exact match, got ${ranked[0].confidence}", ranked[0].confidence > 0.85)
        assertEquals(180, ranked[0].matchedSector?.azimuthDeg)
        assertFalse(ranked[0].reasons.isEmpty())

        // If only Tower C (outside TA annulus) is present, estimator must NOT guess
        assertTrue(TowerEstimator.scoreCandidates(obs, listOf(towerC)).isEmpty())

        // If TA is unavailable, estimator must NOT guess
        assertTrue(TowerEstimator.scoreCandidates(obs.copy(taDistanceM = null, history = emptyList()), listOf(towerA)).isEmpty())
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
}
