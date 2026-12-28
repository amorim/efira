package com.efira.app.modem

import android.content.Context
import android.os.Build
import android.telephony.TelephonyManager
import com.efira.app.BuildConfig
import java.lang.reflect.Method

/**
 * What a SIM's IMS voice (MMTEL) is registered over. [key] is ImsRegistrationImplBase.REGISTRATION_TECH_*, as Android
 * reports it and as the log keeps it.
 */
enum class ImsVoice(val key: Int, val label: String) {
    LTE(0, "VoLTE"),
    WIFI(1, "VoWiFi"),
    /** IMS over the other SIM's mobile data. */
    CROSS_SIM(2, "Cross-SIM"),
    NR(3, "VoNR");

    /**
     * The name for this registration on a SIM served by a [serving] cell. Over the mobile network the access decides,
     * as in P-Access-Network-Info: an NR cell (SA) is VoNR, an LTE one (NSA included) VoLTE. Android's own LTE / NR
     * is not reliable: a Qualcomm IMS service (SM8850, Android 17) reports LTE throughout NR SA.
     */
    fun labelOn(serving: Rat?): String = when {
        this != LTE && this != NR -> label
        serving == Rat.NR -> NR.label
        serving == Rat.LTE -> LTE.label
        else -> label
    }

    companion object {
        fun of(key: Int): ImsVoice? = entries.firstOrNull { it.key == key }

        /**
         * [subscriptionId]'s registration now; null when it is not registered for calls or Android does not say. LTE and
         * NR are as Android reports them ([labelOn] names them by the serving cell).
         * ITelephony guards neither getImsRegTechnologyForMmTel nor isWifiCallingAvailable with a permission (Android
         * 10 to 16), so any app may ask; only the hidden-API check stands in the way.
         */
        fun read(context: Context, subscriptionId: Int, slot: Int): ImsVoice? {
            if (BuildConfig.DEBUG) testWord(slot)?.let { return TEST_WORDS[it] }
            val methods = METHODS ?: return null
            val phone = context.getSystemService(TelephonyManager::class.java)?.createForSubscriptionId(subscriptionId) ?: return null
            val voice = runCatching { of(methods.first.invoke(phone) as Int) }.getOrNull() ?: return null
            // Over Wi-Fi Android also says whether voice is available (an SMS-only registration is possible). Over LTE
            // and NR any app gets only the registration, which carries voice unless calling is turned off.
            if (voice == WIFI || voice == CROSS_SIM) return voice.takeIf { runCatching { methods.second.invoke(phone) == true }.getOrDefault(false) }
            return voice
        }

        /** Whether [read]'s null means that the SIM is not registered for calls: this Android can be asked. */
        val readable: Boolean get() = METHODS != null

        private val METHODS: Pair<Method, Method>? by lazy {
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) org.lsposed.hiddenapibypass.HiddenApiBypass.setHiddenApiExemptions("L")
                TelephonyManager::class.java.getMethod("getImsRegTechnologyForMmTel") to TelephonyManager::class.java.getMethod("isWifiCallingAvailable")
            }.getOrNull()
        }

        /**
         * Debug builds: `adb shell setprop debug.efira.ims lte,wifi` sets the registration per slot (lte, nr, wifi,
         * cross, none), since the emulator has no IMS. Null where the property names nothing for [slot].
         */
        private fun testWord(slot: Int): String? = runCatching {
            val given = Class.forName("android.os.SystemProperties").getMethod("get", String::class.java).invoke(null, "debug.efira.ims") as String
            given.split(',').getOrNull(slot)?.trim()?.lowercase()?.takeIf { it in TEST_WORDS }
        }.getOrNull()

        private val TEST_WORDS = mapOf("lte" to LTE, "nr" to NR, "wifi" to WIFI, "cross" to CROSS_SIM, "none" to null)
    }
}
