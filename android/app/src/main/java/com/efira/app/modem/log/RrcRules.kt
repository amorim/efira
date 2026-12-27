package com.efira.app.modem.log

import java.util.concurrent.ConcurrentHashMap

/**
 * How an RRC field is treated, by its name (without release suffix) and its width or bounds; [RrcMask] explains why.
 * A newer schema brings new names: numbers stay unless named here, bits don't.
 */
internal object RrcRules {
    enum class Side { LTE, NR, UMTS }

    /** Rule by name and bounds; PCI bounds (0–503, 0–1007) mark PCIs or fields holding one, which get stand-ins. */
    fun integer(side: Side, name: String, minimum: Long?, maximum: Long?, value: Long): Rule = when {
        name == "mcc" || name == "mnc" -> Rule.KEEP
        name.startsWith("imsi") || name.startsWith("imei") -> Rule.ZERO
        minimum == 0L && maximum == 503L -> Rule.LTE_CODE
        side == Side.UMTS -> if (name == "primaryScramblingCode" && maximum == 511L) Rule.UMTS_CODE else named3g.getOrPut(name) { if (PLACE_OR_CODE_3G.containsMatchIn(name)) Rule.ZERO else Rule.KEEP }
        minimum == 0L && maximum == 1007L -> if (name.startsWith("eutra") && value < 504) Rule.LTE_CODE else Rule.NR_CODE
        // LTE virtual cell identities run slightly past the PCI range.
        minimum == 0L && (maximum == 504L || maximum == 509L) -> if (value < 504) Rule.LTE_CODE else Rule.ZERO
        minimum == 0L && maximum == 511L && name.startsWith("physCellId") -> Rule.UMTS_CODE
        else -> named.getOrPut(name) {
            when {
                name.startsWith("physCellId", ignoreCase = true) || PLACE_OR_TIME.containsMatchIn(name) -> Rule.ZERO
                SCRAMBLING.containsMatchIn(name) -> Rule.NR_CODE
                else -> Rule.KEEP
            }
        }.let { rule -> if (rule == Rule.NR_CODE && (minimum != 0L || (maximum ?: 0) < 1007 || value >= 1008)) Rule.ZERO else rule }
    }

    fun bits(side: Side, name: String, bits: Int): Rule = if (side == Side.UMTS) bits3g(name) else when {
        name.contains("cellIdentity", ignoreCase = true) || name == "ran-AreaCells" -> Rule.CELL
        name.startsWith("trackingAreaCode") || name.startsWith("trackingAreaList") || name.startsWith("tac-") -> Rule.AREA
        name == "locationAreaCode" -> Rule.LOCATION_AREA
        name == "m-TMSI" || name == "mmec" || name == "mmegi" -> Rule.TMSI
        name == "ng-5G-S-TMSI" || name == "ng-5G-S-TMSI-Part1" -> Rule.AMF_TMSI
        name == "ng-5G-S-TMSI-Part2" -> Rule.AMF_PART_2
        name == "amf-Identifier" -> Rule.AMF
        else -> namedBits.getOrPut(name) { if (RANDOM.containsMatchIn(name)) Rule.TMSI else if (KEPT_BITS.containsMatchIn(name)) Rule.KEEP else Rule.ZERO }
            .let { rule -> if (rule == Rule.TMSI && bits > 64) Rule.ZERO else rule }
    }

    private fun bits3g(name: String): Rule = when (name) {
        "cellIdentity", "cell-id", "cell-Id", "cell-Identity", "servingCell" -> Rule.CELL_3G
        "eutraCellIdentity", "gsmCellIdentity" -> Rule.CELL
        "srnc-Identity" -> Rule.RNC
        "trackingAreaCode" -> Rule.AREA
        "lac" -> Rule.LOCATION_AREA
        "tmsi", "p-TMSI", "tmsi-GSM-MAP", "p-TMSI-GSM-MAP", "s-RNTI" -> Rule.TMSI
        else -> namedBits3g.getOrPut(name) { if (KEPT_BITS_3G.containsMatchIn(name)) Rule.KEEP else Rule.ZERO }
    }

    /** Rule for octets that carry no nested message. */
    fun octets(side: Side, name: String, bits: Int): Rule = if (side == Side.UMTS && name == "cn-CommonGSM-MAP-NAS-SysInfo" && bits == 16) Rule.LOCATION_AREA else Rule.ZERO

    /** Name-only rules, cached per name. */
    private val named = ConcurrentHashMap<String, Rule>()
    private val namedBits = ConcurrentHashMap<String, Rule>()
    private val named3g = ConcurrentHashMap<String, Rule>()
    private val namedBits3g = ConcurrentHashMap<String, Rule>()

    private val SCRAMBLING = Regex("(?i)scrambl|^hoppingId$|^sequenceId$|^sequenceGenerationConfig$|ScrambleID|SequenceID$")
    private val PLACE_OR_TIME = Regex(
        "(?i)rootSequenceIndex|^l(839|139|571|1151)$|^groupAssignmentPUSCH$|mbsfn-AreaId|mbms-SAI|ran-AreaCode|^ranac$|tn-AreaId|intendedServiceAreaId|dcn-ID|^csg|" +
            "timeInfoUTC|localTimeOffset|leapSeconds|^ref(Days|Seconds|MilliSeconds|QuarterMicroSeconds|TenNanoSeconds)|" +
            "latitude|longitude|altitude|position[XYZ]$|velocity|zoneId|eccentric|anomaly|inclination|periapsis|perigee|ascending|ascension|meanMotion|^bStar|semiMajor|epoch|satelliteId|^n?ta-Common|" +
            "elevationAngle|^offset(Lon|Lat)$|^height|radius$|distance(Thresh|From)|^sat(ellite)?Assistance|^t-Service|circularAreaRadius|gps|" +
            "preRegistrationZone|pilotPnPhase|stationCount|^slssid$|^sl-(SSID|PSFCH-HopID|UEIdentityRemote)$",
    )

    /** Network-assigned connection identities; they may contain the RAN node's id. */
    private val RANDOM = Regex("^(fullI-RNTI|shortI-RNTI|resumeIdentity|resumeID|truncatedResumeID|randomValue)$")

    /** Radio configuration, capabilities and timing sent as bits; all other bit strings are zeroed. */
    private val KEPT_BITS = Regex(
        "^(ac-BarringForSpecialAC|additional(BS-Table|DCI)|aperiodicCSI|associatedId|asymmetricBandwidth|aul-(Starting|Subframes)|bfd-Meas|bs\\d|cbsr|channelBWs|" +
            "codebook|commSupported|csi-|clockFrequency|currentSFN|dmrsType|dummy|eab-Barring|earfcn-LSB|eight|eimta-CommandSubframe|eutra-MeasEMW|fdd-Uplink|featureGroupInd|" +
            "five|four|freqMonitor|frequencyDomain|frameStructure|gap|groupPresence|hyperSFN|hsfn|inOneGroup|initialRX|interBandTDD|laa-SCell|lch-Cell|longBitmap|mappingTo|" +
            "measGap|measurementSlots|mediumBitmap|modifiedMPR|monitoringSymbols|msgA-HoppingBits|n\\d+$|n\\dTxAntenna|narrowband|ncsg|neighCellConfig|networkControlOrder|nr-BandList|" +
            "nrb\\d|numRUs|numRepetitions|numOfPort|numberOfMsg4|offloadPreference|one(Frame|Slot|Ports)|other$|p\\d+$|pdsch-TCI|perHARQ|prb-Allocation|preConfGap|puncturedSub|" +
            "ra-Prioritization|rbg-Bitmap|requested(Pos)?SI|resourceBlock|resourceConfigList|ri-Restriction|row\\d|sc-mtch-neigh|scs|sf-Alloc|shortBitmap|simultaneousRxTx|six|slot|" +
            "spare$|srs-Switching|ssbRLM|subbands|subframe|subslot|supported|switchingPattern|symbolBitmap|systemFrameNumber|tdd-FDD|thirtyTwo|three|timeGap|tpc-SubframeSet|" +
            "transmissionComb|transmissionModeList|trigger\\d|trpt|twelve|twenty|two|typeI|uac-Barring|uei-Mode|ul-(GapFR2|Grant|SRS)|uplinkTxSwitching|v2x-Supported|zeroTxPower|" +
            // Per-cell connection RNTIs, not the phone's identity.
            "c-RNTI|newUE-Identity|semiPersistSchedC-RNTI|tpc-RNTI|eimta-RNTI|aul-CRNTI|srs-TPC-RNTI|sst$)",
    )

    /** 3G codes (the phone's and other-RAT neighbours'), 2G colour codes, locations and satellites. */
    private val PLACE_OR_CODE_3G = Regex(
        "(?i)scrambl|PSC|^ncc$|^bcc$|cellParametersID|referenceCellIdentity|dcnIdentity|^sid$|^nid$|csg|gps|gnss|ganss|bds|^glo[A-Z]|sat(ellite)?ID|altitude|latitude|longitude|" +
            "relative(North|East|Altitude)|uncertainty|roundTripTime|sfn-?sfn|accuracy|week|day|utc|sbas|alm|preambleScr|toe|horizontal|vertical|bearing|speed|velocity",
    )
    private val KEPT_BITS_3G = Regex(
        "^(cipheringAlgorithmCap|integrityProtectionAlgorithmCap|gsmSecurityCapability|availableS|assignedSubChannel|subchannels|bitmap|timeslot|harqProcess|ms2-|mac-d-Flow|eutra-?Frequency|" +
            "nas-Synchronisation|gsm-MAP-RAB-Identity|channelisationCodeIndices|carrierQuality|offloadPreference|dtchTransmission|precodingWeight|ncMode)",
    )
}
