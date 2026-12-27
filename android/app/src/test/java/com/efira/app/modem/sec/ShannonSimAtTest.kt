package com.efira.app.modem.sec

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** Commands for one SIM over an AT channel that serves one at a time; the answers are an Exynos 5400's. */
class ShannonSimAtTest {
    /** A modem with two SIMs, [select] false without `+CSUS`. */
    private class Modem(var serves: Int = 1, val select: Boolean = true) {
        val imsi = mapOf(1 to "262021234567890", 2 to "262011234567890")
        val radio = mutableMapOf(1 to 1, 2 to 1)
        val attached = mutableMapOf(1 to 1, 2 to 1)
        val sent = ArrayList<String>()

        /** Commands the modem answers with an error, changing nothing. */
        var refuses = emptySet<String>()
        val at = ShannonSimAt { commands, _ -> commands.map(::answer) }

        private fun answer(command: String): ShannonNv.Answer {
            if (command.startsWith(ShannonNv.PAUSE)) return ShannonNv.Answer(emptyList())
            if (command in refuses || !select && "CSUS" in command) return ShannonNv.Answer(listOf("ERROR"))
            if (!command.endsWith("?") && command != "AT+CIMI") sent += "$serves:$command"
            return ShannonNv.Answer(
                when (command) {
                    "AT+CSUS?" -> listOf("+CSUS: $serves", "OK")
                    "AT+CIMI" -> listOf(imsi.getValue(serves), "OK")
                    "AT+CFUN?" -> listOf("+CFUN: ${radio[serves]}", "OK")
                    "AT+CGATT?" -> listOf("+CGATT:${attached[serves]}", "OK")
                    else -> {
                        val value = command.substringAfter('=').toInt()
                        when {
                            "CSUS" in command -> serves = value
                            "CFUN" in command -> radio[serves] = value
                            "CGATT" in command -> attached[serves] = value
                        }
                        // Reports of the modem's own may come before the answer.
                        listOf("IMS Registered", "OK")
                    }
                },
            )
        }
    }

    @Test
    fun theFirstSimNeedsNoTurn() {
        val modem = Modem()
        modem.at.cycleRadio(0, "26202")
        assertEquals(listOf("1:AT+CFUN=4", "1:AT+CFUN=1"), modem.sent)
    }

    @Test
    fun theChannelIsTurnedToTheOtherSimAndBack() {
        val modem = Modem()
        modem.at.cycleRadio(1, "26201")
        modem.at.reattach(1, "26201")
        assertEquals(listOf("2:AT+CFUN=4", "2:AT+CFUN=1", "2:AT+CGATT=0", "2:AT+CGATT=1"), modem.sent.filter { "CSUS" !in it })
        assertEquals(1, modem.serves)
        // Left on SIM 2 by someone else: turned for SIM 1 and left as found.
        val left = Modem(serves = 2)
        left.at.reattach(0, "26202")
        assertEquals(listOf("1:AT+CGATT=0", "1:AT+CGATT=1"), left.sent.filter { "CSUS" !in it })
        assertEquals(2, left.serves)
    }

    /** Runs [work], which must fail having sent nothing but turns of the channel. */
    private fun untouched(modem: Modem, work: () -> Unit) {
        assertThrows(IOException::class.java) { work() }
        assertTrue(modem.sent.toString(), modem.sent.all { "CSUS" in it })
        assertEquals(1, modem.serves)
    }

    @Test
    fun anotherSimsRadioIsNotTouched() {
        // The slots and the modem's numbers disagree.
        Modem().let { modem -> untouched(modem) { modem.at.cycleRadio(1, "26202") } }
        // The turn was refused, so the channel still answers for SIM 1.
        Modem().apply { refuses = setOf("AT+CSUS=2") }.let { modem -> untouched(modem) { modem.at.cycleRadio(1, "26201") } }
        // Android doesn't name the SIM's network.
        Modem().let { modem -> untouched(modem) { modem.at.cycleRadio(0, "") } }
        Modem().let { modem -> untouched(modem) { modem.at.reattach(0, null) } }
    }

    @Test
    fun withoutAChoiceOfSimTheChannelIsTheFirstOnes() {
        val modem = Modem(select = false)
        modem.at.cycleRadio(0, "26202")
        assertEquals(listOf("1:AT+CFUN=4", "1:AT+CFUN=1"), modem.sent)
        modem.sent.clear()
        untouched(modem) { modem.at.cycleRadio(1, "26201") }
    }

    @Test
    fun aRadioThatIsOffStaysOff() {
        // Airplane mode.
        val modem = Modem().apply { radio[1] = 4 }
        untouched(modem) { modem.at.cycleRadio(0, "26202") }
        untouched(modem) { modem.at.reattach(0, "26202") }
        assertEquals(4, modem.radio[1])
    }

    @Test
    fun aRadioNotSeenOnAgainIsAFailure() {
        val modem = Modem().apply { refuses = setOf("AT+CFUN=1") }
        assertThrows(IOException::class.java) { modem.at.cycleRadio(1, "26201") }
        // Turned back even then.
        assertEquals(1, modem.serves)
        val refused = Modem().apply { refuses = setOf("AT+CFUN=4") }
        assertThrows(IOException::class.java) { refused.at.cycleRadio(0, "26202") }
        assertEquals(1, refused.radio[1])
        assertThrows(IOException::class.java) { Modem().apply { refuses = setOf("AT+CGATT=1") }.at.reattach(0, "26202") }
        assertThrows(IOException::class.java) { Modem().apply { refuses = setOf("AT+CGATT=0") }.at.reattach(0, "26202") }
    }
}
