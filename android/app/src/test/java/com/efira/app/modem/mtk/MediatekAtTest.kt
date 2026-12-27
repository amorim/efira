package com.efira.app.modem.mtk

import com.efira.app.modem.BandFamily
import com.efira.app.modem.ForcingCommand
import com.efira.app.modem.Rat
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** AT commands the app builds, and answers in MediaTek's documented formats. */
class MediatekAtTest {
    @Test
    fun technologiesAreBitsLessOne() {
        assertEquals("AT+ERAT=3,0", MediatekAt.erat(setOf(Rat.LTE)))
        assertEquals("AT+ERAT=6,4", MediatekAt.erat(setOf(Rat.GSM, Rat.WCDMA, Rat.LTE)))
        assertEquals("AT+ERAT=19,128", MediatekAt.erat(setOf(Rat.LTE, Rat.NR)))
        assertEquals("AT+ERAT=22,128", MediatekAt.erat(setOf(Rat.GSM, Rat.WCDMA, Rat.LTE, Rat.NR)))
        assertEquals("AT+ERAT=2,0", MediatekAt.erat(setOf(Rat.GSM, Rat.WCDMA)))
        assertEquals(setOf(Rat.LTE, Rat.NR), MediatekAt.technologies("+ERAT: 19,0,19,0"))
        assertEquals(setOf(Rat.GSM, Rat.WCDMA, Rat.LTE), MediatekAt.technologies("+ERAT: 6"))
        assertNull(MediatekAt.technologies("OK"))
    }

    @Test
    fun extendedBandsAreWordsOfHex() {
        // B1, B3, B7, B20 → word 1 = bits 0, 2, 6, 19.
        assertEquals("000800450000000000000000", MediatekAt.hex(setOf(1, 3, 7, 20)))
        // n78 = bit 77 → word 3, bit 13; at least three words are always written.
        assertEquals("000000000000000000002000", MediatekAt.hex(setOf(78)))
        assertEquals(setOf(1, 3, 7, 20), MediatekAt.bandsOfHex("000800450000000000000000"))
        val bands = mapOf(
            BandFamily.GSM to setOf(900, 1800),
            BandFamily.WCDMA to setOf(1, 8),
            BandFamily.LTE to setOf(1, 3, 7, 20),
            BandFamily.NR to setOf(1, 78),
        )
        val command = MediatekAt.bandCommand(bands, extended = true)
        assertEquals("AT+EPBSEH=\"0000000A\",\"00000081\",\"000800450000000000000000\",\"000000010000000000002000\"", command)
        assertEquals(bands, MediatekAt.bands("+EPBSEH: " + command.substringAfter('='), extended = true))
    }

    @Test
    fun wordsAreWholeAndAsManyAsTheBandsTake() {
        // n104 is in the fourth word, which is written whole.
        assertEquals("000000000000000000002000" + "00000080", MediatekAt.hex(setOf(78, 104)))
        // mmWave bands are past eight words: n257, n258, n260, n261 are in the ninth.
        val mmWave = "000000000000000000002000" + "0".repeat(40) + "0000001B"
        assertEquals(mmWave, MediatekAt.hex(setOf(78, 257, 258, 260, 261)))
        assertEquals(setOf(78, 257, 258, 260, 261), MediatekAt.bandsOfHex(mmWave))
        // Older format, with single zero digits dropped.
        assertEquals(setOf(78, 105), MediatekAt.bandsOfHex("000000000000000000002000" + "000001"))
    }

    @Test
    fun oldBandsAreDecimal() {
        val command = MediatekAt.bandCommand(mapOf(BandFamily.GSM to setOf(850, 1900), BandFamily.WCDMA to setOf(1), BandFamily.LTE to setOf(3, 38, 40)), extended = false)
        assertEquals("AT+EPBSE=144,1,4,160", command)
        assertEquals(setOf(3, 38, 40), MediatekAt.bands("+EPBSE: 144,1,4,160", extended = false)?.get(BandFamily.LTE))
    }

    @Test
    fun cellLocks() {
        assertEquals("AT+EMMCHLCK=1,7,0,1300,429,3", MediatekAt.lock(MediatekAt.ACT_LTE, 1300, 429))
        // Whole-channel lock that also holds when connected: cell −1; without the mode, just the channel.
        assertEquals("AT+EMMCHLCK=1,7,0,6400,-1,3", MediatekAt.lock(MediatekAt.ACT_LTE, 6400, null))
        assertEquals("AT+EMMCHLCK=1,7,0,6400", MediatekAt.lock(MediatekAt.ACT_LTE, 6400, null, mode = null))
        assertEquals("AT+EMMCHLCK=1,7,0,1300,429", MediatekAt.lock(MediatekAt.ACT_LTE, 1300, 429, mode = null))
        assertEquals("AT+EMMCHLCK=1,11,0,627264,201,3", MediatekAt.lock(MediatekAt.ACT_NR, 627264, 201))
        assertEquals(Triple(7, 1300, 429), MediatekAt.lockOf("+EMMCHLCK: 1,7,0,1300,429,3"))
        assertEquals(3, MediatekAt.lockModeOf("+EMMCHLCK: 1,7,0,1300,429,3"))
        assertNull(MediatekAt.lockModeOf("+EMMCHLCK: 1,7,0,1300,429"))
        // A whole-channel lock is read back with an invalid cell.
        assertEquals(Triple(7, 6400, -1), MediatekAt.lockOf("+EMMCHLCK: 1,7,0,6400,-1,3"))
        assertEquals(Triple(7, 6400, -1), MediatekAt.lockOf("+EMMCHLCK: 1,7,0,6400,65535,3"))
        assertNull(MediatekAt.lockOf("+EMMCHLCK: 0"))
        assertNull(MediatekAt.lockModeOf("+EMMCHLCK: 0"))
    }

    /**
     * The `+ERAT?` preference is kept while the new set still contains its RAT: on a Helio A22 a "6,4" turned into a
     * bare "6" (preference 0) stays on GSM after the next reselection.
     */
    @Test
    fun preferenceIsKept() {
        assertEquals(4, MediatekAt.preferred("+ERAT: 7,0,6,4"))
        assertNull(MediatekAt.preferred("+ERAT: 6"))
        assertEquals("AT+ERAT=6,4", MediatekAt.erat(setOf(Rat.GSM, Rat.WCDMA, Rat.LTE), current = 4))
        assertEquals("AT+ERAT=2,2", MediatekAt.erat(setOf(Rat.GSM, Rat.WCDMA), current = 2))
        // Preferred RAT removed: LTE if LTE remains with an older RAT, none for a single RAT.
        assertEquals("AT+ERAT=4,4", MediatekAt.erat(setOf(Rat.GSM, Rat.LTE), current = 2))
        assertEquals("AT+ERAT=3,0", MediatekAt.erat(setOf(Rat.LTE), current = 4))
    }

    @Test
    fun oemAnswersAreTakenApart() {
        assertEquals("+ERAT: 7,0,6,4", MediatekForcing.answerOf("AT+ERAT?", "+ERAT: 7,0,6,4\r\n\r\nOK\r\n"))
        assertEquals("", MediatekForcing.answerOf("AT+ERAT=6,4", "OK"))
        val refused = runCatching { MediatekForcing.answerOf("AT+EPBSEH=?", "+CME ERROR: 100") }.exceptionOrNull()
        assertEquals("AT+EPBSEH=?: +CME ERROR: 100", refused?.message)
    }

    /** Answers from a Helio A22 (MT6761, LR12A modem). */
    @Test
    fun helioA22Answers() {
        assertEquals(setOf(Rat.GSM, Rat.WCDMA, Rat.LTE), MediatekAt.technologies("\n+ERAT: 7,0,6,4\n"))
        val bands = MediatekAt.bands("+EPBSE: 154,147,524511,160,0,0,0,0,0,0", extended = false)!!
        assertEquals(setOf(850, 900, 1800, 1900), bands[BandFamily.GSM])
        assertEquals(setOf(1, 2, 5, 8), bands[BandFamily.WCDMA])
        assertEquals(setOf(1, 2, 3, 4, 5, 7, 8, 20, 38, 40), bands[BandFamily.LTE])
        assertEquals(setOf(0, 2, 7), MediatekAt.lockActs("+EMMCHLCK: (0-1),(0,2,7),(0,1),(0-46589),(0-511)"))
        assertEquals(Triple(7, 1300, 429), MediatekAt.lockOf("+EMMCHLCK: 1,7,0,1300,429"))
    }

    @Test
    fun aLockRefusedWithItsModeGoesOnceMoreWithout() {
        val sent = ArrayList<String>()
        // A modem that doesn't report its lock format and rejects a lock mode after the cell (possibly a Helio A22).
        val forcing = MediatekForcing { command ->
            sent += command
            when {
                command == "AT+EMMCHLCK=?" -> throw IOException("$command: ERROR")
                command.startsWith("AT+EMMCHLCK=1,") && command.endsWith(",3") -> throw IOException("$command: +CME ERROR: 50")
                else -> ""
            }
        }
        forcing.apply(ForcingCommand.LockCells(1300, listOf(429)))
        assertEquals(listOf("AT+EMMCHLCK=?", "AT+EMMCHLCK=1,7,0,1300,429,3", "AT+EMMCHLCK=1,7,0,1300,429"), sent)
        // The accepted format is used from then on.
        sent.clear()
        forcing.apply(ForcingCommand.LockCells(1300, listOf(430)))
        assertEquals(listOf("AT+EMMCHLCK=1,7,0,1300,430"), sent)
        // A whole channel is tried with the mode (cell −1), then alone; refusing both is a failure.
        val tried = ArrayList<String>()
        val refusing = MediatekForcing { command -> tried += command; if (command.startsWith("AT+EMMCHLCK=1,")) throw IOException("$command: ERROR") else "" }
        assertEquals("AT+EMMCHLCK=1,7,0,1300: ERROR", runCatching { refusing.apply(ForcingCommand.LockCells(1300, emptyList())) }.exceptionOrNull()?.message)
        assertEquals(listOf("AT+EMMCHLCK=1,7,0,1300,-1,3", "AT+EMMCHLCK=1,7,0,1300"), tried.filter { it.startsWith("AT+EMMCHLCK=1,") })
    }

    /** A modem that takes [answers] in turn for `AT+CGATT=…` (null: OK) and says whether it is [attached]. */
    private class Packet(var attached: Boolean?, vararg answers: String?) {
        private val left = ArrayDeque(answers.toList())
        val sent = ArrayList<String>()

        fun ask(command: String): String {
            if (command == "AT+CGATT?") return "+CGATT: ${if (attached ?: throw java.io.IOException("no answer")) 1 else 0}"
            sent += command
            left.removeFirstOrNull()?.let { throw java.io.IOException(it) }
            return ""
        }
    }

    @Test
    fun reattachesPacketData() {
        val fine = Packet(attached = false)
        assertNull(MediatekAt.reattach(fine::ask))
        assertEquals(listOf("AT+CGATT=0", "AT+CGATT=1"), fine.sent)
        // Refused at once: the SIM never left.
        val refused = Packet(attached = true, "+CME ERROR: 100")
        assertEquals("the detach: +CME ERROR: 100", MediatekAt.reattach(refused::ask))
        assertEquals(listOf("AT+CGATT=0"), refused.sent)
        // No answer to the detach, nor to what it did: attached anyway.
        val silent = Packet(attached = null, "no final answer")
        assertNull(MediatekAt.reattach(silent::ask))
        assertEquals(listOf("AT+CGATT=0", "AT+CGATT=1"), silent.sent)
        // The network refuses the SIM's data.
        val barred = Packet(attached = false, null, "+CME ERROR: 107", "+CME ERROR: 107", "+CME ERROR: 107")
        assertEquals("detached, but the attach after it: +CME ERROR: 107", MediatekAt.reattach(barred::ask))
        assertEquals(4, barred.sent.size)
    }
}
