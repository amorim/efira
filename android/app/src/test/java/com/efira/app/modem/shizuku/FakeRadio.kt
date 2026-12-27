package com.efira.app.modem.shizuku

import java.io.IOException

/** Fake telephony for tests: records what it is told and answers as the test configures. */
internal class FakeRadio : PhoneRadio {
    /** Calls made, in order ("types 0x1000", "search …", "airplane on"…). */
    val calls = ArrayList<String>()

    // ── Network types ──
    val reasons = HashMap<Int, Long>()
    var inForce: Long? = null
    var modems = mapOf<Int, Long>()
    var unset: Long? = null
    var networkType: Int? = 13

    /** How telephony handles a user mask; by default it accepts it and the modem switches to it. */
    var onTypes: (Long) -> Boolean = { mask ->
        reasons[NetworkTypes.USER] = mask
        inForce = mask
        true
    }

    override fun typesFor(subId: Int, reason: Int): Long? = reasons[reason]
    override fun typesInForce(subId: Int): Long? = inForce
    override fun typesOfModem(slot: Int): Long? = modems[slot]
    override fun typesUnset(): Long? = unset
    override fun setTypes(subId: Int, mask: Long): Boolean {
        calls += "types 0x%X".format(mask)
        return onTypes(mask)
    }

    override fun networkType(subId: Int): Int? = networkType
    override fun service(subId: Int): android.telephony.ServiceState? = null

    // ── System selection ──
    override var searchable = true

    /** What the radio holds; null for a radio that can't report it. */
    var held: List<Search>? = emptyList()
    val requests = ArrayList<List<Search>>()

    /** The radio's answer to a request; by default yes, and it keeps it. */
    var onSearch: (List<Search>) -> Taken = { Taken.YES }

    /** Whether an accepted request becomes what the radio reports. */
    var keeps = true

    override fun searches(subId: Int): List<Search> = held ?: throw IOException("the radio did not say")

    override fun search(subId: Int, searches: List<Search>): Taken {
        requests += searches
        calls += "search " + searches.joinToString(" ") { "${it.rat}${it.bands}${if (it.channels.isEmpty()) "" else "@" + it.channels}" }
        val taken = onSearch(searches)
        if (taken == Taken.YES && keeps && held != null) held = searches
        return taken
    }

    // ── Network selection ──
    var chosen: String? = null
    var registers = true

    override fun chosenNetwork(subId: Int): String? = chosen
    override fun chooseNetwork(subId: Int, plmn: String): Boolean {
        calls += "network $plmn"
        if (registers) chosen = plmn
        return registers
    }

    override fun chooseAutomatically(subId: Int) {
        calls += "network auto"
        chosen = null
    }

    // ── Usage setting ──
    /** Values set, by subscription. */
    val usages = HashMap<Int, Int>()

    override fun setUsage(subId: Int, usage: Int): Boolean {
        usages[subId] = usage
        return true
    }

    // ── NR beside LTE ──
    override var dualConnectivitySwitch = true
    var dual: Boolean? = true
    var dualAnswer = 0

    override fun dualConnectivity(subId: Int): Boolean? = dual
    override fun setDualConnectivity(subId: Int, on: Boolean): Int {
        if (dualAnswer == 0) dual = on
        return dualAnswer
    }

    // ── Restarts ──
    var reboots = true
    var radio: Boolean? = true

    /** How many radio-state queries pass before "off" shows. */
    var offAfter = 0
    private var offAsked = 0
    private var goingOff = false

    override fun rebootModem(slot: Int): Boolean {
        calls += "reboot"
        return reboots
    }

    override fun radioOn(subId: Int): Boolean? {
        if (goingOff && ++offAsked > offAfter) {
            radio = false
            goingOff = false
        }
        return radio
    }

    override fun setRadio(subId: Int, on: Boolean) {
        calls += "radio " + if (on) "on" else "off"
        if (radio == null) return
        if (on) radio = true else {
            goingOff = true
            offAsked = 0
        }
    }

    override fun setAirplaneMode(on: Boolean) {
        calls += "airplane " + if (on) "on" else "off"
    }
}

/** Memory that lasts for the test. */
internal class FakeMemory : Memory {
    val kept = HashMap<String, String>()

    override fun get(key: String): String? = kept[key]
    override fun set(key: String, value: String?) {
        if (value == null) kept.remove(key) else kept[key] = value
    }

    override fun keys(): Set<String> = kept.keys.toSet()
}
