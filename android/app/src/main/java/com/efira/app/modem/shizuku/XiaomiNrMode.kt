package com.efira.app.modem.shizuku

import android.os.Build
import com.efira.app.R
import com.efira.app.modem.NrMode

/**
 * A Xiaomi's NR mode, without root. Its phone app keeps the choice of the hidden "5G network mode" setting (NSA, or SA +
 * NSA) for the mobile data SIM. Its telephony service takes the choice from the shell user and hands it to the modem at
 * once. Where the service lacks the call, and for the phone's own choice, the setting is written and that SIM's carrier
 * settings are told to have changed: the phone app then hands the mode on, on some phones only after 30 s, Android's wait
 * for a carrier app that does not answer. The setting has no SA alone: NSA goes by Android's EN-DC switch.
 */
internal class XiaomiNrMode(
    private val gate: Gate,
    private val radio: PhoneRadio,
    private val memory: Memory,
    private val direct: ((sa: Boolean, slot: Int) -> Unit)? = null,
    private val pause: (Long) -> Unit = Thread::sleep,
    private val announce: (subId: Int) -> Unit = { subId ->
        val carrier = gate.remote(CARRIER_CONFIG, CARRIER_CONFIG_INTERFACE) ?: throw Refusal(Remark(R.string.shizuku_samsung_no_mode))
        carrier.call("notifyConfigChangedForSubId", subId)
    },
) {
    /** What the phone says of the mode: [mode], or [text] for a state that is none of the three. */
    data class Told(val mode: NrMode, val text: String? = null, val forced: Boolean = mode != NrMode.BOTH)

    /** Xiaomi's telephony is here and the phone is not marked as one without SA (1 or less; some keep the mark from the shell). */
    val available: Boolean by lazy {
        Build.MANUFACTURER.equals("Xiaomi", ignoreCase = true) && runCatching {
            gate.binder(SERVICE) != null && (gate.shell("getprop ro.vendor.radio.5g").trim().toIntOrNull() ?: WITH_SA) >= WITH_SA
        }.getOrDefault(false)
    }

    /** The telephony service's own call for SA on or off on a SIM slot; null when it has none. */
    private val service: ((Boolean, Int) -> Unit)? by lazy {
        val telephony = runCatching { gate.remote(SERVICE, INTERFACE) }.getOrNull()?.takeIf { it.has(SET_SA, 2) } ?: return@lazy null
        { sa: Boolean, slot: Int -> telephony.call(SET_SA, sa, slot) }
    }

    /** The call was made and nothing came of it. */
    @Volatile
    private var silent = false

    /** The modes the phone can be given: SA alone needs a radio with the EN-DC switch ([enDc] is null without it). */
    fun offered(enDc: Boolean?): List<NrMode> = if (enDc == null) listOf(NrMode.BOTH, NrMode.NSA) else NrMode.entries

    /** The SIM's mode; null for the SIM without mobile data, which the setting is not for, or when it can't be read. */
    fun read(sim: Sim, dataSubId: Int, enDc: Boolean?): Told? {
        if (sim.subId != dataSubId) return null
        return runCatching { told(kept(GLOBAL, SETTING)?.toIntOrNull(), enDc) }.getOrNull()
    }

    /** Sets the mode; throws a [Refusal] for the other SIM, or when the radio does not switch NSA. */
    fun set(sim: Sim, dataSubId: Int, mode: NrMode, enDc: Boolean?) {
        if (sim.subId != dataSubId) throw Refusal(Remark(R.string.shizuku_samsung_data_sim))
        if (mode !in offered(enDc)) throw Refusal(Remark(R.string.shizuku_mode_no_sa_alone))
        val setting = kept(GLOBAL, SETTING)
        val shown = kept(SYSTEM, SHOWN)
        switchNsa(sim, enDc, mode != NrMode.SA)
        undoing(setting, shown) {
            // Until the setting was shown once, the phone app clears a choice the carrier does not offer.
            keep(SYSTEM, SHOWN, "1")
            val sa = mode != NrMode.NSA
            if (!takenAtOnce(sim, sa, setting)) {
                keep(GLOBAL, SETTING, "${if (sa) WITH_SA else WITHOUT_SA}")
                announce(sim.subId)
            }
        }
        // Only a choice that was no forcing itself is worth going back to.
        if (memory[BEFORE] == null && !told(setting?.toIntOrNull(), null).forced) memory[BEFORE] = "${setting.orEmpty()}|${shown.orEmpty()}"
    }

    /** Both SA and NSA again, by the settings as they were before the first [set] when they are known. */
    fun clear(sim: Sim, dataSubId: Int, enDc: Boolean?) {
        val before = memory[BEFORE]?.split('|')?.takeIf { it.size == 2 } ?: return set(sim, dataSubId, NrMode.BOTH, enDc)
        if (sim.subId != dataSubId) throw Refusal(Remark(R.string.shizuku_samsung_data_sim))
        val setting = kept(GLOBAL, SETTING)
        val shown = kept(SYSTEM, SHOWN)
        switchNsa(sim, enDc, true)
        undoing(setting, shown) {
            // What the phone's own choice comes to only it knows: it is asked by the settings then.
            if (before[0] != "$WITH_SA" || !takenAtOnce(sim, true, setting)) {
                keep(GLOBAL, SETTING, before[0].ifEmpty { null })
                keep(SYSTEM, SHOWN, before[1].ifEmpty { null })
                announce(sim.subId)
            } else {
                keep(SYSTEM, SHOWN, before[1].ifEmpty { null })
            }
        }
        memory[BEFORE] = null
    }

    /** For the debug archive: the settings behind the mode, and what the phone app and the radio logged of handing it on. */
    fun summary(): String = runCatching {
        "at once: ${(direct ?: service) != null && !silent}, $SETTING=${kept(GLOBAL, SETTING)}, $SHOWN=${kept(SYSTEM, SHOWN)}, dual_sa_enabled=${kept(GLOBAL, "dual_sa_enabled")}, before=${memory[BEFORE]}\n" +
            gate.shell("logcat -d -v time -b main,system,radio | grep -F -e FiveG -e E5GOPT -e N1Mode | grep -E '$LOGGED' | tail -n 60", LOG_MS).trim()
    }.getOrElse { "not read: ${it.message}" }

    /**
     * Has the telephony service hand SA on or off to the modem at once. Some phones have the call and silently do nothing,
     * so only the phone app's own write of the setting ([setting] is the value before) counts; without it the call is not
     * made again.
     */
    private fun takenAtOnce(sim: Sim, sa: Boolean, setting: String?): Boolean {
        val call = (direct ?: service)?.takeUnless { silent } ?: return false
        val written = "${if (sa) WITH_SA else BY_PHONE_WITHOUT_SA}"
        if (runCatching { call(sa, sim.slot) }.isFailure) {
            silent = true
            return false
        }
        // The same value would be no sign.
        if (setting == written) return false
        repeat(TAKEN_LOOKS) {
            if (kept(GLOBAL, SETTING) == written) return true
            pause(TAKEN_LOOK_MS)
        }
        silent = true
        return false
    }

    /** Runs [change]; when it fails the settings are put back, as nothing has reached the modem. */
    private fun undoing(setting: String?, shown: String?, change: () -> Unit) {
        try {
            change()
        } catch (failure: Exception) {
            runCatching {
                keep(GLOBAL, SETTING, setting)
                keep(SYSTEM, SHOWN, shown)
            }
            throw failure
        }
    }

    private fun switchNsa(sim: Sim, enDc: Boolean?, on: Boolean) {
        if (enDc != null && enDc != on) enDcProblem(radio.setDualConnectivity(sim.subId, on))?.let { throw Refusal(it) }
    }

    private fun kept(table: String, key: String): String? = gate.shell("settings get $table $key").trim().takeIf { it.isNotEmpty() && it != "null" }

    private fun keep(table: String, key: String, value: String?) {
        gate.shell(if (value == null) "settings delete $table $key" else "settings put $table $key ${value.asShellWord()}")
    }

    companion object {
        private const val SERVICE = "miui.radio.extphone"
        private const val INTERFACE = "miui.telephony.IMiuiTelephony"
        private const val SET_SA = "setUserFiveGSaEnabled"
        private const val CARRIER_CONFIG = "carrier_config"
        private const val CARRIER_CONFIG_INTERFACE = "com.android.internal.telephony.ICarrierConfigLoader"

        private const val GLOBAL = "global"
        private const val SYSTEM = "system"

        /** The choice, and whether the phone's own settings show it (Xiaomi's spelling). */
        private const val SETTING = "fiveg_network_mode"
        private const val SHOWN = "5g_network_mode_selection_visiable"
        private const val WITHOUT_SA = 1
        private const val BY_PHONE_WITHOUT_SA = 0
        private const val WITH_SA = 2

        /** Log lines about the mode: the phone app's, and MediaTek's command for it. Reading whole buffers takes seconds. */
        private const val LOGGED = "SaStatus|setSaEnabled|switch mode|NetworkMode|E5GOPT|N1Mode"
        private const val LOG_MS = 40_000L

        /** How long the phone app's write is waited for. */
        private const val TAKEN_LOOKS = 10
        private const val TAKEN_LOOK_MS = 150L

        /** [Memory]'s key for both settings as they were before the app's first change. */
        private const val BEFORE = "xiaomiNrModeBefore"

        /** Never chosen (−1 or absent), the phone goes by the carrier, which it does not tell: no mode is claimed then. */
        fun told(setting: Int?, enDc: Boolean?): Told {
            val nsa = enDc != false
            return when (setting) {
                WITH_SA -> Told(if (nsa) NrMode.BOTH else NrMode.SA)
                0, WITHOUT_SA -> if (nsa) Told(NrMode.NSA) else Told(NrMode.NSA, "Off")
                else -> if (nsa) Told(NrMode.BOTH, "Phone decides") else Told(NrMode.BOTH, "NSA off", forced = true)
            }
        }

        /** Why the radio did not switch EN-DC, by its answer; null when it did. */
        fun enDcProblem(code: Int): Remark? = when (code) {
            0 -> null
            1 -> Remark(R.string.shizuku_endc_not_now)
            2 -> Remark(R.string.shizuku_endc_error)
            3 -> Remark(R.string.shizuku_endc_refused)
            else -> Remark(R.string.shizuku_endc_code, code)
        }
    }
}
