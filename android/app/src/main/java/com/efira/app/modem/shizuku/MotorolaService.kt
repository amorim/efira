package com.efira.app.modem.shizuku

import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Motorola's telephony extension (`motoexttelephony`), reached as the shell user through a [Gate].
 *
 * Read-only calls only: getters guarded by `READ_PHONE_STATE`, which answer the shell user. Whatever sends the modem a
 * command of the caller's is refused to it (`enforceModifyPermission`).
 *
 * Calls go one at a time through one thread; one that hangs (a binder call cannot be interrupted) keeps it, and the calls
 * after it are refused until it returns.
 */
internal class MotorolaService(private val gate: Gate) : MotoLteSource {
    /** Result of one call: the value, or what went wrong (class and message as the service/binder reported it). */
    private class Reply(val value: Any?, val error: String?)

    private class Link(val remote: Remote?, val error: String?)

    private val link: Link by lazy {
        // Not an app's to find: looked up as the shell user.
        val binder = try {
            gate.found(SERVICE)
        } catch (failure: Exception) {
            return@lazy Link(null, "binder: ${failure.javaClass.simpleName}: ${failure.message}")
        } ?: return@lazy Link(null, "no $SERVICE service, not even for the shell user")
        try {
            val stub = MakerFramework.type("$INTERFACE\$Stub")
            Link(Remote(binder.asHidden(INTERFACE, stub?.classLoader)) { gate.caller }, null)
        } catch (failure: Throwable) {
            Link(null, "interface: ${failure.javaClass.simpleName}: ${failure.message}")
        }
    }

    private val worker = Executors.newSingleThreadExecutor { task -> Thread(task, "efira-moto").apply { isDaemon = true } }

    /** The call last started; while it runs, no other is. */
    private var running: Future<Any?>? = null

    @Synchronized
    private fun timed(block: () -> Any?): Reply {
        if (running?.isDone == false) return Reply(null, "busy: an earlier call has not returned")
        return try {
            val task = worker.submit<Any?> { block() }
            running = task
            Reply(task.get(CALL_MS, TimeUnit.MILLISECONDS), null)
        } catch (_: TimeoutException) {
            Reply(null, "timed out after $CALL_MS ms")
        } catch (failure: ExecutionException) {
            val cause = failure.cause ?: failure
            val name = cause.javaClass.simpleName
            Reply(null, (cause.message ?: "").let { if (it.isEmpty()) name else "$name: $it" })
        } catch (failure: Exception) {
            Reply(null, "${failure.javaClass.simpleName}: ${failure.message}")
        }
    }

    private fun call(method: String, vararg args: Any?): Reply {
        val remote = link.remote ?: return Reply(null, link.error ?: "no $SERVICE service")
        return timed { remote.call(method, *args) }
    }

    override fun reach(): String? = link.error

    override fun lteData(subId: Int): Pair<MotoLte?, String?> {
        val reply = call("getLteData", subId)
        reply.error?.let { return null to it }
        return MotoLte.of(reply.value)?.let { it to null } ?: (null to if (reply.value == null) "no LTE data" else "LTE data without its fields")
    }


    override fun lteRrcState(subId: Int): String? = rrcState(call("getLTERRCState", subId).value)

    override fun speechCodec(subId: Int): String? = codec(call("getActiveCallAudioCodec", subId).value)

    /** Ends the thread calls go through; a call it still waits on is left behind. */
    override fun close() {
        worker.shutdownNow()
    }

    companion object {
        const val SERVICE = "motoexttelephony"
        const val INTERFACE = "com.motorola.android.internal.telephony.IMotoExtTelephony"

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

        const val CONNECTED = "Connected"
        const val IDLE = "Idle"

        const val CALL_MS = 2_500L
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
