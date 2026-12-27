package com.efira.app.modem.shizuku

import com.efira.app.modem.mtk.MediatekSource
import android.os.Build
import java.lang.reflect.Modifier
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Motorola's telephony extension (`motoexttelephony`), reached as the shell user through a [Gate].
 *
 * Read-only calls only. The service refuses whatever sends the modem a command of the caller's to uid 2000
 * (`enforceModifyPermission`: its raw OEM request, and the getters built on it, such as getSignalCellInfo and
 * getNrModeDisabled), and those are not called. Getters guarded only by `READ_PHONE_STATE` answer: their own requests to
 * the vendor RIL, or what the service keeps. `getEcholocateMetrics(index)` is one of them: the vendor RIL turns each of
 * [ECHOLOCATE_INDICES] into a fixed query of the modem. Never called: `getNRCheckinEvents`, which empties what the
 * service collects for Motorola's own statistics.
 *
 * Calls go one at a time through one thread; one that hangs (a binder call cannot be interrupted) keeps it, and the calls
 * after it are refused until it returns.
 */
internal class MotorolaService(private val gate: Gate) : MotoLteSource {
    /** Result of one call: the value, or what went wrong (class and message as the service/binder reported it). */
    class Reply(val value: Any?, val error: String?)

    private class Link(val remote: Remote?, val descriptor: String?, val error: String?)

    private val link: Link by lazy {
        // Not an app's to find: looked up as the shell user.
        val binder = try {
            gate.found(SERVICE)
        } catch (failure: Exception) {
            return@lazy Link(null, null, "binder: ${failure.javaClass.simpleName}: ${failure.message}")
        } ?: return@lazy Link(null, null, "no $SERVICE service, not even for the shell user")
        val descriptor = runCatching { binder.interfaceDescriptor }.getOrNull()
        try {
            val stub = MakerFramework.type("$INTERFACE\$Stub")
            val target = binder.asHidden(INTERFACE, stub?.classLoader)
            Link(Remote(target) { gate.caller }, descriptor ?: INTERFACE, null)
        } catch (failure: Throwable) {
            Link(null, descriptor, "interface: ${failure.javaClass.simpleName}: ${failure.message}")
        }
    }

    /** True when the binder and its interface are reachable; calls can still be refused by Motorola. */
    val available: Boolean get() = link.remote != null

    /** Why the service could not be reached; null when [available]. */
    val problem: String? get() = link.error

    private val worker = Executors.newSingleThreadExecutor { task -> Thread(task, "efira-moto").apply { isDaemon = true } }

    /** The call last started; while it runs, no other is. */
    private var running: Future<Any?>? = null

    @Synchronized
    private fun timed(timeoutMs: Long, block: () -> Any?): Reply {
        if (running?.isDone == false) return Reply(null, "busy: an earlier call has not returned")
        return try {
            val task = worker.submit<Any?> { block() }
            running = task
            Reply(task.get(timeoutMs, TimeUnit.MILLISECONDS), null)
        } catch (_: TimeoutException) {
            Reply(null, "timed out after $timeoutMs ms")
        } catch (failure: ExecutionException) {
            val cause = failure.cause ?: failure
            val name = cause.javaClass.simpleName
            Reply(null, (cause.message ?: "").let { if (it.isEmpty()) name else "$name: $it" })
        } catch (failure: Exception) {
            Reply(null, "${failure.javaClass.simpleName}: ${failure.message}")
        }
    }

    private fun call(method: String, vararg args: Any?, timeoutMs: Long = CALL_MS): Reply {
        val remote = link.remote ?: return Reply(null, link.error ?: "no $SERVICE service")
        return timed(timeoutMs) { remote.call(method, *args) }
    }

    override fun reach(): String? = if (available) null else problem ?: "not reachable"

    override fun lteData(subId: Int): Pair<MotoLte?, String?> = lteData(subId, CALL_MS)

    /** What `getLteData` says of [subId]'s LTE cell; null and why not when it says nothing usable. */
    fun lteData(subId: Int, timeoutMs: Long): Pair<MotoLte?, String?> {
        val reply = call("getLteData", subId, timeoutMs = timeoutMs)
        reply.error?.let { return null to it }
        return MotoLte.of(reply.value)?.let { it to null } ?: (null to "no LTE data: ${describeValue(reply.value, 300)}")
    }

    override fun lteRrcState(subId: Int): String? = rrcState(call("getLTERRCState", subId).value)

    override fun speechCodec(subId: Int): String? = codec(call("getActiveCallAudioCodec", subId).value)

    /** Motorola's own registry of listeners, and what it calls them by; null where this phone has none. */
    private val registry: Pair<Remote, Class<*>>? by lazy {
        runCatching {
            val binder = gate.found(REGISTRY) ?: return@runCatching null
            val kind = MakerFramework.type(LISTENER) ?: return@runCatching null
            val stub = MakerFramework.type("$REGISTRY_INTERFACE\$Stub") ?: return@runCatching null
            Remote(binder.asHidden(REGISTRY_INTERFACE, stub.classLoader)) { gate.caller } to kind
        }.getOrNull()
    }

    /**
     * Hears the modem's reports for the SIM ([MTK_EVENTS], [QC_EVENTS]) until the result is closed: the phone's own reader
     * has the modem send them while somebody listens, and the registry drops a listener whose process is gone. Null on
     * another chip; throws when the registry refuses.
     */
    override fun listen(subId: Int, heard: (event: String, value: Any?) -> Unit): AutoCloseable? {
        val events = when {
            MediatekSource.likely() -> MTK_EVENTS
            Build.VERSION.SDK_INT >= 31 && Build.SOC_MANUFACTURER in QUALCOMM -> QC_EVENTS
            else -> return null
        }
        val (remote, kind) = registry ?: return null
        val ear = Ear(kind) { event, carried -> if (event.isNotEmpty()) heard(event, carried.firstOrNull()) }
        fun ask(events: IntArray) = remote.call("listenWithDiagnosisEventList", subId, ear.listener, events, true)
        ask(events)
        return AutoCloseable { runCatching { ask(IntArray(0)) } }
    }

    /** One `getEcholocateMetrics(index)` call as text, with every replied line. */
    fun echolocateReport(subId: Int, index: Int, timeoutMs: Long = ECHOLOCATE_MS): String {
        val reply = call("getEcholocateMetrics", index, subId, timeoutMs = timeoutMs)
        val head = "getEcholocateMetrics($index, subId=$subId)"
        reply.error?.let { return "$head = error: $it" }
        val value = reply.value ?: return "$head = null"
        return buildString {
            val result = getter(value, "getResult") as? List<*>
            if (result == null) {
                appendLine("$head = ${describeValue(value)}")
                return@buildString
            }
            val status = getter(value, "getStatus")
            appendLine("$head (status=$status, lines=${result.size})")
            for (line in result) appendLines("  ", line?.toString().orEmpty(), 1000)
        }.trimEnd()
    }

    /** Reaches the service and calls only read-only methods; the result is for the debug archive. */
    fun probe(subId: Int, timeoutMs: Long = CALL_MS, totalMs: Long = 30_000L): String = buildString {
        appendLine("Motorola telephony service ($SERVICE), subId $subId, caller ${gate.caller}")
        val resolved = link
        if (resolved.remote == null) {
            appendLine("unavailable: ${resolved.error}")
            return@buildString
        }
        appendLine("present: ${resolved.descriptor ?: INTERFACE}")

        val deadline = System.currentTimeMillis() + totalMs
        fun remaining(): Long = deadline - System.currentTimeMillis()
        fun timeout(): Long = minOf(timeoutMs, remaining().coerceAtLeast(200L))

        fun value(method: String, label: String, vararg args: Any?, limitMs: Long = timeoutMs) {
            if (remaining() <= 0) {
                appendLine("$label = skipped (time budget)")
                return
            }
            val reply = call(method, *args, timeoutMs = minOf(limitMs, timeout()))
            val text = reply.error?.let { "error: $it" } ?: describeValue(reply.value)
            appendLine("$label = ${clip(text, 6000)}")
        }

        fun list(method: String, label: String, vararg args: Any?, limitMs: Long = timeoutMs) {
            if (remaining() <= 0) {
                appendLine("$label = skipped (time budget)")
                return
            }
            val reply = call(method, *args, timeoutMs = minOf(limitMs, timeout()))
            if (reply.error != null) {
                appendLine("$label = error: ${reply.error}")
                return
            }
            val items = reply.value as? List<*>
            if (items == null) {
                appendLine("$label = ${clip(describeValue(reply.value), 4000)}")
                return
            }
            appendLine("$label (lines=${items.size})")
            for (item in items) appendLines("  ", item?.toString().orEmpty(), 1000)
        }

        value("isEchoLocateEnabledOnDevice", "isEchoLocateEnabledOnDevice()")
        value("isEchoLocateEnabledForSubId", "isEchoLocateEnabledForSubId($subId)", subId)
        value("getLteData", "getLteData($subId)", subId, limitMs = DATA_MS)
        value("getLTERRCState", "getLTERRCState($subId)", subId)
        value("getEndcEnabled", "getEndcEnabled($subId)", subId)
        value("get4x4MimoEnabled", "get4x4MimoEnabled($subId)", subId)
        for (flag in listOf("getQAMDLEnabled", "getQAMULEnabled", "getFDDTM9Enabled", "getTDDTM9Enabled", "getHighSpeedTrainMode")) value(flag, "$flag($subId)", subId)
        for (each in listOf("getNextLteScan", "getNRDeviceType", "getBandPriorityList", "getActiveCallType", "getActiveCallAudioCodec")) value(each, "$each($subId)", subId)
        for (combos in listOf("getCAMultiDLList", "getCAMultiDLULList")) value(combos, "$combos($subId)", subId, limitMs = DATA_MS)
        for (band in CA_BANDS) value("getCABitmapForBand", "getCABitmapForBand($band, $subId)", band, subId)
        value("getNRModeBitMask", "getNRModeBitMask($subId)", subId)
        value("getBandConfigBitMap", "getBandConfigBitMap($subId)", subId)
        value("getLTEBandConfigBitmap", "getLTEBandConfigBitmap($subId)", subId)
        value("getBandInfo", "getBandInfo($subId)", subId)
        value("getNRSysInfo", "getNRSysInfo($subId)", subId)
        value("getTOEInfo", "getTOEInfo($subId)", subId)
        value("getArfcnForNwType", "getArfcnForNwType($subId, LTE)", subId, 13)
        value("getArfcnForNwType", "getArfcnForNwType($subId, NR)", subId, 20)
        value("getLteTransmissionMode", "getLteTransmissionMode($subId)", subId)
        value("getLteModulationInfo", "getLteModulationInfo($subId)", subId)
        value("getNRModulationInfo", "getNRModulationInfo($subId)", subId)
        value("getNr5gRegistrationStatus", "getNr5gRegistrationStatus($subId)", subId)
        list("getSRSConfig", "getSRSConfig($subId)", subId)

        appendLine("getEcholocateMetrics:")
        for (index in ECHOLOCATE_INDICES) {
            if (remaining() <= 0) {
                appendLine("  index $index: skipped (time budget)")
                continue
            }
            appendLine(clip(echolocateReport(subId, index, minOf(ECHOLOCATE_MS, timeout())), 6000).prependIndent("  "))
        }
        if (remaining() <= 0) appendLine("(time budget reached)")
    }

    private fun getter(target: Any, name: String): Any? = runCatching { target.javaClass.getMethod(name).invoke(target) }.getOrNull()

    /** Ends the thread calls go through; a call it still waits on is left behind. */
    override fun close() {
        worker.shutdownNow()
    }

    companion object {
        const val SERVICE = "motoexttelephony"
        const val INTERFACE = "com.motorola.android.internal.telephony.IMotoExtTelephony"

        /**
         * Indices Motorola's vendor RIL maps to a modem command: 1–8 and 10–16 (RF/voice metrics and `AT+EGREG?`),
         * 100–104, 201 and 301–303 (the last three include SRS config). Other indices are refused by the RIL.
         */
        val ECHOLOCATE_INDICES: IntArray = intArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 10, 11, 12, 13, 14, 15, 16, 100, 101, 102, 103, 104, 201, 301, 302, 303)

        /** What `getLTERRCState` answers: 0 idle, 2 connected, 3 disconnected; 1 (scanning) and 255 (an error) say neither. */
        internal fun rrcState(value: Any?): String? = when (value) {
            2 -> CONNECTED
            0, 3 -> IDLE
            else -> null
        }

        /** What `getActiveCallAudioCodec` answers (ImsStreamMediaProfile's AUDIO_QUALITY numbers); 0: none, or not HD. */
        internal fun codec(value: Any?): String? = when (value) {
            1 -> "AMR"
            2 -> "AMR-WB"
            17 -> "EVS-NB"
            18 -> "EVS-WB"
            19 -> "EVS-SWB"
            20 -> "EVS-FB"
            else -> null
        }

        const val REGISTRY = "moto_ext_telephony.registry"
        const val REGISTRY_INTERFACE = "com.motorola.android.internal.telephony.IMotoExtTelephonyRegistry"
        const val LISTENER = "com.motorola.android.internal.telephony.IMotoDiagnosisPhoneStateListener"

        /** The events the service has on a MediaTek: NR transmit power, NR carriers and RRC, SCG failures, SSB layers. */
        private val MTK_EVENTS = intArrayOf(1, 2, 3, 4)

        /**
         * And on a Snapdragon, besides: RTP losses (5), RTCP (6), SIP (7), LTE and NR RRC (8, 9; 10–12), the end of a random
         * access (19, 20). Not asked for: 13 and 18, whose values the reader's native part does not give (DL BLER would
         * always be 0), and 14–17, the phone's own choice of networks.
         */
        private val QC_EVENTS = intArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 19, 20)
        private val QUALCOMM = listOf("QTI", "Qualcomm")

        /** LTE bands whose CA pairs the archive asks for: Europe's. */
        private val CA_BANDS = listOf(1, 3, 7, 8, 20, 28, 38, 40)

        const val CONNECTED = "Connected"
        const val IDLE = "Idle"

        const val CALL_MS = 2_500L
        const val DATA_MS = 5_000L
        const val ECHOLOCATE_MS = 4_000L
    }
}

/** Where [ShellMoto] takes the LTE data from: Motorola's telephony service ([MotorolaService]). */
internal interface MotoLteSource {
    /** Null when the service can be called; else why not. */
    fun reach(): String?

    /** What the service says of the SIM's LTE cell; null and why not when it says nothing usable. */
    fun lteData(subId: Int): Pair<MotoLte?, String?>

    /** Whether the SIM has an LTE RRC connection ([MotorolaService.rrcState]); null when not known. */
    fun lteRrcState(subId: Int): String?

    /** The codec of the call going on; null when not known. */
    fun speechCodec(subId: Int): String? = null

    /** Hears the modem's reports for the SIM until the result is closed; null where the phone has none. */
    fun listen(subId: Int, heard: (event: String, value: Any?) -> Unit): AutoCloseable? = null

    fun close()
}

/**
 * What Motorola's `getLteData` gives of the serving LTE cell (its LteData parcel's fields): the downlink EARFCN and cell
 * id it is for, and the phone's transmit power as it comes, in dBm or tenths of it ([ShellMoto]); 0 when there is none.
 * The parcel's levels (RSRP and RSRQ are swapped there, both without their sign) are Android's own and not read.
 */
internal data class MotoLte(val dlChannel: Int, val cellId: Int?, val txPower: Int?) {
    companion object {
        /** From the parcel by its field names; null when it lacks them. */
        fun of(value: Any?): MotoLte? {
            value ?: return null
            fun field(name: String): Int? = runCatching { value.javaClass.getField(name).getInt(value) }.getOrNull()
            // EARFCN 0 is a channel (band 1's lowest); which cell it is for, the serving cell's channel decides.
            val channel = field("dlChannel")?.takeIf { it >= 0 } ?: return null
            val power = field("txPower") ?: return null
            return MotoLte(channel, field("cellId")?.takeIf { it > 0 }, power.takeIf { it != 0 })
        }
    }
}

/** A returned value as one text line, without dumping huge arrays; vendor objects show their public fields. */
internal fun describeValue(value: Any?, maxChars: Int = 4096): String = clip(describe(value), maxChars)

private fun describe(value: Any?): String = when (value) {
    null -> "null"
    is String -> clip(value.replace("\r", "").replace("\n", "\\n"), 4000)
    is ByteArray -> value.joinToString(" ") { "%02X".format(it) }
    is IntArray -> value.contentToString()
    is LongArray -> value.contentToString()
    is BooleanArray -> value.contentToString()
    is Array<*> -> value.contentToString()
    is List<*> -> value.joinToString(" | ") { describe(it) }
    is Number, is Boolean, is Char -> value.toString()
    else -> {
        val type = value.javaClass
        if (type.isEnum || type.name.startsWith("java.")) {
            value.toString()
        } else {
            val fields = runCatching {
                type.fields.filter { !Modifier.isStatic(it.modifiers) && it.name != "CREATOR" }
            }.getOrDefault(emptyList())
            if (fields.isEmpty()) {
                value.toString()
            } else {
                fields.joinToString(", ") { field ->
                    val named = runCatching { field.get(value) }.getOrNull()
                    "${field.name}=${describe(named)}"
                }
            }
        }
    }
}

private fun StringBuilder.appendLines(indent: String, text: String, maxLine: Int) {
    val lines = text.replace("\r", "").split('\n')
    for (line in lines) {
        val trimmed = line.trimEnd()
        if (trimmed.isNotEmpty()) appendLine(indent + clip(trimmed, maxLine))
    }
}

internal fun clip(text: String, maxChars: Int): String =
    if (text.length <= maxChars) text else text.take(maxChars) + "… (+${text.length - maxChars} chars)"
