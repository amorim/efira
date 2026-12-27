package com.efira.app.modem

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.SystemClock
import android.telecom.TelecomManager
import android.telephony.AccessNetworkConstants
import android.telephony.NetworkRegistrationInfo
import android.telephony.ServiceState
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import com.efira.app.modem.qc.RootAccess
import com.efira.app.modem.qc.RootShell
import com.efira.app.modem.sec.ShannonNv
import com.efira.app.modem.shizuku.Hidden
import com.efira.app.modem.shizuku.ShizukuAccess
import com.efira.app.modem.shizuku.ShizukuShell
import com.efira.app.modem.shizuku.asShellWord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.IOException
import kotlin.time.Duration.Companion.milliseconds

/**
 * Switches the phone's SIMs the way Android's settings do: which SIM carries mobile data (and data on or off), and
 * turning a SIM off or on by disabling its applications (the card stays in; the modem leaves the network). Reads use
 * the public API; changes go through the system's binder (`service call`, with each transaction number taken from the
 * framework's own stub, so renumbering in a new release is followed), as root or else as the shell user via Shizuku.
 *
 * A disabled SIM is no longer an active subscription (Android drops its slot), so each slot's last subscription is
 * remembered: a slot with a card but no active subscription holds that subscription, disabled, and is re-enabled by it.
 */
class SimControl(private val context: Context) {
    /** A phone SIM: [data] if it carries mobile data, [dataOn] if data is on; [enabled] false if turned off. */
    data class PhoneSim(val slot: Int, val subId: Int, val name: String, val embedded: Boolean, val data: Boolean, val dataOn: Boolean, val enabled: Boolean)

    /**
     * An eSIM profile on the eUICC: subscription, card, port, and slot while active (else -1); [apps] false if its
     * applications are disabled.
     */
    data class Esim(val subId: Int, val cardId: Int, val port: Int, val slot: Int, val apps: Boolean, val name: String)

    /**
     * IMS call types with the getter and setter of their telephony switch; declaration order (VoNR first) is the
     * display order.
     */
    enum class CallKind(val label: String, internal val asked: String, internal val set: String) {
        VONR("VoNR", "isVoNrEnabled", "setVoNrEnabled"),
        VOLTE("VoLTE", "isAdvancedCallingSettingEnabled", "setAdvancedCallingSettingEnabled"),
        WIFI("Wi-Fi calling", "isVoWiFiSettingEnabled", "setVoWiFiSettingEnabled"),
    }

    /** How a SIM's return to the network went ([awaitRegistered]). */
    sealed interface Registration {
        /** Registered since [at] (SystemClock.elapsedRealtime). */
        data class Back(val at: Long) : Registration

        /** Not registered within the wait. */
        data object Away : Registration

        /** Neither Android nor the shell says. */
        data object Unknown : Registration
    }

    /** How changes are made: as root, as the shell user via Shizuku, or not at all. */
    enum class Route { ROOT, SHIZUKU, NONE }

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** The phone's SIMs by slot, including disabled ones; empty without the phone permission. */
    fun read(): List<PhoneSim> {
        val subscriptions = context.getSystemService(SubscriptionManager::class.java) ?: return emptyList()
        val telephony = context.getSystemService(TelephonyManager::class.java) ?: return emptyList()
        val listed = try {
            subscriptions.activeSubscriptionInfoList.orEmpty()
        } catch (_: SecurityException) {
            return emptyList()
        }.filter { it.simSlotIndex >= 0 }.map { info ->
            Active(info.simSlotIndex, info.subscriptionId, info.displayName?.toString().orEmpty().ifEmpty { info.carrierName?.toString().orEmpty() }, info.isEmbedded)
        }
        // Some systems (MIUI) return an empty SIM list regardless of permissions (readings hit this too); query slot
        // by slot then.
        val active = listed.ifEmpty { bySlot(telephony, subscriptions) }
        val dataSub = SubscriptionManager.getDefaultDataSubscriptionId()
        val on = active.map { sim ->
            remember(sim.slot, sim.subId, sim.name, sim.embedded)
            val dataOn = runCatching { telephony.createForSubscriptionId(sim.subId).isDataEnabled }.getOrDefault(false)
            PhoneSim(sim.slot, sim.subId, sim.name, sim.embedded, sim.subId == dataSub, dataOn, enabled = true)
        }
        val off = remembered().filter { (slot, _) ->
            on.none { it.slot == slot } && runCatching { telephony.getSimState(slot) }.getOrNull() == TelephonyManager.SIM_STATE_NOT_READY
        }.map { (slot, sim) -> sim.copy(slot = slot) }
        return (on + off).sortedBy { it.slot }
    }

    private class Active(val slot: Int, val subId: Int, val name: String, val embedded: Boolean)

    /** Each slot's subscription where a card is ready (the slot doesn't say whether it is an eSIM). */
    @Suppress("DEPRECATION")
    private fun bySlot(telephony: TelephonyManager, subscriptions: SubscriptionManager): List<Active> {
        val count = if (Build.VERSION.SDK_INT >= 30) telephony.activeModemCount else telephony.phoneCount
        return (0 until count).mapNotNull { slot ->
            val id = SimSlots.subscription(subscriptions, slot)?.takeIf { it >= 0 } ?: return@mapNotNull null
            val own = telephony.createForSubscriptionId(id)
            if (runCatching { own.simState }.getOrNull() != TelephonyManager.SIM_STATE_READY) return@mapNotNull null
            Active(slot, id, own.simOperatorName.orEmpty().ifEmpty { own.networkOperatorName.orEmpty() }, embedded = false)
        }
    }

    /**
     * Whether a physical SIM can be turned off via [setEnabled] (radio HAL of Android 11+); null if unknown. eSIM
     * profiles can be on any phone that has one.
     */
    suspend fun canTurnOffPhysical(): Boolean? =
        if (miui) true else runCatching { call("isub", ISUB, "canDisablePhysicalSubscription", "").firstOrNull()?.let { it != 0 } }.getOrNull()

    /** True if MIUI's own telephony exists (Xiaomi); the data SIM and physical SIM switching then go through it. */
    private val miui: Boolean by lazy { transaction(MIUI, "setDefaultDataSlotId") != null && transaction(MIUI, "setIccCardActivate") != null }

    /** The current route: root if granted, else Shizuku if running and permitted. */
    fun route(): Route = when {
        RootShell.access.value == RootAccess.GRANTED -> Route.ROOT
        ShizukuAccess.allowed() -> Route.SHIZUKU
        else -> Route.NONE
    }

    /** Makes [sim] the data SIM and turns data on (Android's settings do both when a data SIM is picked). */
    suspend fun useForData(sim: PhoneSim) {
        // MIUI immediately reverts a data SIM set the standard way; its own telephony sets it by slot.
        if (miui) {
            val done = call(MIUI_SERVICE, MIUI, "setDefaultDataSlotId", "i32 ${sim.slot} s16 $CALLER")
            if (done.firstOrNull() == 0) throw IOException("MIUI did not take SIM ${sim.slot + 1} for data")
        } else {
            call("isub", ISUB, "setDefaultDataSubId", "i32 ${sim.subId}")
        }
        setData(sim, true)
    }

    /** Turns [sim]'s mobile data on or off for Android's user reason (not the carrier's or a policy's). */
    suspend fun setData(sim: PhoneSim, on: Boolean) {
        val flag = if (on) 1 else 0
        // Android 12+: by reason (0 = user); earlier: the user switch only.
        if (transaction(TELEPHONY, "setDataEnabledForReason") != null) {
            call("phone", TELEPHONY, "setDataEnabledForReason", "i32 ${sim.subId} i32 0 i32 $flag s16 $CALLER")
        } else {
            call("phone", TELEPHONY, "setUserDataEnabled", "i32 ${sim.subId} i32 $flag")
        }
    }

    /**
     * [sim]'s VoLTE, Wi-Fi calling and VoNR switches as in the phone's settings; only the kinds this Android answers
     * for (older versions lack some, phones without IMS refuse).
     */
    suspend fun calling(sim: PhoneSim): Map<CallKind, Boolean> = buildMap {
        for (kind in CallKind.entries) {
            runCatching { call("phone", TELEPHONY, kind.asked, "i32 ${sim.subId}").firstOrNull() }.getOrNull()?.let { put(kind, it != 0) }
        }
    }

    /** Sets one of [sim]'s call switches as Android's own setting would. */
    suspend fun setCalling(sim: PhoneSim, kind: CallKind, on: Boolean) {
        val answer = call("phone", TELEPHONY, kind.set, "i32 ${sim.subId} i32 ${if (on) 1 else 0}")
        // VoNR goes to the radio, which returns a result: 0 = success.
        if (kind == CallKind.VONR) answer.firstOrNull()?.takeIf { it != 0 }?.let { throw IOException("the radio did not take it (result $it)") }
    }

    /**
     * Turns [sim] on or off. A physical SIM only where the radio supports it (radio HAL of Android 11+), or via MIUI's
     * own switch (Xiaomi), which leaves the slot like Android does: card in, not ready. Turning on an eSIM waits for it
     * ([turnOnEsim]).
     */
    suspend fun setEnabled(sim: PhoneSim, on: Boolean) {
        if (miui && !sim.embedded) {
            call(MIUI_SERVICE, MIUI, "setIccCardActivate", "i32 ${sim.slot} i32 ${if (on) 1 else 0}")
            return
        }
        if (!on && !sim.embedded && canTurnOffPhysical() == false) throw IOException("the radio cannot turn off a physical SIM")
        if (on && sim.embedded) return turnOnEsim(sim)
        call("isub", ISUB, "setUiccApplicationsEnabled", "i32 ${if (on) 1 else 0} i32 ${sim.subId}")
    }

    /**
     * An eSIM can be off in two ways that look the same in its slot (not ready): applications disabled (as
     * [setEnabled] does), or the profile itself disabled (as Android's settings do), in which case enabling the
     * applications is accepted but changes nothing (seen on an SM8550). So enable the applications first if they
     * are off, then the profile; fail if the SIM doesn't come up.
     */
    private suspend fun turnOnEsim(sim: PhoneSim) {
        val profile = runCatching { esims() }.getOrNull()?.firstOrNull { it.subId == sim.subId }
        if (profile?.apps != true) {
            call("isub", ISUB, "setUiccApplicationsEnabled", "i32 1 i32 ${sim.subId}")
            if (comesUp(sim.subId, APPS_WAIT_MS)) return
        }
        // Let Android choose the port: no active profile in the slot to take it from.
        if (profile != null) switched(helper("switch ${profile.cardId} ${profile.subId} -1", SWITCH_MS))
        if (!comesUp(sim.subId, DATA_WAIT_MS)) throw IOException("the SIM did not come up")
    }

    /** Waits until [subId] is active; false if not within [timeoutMs]. */
    private suspend fun comesUp(subId: Int, timeoutMs: Long): Boolean {
        val until = SystemClock.elapsedRealtime() + timeoutMs
        while (true) {
            if (read().any { it.subId == subId && it.enabled }) return true
            if (SystemClock.elapsedRealtime() >= until) return false
            delay(500)
        }
    }

    /**
     * Takes [sim] off the network briefly (its radio only; an X52's other SIM loses service too, for some 6 s) so it
     * searches and registers again, as after airplane mode. Returns when it was first seen registered again
     * (SystemClock.elapsedRealtime); null if it wasn't by the time the radio settled ([awaitRegistered] waits on).
     */
    suspend fun reregister(sim: PhoneSim): Long? {
        if (throughModem(sim)) return null
        // Null if neither Android nor the shell says: then timing alone decides.
        suspend fun poweredOff(): Boolean? = service(sim)?.let { it.voice == ServiceState.STATE_POWER_OFF }
        suspend fun on() = call("phone", TELEPHONY, "setRadioForSubscriber", "i32 ${sim.subId} i32 1")
        // Must finish even if the caller is cancelled, from the "off" on: the radio must not be left off.
        return withContext(NonCancellable) {
            var registeredAt: Long? = null
            call("phone", TELEPHONY, "setRadioForSubscriber", "i32 ${sim.subId} i32 0")
            // Android powers the radio off only after the SIM's data and IMS are torn down (9 to 31 s); an "on" sent
            // before that counts as already done, so the off lands afterwards and sticks.
            val deadline = SystemClock.elapsedRealtime() + RADIO_WAIT_MS
            var sawOff = false
            if (poweredOff() == null) delay(RADIO_BLIND_MS)
            while (SystemClock.elapsedRealtime() < deadline) {
                val off = poweredOff()
                if (off != false) {
                    sawOff = off == true
                    break
                }
                delay(300)
            }
            delay(RADIO_OFF_MS)
            // Turn on, repeating while it reads off; done once it has read on for a few seconds after being off.
            var onSince = 0L
            while (true) {
                val off = poweredOff()
                val now = SystemClock.elapsedRealtime()
                when {
                    off == null -> {
                        on()
                        break
                    }
                    off == true -> {
                        on()
                        sawOff = true
                        onSince = 0L
                        registeredAt = null
                    }
                    sawOff && onSince == 0L -> onSince = now
                }
                if (onSince != 0L && registeredAt == null && registered(sim) == true) registeredAt = now
                if (onSince != 0L && now - onSince >= RADIO_SETTLE_MS) break
                if (now >= deadline) {
                    on()
                    break
                }
                delay(1000)
            }
            registeredAt
        }
    }

    /**
     * [reregister] on a Pixel with root, by the modem's own command: telephony, with two SIMs, turns one's radio off only
     * after 10 s of waiting for the other's data to end. False if the modem didn't do it, or not all of it.
     */
    private suspend fun throughModem(sim: PhoneSim): Boolean {
        if (!ShannonNv.pixel || route() != Route.ROOT) return false
        return withContext(NonCancellable + Dispatchers.IO) {
            try {
                ShannonNv.of(context).cycleRadio(sim.slot, SimSlots.home(context, sim.slot))
                awaitLost(sim, LOST_SOON_MS)
                true
            } catch (failure: IOException) {
                ModemJournal.add("Re-register through telephony: ${failure.message}", sim.slot)
                false
            }
        }
    }

    /** A SIM's state on the cellular network, for calls and for packet data (ServiceState.STATE_*). */
    internal data class Service(val voice: Int, val data: Int)

    /** [sim]'s state from Android, or as the shell user where an app gets none (MIUI); null if neither says. */
    @Suppress("DEPRECATION") // isRegistered: its successor needs Android 14
    private suspend fun service(sim: PhoneSim): Service? {
        val own = runCatching { context.getSystemService(TelephonyManager::class.java)?.createForSubscriptionId(sim.subId)?.serviceState }.getOrNull()
            ?: return try {
                serviceOf(shell("dumpsys telephony.registry | grep -E 'Phone Id=|mServiceState='"), sim.slot)
            } catch (_: IOException) {
                null
            }
        val packet = if (Build.VERSION.SDK_INT < 30) emptyList() else own.networkRegistrationInfoList.filter {
            it.transportType == AccessNetworkConstants.TRANSPORT_TYPE_WWAN && it.domain and NetworkRegistrationInfo.DOMAIN_PS != 0
        }
        // Before Android 11 (and where the list is empty) only the state for calls.
        return Service(own.state, if (packet.isEmpty()) own.state else if (packet.any { it.isRegistered }) ServiceState.STATE_IN_SERVICE else ServiceState.STATE_OUT_OF_SERVICE)
    }

    /** Whether [sim] is registered ([data]: for packet data), not for emergency calls only; null if nothing says. */
    private suspend fun registered(sim: PhoneSim, data: Boolean = false): Boolean? =
        service(sim)?.let { it.data == ServiceState.STATE_IN_SERVICE || (!data && it.voice == ServiceState.STATE_IN_SERVICE) }

    /** Waits up to [SERVICE_WAIT_MS] until [sim] is registered ([registered]). */
    suspend fun awaitRegistered(sim: PhoneSim, data: Boolean = false): Registration =
        awaitRegistration(SERVICE_WAIT_MS, SERVICE_POLL_MS, SystemClock::elapsedRealtime) { registered(sim, data) }

    /** Waits until [sim] is seen off the network; false if it is still on it after [waitMs]. */
    private suspend fun awaitLost(sim: PhoneSim, waitMs: Long): Boolean {
        val until = SystemClock.elapsedRealtime() + waitMs
        while (registered(sim) == true) {
            if (SystemClock.elapsedRealtime() >= until) return false
            delay(SERVICE_POLL_MS)
        }
        return true
    }

    /**
     * Once [sim]'s radio was told to go off and on: waits until it is off the network, which telephony may put off by
     * 10 s, then until it is back. Unknown if it was never seen off.
     */
    suspend fun awaitReturn(sim: PhoneSim): Registration = if (awaitLost(sim, LOST_WAIT_MS)) awaitRegistered(sim) else Registration.Unknown

    /** [inCall] of the companion. */
    fun inCall(): Boolean = inCall(context)

    /** Waits out the call; whether what it held back is [still] wanted then. */
    suspend fun afterCall(still: () -> Boolean): Boolean = afterCall(CALL_POLL_MS, ::inCall, still)

    /**
     * Moves mobile data to [sim] (and turns it on), then waits until it is up there; false if not within [timeoutMs].
     * If data already goes through [sim], nothing is moved and no new network is awaited.
     */
    suspend fun moveData(sim: PhoneSim, timeoutMs: Long = DATA_WAIT_MS): Boolean {
        val connectivity = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val there = sim.data && sim.dataOn && dataSubscription() == sim.subId
        // Networks up before the move: wait for a different one (Android doesn't tell apps a network's SIM, so the old
        // SIM's lingering network would pass for the new one).
        val before = if (there) null else cellularNetworks(connectivity)
        when {
            !sim.data -> useForData(sim)
            !sim.dataOn -> setData(sim, true)
        }
        val telephony = context.getSystemService(TelephonyManager::class.java)?.createForSubscriptionId(sim.subId)
        val until = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < until) {
            val connected = runCatching { telephony?.dataState == TelephonyManager.DATA_CONNECTED }.getOrDefault(true)
            if (dataSubscription() == sim.subId && connected && cellularNetworks(connectivity).any { before == null || it !in before }) return true
            delay(300)
        }
        return false
    }

    /** The current data subscription. */
    fun dataSubscription(): Int =
        if (Build.VERSION.SDK_INT >= 30) SubscriptionManager.getActiveDataSubscriptionId() else SubscriptionManager.getDefaultDataSubscriptionId()

    /** Currently connected, validated cellular networks. */
    @Suppress("DEPRECATION")
    private fun cellularNetworks(connectivity: ConnectivityManager): Set<android.net.Network> = connectivity.allNetworks.filter { network ->
        val caps = connectivity.getNetworkCapabilities(network) ?: return@filter false
        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }.toSet()

    /** The phone's eSIM profiles, excluding satellite-only ones. */
    suspend fun esims(): List<Esim> = helper("esims", HELPER_MS).lines().mapNotNull(::esimOf)

    /**
     * Switches the eSIM in [sim]'s slot to [profile] (on [port], the slot's current port). Data stays on the slot if it
     * was there: the profile is a separate subscription, so data follows once Android has it.
     */
    suspend fun switchEsim(sim: PhoneSim, profile: Esim, port: Int) {
        // Defaults held by the slot's profile: Android moves calls and SMS to another SIM (or to prompting) when a
        // profile goes, so the new one takes them over, like data.
        val voice = SubscriptionManager.getDefaultVoiceSubscriptionId() == sim.subId
        val sms = SubscriptionManager.getDefaultSmsSubscriptionId() == sim.subId
        switched(helper("switch ${profile.cardId} ${profile.subId} $port", SWITCH_MS))
        if (!sim.data && !voice && !sms) return
        val until = SystemClock.elapsedRealtime() + DATA_WAIT_MS
        var now: PhoneSim? = null
        while (now == null && SystemClock.elapsedRealtime() < until) {
            now = read().firstOrNull { it.slot == sim.slot && it.subId == profile.subId && it.enabled }
            if (now == null) delay(500)
        }
        val taken = now ?: return
        suspend fun defaults() {
            if (voice && SubscriptionManager.getDefaultVoiceSubscriptionId() != taken.subId) runCatching { call("isub", ISUB, "setDefaultVoiceSubId", "i32 ${taken.subId}") }
            if (sms && SubscriptionManager.getDefaultSmsSubscriptionId() != taken.subId) runCatching { call("isub", ISUB, "setDefaultSmsSubId", "i32 ${taken.subId}") }
        }
        defaults()
        if (sim.data) useForData(taken)
        // Android settles its defaults shortly after a SIM appears; restore whatever it moved, once.
        delay(DEFAULTS_SETTLE_MS)
        defaults()
    }

    /** Checks the helper's answer to a switch; throws if it failed. */
    private fun switched(answer: String) {
        val result = answer.lineSequence().firstOrNull { it.startsWith("result|") }?.split('|')
            ?: throw IOException(answer.lineSequence().firstOrNull { it.startsWith("error|") }?.substringAfter('|') ?: answer.trim().take(200).ifEmpty { "no answer" })
        // EuiccManager result: 0 success, 1 needs user consent (not asked of the shell), 2 error with a detailed code.
        if (result.getOrNull(1) != "0") throw IOException("eSIM: ${result.drop(1).joinToString(" ")}")
    }

    /**
     * Runs [SimHelper] with [args] as the shell user (root's `su 2000`, or Shizuku) via app_process from the app's own
     * APK; returns its output.
     */
    private suspend fun helper(args: String, timeoutMs: Long): String {
        val command = "CLASSPATH=${context.applicationInfo.sourceDir.asShellWord()} app_process /system/bin ${SimHelper::class.java.name} $args"
        return when (route()) {
            Route.ROOT -> runInterruptible(Dispatchers.IO) { RootShell.runAsShellUser(command, timeoutMs) }
            Route.SHIZUKU -> ShizukuShell.run(command, timeoutMs.milliseconds)
            Route.NONE -> throw IOException("no root, no Shizuku")
        }
    }

    /**
     * One `service call` to a system service; returns the reply words after the exception code. Throws with the
     * service's own message if it threw (a refusal, an unknown subscription).
     */
    private suspend fun call(service: String, stub: String, method: String, args: String): List<Int> = withContext(Dispatchers.IO) {
        val code = transaction(stub, method) ?: throw IOException("$method is not in this Android")
        val out = shell("service call $service $code $args".trim())
        val words = parcelWords(out) ?: throw IOException(out.trim().ifEmpty { "no answer" })
        val exception = words.firstOrNull() ?: 0
        if (exception != 0) throw IOException(exceptionMessage(words) ?: "exception $exception")
        words.drop(1)
    }

    /**
     * Runs [command] as the shell user, through root or Shizuku; not as root itself, since MIUI's telephony looks up the
     * caller's packages and finds none for root.
     */
    private suspend fun shell(command: String): String = when (route()) {
        Route.ROOT -> runInterruptible(Dispatchers.IO) { RootShell.runAsShellUser(command, CALL_MS) }
        Route.SHIZUKU -> ShizukuShell.run(command)
        Route.NONE -> throw IOException("no root, no Shizuku")
    }

    private fun remember(slot: Int, subId: Int, name: String, embedded: Boolean) {
        val value = "$subId|${if (embedded) 1 else 0}|$name"
        if (prefs.getString("$SLOT$slot", null) != value) prefs.edit().putString("$SLOT$slot", value).apply()
    }

    /** Each slot's last subscription, as a disabled SIM. */
    private fun remembered(): Map<Int, PhoneSim> = prefs.all.mapNotNull { (key, value) ->
        val slot = key.removePrefix(SLOT).takeIf { key.startsWith(SLOT) }?.toIntOrNull() ?: return@mapNotNull null
        val parts = (value as? String)?.split('|', limit = 3)?.takeIf { it.size == 3 } ?: return@mapNotNull null
        val subId = parts[0].toIntOrNull() ?: return@mapNotNull null
        slot to PhoneSim(slot, subId, parts[2], parts[1] == "1", data = false, dataOn = false, enabled = false)
    }.toMap()

    companion object {
        /** Slot (0-based) of Android's default data SIM; null if none or unknown. */
        fun dataSlot(context: Context): Int? {
            val subId = SubscriptionManager.getDefaultDataSubscriptionId().takeIf { it != SubscriptionManager.INVALID_SUBSCRIPTION_ID } ?: return null
            return SimSlots.slot(context, subId).takeIf { it >= 0 }
        }

        private const val PREFS = "sim_control"
        private const val SLOT = "slot"
        private const val ISUB = "com.android.internal.telephony.ISub"

        /** MIUI's telephony interface (Xiaomi) and its service name. */
        private const val MIUI = "miui.telephony.IMiuiTelephony"
        private const val MIUI_SERVICE = "miui.radio.extphone"

        /** Timeout of one `service call`. */
        private const val CALL_MS = 20_000L

        /** How long the radio stays off before turning back on. */
        private const val RADIO_OFF_MS = 1_500L

        /** Max re-registration time: Android powering the radio off (after data and IMS teardown) and on again. */
        private const val RADIO_WAIT_MS = 120_000L

        /** If radio state can't be read: how long to wait after "off" before "on". */
        private const val RADIO_BLIND_MS = 40_000L

        /** How long a SIM may take to register once its radio is on or it is told to attach. */
        private const val SERVICE_WAIT_MS = 60_000L
        private const val SERVICE_POLL_MS = 500L

        /** How long a SIM told to leave the network may still read as registered: by the modem itself, and through telephony. */
        private const val LOST_SOON_MS = 2_000L
        private const val LOST_WAIT_MS = 13_000L

        /** Whether the phone is in a call, on either SIM or over the internet; false without the phone permission. */
        @SuppressLint("MissingPermission")
        fun inCall(context: Context): Boolean = runCatching { context.getSystemService(TelecomManager::class.java)?.isInCall == true }.getOrDefault(false)

        /** Asks [inCall] every [pollMs] until the call is over, then [still], once. */
        internal suspend fun afterCall(pollMs: Long, inCall: () -> Boolean, still: () -> Boolean): Boolean {
            while (inCall()) delay(pollMs)
            return still()
        }

        private const val CALL_POLL_MS = 1_000L

        /** The state of the SIM in [slot] from telephony.registry's dump (lines «Phone Id=» and «mServiceState=»). */
        internal fun serviceOf(dump: String, slot: Int): Service? {
            val line = dump.lineSequence().dropWhile { it.trim() != "Phone Id=$slot" }.drop(1).takeWhile { "Phone Id=" !in it }.firstOrNull { "mServiceState=" in it } ?: return null
            fun state(of: String) = Regex("$of=(\\d+)").find(line)?.groupValues?.get(1)?.toInt()
            return Service(state("mVoiceRegState") ?: return null, state("mDataRegState") ?: return null)
        }

        /** Asks [registered] every [pollMs] until it says yes, for up to [waitMs] of [now]'s clock. */
        internal suspend fun awaitRegistration(waitMs: Long, pollMs: Long, now: () -> Long, registered: suspend () -> Boolean?): Registration {
            val until = now() + waitMs
            while (true) {
                when (registered()) {
                    true -> return Registration.Back(now())
                    null -> return Registration.Unknown
                    false -> if (now() >= until) return Registration.Away
                }
                delay(pollMs)
            }
        }

        /** How long Android takes to settle the call and SMS SIM after a SIM appears. */
        private const val DEFAULTS_SETTLE_MS = 3_000L

        /** A radio reading on for this long is considered on. */
        private const val RADIO_SETTLE_MS = 3_000L

        /** How long an eSIM may take to come up after enabling its applications, before trying the profile. */
        private const val APPS_WAIT_MS = 8_000L

        /** How long mobile data may take to come up on another SIM. */
        private const val DATA_WAIT_MS = 30_000L

        /** Helper timeouts: listing profiles (app_process starts in ~1 s), switching (the eUICC may take a minute). */
        private const val HELPER_MS = 20_000L
        private const val SWITCH_MS = 120_000L
        private const val TELEPHONY = "com.android.internal.telephony.ITelephony"

        /** Caller package named in calls: the shell's (root passes permission checks anyway). */
        private const val CALLER = "com.android.shell"

        /** [method]'s binder transaction number on this Android; null if there is no such method. */
        private fun transaction(stub: String, method: String): Int? = runCatching { Hidden.number(stub, method) }.getOrNull()

        /** Parses a profile from a [SimHelper] `esims` line; null for other lines and satellite-only profiles. */
        internal fun esimOf(line: String): Esim? {
            val parts = line.split('|', limit = 8)
            if (parts.size < 8 || parts[0] != "esim" || parts[5] == "1") return null
            val subId = parts[1].toIntOrNull() ?: return null
            return Esim(subId, parts[2].toIntOrNull() ?: 0, parts[3].toIntOrNull() ?: -1, parts[4].toIntOrNull() ?: -1, parts[6] != "0", parts[7])
        }

        /**
         * Parses `Result: Parcel(00000000 00000018 '........')`, also multi-line with offsets, into 32-bit words. Each
         * line's text column follows the words in quotes and may itself contain a quote ("doesn't"), so only the part
         * before the first quote is read.
         */
        internal fun parcelWords(out: String): List<Int>? {
            val start = out.indexOf(PARCEL).takeIf { it >= 0 } ?: return null
            return out.substring(start + PARCEL.length).lineSequence().flatMap { line ->
                line.substringBefore('\'').replace(OFFSET, " ").trim().split(SPACES).filter { WORD.matches(it) }
            }.map { it.toLong(16).toInt() }.toList()
        }

        private const val PARCEL = "Result: Parcel("
        private val OFFSET = Regex("0x[0-9a-fA-F]+:")
        private val SPACES = Regex("\\s+")
        private val WORD = Regex("[0-9a-fA-F]{8}")

        /** The exception message from a reply: after the code, the string length, then UTF-16 chars two per word. */
        internal fun exceptionMessage(words: List<Int>): String? {
            val length = words.getOrNull(1)?.takeIf { it in 1..1000 } ?: return null
            val chars = StringBuilder()
            for (word in words.drop(2)) {
                if (chars.length >= length) break
                chars.append((word and 0xFFFF).toChar())
                if (chars.length < length) chars.append((word ushr 16).toChar())
            }
            return chars.toString().takeIf { it.isNotBlank() }
        }
    }
}
