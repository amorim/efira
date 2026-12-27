package com.efira.app.modem

import android.annotation.SuppressLint
import android.os.Build
import android.telephony.AccessNetworkConstants
import android.telephony.CellIdentityGsm
import android.telephony.CellIdentityLte
import android.telephony.CellIdentityNr
import android.telephony.CellIdentityWcdma
import android.telephony.NetworkRegistrationInfo
import android.telephony.ServiceState
import android.telephony.TelephonyManager
import com.efira.app.modem.shizuku.NetworkTypes

/**
 * The channel a SIM is registered on, from its service state: known at once, while Android renews its cell lists every
 * 2 s at most and gives none to an app that isn't in front.
 */
internal object RegisteredCell {
    /** Its technology and channel; null without service, or where Android doesn't say. [phone] is the SIM's own. */
    @SuppressLint("MissingPermission")
    fun of(phone: TelephonyManager): Pair<Rat, Int>? = runCatching { phone.serviceState?.let { of(it, phone.dataNetworkType) } }.getOrNull()

    /** The same from a [service] state and the SIM's network [type] (TelephonyManager's number). */
    fun of(service: ServiceState, type: Int): Pair<Rat, Int>? {
        if (service.state != ServiceState.STATE_IN_SERVICE) return null
        // The channel follows the modem's carriers, seconds before the cell of the registration does (Snapdragon X52); some
        // radios leave it out (−1), most of all in idle (Exynos 5400).
        return service.channelNumber.takeIf { it in 1 until Int.MAX_VALUE }?.let { channel -> NetworkTypes.ratOf(type)?.let { it to channel } }
            ?: byRegistration(service)
    }

    /** Whether [service] says the SIM is registered on the cellular network; over Wi-Fi alone does not count. */
    @Suppress("DEPRECATION") // isRegistered: its successor needs Android 14
    fun onAir(service: ServiceState): Boolean {
        val cellular = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) emptyList()
        else service.networkRegistrationInfoList.filter { it.transportType == AccessNetworkConstants.TRANSPORT_TYPE_WWAN }
        return if (cellular.isEmpty()) service.state == ServiceState.STATE_IN_SERVICE else cellular.any { it.isRegistered }
    }

    private fun byRegistration(service: ServiceState): Pair<Rat, Int>? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val cells = service.networkRegistrationInfoList
            .filter { it.isRegistered && it.transportType == AccessNetworkConstants.TRANSPORT_TYPE_WWAN }
            .sortedByDescending { it.domain and NetworkRegistrationInfo.DOMAIN_PS != 0 }
            .mapNotNull { it.cellIdentity }
        return cells.firstNotNullOfOrNull { cell ->
            val (rat, channel) = when (cell) {
                is CellIdentityLte -> Rat.LTE to cell.earfcn
                is CellIdentityNr -> Rat.NR to cell.nrarfcn
                is CellIdentityWcdma -> Rat.WCDMA to cell.uarfcn
                is CellIdentityGsm -> Rat.GSM to cell.arfcn
                else -> return@firstNotNullOfOrNull null
            }
            (rat to channel).takeIf { channel in 0 until Int.MAX_VALUE }
        }
    }
}
