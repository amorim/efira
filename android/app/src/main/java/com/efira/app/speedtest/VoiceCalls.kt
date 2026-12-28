package com.efira.app.speedtest

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import com.efira.app.modem.SimSlots
import com.efira.app.modem.qc.RootAccess
import com.efira.app.modem.qc.RootShell
import com.efira.app.modem.shizuku.Running
import com.efira.app.modem.shizuku.ShizukuAccess
import com.efira.app.modem.shizuku.ShizukuShell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** Call state. */
enum class CallPhase { DIALING, ALERTING, WAITING, RINGING, ACTIVE }

/**
 * A placed or answered call: time from dial (or ring) to far-end ringing and to answer, ms (null where unknown: without
 * root only "in a call" is known), and the conversation length.
 */
class CallResult(val setupMs: Long?, val alertMs: Long?, val talkMs: Long)

/** A failed call step, with what was measured before the failure (a call set up, then dropped). */
class CallFailure(message: String, val setupMs: Long? = null, val alertMs: Long? = null, val talkMs: Long? = null) : IOException(message)

/**
 * Voice Originate and Terminate: calls a number, holds and hangs up, or waits for a call, answers and holds it. The
 * precise call state (dialling, far-end ringing, active, ended and why) is read as root from the telephony registry
 * every 250 ms; without root only whether the phone is in a call is known.
 */
class VoiceCalls(private val context: Context) {
    private val telecom = context.getSystemService(TelecomManager::class.java)
    private val telephony = context.getSystemService(TelephonyManager::class.java)

    fun permitted(): Boolean = PERMISSIONS.all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    /**
     * Calls [number] from SIM [slot] (-1: default), waits up to [setupSeconds] for an answer, holds for [talkSeconds]
     * and hangs up. A call that ends earlier counts as dropped.
     */
    @SuppressLint("MissingPermission")
    suspend fun originate(number: String, slot: Int, setupSeconds: Int, talkSeconds: Int, onPhase: (CallPhase, Float?) -> Unit): CallResult = withContext(Dispatchers.IO) {
        val digits = number.trim()
        if (digits.isEmpty()) throw CallFailure("no number")
        if (isEmergency(digits)) throw CallFailure("an emergency number is not called")
        if (!permitted()) throw CallFailure("no permission to make calls")
        if (inCall()) throw CallFailure("the phone is already in a call")
        PreciseWatch.open().use { watch ->
            val extras = Bundle()
            account(slot)?.let { extras.putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, it) }
            val back = Comeback(onScreen())
            val dialledAt = System.currentTimeMillis()
            val dialled = System.nanoTime()
            telecom.placeCall(Uri.fromParts("tel", digits, null), extras)
            var alerting: Long? = null
            var measured: CallResult? = null
            var failure: CallFailure? = null
            try {
                var active: Long? = null
                var seenCall = false
                // Consecutive polls without a call after one was seen: a single poll may fall between two states.
                var gone = 0
                // Until the answer.
                while (active == null) {
                    delay(POLL_MS)
                    back.check()
                    val since = (System.nanoTime() - dialled) / 1_000_000
                    val call = watch?.call(slot)
                    if (watch != null) {
                        // Telecom knows the call at once; a call the network refuses may never show as dialling in a
                        // 250 ms poll.
                        val telecomCall = inCall()
                        val state = call?.foreground
                        if (telecomCall || state in DIALING_STATES || state == ACTIVE) seenCall = true
                        when (state) {
                            ALERTING -> if (alerting == null) alerting = since
                            ACTIVE -> active = since
                        }
                        gone = if (seenCall && !telecomCall && state !in DIALING_STATES && state != ACTIVE) gone + 1 else 0
                        if (gone >= GONE_POLLS) throw CallFailure(ended(watch, slot, call, "before the answer"), alertMs = alerting)
                        if (!seenCall && since > NO_CALL_MS) throw CallFailure("the call did not go out" + reason(watch, slot, call))
                        onPhase(if (alerting != null) CallPhase.ALERTING else CallPhase.DIALING, (since / 1000f / setupSeconds).coerceIn(0f, 1f))
                    } else {
                        // Without root: "in a call" from the dial on, so the conversation is timed from there.
                        if (inCall()) seenCall = true else if (seenCall || since > NO_CALL_MS) throw CallFailure("the call ended before the answer")
                        if (seenCall) active = since
                    }
                    if (active == null && since >= setupSeconds * 1000L) throw CallFailure("no answer in $setupSeconds s", alertMs = alerting)
                }
                val answered = System.nanoTime()
                back.answered()
                var lost = 0
                // The conversation.
                while (true) {
                    val talked = (System.nanoTime() - answered) / 1_000_000
                    if (talked >= talkSeconds * 1000L) break
                    onPhase(CallPhase.ACTIVE, (talked / 1000f / talkSeconds).coerceIn(0f, 1f))
                    delay(POLL_MS)
                    back.check()
                    val call = watch?.call(slot)
                    val still = if (watch != null) call?.foreground == ACTIVE || call?.foreground == HOLDING else inCall()
                    lost = if (still) 0 else lost + 1
                    if (lost >= GONE_POLLS) {
                        // A hang-up on this phone is not a drop.
                        val how = if (watch?.hungUpHere(slot) == true) "hung up on this phone" else "dropped"
                        throw CallFailure(
                            "$how after ${String.format(java.util.Locale.US, "%.1f", talked / 1000.0)} s" + reason(watch, slot, call),
                            setupMs = if (watch != null) active else null, alertMs = if (watch != null) alerting else null, talkMs = talked,
                        )
                    }
                }
                measured = CallResult(if (watch != null) active else null, if (watch != null) alerting else null, (System.nanoTime() - answered) / 1_000_000)
            } catch (e: CallFailure) {
                failure = e
            } finally {
                withContext(NonCancellable) { hangUp() }
            }
            // Telecom's record gives exact times, who hung up and why it ended (polls miss short states, and the
            // registry keeps causes from the previous call).
            val record = if (watch != null) TelecomLog.read(context.packageName, incoming = false, notBefore = dialledAt) else null
            settle(record, measured, failure, if (watch != null) alerting else null, failure?.message?.startsWith("no answer") == true)
        }
    }

    /**
     * The call's figures and outcome, from Telecom's record where available. Answered and held to the end: the result.
     * Answered but ended early: hung up here, by the far end, or dropped. Never answered: why.
     */
    private fun settle(record: TelecomRecord?, measured: CallResult?, failure: CallFailure?, alerting: Long?, timedOut: Boolean): CallResult {
        if (record == null) return measured ?: throw failure!!
        val setup = record.activeAt?.let { record.ms(record.createdAt, it) }
        val talk = record.activeAt?.let { active -> record.disconnectedAt?.let { record.ms(active, it) } }
        if (record.activeAt == null) {
            // We timed out waiting for the answer: that stays the reason.
            if (timedOut && failure != null) throw failure
            throw CallFailure("the call ended before the answer (${record.causeText})", alertMs = alerting)
        }
        if (measured != null && failure == null) return CallResult(setup, alerting, measured.talkMs)
        val seconds = String.format(java.util.Locale.US, "%.1f", (talk ?: 0) / 1000.0)
        val how = when {
            record.hungUpBy == HangUp.SCREEN -> "hung up on this phone"
            record.remote -> "the far end hung up"
            else -> "dropped"
        }
        throw CallFailure("$how after $seconds s (${record.causeText})", setupMs = setup, alertMs = alerting, talkMs = talk)
    }

    /**
     * Waits up to [waitSeconds] for a call (to SIM [slot], -1: any), answers it, and holds it for [talkSeconds] or
     * until the far end hangs up (0: only the latter).
     */
    @SuppressLint("MissingPermission")
    suspend fun answer(slot: Int, waitSeconds: Int, talkSeconds: Int, onPhase: (CallPhase, Float?) -> Unit): CallResult = withContext(Dispatchers.IO) {
        if (!permitted()) throw CallFailure("no permission to answer calls")
        PreciseWatch.open().use { watch ->
            val waitingAt = System.currentTimeMillis()
            val waiting = System.nanoTime()
            // As of the poll before the ring: a full-screen ringing screen may cover the app before the ring is seen.
            var shown = onScreen()
            // Wait for the ring.
            while (true) {
                val since = (System.nanoTime() - waiting) / 1_000_000
                if (since >= waitSeconds * 1000L) throw CallFailure("no call in $waitSeconds s")
                onPhase(CallPhase.WAITING, (since / 1000f / waitSeconds).coerceIn(0f, 1f))
                val ringing = if (watch != null) watch.call(slot)?.ringing == INCOMING else ringing()
                if (ringing) break
                shown = onScreen()
                delay(POLL_MS)
            }
            val rang = System.nanoTime()
            val back = Comeback(shown)
            onPhase(CallPhase.RINGING, null)
            telecom.acceptRingingCall()
            var active: Long? = null
            var gone = 0
            var measured: CallResult? = null
            var failure: CallFailure? = null
            try {
                while (active == null) {
                    delay(POLL_MS)
                    back.check()
                    val since = (System.nanoTime() - rang) / 1_000_000
                    val call = watch?.call(slot)
                    val connected = if (watch != null) call?.foreground == ACTIVE else inCall() && !ringing()
                    if (connected) {
                        active = since
                    } else {
                        gone = if (watch != null && call?.ringing != INCOMING && call?.foreground !in ANSWERING_STATES) gone + 1 else 0
                        if (gone >= GONE_POLLS) throw CallFailure(ended(watch, slot, call, "before the answer"))
                        if (since >= ANSWER_MS) throw CallFailure("the call was not answered")
                    }
                }
                val answered = System.nanoTime()
                back.answered()
                var lost = 0
                while (true) {
                    val talked = (System.nanoTime() - answered) / 1_000_000
                    if (talkSeconds > 0 && talked >= talkSeconds * 1000L) break
                    if (talked >= MAX_TALK_MS) break
                    onPhase(CallPhase.ACTIVE, if (talkSeconds > 0) (talked / 1000f / talkSeconds).coerceIn(0f, 1f) else null)
                    delay(POLL_MS)
                    back.check()
                    val call = watch?.call(slot)
                    val still = if (watch != null) call?.foreground == ACTIVE || call?.foreground == HOLDING else inCall()
                    // The far end hung up: done (with [talkSeconds] set, it ended early).
                    lost = if (still) 0 else lost + 1
                    if (lost >= GONE_POLLS) {
                        if (talkSeconds > 0) {
                            throw CallFailure(
                                "ended after ${String.format(java.util.Locale.US, "%.1f", talked / 1000.0)} s" + reason(watch, slot, call),
                                setupMs = if (watch != null) active else null, talkMs = talked,
                            )
                        }
                        break
                    }
                }
                measured = CallResult(if (watch != null) active else null, null, (System.nanoTime() - answered) / 1_000_000)
            } catch (e: CallFailure) {
                failure = e
            } finally {
                withContext(NonCancellable) { hangUp() }
            }
            val record = if (watch != null) TelecomLog.read(context.packageName, incoming = true, notBefore = waitingAt) else null
            settleAnswer(record, measured, failure, talkSeconds)
        }
    }

    /** [settle] for an answered call: a far-end hang-up is the normal end unless [talkSeconds] was set. */
    private fun settleAnswer(record: TelecomRecord?, measured: CallResult?, failure: CallFailure?, talkSeconds: Int): CallResult {
        if (record == null) return measured ?: throw failure!!
        val setup = record.activeAt?.let { record.ms(record.createdAt, it) }
        val talk = record.activeAt?.let { active -> record.disconnectedAt?.let { record.ms(active, it) } }
        if (record.activeAt == null) throw CallFailure("the call ended before the answer (${record.causeText})")
        val early = talkSeconds > 0 && (talk ?: 0) < talkSeconds * 1000L - 1000
        if (failure == null && !early) return CallResult(setup, null, talk ?: measured?.talkMs ?: 0)
        if (record.hungUpBy == HangUp.APP && !early) return CallResult(setup, null, talk ?: 0)
        val seconds = String.format(java.util.Locale.US, "%.1f", (talk ?: 0) / 1000.0)
        val how = when {
            record.hungUpBy == HangUp.SCREEN -> "hung up on this phone"
            record.remote -> "the far end hung up"
            else -> "dropped"
        }
        throw CallFailure("$how after $seconds s (${record.causeText})", setupMs = setup, talkMs = talk)
    }

    @SuppressLint("MissingPermission")
    private fun inCall(): Boolean = runCatching { telecom.isInCall }.getOrDefault(false)

    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    private fun ringing(): Boolean = runCatching { telephony.callState == TelephonyManager.CALL_STATE_RINGING }.getOrDefault(false)

    /** Telephony has a call dialling, connected or on hold; not yet while the dialer asks which SIM to call from. */
    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    private fun offHook(): Boolean = runCatching { telephony.callState == TelephonyManager.CALL_STATE_OFFHOOK }.getOrDefault(false)

    /** An activity of this app is on the screen (the process is top; under the lock screen it is not). */
    private fun onScreen(): Boolean =
        ActivityManager.RunningAppProcessInfo().also(ActivityManager::getMyMemoryState).importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND

    /**
     * Brings the app back over the dialer's call screen when the app was on screen as the call began ([shown]). One
     * return for a cover that began within [START_MS] of the call and one within [ANSWERED_MS] of the answer (some
     * dialers raise their screen again then); a call screen opened later stays. Waits [SETTLE_MS] after the cover so
     * the dialer's own start-up does not cover the app again, and until the call is off hook, so a SIM choice stays.
     * Polled from the call loops.
     */
    private inner class Comeback(private var shown: Boolean) {
        private val wanted = shown
        private val began = SystemClock.elapsedRealtime()
        private var answeredAt: Long? = null
        /** When the app was last covered; null while on screen. */
        private var coveredAt: Long? = null
        private var startDone = false
        private var answerDone = false

        fun answered() {
            answeredAt = SystemClock.elapsedRealtime()
        }

        fun check() {
            if (!wanted || (startDone && answerDone)) return
            val now = SystemClock.elapsedRealtime()
            val front = onScreen()
            if (shown && !front) coveredAt = now
            shown = front
            if (front) coveredAt = null
            val covered = coveredAt ?: return
            if (now - covered < SETTLE_MS || !offHook()) return
            coveredAt = null
            val answer = answeredAt
            if (answer == null || covered < answer) {
                if (startDone || covered - began >= START_MS) return
                startDone = true
            } else {
                if (answerDone || covered - answer >= ANSWERED_MS) return
                answerDone = true
            }
            // Off the poll thread: `su` takes a few hundred ms and the call's timings are polled.
            thread(name = "efira-call-back", isDaemon = true) { bringBack() }
        }
    }

    /**
     * Starts this app's launcher activity. Android refuses activity starts from the background to an app without a
     * visible window, so `am start` as root or the Shizuku user (shell may start them) goes first; a plain start
     * remains for systems that allow it.
     */
    private fun bringBack() {
        val intent = context.packageManager.getLaunchIntentForPackage(context.packageName)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) ?: return
        val command = intent.component?.let { "am start -n ${it.flattenToShortString()}" }
        val started = when {
            command == null -> false
            RootShell.access.value == RootAccess.GRANTED -> RootShell.run(command, 5_000)?.code == 0
            ShizukuAccess.allowed() -> runCatching { ShizukuShell.exec(command, 5_000) }.isSuccess
            else -> false
        }
        if (!started) runCatching { context.startActivity(intent) }
    }

    /** Hangs up any call and waits briefly for it to end. */
    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    private suspend fun hangUp() {
        if (!inCall()) return
        val ended = runCatching { telecom.endCall() }.getOrDefault(false)
        if (!ended && RootShell.ask() == RootAccess.GRANTED) RootShell.run("input keyevent KEYCODE_ENDCALL", 5_000)
        repeat(20) {
            if (!inCall()) return
            delay(250)
        }
    }

    private fun isEmergency(number: String): Boolean =
        if (Build.VERSION.SDK_INT >= 29) runCatching { telephony.isEmergencyNumber(number) }.getOrDefault(true) else number in setOf("112", "911", "101", "102", "103", "104")

    /** The SIM's calling account; null for the default. */
    @SuppressLint("MissingPermission")
    private fun account(slot: Int): PhoneAccountHandle? {
        if (slot < 0) return null
        return runCatching {
            telecom.callCapablePhoneAccounts.firstOrNull { handle ->
                val subscription = if (Build.VERSION.SDK_INT >= 30) telephony.getSubscriptionId(handle) else handle.id.toIntOrNull() ?: -1
                subscription >= 0 && SimSlots.slot(context, subscription) == slot
            }
        }.getOrNull() ?: throw CallFailure("no SIM ${slot + 1} to call from")
    }

    private fun ended(watch: PreciseWatch?, slot: Int, call: PreciseCall?, stage: String): String = "the call ended $stage" + reason(watch, slot, call)

    /**
     * Why the call ended: the precise state's cause if set, else the SIM's last CS cause and IMS (SIP) reason, only if
     * they changed during this call (they persist from the previous one).
     */
    private fun reason(watch: PreciseWatch?, slot: Int, call: PreciseCall?): String {
        if (watch == null) return ""
        val (cs, ims) = watch.newCause(slot)
        val cause = call?.cause?.takeIf { it > 0 } ?: cs
        val parts = listOfNotNull(cause?.let { PreciseWatch.causeName(it) }, call?.preciseCause?.takeIf { it > 0 }?.let { "precise $it" }, ims)
        return " (" + parts.joinToString(", ").ifEmpty { "no cause" } + ")"
    }

    /** Who requested the hang-up: the call screen (its button or notification), or an app through Telecom. */
    internal enum class HangUp { SCREEN, APP }

    /**
     * One call from `dumpsys telecom`: created, answered, end requested (and by whom) and ended, as time of day in ms,
     * and why it ended (Telecom's code and reason, Android's cause, the IMS reason).
     */
    internal class TelecomRecord(
        val incoming: Boolean,
        val createdAt: Long,
        val activeAt: Long?,
        val hungUpBy: HangUp?,
        val disconnectedAt: Long?,
        val code: String?,
        val reason: String?,
        val telephonyCause: Int?,
        val ims: String?,
    ) {
        /** Milliseconds from [from] to [to], across midnight too. */
        fun ms(from: Long, to: Long): Long = ((to - from) % DAY + DAY) % DAY

        val remote: Boolean get() = code == "REMOTE" || reason == "REMOTE"

        val causeText: String
            get() = listOfNotNull(
                reason?.takeIf { it.isNotBlank() } ?: code?.takeIf { it.isNotBlank() },
                telephonyCause?.takeIf { it > 0 && reason == null }?.let { PreciseWatch.causeName(it) },
                ims,
            ).joinToString(", ").ifEmpty { "no cause" }

        companion object {
            const val DAY = 24 * 3600 * 1000L
        }
    }

    /** Telecom's call history, read as root, and this app's last outgoing call (or the last incoming one) from it. */
    internal object TelecomLog {
        private val HEADER = Regex("""^\s*CallTC@\S+ \[(\d+ \w+ \d+ \d\d:\d\d:\d\d)]\((MO|MT) - """)
        private val EVENT = Regex("""^\s+(\d\d):(\d\d):(\d\d)\.(\d{3}) - (\w+)(.*)$""")
        private val CODE = Regex("""Code: \((\w*)\)""")
        private val REASON = Regex("""Reason: \((\w*)\)""")
        private val TELEPHONY = Regex("""TelephonyCause: (-?\d+)""")

        fun read(packageName: String, incoming: Boolean, notBefore: Long): TelecomRecord? {
            val dump = RootShell.run("dumpsys telecom", 10_000)?.out ?: return null
            return parse(dump, packageName, incoming, notBefore)
        }

        /** The last call of its kind (an outgoing one: placed by [packageName]) that began at [notBefore] or later. */
        internal fun parse(dump: String, packageName: String, incoming: Boolean, notBefore: Long): TelecomRecord? {
            val format = java.text.SimpleDateFormat("dd MMM yyyy HH:mm:ss", java.util.Locale.US)
            var best: TelecomRecord? = null
            var events: MutableList<Pair<Long, String>>? = null
            var take = false
            fun finish() {
                val list = events ?: return
                events = null
                if (!take) return
                record(list, incoming, packageName)?.let { best = it }
            }
            for (line in dump.lineSequence()) {
                val header = HEADER.find(line)
                if (header != null) {
                    finish()
                    val began = runCatching { format.parse(header.groupValues[1])!!.time }.getOrNull() ?: continue
                    // Header times are whole seconds: allow one second of slack.
                    take = (header.groupValues[2] == "MT") == incoming && began >= notBefore - 1000
                    events = ArrayList()
                    continue
                }
                // A call's events end with its timings; what follows belongs to another call.
                if (line.contains("Timings (average")) {
                    finish()
                    continue
                }
                val event = EVENT.find(line) ?: continue
                val (h, m, sec, milli) = event.destructured
                events?.add((h.toLong() * 3600_000 + m.toLong() * 60_000 + sec.toLong() * 1000 + milli.toLong()) to line)
            }
            finish()
            return best
        }

        private fun record(events: List<Pair<Long, String>>, incoming: Boolean, packageName: String): TelecomRecord? {
            fun first(name: String) = events.firstOrNull { it.second.contains(" - $name") }
            val created = first("CREATED") ?: return null
            if (!incoming && !created.second.contains(packageName)) return null
            val asked = first("REQUEST_DISCONNECT")
            val disconnected = first("SET_DISCONNECTED") ?: first("SET_DISCONNECTED_ORIG")
            val cause = disconnected?.second.orEmpty()
            return TelecomRecord(
                incoming = incoming,
                createdAt = created.first,
                activeAt = first("SET_ACTIVE")?.first,
                hungUpBy = asked?.second?.let { if (it.contains(":ICA.")) HangUp.SCREEN else if (it.contains(":TSI.")) HangUp.APP else null },
                disconnectedAt = disconnected?.first,
                code = CODE.find(cause)?.groupValues?.get(1)?.ifEmpty { null },
                reason = REASON.find(cause)?.groupValues?.get(1)?.ifEmpty { null },
                telephonyCause = TELEPHONY.find(cause)?.groupValues?.get(1)?.toIntOrNull(),
                ims = PreciseWatch.imsReason(cause),
            )
        }
    }

    /** One SIM's precise call state, as the telephony registry prints it. */
    internal class PreciseCall(val ringing: Int, val foreground: Int, val background: Int, val cause: Int, val preciseCause: Int)

    /**
     * Precise call states of every SIM, printed every 250 ms by one root shell from the telephony registry dump (apps
     * may not request them). The shell is one of [RootShell]'s, kept for the next call: a `su` of its own would be a new
     * request to the root manager at every call. [open] returns null without root.
     */
    internal class PreciseWatch private constructor(private val loop: Running) : AutoCloseable {
        private val states = AtomicReference<Map<Int, PreciseCall>>(emptyMap())

        /** Each SIM's last CS disconnect cause and IMS reason; [baseline] as they were when the watch began. */
        private val causes = AtomicReference<Map<Int, Pair<Int, String?>>>(emptyMap())
        private val baseline = AtomicReference<Map<Int, Pair<Int, String?>>?>(null)

        /** The SIM last seen in a call (for a call made from the default SIM). */
        @Volatile
        private var busy = -1

        private val reader = Thread {
            runCatching {
                val block = LinkedHashMap<Int, PreciseCall>()
                val blockCauses = LinkedHashMap<Int, Pair<Int, String?>>()
                var phone = 0
                loop.output.bufferedReader().forEachLine { line ->
                    when {
                        line.startsWith("==") -> {
                            states.set(HashMap(block))
                            causes.set(HashMap(blockCauses))
                            baseline.compareAndSet(null, HashMap(blockCauses))
                            block.clear()
                            blockCauses.clear()
                        }
                        else -> {
                            PHONE.find(line)?.let { phone = it.groupValues[1].toInt() }
                            parse(line)?.let { block[phone] = it }
                            CS_CAUSE.find(line)?.let { blockCauses[phone] = it.groupValues[1].toInt() to blockCauses[phone]?.second }
                            if (line.contains("mImsCallDisconnectCause=")) blockCauses[phone] = (blockCauses[phone]?.first ?: -1) to imsReason(line)
                        }
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        /** The SIM's CS cause and IMS reason, each only when it changed since the watch began. */
        fun newCause(slot: Int): Pair<Int?, String?> {
            val phone = if (slot >= 0) slot else busy
            val now = causes.get()[phone] ?: return null to null
            val before = baseline.get()?.get(phone)
            return now.first.takeIf { it > 0 && it != before?.first } to now.second.takeIf { it != null && it != before?.second }
        }

        /** True if the call was hung up on this phone: Android's LOCAL cause, or IMS 501 USER_TERMINATED. */
        fun hungUpHere(slot: Int): Boolean {
            val (cs, ims) = newCause(slot)
            return cs == 3 || ims?.startsWith("IMS 501 ") == true
        }

        /** The SIM's call; with no SIM given, the one in a call (ringing first). */
        fun call(slot: Int): PreciseCall? {
            val now = states.get()
            if (slot >= 0) return now[slot]
            val inCall = now.entries.firstOrNull { it.value.ringing == INCOMING || it.value.foreground in BUSY_STATES }
            if (inCall != null) busy = inCall.key
            return inCall?.value ?: now[busy] ?: now.values.firstOrNull()
        }

        /** Ends the loop, and with it [reader], which is not interrupted: it may be the one to end a loop closed at once. */
        override fun close() = loop.stop()

        companion object {
            private val PHONE = Regex("""Phone Id=(\d+)""")
            private val CS_CAUSE = Regex("""mCallDisconnectCause=(-?\d+)""")
            private val IMS = Regex("""\{(\d+) : (\w+), (-?\d+), ([^}]*)\}""")

            /**
             * "ImsReasonInfo :: {332 : CODE_SIP_FORBIDDEN, 79, CC_ORIG_IMSI_NOT_FOUND}" →
             * "IMS 332 SIP_FORBIDDEN: CC_ORIG_IMSI_NOT_FOUND"; null for 0.
             */
            internal fun imsReason(line: String): String? {
                val match = IMS.find(line) ?: return null
                val code = match.groupValues[1].toInt()
                if (code == 0) return null
                val message = match.groupValues[4].trim().takeIf { it.isNotEmpty() && it != "null" }
                return "IMS $code ${match.groupValues[2].removePrefix("CODE_")}" + (message?.let { ": $it" } ?: "")
            }

            /** Names of common android.telephony.DisconnectCause values. */
            internal fun causeName(cause: Int): String = when (cause) {
                2 -> "normal"
                3 -> "hung up here"
                4 -> "busy"
                5 -> "congestion"
                7 -> "invalid number"
                8 -> "number unreachable"
                9 -> "server unreachable"
                11 -> "out of network"
                12 -> "server error"
                13 -> "timed out"
                14 -> "lost signal"
                16 -> "rejected"
                17 -> "radio off"
                18 -> "out of service"
                19 -> "SIM error"
                20 -> "call barred"
                21 -> "FDN blocked"
                22 -> "CS restricted"
                else -> "cause $cause"
            }
            private val STATE = Regex("""Ringing call state: (-?\d+), Foreground call state: (-?\d+), Background call state: (-?\d+), Disconnect cause: (-?\d+), Precise disconnect cause: (-?\d+)""")

            internal fun parse(line: String): PreciseCall? {
                if (!line.contains("mPreciseCallState=")) return null
                val match = STATE.find(line) ?: return null
                val v = match.groupValues.drop(1).map { it.toInt() }
                return PreciseCall(v[0], v[1], v[2], v[3], v[4])
            }

            fun open(): PreciseWatch? {
                if (RootShell.ask() != RootAccess.GRANTED) return null
                // The trap: told to end, the loop finishes its pipeline first in any sh. A grep left behind would write into the
                // shell's next command.
                val loop = "trap exit TERM; while true; do dumpsys telephony.registry | grep -E 'Phone Id=|mPreciseCallState=|mCallDisconnectCause=|mImsCallDisconnectCause='; echo ==; sleep 0.25; done"
                val running = runCatching { RootShell.stream(arrayOf("sh", "-c", loop)) }.getOrNull() ?: return null
                return PreciseWatch(running).also { Thread.sleep(400) }
            }
        }
    }

    companion object {
        val PERMISSIONS = arrayOf(Manifest.permission.CALL_PHONE, Manifest.permission.ANSWER_PHONE_CALLS, Manifest.permission.READ_PHONE_STATE)

        // PreciseCallState values.
        private const val ACTIVE = 1
        private const val HOLDING = 2
        private const val DIALING = 3
        private const val ALERTING = 4
        private const val INCOMING = 5
        private const val DISCONNECTING = 8
        private val DIALING_STATES = setOf(DIALING, ALERTING)
        private val ANSWERING_STATES = setOf(INCOMING, ACTIVE, DISCONNECTING, 6)
        private val BUSY_STATES = setOf(ACTIVE, HOLDING, DIALING, ALERTING, 6)

        private const val POLL_MS = 250L
        private const val GONE_POLLS = 3
        /** Without root: a call not seen this soon after dialling never went out. */
        private const val NO_CALL_MS = 5_000L
        private const val ANSWER_MS = 10_000L
        private const val MAX_TALK_MS = 3600_000L

        /** [Comeback]: how long the call screen stands before the app comes back, and the windows for a return. */
        private const val SETTLE_MS = 600L
        private const val START_MS = 10_000L
        private const val ANSWERED_MS = 3_000L
    }
}
