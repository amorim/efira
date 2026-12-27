package com.efira.app.modem.sec

import java.io.IOException

/**
 * Commands of a Pixel's AT channel that act on one SIM. The channel serves one SIM at a time, SIM 1 unless told
 * otherwise (`+CSUS`, 1-based); it is turned to the SIM asked for and back within the same shell. [at] sends a list of
 * commands in one shell, waiting up to so many seconds for each answer ([ShannonNv.PAUSE] pauses between two).
 */
internal class ShannonSimAt(private val at: (commands: List<String>, waitSeconds: Int) -> List<ShannonNv.Answer?>) {
    /**
     * Turns the radio of the SIM in [slot] off and on; the other SIM stays up. Telephony doesn't hear of it: it neither
     * holds the radio on until the data of both SIMs is down (10 s, as the other SIM's never is) nor turns it on again
     * itself. So one shell sends both commands, and after a failure telephony must cycle the radio.
     */
    fun cycleRadio(slot: Int, home: String?) {
        val said = send(slot, home, listOf("AT+CFUN=4", OFF, "AT+CFUN=1", "AT+CFUN?"), RADIO_WAIT_S)
        if (number(said[3], "CFUN") != 1) throw IOException("the modem did not say its radio is on again")
        if (said[0]?.ok != true) throw IOException("the modem did not turn the radio off")
    }

    /**
     * Detaches the SIM in [slot] from the packet network and attaches it again. An Exynos 5400 attaches by itself within
     * a second of the detach, and the second command then changes nothing.
     */
    fun reattach(slot: Int, home: String?) {
        val said = send(slot, home, listOf("AT+CGATT=0", OFF, "AT+CGATT=1", "AT+CGATT?"), ATTACH_WAIT_S)
        if (said[0]?.ok != true) throw IOException("the modem did not take the detach")
        if (number(said[3], "CGATT") != 1) throw IOException("detached, but the modem did not attach again")
    }

    /**
     * Sends [commands] for the SIM in [slot]. First makes sure the channel answers for it, by the card's IMSI against
     * [home] (its home network, "26202"), and that its radio is on: in airplane mode it must stay off.
     */
    private fun send(slot: Int, home: String?, commands: List<String>, waitSeconds: Int): List<ShannonNv.Answer?> {
        val serves = number(at(listOf("AT+CSUS?"), ASK_WAIT_S).firstOrNull(), "CSUS")
        // Firmware without the command: the channel is SIM 1's.
        if (serves == null && slot != 0) throw IOException("the modem's AT channel serves SIM 1 only")
        val turn = if (serves == null || serves == slot + 1) emptyList() else listOf("AT+CSUS=${slot + 1}")
        val back = if (turn.isEmpty()) emptyList() else listOf("AT+CSUS=$serves")
        val (card, radio) = at(turn + "AT+CIMI" + "AT+CFUN?" + back, ASK_WAIT_S).drop(turn.size)
        val imsi = card?.lines?.firstOrNull { IMSI.matches(it) }
        if (imsi == null || home.isNullOrEmpty() || !imsi.startsWith(home)) throw IOException("the modem's AT channel does not answer for SIM ${slot + 1}")
        if (number(radio, "CFUN") != 1) throw IOException("the SIM's radio is off")
        return at(turn + commands + back, waitSeconds).drop(turn.size)
    }

    private fun number(answer: ShannonNv.Answer?, of: String): Int? =
        answer?.lines?.firstNotNullOfOrNull { Regex("\\+$of ?: ?(\\d+)").matchEntire(it)?.groupValues?.get(1)?.toIntOrNull() }

    private companion object {
        val IMSI = Regex("\\d{14,15}")

        /** Between off and on, seconds. */
        const val OFF = "${ShannonNv.PAUSE}1.5"
        const val ASK_WAIT_S = 3
        const val RADIO_WAIT_S = 5
        const val ATTACH_WAIT_S = 20
    }
}
