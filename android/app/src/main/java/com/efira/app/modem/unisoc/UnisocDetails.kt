package com.efira.app.modem.unisoc

import com.efira.app.modem.CarrierFacts
import com.efira.app.modem.DataLink

/**
 * What Info shows for a UNISOC phone: the modem's own log identity, the phone's identifiers, and the SIM's carrier,
 * APN and carrier-config settings. Null fields are not answered by this phone or not readable without root.
 */
class UnisocDetails(
    val chip: String?,
    val firmware: String?,
    val baseband: String?,
    val imei: String?,
    val imeisv: String?,
    val simCarrier: String?,
    val simOperator: String?,
    val simPlmn: String?,
    val simCountry: String?,
    val networkOperator: String?,
    val networkPlmn: String?,
    val networkCountry: String?,
    val roaming: Boolean?,
    val links: List<DataLink>,
    val carrierConfig: CarrierFacts?,
    val logFile: String?,
    val blocks: Long,
    val records: Long,
)
