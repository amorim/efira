package com.efira.app.modem

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.telephony.SubscriptionInfo
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager

/**
 * Maps SIM slots to subscriptions and back on every supported Android version. Android 10+ asks telephony directly
 * (getSubscriptionIds, getSlotIndex); Android 9 lacks both and uses the active subscription list.
 */
object SimSlots {
    /** Subscription of the SIM in [slot] (0-based); null if none or telephony doesn't say. */
    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    fun subscription(manager: SubscriptionManager?, slot: Int): Int? = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) manager?.getSubscriptionIds(slot)?.firstOrNull()
        else manager?.getActiveSubscriptionInfoForSimSlotIndex(slot)?.subscriptionId
    }.getOrNull()

    /** Home network of the SIM in [slot] as Android has it ("26202"); null when it doesn't say. */
    fun home(context: Context, slot: Int): String? = runCatching {
        subscription(context.getSystemService(SubscriptionManager::class.java), slot)
            ?.let { context.getSystemService(TelephonyManager::class.java)?.createForSubscriptionId(it)?.simOperator }
    }.getOrNull()

    /**
     * Active SIMs (Android's subscription list), re-queried only after Android reports a change or [ACTIVE_MOST_MS]
     * after the last query. Readings need it up to four times a second, and each query is a telephony call that also
     * logs the app's access to phone data with a stack trace. Empty if telephony refuses (no permission) or returns an
     * empty list (MIUI); such answers are not cached.
     */
    @SuppressLint("MissingPermission")
    fun active(manager: SubscriptionManager?): List<SubscriptionInfo> {
        manager ?: return emptyList()
        listen(manager)
        val now = SystemClock.elapsedRealtime()
        activeList?.let { if (!activeChanged && now - activeAt < ACTIVE_MOST_MS) return it }
        // Cleared before the query, so a change reported during it triggers another query.
        activeChanged = false
        val listed = runCatching { manager.activeSubscriptionInfoList }.getOrNull().orEmpty()
        activeList = listed.ifEmpty { null }
        activeAt = now
        return listed
    }

    @Volatile
    private var activeList: List<SubscriptionInfo>? = null

    @Volatile
    private var activeAt = 0L

    @Volatile
    private var activeChanged = true

    @Volatile
    private var listening = false

    /** Subscribes to SIM changes (inserted, removed, disabled, eSIM profile switched). */
    private fun listen(manager: SubscriptionManager) {
        if (listening) return
        synchronized(this) {
            if (listening) return
            listening = true
        }
        // Registered on the main thread: on older Android the listener uses the looper of the thread that created it.
        // If refused (not retried), the list is cached for [ACTIVE_MOST_MS] only.
        Handler(Looper.getMainLooper()).post {
            runCatching {
                manager.addOnSubscriptionsChangedListener(object : SubscriptionManager.OnSubscriptionsChangedListener() {
                    override fun onSubscriptionsChanged() {
                        activeChanged = true
                    }
                })
            }
        }
    }

    /** Maximum cache time for the SIM list if Android reports no change. */
    private const val ACTIVE_MOST_MS = 5_000L

    /** Slot (0-based) of [subscription]; -1 if none or telephony doesn't say. */
    @SuppressLint("MissingPermission")
    fun slot(context: Context, subscription: Int): Int = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) SubscriptionManager.getSlotIndex(subscription)
        else context.getSystemService(SubscriptionManager::class.java)?.getActiveSubscriptionInfo(subscription)?.simSlotIndex
    }.getOrNull() ?: -1
}
