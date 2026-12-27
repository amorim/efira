package com.efira.app.modem.shizuku

import android.telephony.AccessNetworkConstants.GeranBand
import android.telephony.TelephonyManager
import com.efira.app.modem.Rat

/**
 * One entry of a system selection request (where a SIM may search): a RAT, its bands, its channels; an empty list
 * leaves that part open. GSM bands use the interface's own numbers ([GsmBands]); others are band numbers.
 */
internal data class Search(val rat: Rat, val bands: List<Int> = emptyList(), val channels: List<Int> = emptyList())

/** The radio's reply to a [Search] request. */
internal enum class Taken {
    YES,

    /** Refused: the radio rejects this list (too long, an unknown band…). */
    NO,

    /** No reply in time: the radio lacks the request, so retrying in another form is useless. */
    SILENT,
}

/**
 * Telephony calls that change the radio, made as Android's shell user. Each blocks on the phone process: call off the
 * main thread. Throws [java.io.IOException] where this Android lacks the call, and passes on telephony's own errors.
 * Null means telephony didn't say.
 */
internal interface PhoneRadio {
    // ── Network types (bit n−1 of a mask is TelephonyManager's NETWORK_TYPE n) ──

    /** Types allowed for one of Android's reasons ([NetworkTypes.USER]…). */
    fun typesFor(subId: Int, reason: Int): Long?

    /** Types in force: all reasons combined, as last sent to the modem. */
    fun typesInForce(subId: Int): Long?

    /** Types the modem of a SIM slot supports at all. */
    fun typesOfModem(slot: Int): Long?

    /** A reason's value while unset: Android's default for the phone. */
    fun typesUnset(): Long?

    /** Sets the USER reason's mask; false when telephony refuses. */
    fun setTypes(subId: Int, mask: Long): Boolean

    /** The SIM's network type for voice, else data (TelephonyManager's numbers; 0 unknown). */
    fun networkType(subId: Int): Int?

    /** The SIM's service state; null when telephony doesn't say. */
    fun service(subId: Int): android.telephony.ServiceState?

    // ── System selection ──

    /** Whether system selection exists here (Android 11+). */
    val searchable: Boolean

    /** The searches the radio holds now. Throws when it doesn't answer within three seconds. */
    fun searches(subId: Int): List<Search>

    /** Restricts the radio to [searches]; an empty list lifts every restriction. */
    fun search(subId: Int, searches: List<Search>): Taken

    // ── Network selection ──

    /** Null while selection is automatic; else the manual PLMN ("26201"), empty when Android doesn't name it. */
    fun chosenNetwork(subId: Int): String?

    /** Selects [plmn] manually (kept across reboots); waits for registration or failure. False: not registered. */
    fun chooseNetwork(subId: Int, plmn: String): Boolean

    fun chooseAutomatically(subId: Int)

    // ── Usage setting (voice- or data-centric) ──

    /** Sets the usage setting (SubscriptionManager's numbers), which Android keeps and passes on; false if not kept. */
    fun setUsage(subId: Int, usage: Int): Boolean

    // ── NR dual connectivity (EN-DC) ──

    /** Whether the radio allows switching NR dual connectivity. */
    val dualConnectivitySwitch: Boolean

    fun dualConnectivity(subId: Int): Boolean?

    /** 0 when accepted; else the radio's refusal (1 not available now, 2 error, 3 not accepted). */
    fun setDualConnectivity(subId: Int, on: Boolean): Int

    // ── Restarts ──

    /** Restarts the modem itself; false where the radio won't or can't. */
    fun rebootModem(slot: Int): Boolean

    /** Whether one SIM's radio is on; null where this Android can't read or switch a single SIM's radio. */
    fun radioOn(subId: Int): Boolean?

    fun setRadio(subId: Int, on: Boolean)

    fun setAirplaneMode(on: Boolean)
}

/** Android's allowed network types: bits, generations, and the reasons a mask is set for. */
internal object NetworkTypes {
    /** Reasons a mask is set for: user, power saver, carrier config, enable-2G. */
    const val USER = 0
    const val POWER = 1
    const val CARRIER = 2
    const val ALLOW_2G = 3

    /**
     * A TelephonyManager network type and its generation. [own] is false for types that only share the generation
     * (CDMA, iDEN, and LTE CA, which telephony reports but no mask requests).
     */
    private class Type(val number: Int, val rat: Rat, val own: Boolean = true, val cdma: Boolean = false)

    private fun cdma(number: Int, rat: Rat) = Type(number, rat, own = false, cdma = true)

    const val IWLAN = TelephonyManager.NETWORK_TYPE_IWLAN
    private const val LTE = TelephonyManager.NETWORK_TYPE_LTE
    private const val LTE_CA = 19
    private const val NR = TelephonyManager.NETWORK_TYPE_NR

    private val TYPES = listOf(
        Type(TelephonyManager.NETWORK_TYPE_GPRS, Rat.GSM),
        Type(TelephonyManager.NETWORK_TYPE_EDGE, Rat.GSM),
        Type(TelephonyManager.NETWORK_TYPE_GSM, Rat.GSM),
        Type(TelephonyManager.NETWORK_TYPE_IDEN, Rat.GSM, own = false),
        cdma(TelephonyManager.NETWORK_TYPE_CDMA, Rat.GSM),
        cdma(TelephonyManager.NETWORK_TYPE_1xRTT, Rat.GSM),
        Type(TelephonyManager.NETWORK_TYPE_UMTS, Rat.WCDMA),
        Type(TelephonyManager.NETWORK_TYPE_HSDPA, Rat.WCDMA),
        Type(TelephonyManager.NETWORK_TYPE_HSUPA, Rat.WCDMA),
        Type(TelephonyManager.NETWORK_TYPE_HSPA, Rat.WCDMA),
        Type(TelephonyManager.NETWORK_TYPE_HSPAP, Rat.WCDMA),
        Type(TelephonyManager.NETWORK_TYPE_TD_SCDMA, Rat.WCDMA),
        cdma(TelephonyManager.NETWORK_TYPE_EVDO_0, Rat.WCDMA),
        cdma(TelephonyManager.NETWORK_TYPE_EVDO_A, Rat.WCDMA),
        cdma(TelephonyManager.NETWORK_TYPE_EVDO_B, Rat.WCDMA),
        cdma(TelephonyManager.NETWORK_TYPE_EHRPD, Rat.WCDMA),
        Type(LTE, Rat.LTE),
        Type(LTE_CA, Rat.LTE, own = false),
        Type(NR, Rat.NR),
    )

    private fun bit(number: Int): Long = 1L shl (number - 1)

    private fun maskOf(chosen: (Type) -> Boolean): Long = TYPES.filter(chosen).fold(0L) { mask, type -> mask or bit(type.number) }

    /** The mask a technology is requested with: its own types. */
    private val asked: Map<Rat, Long> = Rat.entries.associateWith { rat -> maskOf { it.rat == rat && it.own } }

    /** Every type of a generation, as a read-back mask may contain them. */
    private val held: Map<Rat, Long> = Rat.entries.associateWith { rat -> maskOf { it.rat == rat } }

    /** The technology of a network type telephony names; null for others (CDMA, Wi-Fi, none). */
    fun ratOf(number: Int): Rat? = TYPES.firstOrNull { it.number == number && !it.cdma }?.rat

    val CDMA: Long = maskOf { it.cdma }
    val EVERY: Long = maskOf { true }

    /**
     * The mask requesting [rats]. With both 2G and 3G, CDMA types are added: that is Android's own "global" mode, and a
     * mask without them reads as a narrower mode on phones with CDMA.
     */
    fun mask(rats: Set<Rat>): Long {
        val wanted = rats.fold(0L) { mask, rat -> mask or asked.getValue(rat) }
        return if (rats.containsAll(listOf(Rat.GSM, Rat.WCDMA))) wanted or CDMA else wanted
    }

    /**
     * [base] narrowed or widened to [rats], reusing the types [base] has for them: a radio accepts as its own a mask in
     * its native types (Samsung's omits CDMA and TD-SCDMA and includes LTE CA). RATs [base] lacks are added with their
     * own types. With [whole], nothing is removed.
     */
    fun within(base: Long, rats: Set<Rat>, whole: Boolean = false): Long {
        val kept = if (whole) base else rats.fold(0L) { mask, rat -> mask or (base and held.getValue(rat)) }
        return rats.filterNot { has(base, it) }.fold(kept) { mask, rat -> mask or asked.getValue(rat) }
    }

    /** Whether [mask] has a type of the technology itself (CDMA's 2G and 3G count as neither GSM nor UMTS). */
    fun has(mask: Long, rat: Rat): Boolean = mask and asked.getValue(rat) != 0L

    /**
     * The generations a mask touches. Masks are compared by these, never bit by bit: a modem reads a mask back without
     * the types it lacks.
     */
    fun rats(mask: Long): Set<Rat> = held.filterValues { mask and it != 0L }.keys

    /** [mask] minus what the modem lacks ([supported]), unless nothing would be left or the modem doesn't say. */
    fun reachable(mask: Long, supported: Long?): Long {
        val within = mask and (supported ?: return mask)
        return if (rats(within).isEmpty()) mask else within
    }

    /**
     * Whether a SIM on [networkType] is within [mask]. LTE CA counts as LTE, and LTE satisfies a mask with NR, since
     * EN-DC stays on its LTE anchor. Unknown and IWLAN never contradict it.
     */
    fun allows(mask: Long, networkType: Int): Boolean {
        if (networkType <= 0 || networkType == IWLAN) return true
        val type = if (networkType == LTE_CA) LTE else networkType
        return mask and bit(type) != 0L || type == LTE && mask and bit(NR) != 0L
    }

    /** A mask for the log and debug archive: hex value and generations ("0x8f7ff: GSM WCDMA LTE NR"). */
    fun text(mask: Long?): String = if (mask == null) "not said" else "0x${mask.toString(16)}: " + rats(mask).joinToString(" ").ifEmpty { "nothing known" }
}

/** GSM bands in the radio interface's numbering, keyed by MHz. */
internal object GsmBands {
    private val numbered = linkedMapOf(
        850 to listOf(GeranBand.BAND_850),
        // Primary, extended and railway 900.
        900 to listOf(GeranBand.BAND_P900, GeranBand.BAND_E900, GeranBand.BAND_R900),
        1800 to listOf(GeranBand.BAND_DCS1800),
        1900 to listOf(GeranBand.BAND_PCS1900),
    )

    val all: List<Int> get() = numbered.keys.toList()

    const val DCS_1800 = GeranBand.BAND_DCS1800

    fun numbers(names: Collection<Int>): List<Int> = names.flatMap { numbered[it].orEmpty() }

    /** A name counts when any of its numbers is listed. */
    fun names(numbers: Collection<Int>): List<Int> = numbered.mapNotNull { (name, own) -> name.takeIf { own.any(numbers::contains) } }
}
