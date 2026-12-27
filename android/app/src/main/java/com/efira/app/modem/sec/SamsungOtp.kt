package com.efira.app.modem.sec

import java.math.BigInteger
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Samsung's one-time code for Silent log as its menu checks it. Current builds: HMAC-SHA256 over the six digits shown
 * with the dialog and the current five-minute step, packed as the menu builds the message. Older builds: a decimal
 * hash of a five-character key and the GMT minute, day and hour. The key is shown by the menu, so the code is worked
 * out on the phone while the dialog is open.
 */
internal object SamsungOtp {
    private const val KEY = "120395F099840593405B03838449A72933484040A3034750C0403938290A293B"
    private const val DIGITS = 1_000_000
    private const val STEP_SECONDS = 300L

    /**
     * The code for [displayKey] at [atMs]: taken from the current time and the key's digits, or the older
     * nonce-plus-time hash; null when the key has neither shape.
     */
    fun code(displayKey: String, atMs: Long): String? {
        val key = displayKey.trim()
        if (key.length == 8 && key.all(Char::isDigit)) {
            val nonce = key.substring(2)
            val time = java.lang.Long.toHexString(atMs / 1000L / STEP_SECONDS).uppercase().padStart(16, '0')
            val message = (nonce + time).padStart(22, '0')
            return runCatching {
                val mac = Mac.getInstance("HmacSHA256")
                mac.init(SecretKeySpec(hex("10$KEY"), "RAW"))
                val digest = mac.doFinal(hex("10$message"))
                val offset = digest.last().toInt() and 0x0F
                val value = ((digest[offset].toInt() and 0x7F) shl 24) or
                    ((digest[offset + 1].toInt() and 0xFF) shl 16) or
                    ((digest[offset + 2].toInt() and 0xFF) shl 8) or
                    (digest[offset + 3].toInt() and 0xFF)
                (value % DIGITS).toString().padStart(6, '0')
            }.getOrNull()
        }
        if (key.length == 5 && key.all { it in '0'..'9' || it in 'a'..'z' || it in 'A'..'Z' }) {
            return legacyCode(key, atMs)
        }
        return null
    }

    /** The earlier menu's code: a decimal Java string hash of the nonce and the GMT minute, day and hour. */
    private fun legacyCode(nonce: String, atMs: Long): String {
        val calendar = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("GMT"), java.util.Locale.US)
        calendar.timeInMillis = atMs
        val date = listOf(
            calendar.get(java.util.Calendar.YEAR) - 2000,
            calendar.get(java.util.Calendar.MONTH) + 1,
            calendar.get(java.util.Calendar.MINUTE),
            calendar.get(java.util.Calendar.DAY_OF_MONTH),
            calendar.get(java.util.Calendar.HOUR_OF_DAY),
        ).joinToString("") { it.toString().padStart(2, '0') }
        var hash = 0
        for (c in nonce + date) hash = (hash shl 5) + hash + c.code
        if (hash < 0) hash = -hash
        return hash.toString()
    }

    /** A positive hex string as bytes after its leading marker byte, as the service mode builds its HMAC inputs. */
    private fun hex(marked: String): ByteArray {
        val bytes = BigInteger(marked, 16).toByteArray()
        return bytes.copyOfRange(1, bytes.size)
    }
}
