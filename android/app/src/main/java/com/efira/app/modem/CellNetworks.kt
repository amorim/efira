package com.efira.app.modem

/**
 * The networks of a cell that several share ([RadioCell.networks]). A cell lists them all in its SIB1 (36.331, 38.331:
 * plmn-IdentityList), its primary network first: that of the base station. The SIM uses it in the one it is registered
 * in, which may be any of them.
 */
internal object CellNetworks {
    /** [networks], "262-01" each, as [RadioCell.networks] has them; null for fewer than two different ones. */
    fun join(networks: List<String>): String? = networks.distinct().takeIf { it.size > 1 }?.joinToString(",")

    fun split(networks: String?): List<String> = networks?.split(',').orEmpty()

    /** MCC × 1000 + MNC, as cell files have a network; null for a text that is none. */
    fun number(network: String): Int? = FileCellIndex.networkOf(network.substringBefore('-'), network.substringAfter('-', ""))

    /** ITU-T E.212: MCC 001 is for tests, 999 for private networks; operators' cells list them as well. */
    fun isReserved(network: String): Boolean = network.startsWith("001-") || network.startsWith("999-")

    /** Its operator, by [names]; null for an unknown one. */
    fun nameOf(network: String, names: PlmnNames?): String? = names?.network(network.substringBefore('-'), network.substringAfter('-'))
}

/**
 * The network of the base station where it is another operator's than the SIM's; null where it is not, or is not known.
 * Two codes of one operator, by [names], are no other operator.
 */
internal fun RadioCell.hostNetwork(names: PlmnNames?): String? {
    val listed = CellNetworks.split(networks)
    val first = listed.firstOrNull()?.takeUnless(CellNetworks::isReserved) ?: return null
    val number = FileCellIndex.networkOf(mcc, mnc) ?: return null
    if (CellNetworks.number(first) == number) return null
    val own = listed.firstOrNull { CellNetworks.number(it) == number } ?: return null
    val operator = CellNetworks.nameOf(first, names)
    return first.takeUnless { operator != null && operator == CellNetworks.nameOf(own, names) }
}

/** The cell of a SIM's registration where Android names it by [first], the network it lists first, and not by the SIM's own. */
internal class SharedCell(val rat: Rat, val cellId: Long, val first: String, val mcc: String, val mnc: String)

/** The serving cell under the SIM's own network where it is the one [on] tells of. */
internal fun List<RadioCell>.withOwnNetwork(on: SharedCell?): List<RadioCell> = if (on == null) this else map { cell ->
    if (cell.role != CellRole.PRIMARY || cell.rat != on.rat || cell.cellId != on.cellId) cell
    else cell.copy(mcc = on.mcc, mnc = on.mnc, networks = CellNetworks.join(listOf(on.first, "${on.mcc}-${on.mnc}")))
}

/**
 * The [SharedCell] of a registration: [plmn] is the network the SIM is registered in ("26202"), [mcc] and [mnc] what the
 * cell of [cellId] is named by, [more] the other networks Android lists for it. Null where both are one network, or where
 * the cell lists others and not the SIM's.
 */
internal fun sharedCellOf(rat: Rat, cellId: Long, plmn: String?, mcc: String?, mnc: String?, more: Collection<String>): SharedCell? {
    if (plmn == null || plmn.length !in 5..6 || !plmn.all(Char::isDigit) || mcc == null || mnc == null) return null
    val own = plmn.take(3) to plmn.drop(3)
    if (own.first != mcc || FileCellIndex.networkOf(mcc, mnc) == FileCellIndex.networkOf(own.first, own.second)) return null
    if (more.isNotEmpty() && plmn !in more) return null
    return SharedCell(rat, cellId, "$mcc-$mnc", own.first, own.second)
}
