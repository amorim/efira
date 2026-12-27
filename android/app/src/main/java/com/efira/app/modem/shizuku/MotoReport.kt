package com.efira.app.modem.shizuku

/** An NR carrier as Motorola's service names it; null for what it leaves out. */
internal data class MotoNrCarrier(val pci: Int?, val ssbArfcn: Int?, val band: Int?, val widthMhz: Int? = null)

/**
 * One report of Motorola's telephony registry ([MotoLteSource.listen]), out of its parcel's public fields. The fields'
 * meanings are the service's own: on a MediaTek it fills them from the modem's reports, on a Snapdragon from DIAG logs
 * read by a client of its own.
 */
internal sealed interface MotoReport {
    /** NR transmit power, dBm. */
    data class NrPower(val dbm: Int) : MotoReport

    /** NR's RRC state ("IDLE", "INACTIVE", "CONNECTED") and active carriers, the PCell or PSCell first. */
    data class NrState(val rrc: String?, val standalone: Boolean, val carriers: List<MotoNrCarrier>) : MotoReport

    /** The serving SSB, where all layers are on one. */
    data class NrBeam(val index: Int) : MotoReport

    /** From a call's RTCP: the round trip, ms, and the codec. */
    data class Rtcp(val roundTripMs: Int?, val codec: String?) : MotoReport

    /** Something that happened, named as in the app's event list. */
    data class Event(val title: String, val detail: String?) : MotoReport

    companion object {
        /** [event] is the listener's call; null for one that says nothing usable. */
        fun of(event: String, value: Any?): MotoReport? = when (event) {
            "onNRTxPwrChanged" -> (value as? Int)?.takeIf { it in POWER }?.let(::NrPower)
            "onNRInfoDetailChanged" -> value?.let(::nrState)
            "onNRSsbChanged" -> value?.list("mNRLayerlist")?.map { it.whole("mSSBIndex") }?.distinct()?.singleOrNull()?.takeIf { it in 0..63 }?.let(::NrBeam)
            "onScgFailChanged" -> value?.let(::linkFailure)
            "onImsRTPPktLossEvent" -> value?.let(::lost)
            "onImsRTCPEvent" -> value?.let { Rtcp(it.whole("mRoundtripTime")?.takeIf { ms -> ms in 1..10_000 }, codec(it.text("mCodecType"))) }?.takeIf { it.roundTripMs != null || it.codec != null }
            "onImsSignalling" -> value?.let(::sip)
            "onLteRrcInitial", "onLteRrcHandover" -> value?.text("mRrcInfo")?.let { rrc(it, "ERRC", "LTE") }
            "onNrRrcInitial", "onNrRrcHandover", "onNrRrcReEstab" -> value?.text("mRrcInfo")?.let { rrc(it, "NRRC", "NR") }
            "onLteRachAttempt" -> value?.text("mRachInfo")?.let { access(it, "LTE") }
            "onNrRachAttempt" -> value?.text("mRrcInfo")?.let { access(it, "NR") }
            else -> null
        }

        /** An NR phone's transmit power, dBm; the service has −41 for none. */
        private val POWER = -40..33

        private fun nrState(value: Any): NrState = NrState(
            rrc = when (value.whole("mRrcControllerState")) {
                1 -> "IDLE"
                2 -> "CONNECTED"
                // The number knows only those two; the text has more.
                else -> "INACTIVE".takeIf { value.text("mRrcControllerStateString")?.startsWith(it, ignoreCase = true) == true }
            },
            standalone = value.whole("mConnectivityMode") == 2,
            carriers = value.list("mBWlist").map {
                // A MediaTek's has no SSB channel: its NR-ARFCN is of another point of the carrier and is not taken for
                // it, and what its width counts in is not known. A Snapdragon's is in MHz.
                val ssb = it.whole("mSSBArfcn")?.takeIf { n -> n > 0 }
                MotoNrCarrier(it.whole("mPci")?.takeIf { pci -> pci in 0..1007 }, ssb, it.whole("mBand")?.takeIf { n -> n > 0 }, it.whole("mDlCarrierBw")?.takeIf { mhz -> ssb != null && mhz in 5..400 })
            },
        )

        /** SCG and MCG failures and lost links; the defaults (−158, −45, −25, −41) are the service's for "not given". */
        private fun linkFailure(value: Any): Event? {
            val cause = value.text("mScgFailureType") ?: return null
            return Event(
                "NR_Radio_Link_Failure",
                listOfNotNull(
                    cause, value.whole("mNrBand")?.takeIf { it > 0 }?.let { "n$it" }, value.whole("mPci")?.takeIf { it in 0..1007 }?.let { "PCI: $it" },
                    value.whole("mRsrp")?.takeIf { it in -156..-20 }?.let { "RSRP: $it dBm" }, value.whole("mRsrq")?.takeIf { it in -43..20 && it != 0 }?.let { "RSRQ: $it dB" },
                    value.whole("mSnr")?.takeIf { it in -23..60 && it != 0 }?.let { "SINR: $it dB" }, value.whole("mTxPwr")?.takeIf { it in POWER && it != 0 }?.let { "Tx: $it dBm" },
                ).joinToString(", "),
            )
        }

        private fun lost(value: Any): Event? {
            val lost = value.whole("mTotalLost") ?: return null
            // Comes at a call's end too, with its packets counted.
            if (lost == 0) return value.whole("mPktCount")?.takeIf { it > 0 }?.let { Event("RTP_Report", "$it packets, none lost") }
            val kind = value.text("mLossType")?.removePrefix("RTP ")?.lowercase()
            return Event("RTP_Packets_Lost", listOfNotNull(value.whole("mPktCount")?.takeIf { it > 0 }?.let { "$lost of $it" } ?: "$lost", kind).joinToString(", "))
        }

        /** The first line without its address, which holds a phone number, and nothing of the parties' headers. */
        private fun sip(value: Any): Event? {
            val line = value.text("mSipLine1") ?: return null
            val status = line.substringAfter("SIP/2.0 ", "").ifEmpty { null }
            val method = value.text("mCSeq")?.substringAfter(' ', "")?.ifEmpty { null }
            val said = if (status != null) status + (method?.let { " ($it)" }.orEmpty()) else line.substringBefore(' ')
            val way = when (value.text("mOrigin")) {
                "SENT" -> "SIP_Sent"
                "RECEIVED" -> "SIP_Received"
                else -> "SIP"
            }
            return Event(way, said)
        }

        /** The messages come as their names without spaces, some with the cause after them. */
        private val MESSAGES = listOf(
            "CONNECTIONREESTABLISHMENTCOMPLETE" to "Reestablishment_OK", "REESTABLISHMENTCOMPLETE" to "Reestablishment_OK",
            "REESTABLISHMENTREQUEST" to "Reestablishment_Attempt", "REESTABLISHMENTREJECT" to "Reestablishment_Failure",
            "CONNECTIONRECONFIGURATIONCOMPLETE" to "Reconfiguration_Complete", "RECONFIGURATIONCOMPLETE" to "Reconfiguration_Complete",
            "CONNECTIONRECONFIGURATION" to "Reconfiguration", "RECONFIGURATION" to "Reconfiguration",
            "CONNECTIONSETUPCOMPLETE" to "Connection_Complete", "SETUPCOMPLETE" to "Connection_Complete",
            "CONNECTIONREQUEST" to "Connection_Attempt", "SETUPREQUEST" to "Connection_Attempt",
        )

        private fun rrc(text: String, prefix: String, rat: String): Event {
            val (name, title) = MESSAGES.firstOrNull { text.startsWith(it.first) } ?: return Event("${rat}_RRC", text)
            return Event("${prefix}_$title", text.removePrefix(name).trim(' ', '_', ',', ':', '(', ')').ifEmpty { null })
        }

        private fun access(text: String, rat: String): Event = Event(
            when {
                "SUCCE" in text -> if (rat == "LTE") "LTE_RACH_Attempt_OK" else "NR_RACH_Success"
                "FAIL" in text || "ABORT" in text || "PROBLEM" in text -> if (rat == "LTE") "LTE_RACH_Attempt_Failure" else "NR_RACH_Failure"
                else -> "${rat}_RACH_Attempt"
            },
            text.takeUnless { it.equals("Unknown", ignoreCase = true) },
        )

        private fun codec(text: String?): String? = when {
            text == null -> null
            "EVS" in text -> "EVS"
            "AMR_WB" in text || "AMR-WB" in text -> "AMR-WB"
            "AMR" in text -> "AMR"
            else -> null
        }

        /** When the modem had it (ms), out of the report's own field; null when it has none. Reports come over a second late. */
        fun at(value: Any?): Long? = (value?.field("mTimestamp") as? Long)?.takeIf { it > 0 }

        private fun Any.field(name: String): Any? = runCatching { javaClass.getField(name).get(this) }.getOrNull()
        private fun Any.whole(name: String): Int? = (field(name) as? Number)?.toInt()
        private fun Any.text(name: String): String? = (field(name) as? String)?.trim()?.takeIf { it.isNotEmpty() && it != "NA" }
        private fun Any.list(name: String): List<Any> = (field(name) as? List<*>).orEmpty().filterNotNull()
    }
}
