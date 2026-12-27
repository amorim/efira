package com.efira.app.modem.asn1

import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.L3Message
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * UE Capability Information from a Pixel 9 (Shannon) for requested LTE 1, 3, 7, 20 and NR 3, 28, 78 (capabilities
 * only, no SIM data). Every multi-band combination decoded here matches the modem's own file
 * (PLATFORM_11376227466629817631 / lte_2160127815, read by UeCapConfig), including layers and uplink.
 */
class CapabilityCombosTest {
    private val decoder = MessageDecoder { File("src/main/assets", it).inputStream() }

    private fun message(name: String, layer: L3Layer = L3Layer.NR_RRC): L3Message {
        val hex = javaClass.getResourceAsStream("/modem/capability/$name.hex")!!.bufferedReader().readText().trim()
        val pdu = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        return L3Message(1, 0, 1, layer, true, "UL-DCCH", "UE Capability Information", null, null, null, pdu, "UL-DCCH-Message")
    }

    @Test
    fun theFullCapabilityGivesEveryList() {
        val message = message("pixel9_nr_ue_capability")
        assertTrue(CapabilityCombos.isCapability(message))
        val overview = CapabilityCombos.of(decoder.decode(message)!!)!!
        assertEquals(listOf("NR Rel-16", "LTE Rel-16", "EN-DC"), overview.containers)
        assertEquals(listOf(1, 3, 7, 20), overview.requestedLte)
        assertEquals(listOf(3, 28, 78), overview.requestedNr)
        assertEquals(18, overview.categoryDl)
        assertEquals(18, overview.categoryUl)

        val lte = overview.lte!!
        assertEquals(113, lte.size)
        // Single bands first, in the phone's order.
        assertEquals("1A", lte[0].notation)
        assertEquals(listOf(4), lte[0].bands[0].dlLayers)
        assertEquals("1A", lte[0].uplink)
        assertEquals(4, lte.maxOf { it.dlCarriers })
        assertEquals(14, lte.maxOf { it.dlStreams })

        val endc = overview.endc!!
        assertEquals(91, endc.size)
        assertEquals("1A-7A-20A-n3A-n28A-n78A", endc[0].notation)
        assertEquals(listOf(listOf(4), listOf(4), listOf(2), listOf(4), listOf(2), listOf(4)), endc[0].bands.map { it.dlLayers })
        assertEquals("20A-n28A", endc[0].uplink)
        // A class C band with a one-carrier feature set applies its MIMO to both carriers.
        assertTrue(endc.any { combo -> combo.bands.any { it.dlClass == 'C' && it.dlLayers == listOf(4, 4) } })
        assertFalse(endc.any { combo -> combo.bands.any { band -> band.dlLayers.isEmpty() || band.dlLayers.any { it == 0 } } })

        val nrca = overview.nrca!!
        assertEquals(28, nrca.size)
        assertEquals("n3A-n28A-n78A", nrca[0].notation)
        assertEquals(listOf(listOf(4), listOf(2), listOf(4)), nrca[0].bands.map { it.dlLayers })
        assertEquals("n3A", nrca[0].uplink)
        assertEquals(listOf(2), nrca[0].bands[0].ulLayers)
        assertEquals("n3A-n28A", nrca[1].uplink)
    }

    @Test
    fun aCombinationOfTheUplinkTxSwitchListSendsOnOneBandAtATime() {
        // NR UE Capability from an SM8850 on vodafone.de: n3-n28-n78 twice in
        // supportedBandCombinationList-UplinkTxSwitch-r16, UL on n3+n78 and on n28+n78, each with Rel-16 switchedUL and
        // Rel-17 2T2T switchedUL; the same pairs the modem's own list marks as switched.
        val nrca = CapabilityCombos.of(decoder.decode(message("xiaomi17u_nr_ue_capability"))!!)!!.nrca!!
        val switched = nrca.filter { it.ulSwitched }.map { it.ordered() }
        assertEquals(setOf("n3A-n78A", "n28A-n78A"), switched.map { it.uplink }.toSet())
        assertTrue(switched.all { it.notation == "n3A-n28A-n78A" })
        assertTrue(switched.all { it.ulCarriers == 1 })
        // Combinations from the plain list are not switched.
        assertTrue(nrca.count { !it.ulSwitched } > switched.size)
    }

    @Test
    fun theBandsWith1024QamGiveTheirCarriers1024Qam() {
        // The SM8850 sets pdsch-1024QAM-FR1-r17 on its TDD bands; supportedModulationOrderDL is qam256 everywhere
        // (its maximum), so DL 1024QAM comes only from the per-band field.
        val overview = CapabilityCombos.of(decoder.decode(message("xiaomi17u_nr_ue_capability"))!!)!!
        assertEquals(listOf(38, 40, 41, 48, 77, 78, 79), overview.qam1024)
        assertEquals(emptyList<Int>(), overview.qam1024TwoLayers)
        val nrca = overview.nrca!!
        val bands = nrca.flatMap { it.bands }
        assertTrue(bands.filter { it.band == 78 }.all { band -> band.dlQam == band.dlLayers.map { 1024 } })
        assertTrue(bands.filter { it.band == 3 || it.band == 28 }.all { it.dlQam.isEmpty() })
        val combo = nrca.first { it.notation == "n3A-n28A-n78A" }
        assertEquals(listOf(1024, 256), com.efira.app.modem.qc.ComboRate.summary(listOf(combo)).dlQam)
        val at256 = combo.copy(bands = combo.bands.map { it.copy(dlQam = emptyList()) })
        assertTrue(com.efira.app.modem.qc.ComboRate.dlMbps(combo) > com.efira.app.modem.qc.ComboRate.dlMbps(at256))
    }

    @Test
    fun aBandWith1024QamOnTwoLayersTakesItOnlyThere() {
        fun leaf(name: String, value: String) = AsnNode(name, value, emptyList())
        fun node(name: String, vararg children: AsnNode) = AsnNode(name, null, children.toList())
        // n41 with 1024-QAM on up to two layers (pdsch-1024QAM-2MIMO-FR1-r17): a class C pair with four and two layers.
        val capability = node(
            "ue-CapabilityRAT-Container",
            leaf("accessStratumRelease", "rel17"),
            node(
                "rf-Parameters",
                node("supportedBandListNR", node("[0]", leaf("bandNR", "41"), leaf("pdsch-1024QAM-2MIMO-FR1-r17", "supported"))),
                node(
                    "supportedBandCombinationList",
                    node("[0]", node("bandList", node("[0]", node("nr", leaf("bandNR", "41"), leaf("ca-BandwidthClassDL-NR", "c")))), leaf("featureSetCombination", "0")),
                ),
            ),
            node(
                "featureSets",
                node("featureSetsDownlink", node("[0]", node("featureSetListPerDownlinkCC", leaf("[0]", "1"), leaf("[1]", "2")))),
                node("featureSetsDownlinkPerCC", node("[0]", leaf("maxNumberMIMO-LayersPDSCH", "fourLayers")), node("[1]", leaf("maxNumberMIMO-LayersPDSCH", "twoLayers"))),
            ),
            node("featureSetCombinations", node("[0]", node("[0]", node("[0]", node("nr", leaf("downlinkSetNR", "1"), leaf("uplinkSetNR", "0")))))),
        )
        val tree = node("UL-DCCH-Message", node("ue-CapabilityRAT-ContainerList", node("[0]", leaf("rat-Type", "nr"), capability)))
        val overview = CapabilityCombos.of(tree)!!
        assertEquals(emptyList<Int>(), overview.qam1024)
        assertEquals(listOf(41), overview.qam1024TwoLayers)
        val band = overview.nrca!!.single().bands.single()
        assertEquals(listOf(4, 2), band.dlLayers)
        // 1024-QAM on two layers carries less than 256-QAM on four.
        assertEquals(listOf(256, 1024), band.dlQam)
    }

    @Test
    fun aPhoneWithoutCaHasItsBandsAlone() {
        fun leaf(name: String, value: String) = AsnNode(name, value, emptyList())
        fun node(name: String, vararg children: AsnNode) = AsnNode(name, null, children.toList())
        // Category 4: B3 with 256-QAM down and 64-QAM up, B8 without either, B32 downlink only, B66 numbered beside.
        fun capability(category: String) = node(
            "ue-CapabilityRAT-Container",
            leaf("ue-Category", category),
            node("rf-Parameters", node("supportedBandListEUTRA", *listOf("3", "8", "32", "64").map { node("[0]", leaf("bandEUTRA", it)) }.toTypedArray())),
            node("supportedBandListEUTRA-v9e0", node("[0]"), node("[1]"), node("[2]"), node("[3]", leaf("bandEUTRA-v9e0", "66"))),
            node("supportedBandListEUTRA-v1250", node("[0]", leaf("dl-256QAM-r12", "supported"), leaf("ul-64QAM-r12", "supported")), node("[1]"), node("[2]"), node("[3]")),
        )
        fun overview(category: String) = CapabilityCombos.of(node("UL-DCCH-Message", node("ue-CapabilityRAT-ContainerList", node("[0]", leaf("rat-Type", "eutra"), capability(category)))))!!
        val overview = overview("4")
        assertFalse(overview.combined)
        assertFalse(overview.empty)
        val bands = overview.bands.map { it.bands.single() }
        assertEquals(listOf(3, 8, 32, 66), bands.map { it.band })
        assertEquals(listOf(listOf(256), listOf(64), listOf(64), listOf(64)), bands.map { it.dlQam })
        assertEquals(listOf(listOf(64), listOf(16), emptyList(), listOf(16)), bands.map { it.ulQam })
        assertEquals(listOf(listOf(20), listOf(10), listOf(20), listOf(20)), bands.map { it.dlMhz })
        assertTrue(bands.all { it.dlLayers == listOf(2) })
        assertNull(bands[2].ulClass)
        // Category 4 at 20 MHz: 150 Mbit/s down with 64-QAM, 50 up with 16-QAM (TS 36.306 tables 4.1-1, 4.1-2).
        assertEquals(150.0, com.efira.app.modem.qc.ComboRate.dlMbps(overview.bands[3]), 10.0)
        assertEquals(50.0, com.efira.app.modem.qc.ComboRate.ulMbps(overview.bands[3]), 2.0)
        // Category 1 has one layer, category 5 four and UL 64-QAM everywhere.
        assertTrue(overview("1").bands.all { it.bands.single().dlLayers == listOf(1) })
        assertEquals(listOf(4), overview("5").bands[1].bands.single().dlLayers)
        assertEquals(listOf(64), overview("5").bands[1].bands.single().ulQam)
    }

    @Test
    fun bandsAloneAsTheListsHaveThem() {
        val overview = CapabilityCombos.of(decoder.decode(message("pixel9_nr_ue_capability"))!!)!!
        assertTrue(overview.combined)
        val bands = overview.bands.map { it.bands.single() }
        assertEquals(bands.size, bands.map { it.name }.distinct().size)
        // The band list may name more than the network asked about; those asked have the layers of their own entries.
        assertEquals(listOf(4), bands.first { !it.nr && it.band == 1 }.dlLayers)
        assertEquals(listOf(2), bands.first { !it.nr && it.band == 20 }.dlLayers)
        assertEquals(listOf(4), bands.first { it.nr && it.band == 78 }.dlLayers)
        assertTrue(bands.none { it.nr && it.dlMhz.isNotEmpty() })
    }

    @Test
    fun anEnDcCapabilityPast16KOctetsIsReadFromItsFragments() {
        // LTE UE Capability Information from an SM8850 on Telekom.de, for eutra-nr and nr: 23 214
        // octets, 21 059 of them the EN-DC container. Over 16K, it comes as a 16 384 fragment plus the remainder with
        // its own length (X.691 §11.9.3.8), and must still decode.
        val message = message("xiaomi17u_lte_endc_capability", L3Layer.LTE_RRC)
        assertEquals(23214, message.pdu.size)
        val tree = decoder.decode(message)!!
        val overview = CapabilityCombos.of(tree)!!
        assertEquals(listOf("NR Rel-18", "EN-DC"), overview.containers)
        val endc = overview.endc!!
        assertEquals(461, endc.size)
        assertEquals("3A-7A-8A-32A-n78A", endc[0].notation)
        assertEquals("3A-n78A", endc[0].uplink)
        assertTrue(endc.all { combo -> combo.bands.any { it.nr } && combo.bands.any { !it.nr } })
    }

    @Test
    fun aReducedLteListGivesEachCarrierItsLayers() {
        // UE-EUTRA-Capability as Qualcomm modems send it: supportedBandCombinationReduced-r13, a class C band with
        // per-carrier MIMO for its two carriers.
        fun leaf(name: String, value: String) = AsnNode(name, value, emptyList())
        fun node(name: String, vararg children: AsnNode) = AsnNode(name, null, children.toList())
        val band3 = node(
            "[0]",
            leaf("bandEUTRA-r13", "3"),
            node("bandParametersUL-r13", leaf("ca-BandwidthClassUL-r10", "a")),
            node(
                "bandParametersDL-r13",
                leaf("ca-BandwidthClassDL-r13", "c"),
                leaf("supportedMIMO-CapabilityDL-r13", "twoLayers"),
                leaf("fourLayerTM3-TM4-r13", "supported"),
                node(
                    "intraBandContiguousCC-InfoList-r13",
                    node("[0]", leaf("fourLayerTM3-TM4-perCC-r12", "supported"), leaf("supportedCSI-Proc-r12", "n1")),
                    node("[1]", leaf("supportedMIMO-CapabilityDL-r12", "twoLayers")),
                ),
            ),
        )
        val band20 = node("[1]", leaf("bandEUTRA-r13", "20"), node("bandParametersDL-r13", leaf("ca-BandwidthClassDL-r13", "a")))
        val capability = node(
            "ueCapabilityRAT-Container",
            leaf("accessStratumRelease", "rel15"),
            leaf("ue-Category", "4"),
            node(
                "nonCriticalExtension",
                node("supportedBandCombinationReduced-r13", node("[0]", node("bandParameterList-r13", band3, band20))),
                leaf("ue-CategoryDL-r12", "12"),
                leaf("ue-CategoryUL-r12", "13"),
                leaf("ue-CategoryDL-v1310", "m1"),
            ),
        )
        val tree = node("UL-DCCH-Message", node("ueCapabilityRAT-ContainerList", node("[0]", leaf("rat-Type", "eutra"), capability)))
        val overview = CapabilityCombos.of(tree)!!
        assertEquals(listOf("LTE Rel-15"), overview.containers)
        assertNull(overview.endc)
        assertNull(overview.nrca)
        assertEquals(12, overview.categoryDl)
        assertEquals(13, overview.categoryUl)
        val combo = overview.lte!!.single()
        assertEquals("3C-20A", combo.notation)
        assertEquals(listOf(4, 2), combo.bands[0].dlLayers)
        assertEquals(listOf(2), combo.bands[1].dlLayers)
        assertEquals("3A", combo.uplink)
        assertEquals(listOf(1), combo.bands[0].ulLayers)
    }

    @Test
    fun anLteBandWith1024QamInItsCombinationTakesItWithThePhonesLimit() {
        // A Reduced list with its -v1530 twin: 1A-3A where only band 3 carries dl-1024QAM-r15, then 3A alone with an
        // empty -v1530 entry; RF-Parameters-v1570 gives scaling 1.25 and 10 + 2 × 2 = 14 weighted layers.
        fun leaf(name: String, value: String) = AsnNode(name, value, emptyList())
        fun node(name: String, vararg children: AsnNode) = AsnNode(name, null, children.toList())
        fun band(index: Int, number: Int) = node("[$index]", leaf("bandEUTRA-r13", "$number"), node("bandParametersDL-r13", leaf("ca-BandwidthClassDL-r13", "a"), leaf("fourLayerTM3-TM4-r13", "supported")))
        val capability = node(
            "ueCapabilityRAT-Container",
            leaf("accessStratumRelease", "rel15"),
            node(
                "nonCriticalExtension",
                node(
                    "supportedBandCombinationReduced-r13",
                    node("[0]", node("bandParameterList-r13", band(0, 1), band(1, 3))),
                    node("[1]", node("bandParameterList-r13", band(0, 3))),
                ),
                node(
                    "rf-Parameters-v1530",
                    node(
                        "supportedBandCombinationReduced-v1530",
                        node("[0]", node("bandParameterList-v1530", node("[0]"), node("[1]", leaf("dl-1024QAM-r15", "supported")))),
                        node("[1]"),
                    ),
                ),
                node("rf-Parameters-v1570", leaf("dl-1024QAM-ScalingFactor-r15", "v1dot25"), leaf("dl-1024QAM-TotalWeightedLayers-r15", "2")),
            ),
        )
        val tree = node("UL-DCCH-Message", node("ueCapabilityRAT-ContainerList", node("[0]", leaf("rat-Type", "eutra"), capability)))
        val overview = CapabilityCombos.of(tree)!!
        assertEquals(listOf(3), overview.qam1024Lte)
        val (pair, alone) = overview.lte!!
        assertEquals(emptyList<Int>(), pair.bands[0].dlQam)
        assertEquals(listOf(1024), pair.bands[1].dlQam)
        assertEquals(com.efira.app.modem.qc.Qam1024Limit(1.25, 14), pair.qam1024Limit)
        assertEquals(emptyList<Int>(), alone.bands[0].dlQam)
        assertNull(alone.qam1024Limit)
    }

    @Test
    fun anEnDcLteBandTakes1024QamFromItsFeatureSetAndTheCombinationsOwnLayers() {
        // EN-DC 3A-n78A: the LTE DL set 1 has dl-1024QAM-r15 in featureSetsDL-v1550; the combination's
        // BandCombination-v1570 says 10 + 2 × 0 = 10 weighted layers, over the LTE container's 14. n78's DL set has
        // scalingFactor-1024QAM-FR1-r17 f0p8.
        fun leaf(name: String, value: String) = AsnNode(name, value, emptyList())
        fun node(name: String, vararg children: AsnNode) = AsnNode(name, null, children.toList())
        val eutra = node(
            "ueCapabilityRAT-Container",
            node("rf-Parameters-v1570", leaf("dl-1024QAM-ScalingFactor-r15", "v1dot2"), leaf("dl-1024QAM-TotalWeightedLayers-r15", "2")),
            node(
                "featureSetsEUTRA-r15",
                node("featureSetsDL-r15", node("[0]", node("featureSetPerCC-ListDL-r15", leaf("[0]", "0")))),
                node("featureSetsDL-PerCC-r15", node("[0]", leaf("fourLayerTM3-TM4-r15", "supported"))),
                node("featureSetsDL-v1550", node("[0]", leaf("dl-1024QAM-r15", "supported"))),
                node("featureSetsUL-r15", node("[0]", node("featureSetPerCC-ListUL-r15", leaf("[0]", "0")))),
                node("featureSetsUL-PerCC-r15", node("[0]", leaf("ul-256QAM-r15", "supported"))),
            ),
        )
        val nr = node(
            "ue-CapabilityRAT-Container",
            leaf("accessStratumRelease", "rel17"),
            node("rf-Parameters", node("supportedBandListNR", node("[0]", leaf("bandNR", "78"), leaf("pdsch-1024QAM-FR1-r17", "supported")))),
            node(
                "featureSets",
                node("featureSetsDownlink", node("[0]", node("featureSetListPerDownlinkCC", leaf("[0]", "1")))),
                node("featureSetsDownlinkPerCC", node("[0]", leaf("maxNumberMIMO-LayersPDSCH", "fourLayers"))),
                node("featureSetsDownlink-v1700", node("[0]", leaf("scalingFactor-1024QAM-FR1-r17", "f0p8"))),
            ),
        )
        val mrdc = node(
            "ue-CapabilityRAT-Container",
            node(
                "rf-ParametersMRDC",
                node(
                    "supportedBandCombinationList",
                    node(
                        "[0]",
                        node(
                            "bandList",
                            node("[0]", node("eutra", leaf("bandEUTRA", "3"), leaf("ca-BandwidthClassDL-EUTRA", "a"), leaf("ca-BandwidthClassUL-EUTRA", "a"))),
                            node("[1]", node("nr", leaf("bandNR", "78"), leaf("ca-BandwidthClassDL-NR", "a"))),
                        ),
                        leaf("featureSetCombination", "0"),
                    ),
                ),
                node("supportedBandCombinationList-v1570", node("[0]", node("ca-ParametersEUTRA-v1570", leaf("dl-1024QAM-TotalWeightedLayers", "0")))),
            ),
            node(
                "featureSetCombinations",
                node(
                    "[0]",
                    node("[0]", node("[0]", node("eutra", leaf("downlinkSetEUTRA", "1"), leaf("uplinkSetEUTRA", "1")))),
                    node("[1]", node("[0]", node("nr", leaf("downlinkSetNR", "1"), leaf("uplinkSetNR", "0")))),
                ),
            ),
        )
        val tree = node(
            "UL-DCCH-Message",
            node(
                "ue-CapabilityRAT-ContainerList",
                node("[0]", leaf("rat-Type", "eutra"), eutra),
                node("[1]", leaf("rat-Type", "nr"), nr),
                node("[2]", leaf("rat-Type", "eutra-nr"), mrdc),
            ),
        )
        val overview = CapabilityCombos.of(tree)!!
        val combo = overview.endc!!.single()
        assertEquals(listOf(1024), combo.bands[0].dlQam)
        assertEquals(listOf(256), combo.bands[0].ulQam)
        assertEquals(listOf(4), combo.bands[0].dlLayers)
        assertEquals(com.efira.app.modem.qc.Qam1024Limit(1.2, 10), combo.qam1024Limit)
        assertEquals(listOf(1024), combo.bands[1].dlQam)
        assertEquals(0.8, combo.bands[1].qam1024Scale!!, 1e-9)
        assertEquals(listOf(3), overview.qam1024Lte)
    }

    @Test
    fun lteCaTakesUplinkModulationFromThePhone() {
        // Two 20 MHz LTE carriers, one UL layer each, 64-QAM on both bands (as a category 13 phone states).
        fun leaf(name: String, value: String) = AsnNode(name, value, emptyList())
        fun node(name: String, vararg children: AsnNode) = AsnNode(name, null, children.toList())
        fun band(index: Int, number: Int) = node(
            "[$index]",
            leaf("bandEUTRA-r10", "$number"),
            node("bandParametersDL-r10", node("parameters", leaf("ca-BandwidthClassDL-r10", "a"), leaf("supportedMIMO-CapabilityDL-r10", "oneLayer"))),
            node("bandParametersUL-r10", node("parameters", leaf("ca-BandwidthClassUL-r10", "a"), leaf("supportedMIMO-CapabilityUL-r10", "oneLayer"))),
        )
        val capability = node(
            "ueCapabilityRAT-Container",
            leaf("ue-Category", "13"),
            leaf("ue-CategoryDL-r12", "13"),
            leaf("ue-CategoryUL-r12", "13"),
            node(
                "rf-Parameters",
                node("supportedBandListEUTRA", node("[0]", leaf("bandEUTRA", "1")), node("[1]", leaf("bandEUTRA", "3"))),
                node("supportedBandCombination-r10", node("[0]", band(0, 1), band(1, 3))),
            ),
            node(
                "supportedBandListEUTRA-v1250",
                node("[0]", leaf("ul-64QAM-r12", "supported")),
                node("[1]", leaf("ul-64QAM-r12", "supported")),
            ),
            node(
                "supportedBandCombination-v1430",
                node(
                    "[0]",
                    node("bandParameterList-v1430", node("[0]", leaf("ul-256QAM-r14", "supported")), node("[1]")),
                ),
            ),
        )
        val tree = node("UL-DCCH-Message", node("ueCapabilityRAT-ContainerList", node("[0]", leaf("rat-Type", "eutra"), capability)))
        val combo = CapabilityCombos.of(tree)!!.lte!!.single()
        assertEquals(listOf(listOf(256), listOf(64)), combo.bands.map { it.ulQam })
        // The same band without the -v1430 256-QAM statement stays at the phone's 64-QAM.
        assertEquals(256, combo.bands[0].ulQam.single())
        assertEquals(64, combo.bands[1].ulQam.single())

        val no256 = node(
            "ueCapabilityRAT-Container",
            leaf("ue-Category", "13"),
            node(
                "rf-Parameters",
                node("supportedBandListEUTRA", node("[0]", leaf("bandEUTRA", "1")), node("[1]", leaf("bandEUTRA", "3"))),
                node("supportedBandCombination-r10", node("[0]", band(0, 1), band(1, 3))),
            ),
            node("supportedBandListEUTRA-v1250", node("[0]", leaf("ul-64QAM-r12", "supported")), node("[1]", leaf("ul-64QAM-r12", "supported"))),
        )
        val lteTree = node("UL-DCCH-Message", node("ueCapabilityRAT-ContainerList", node("[0]", leaf("rat-Type", "eutra"), no256)))
        val lte = CapabilityCombos.of(lteTree)!!.lte!!.single()
        assertEquals(listOf(64, 64), lte.bands.map { it.ulQam.single() })
        // Two 20 MHz carriers at 64-QAM: about 147 Mbit/s, not 196 at 256-QAM.
        assertEquals(147.0, com.efira.app.modem.qc.ComboRate.ulMbps(lte), 1.0)
    }

    @Test
    fun nrCombinationsReadPusch256QamPerBand() {
        fun leaf(name: String, value: String) = AsnNode(name, value, emptyList())
        fun node(name: String, vararg children: AsnNode) = AsnNode(name, null, children.toList())
        val capability = node(
            "ue-CapabilityRAT-Container",
            leaf("accessStratumRelease", "rel17"),
            node(
                "rf-Parameters",
                node(
                    "supportedBandListNR",
                    node("[0]", leaf("bandNR", "3")),
                    node("[1]", leaf("bandNR", "78"), leaf("pusch-256QAM", "supported")),
                ),
                node(
                    "supportedBandCombinationList",
                    node(
                        "[0]",
                        node(
                            "bandList",
                            node("[0]", node("nr", leaf("bandNR", "3"), leaf("ca-BandwidthClassDL-NR", "a"), leaf("ca-BandwidthClassUL-NR", "a"))),
                            node("[1]", node("nr", leaf("bandNR", "78"), leaf("ca-BandwidthClassDL-NR", "a"), leaf("ca-BandwidthClassUL-NR", "a"))),
                        ),
                        leaf("featureSetCombination", "0"),
                    ),
                ),
            ),
            node(
                "featureSets",
                node("featureSetsDownlink", node("[0]", node("featureSetListPerDownlinkCC", leaf("[0]", "1")))),
                node("featureSetsDownlinkPerCC", node("[0]", leaf("maxNumberMIMO-LayersPDSCH", "oneLayer"))),
                node("featureSetsUplink", node("[0]", node("featureSetListPerUplinkCC", leaf("[0]", "1")))),
                node("featureSetsUplinkPerCC", node("[0]")),
            ),
            node(
                "featureSetCombinations",
                node("[0]",
                    node("[0]", node("[0]", node("nr", leaf("downlinkSetNR", "1"), leaf("uplinkSetNR", "1")))),
                    node("[1]", node("[0]", node("nr", leaf("downlinkSetNR", "1"), leaf("uplinkSetNR", "1"))))
                ),
            ),
        )
        val tree = node("UL-DCCH-Message", node("ueCapabilityRAT-ContainerList", node("[0]", leaf("rat-Type", "nr"), capability)))
        val combo = CapabilityCombos.of(tree)!!.nrca!!.single()
        assertEquals(3 to listOf(64), combo.bands.first { it.band == 3 }.let { it.band to it.ulQam })
        assertEquals(78 to listOf(256), combo.bands.first { it.band == 78 }.let { it.band to it.ulQam })
    }

    @Test
    fun onlyThePhonesCapabilityHasAnOverview() {
        val enquiry = L3Message(1, 0, 1, L3Layer.NR_RRC, false, "DL-DCCH", "UE Capability Enquiry", null, null, null, ByteArray(4), "DL-DCCH-Message")
        assertFalse(CapabilityCombos.isCapability(enquiry))
        assertNull(CapabilityCombos.of(AsnNode("UL-DCCH-Message", null, emptyList())))
    }
}
