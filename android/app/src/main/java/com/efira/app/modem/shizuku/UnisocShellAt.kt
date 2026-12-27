package com.efira.app.modem.shizuku

import android.content.Context
import android.os.Build
import com.efira.app.modem.qc.hexToBytes
import com.efira.app.modem.qc.toHex
import org.json.JSONObject
import java.io.IOException

/** One AT command as the shell user through the Unisoc shell bridge ([UnisocShellAt]). */
internal fun interface UnisocAtBridge {
    fun send(slot: Int, command: String): String
}

/**
 * AT commands to a UNISOC modem as the shell user (Shizuku), through the phone's log service: its abstract socket
 * `hidl_common_socket` forwards `"miscserver sendAt <slot> <command>"` to the vendor log HAL and on to `srtd`
 * (see modemd/efira-unisocat.c). The helper process takes an admitted client process name before connecting and is
 * one process for the whole app; each call sends one line and waits for its reply.
 */
internal class UnisocShellAt private constructor(context: Context) : UnisocAtBridge {
    private val helper = ShellHelper(
        context.applicationContext,
        asset = if (Build.SUPPORTED_64_BIT_ABIS.isEmpty()) "modem/efira-unisocat-arm" else "modem/efira-unisocat",
        process = "efira-unisocat",
        version = VERSION,
        arguments = { emptyList() },
    )

    @Synchronized
    override fun send(slot: Int, command: String): String {
        helper.ensure()
        val body = JSONObject()
            .put("cmd", "at")
            .put("slot", slot)
            .put("line_hex", command.toByteArray(Charsets.US_ASCII).toHex())
        val reply = helper.request(body)
        if (!reply.optBoolean("ok")) throw IOException(reply.optString("error", "the log service refused $command"))
        val hex = reply.optString("hex")
        return String(hexToBytes(hex), Charsets.ISO_8859_1)
    }

    companion object {
        const val VERSION = "1"

        @Volatile
        private var shared: UnisocShellAt? = null

        /** The process-wide bridge, started on first use. */
        fun of(context: Context): UnisocShellAt = shared ?: synchronized(this) {
            shared ?: UnisocShellAt(context).also { shared = it }
        }
    }
}
