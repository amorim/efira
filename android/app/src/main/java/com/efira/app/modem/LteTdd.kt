package com.efira.app.modem

import com.efira.app.modem.asn1.AsnNode

/**
 * An LTE TDD cell's frame, from SIB1's tdd-Config: [config] is the uplink-downlink configuration (36.211 table 4.2-2),
 * [special] the special subframe's one (table 4.2-1).
 */
data class LteTdd(val config: Int, val special: Int?) {
    /** One letter per subframe, "S" for special. */
    val subframes: String get() = SUBFRAMES[config]

    /** The downlink-to-uplink switch-point periodicity: a second special subframe makes it half a frame. */
    val periodMs: Int get() = if (subframes[6] == 'S') 5 else 10

    val configName: String get() = "sa$config"
    val specialName: String? get() = special?.let { "ssp$it" }

    companion object {
        private val SUBFRAMES = listOf("DSUUUDSUUU", "DSUUDDSUUD", "DSUDDDSUDD", "DSUUUDDDDD", "DSUUDDDDDD", "DSUDDDDDDD", "DSUUUDSUUD")

        /** Later releases' fields replace the first one: ssp9 comes over ssp5, ssp10 over ssp0 or ssp5 (36.331 TDD-Config). */
        private val LATER_SPECIAL = listOf("specialSubframePatterns-v1450", "specialSubframePatterns-v1430", "specialSubframePatterns-v1130")

        /** Null for FDD. */
        fun of(sib1: AsnNode): LteTdd? {
            val frame = sib1.children.firstOrNull { it.name == "tdd-Config" } ?: return null
            val config = frame.find("subframeAssignment").number("sa")?.takeIf { it in SUBFRAMES.indices } ?: return null
            return LteTdd(config, LATER_SPECIAL.firstNotNullOfOrNull { sib1.find(it).number("ssp") } ?: frame.find("specialSubframePatterns").number("ssp"))
        }

        /** The number after [prefix]; "ssp10-CRS-LessDwPTS" has more after it. */
        private fun AsnNode?.number(prefix: String): Int? =
            this?.value?.takeIf { it.startsWith(prefix) }?.drop(prefix.length)?.takeWhile(Char::isDigit)?.toIntOrNull()
    }
}

/**
 * How a phone on a TDD cell answers for several downlink subframes in one uplink one (36.213 10.1.3): one answer for
 * all of them, or one each.
 */
enum class TddAckNack(val title: String) {
    BUNDLING("Bundling"), MULTIPLEXING("Multiplexing");

    companion object {
        /** The mode a primary cell's physicalConfigDedicated sets (tdd-AckNackFeedbackMode). */
        fun of(physical: AsnNode?): TddAckNack? = when ((physical?.find("tdd-AckNackFeedbackMode") ?: physical?.find("tdd-AckNackFeedbackMode-r13"))?.value) {
            "bundling" -> BUNDLING
            "multiplexing" -> MULTIPLEXING
            else -> null
        }

        /**
         * The mode in force after [physical], [before] it being the one so far. PUCCH settings without the mode end it,
         * and so does PUCCH format 3 or channel selection, which carriers in aggregation are answered with instead.
         */
        fun after(physical: AsnNode?, before: TddAckNack?): TddAckNack? =
            of(physical) ?: before.takeIf { PUCCH.none { physical?.find(it) != null } }

        private val PUCCH = listOf("pucch-ConfigDedicated", "pucch-Format-r10", "pucch-ConfigDedicated-r13")
    }
}
