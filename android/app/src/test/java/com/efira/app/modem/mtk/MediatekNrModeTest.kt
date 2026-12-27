package com.efira.app.modem.mtk

import com.efira.app.modem.BandFamily
import com.efira.app.modem.ForcingCommand
import com.efira.app.modem.NrMode
import com.efira.app.modem.Rat
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** The NR mode and the phone's own bands against a fake modem with an MT6899's answers. */
class MediatekNrModeTest {
    private class Dimensity {
        val sent = ArrayList<String>()

        /** B71 is among the modem's bands and off by the phone's own choice. */
        val hardware = "0A0E00DF000083A000000042"
        val nr = "0A0800D7000081A000003042"
        var lte = "0A0E00DF000083A000000002"
        var nrNow = nr
        var options: Int? = 7
        var takesOptions = true

        fun answer(command: String): String {
            sent += command
            return when {
                command == "AT+EPBSEH=?" -> "+EPBSEH: \"0000009a\",\"000400bb\",\"$hardware\",\"$nr\""
                command == "AT+EPBSEH?" -> "+EPBSEH: \"0000009a\",\"000400bb\",\"$lte\",\"$nrNow\",\"080800D5000001A000003042\""
                command.startsWith("AT+EPBSEH=") -> "".also {
                    val fields = command.substringAfter('=').split(',').map { it.trim('"') }
                    lte = fields[2]
                    nrNow = fields[3]
                }
                command == "AT+ERAT?" -> "+ERAT: 11,0,22,128,0"
                command == "AT+EMMCHLCK?" -> "+EMMCHLCK: 0"
                command == "AT+EMMCHLCK=?" -> "+EMMCHLCK: (0-3),(0,2,7,11),(0,1),(0-2279165),(0-1007)"
                command == "AT+ECASW?" -> "+ECASW: 1"
                command == "AT+E5GOPT?" -> options?.let { "+E5GOPT: $it" } ?: throw IOException("$command: ERROR")
                command.startsWith("AT+E5GOPT=") -> "".also { if (takesOptions) options = command.substringAfter('=').toInt() }
                else -> ""
            }
        }
    }

    private val store = HashMap<String, String>()
    private val kept = object : TensorBands.Kept {
        override fun get(key: String): String? = store[key]
        override fun set(key: String, value: String?) {
            if (value == null) store.remove(key) else store[key] = value
        }
    }

    private fun forcing(modem: Dimensity) = MediatekForcing(kept = kept, scope = { "sub1" }, at = modem::answer)

    @Test
    fun theModeIsSetAndReadBack() {
        val modem = Dimensity()
        val forcing = forcing(modem)
        val start = forcing.read()
        assertEquals(NrMode.BOTH, start.nrMode)
        assertTrue(start.nrModeSettable)
        assertFalse(start.modeForced)
        forcing.apply(ForcingCommand.Mode(NrMode.NSA))
        assertTrue("AT+E5GOPT=5" in modem.sent)
        // Kept across a restart of the app, as the modem keeps the mode.
        val state = forcing(modem).read()
        assertEquals(NrMode.NSA, state.nrMode)
        assertTrue(state.modeForced)
        assertTrue(state.any)
        forcing.apply(ForcingCommand.Mode(NrMode.SA))
        assertEquals(3, modem.options)
        forcing(modem).apply(ForcingCommand.ClearAll(forcing.read()))
        assertEquals(7, modem.options)
        assertFalse(forcing.read().any)
    }

    /** Some phones hold a SIM to NSA by themselves: that is no forcing, and «Clear all» gives back that. */
    @Test
    fun thePhonesOwnModeComesBack() {
        val modem = Dimensity().apply { options = 5 }
        val forcing = forcing(modem)
        assertFalse(forcing.read().modeForced)
        forcing.apply(ForcingCommand.Mode(NrMode.BOTH))
        assertTrue(forcing.read().modeForced)
        forcing.apply(ForcingCommand.ClearAll(forcing.read()))
        assertEquals(5, modem.options)
        // NR switched off altogether has no mode of ours.
        modem.options = 1
        assertEquals("Off", forcing.read().modeLabel)
    }

    @Test
    fun aModemWithoutTheOptionOffersNoMode() {
        val modem = Dimensity().apply { options = null }
        val forcing = forcing(modem)
        val state = forcing.read()
        assertFalse(state.nrModeSettable)
        assertFalse(state.modeForced)
        assertThrows(IOException::class.java) { forcing.apply(ForcingCommand.Mode(NrMode.NSA)) }
        assertTrue(modem.sent.none { it.startsWith("AT+E5GOPT=") })
        // One that takes the command and changes nothing is not believed.
        val deaf = Dimensity().apply { takesOptions = false }
        val refused = assertThrows(IOException::class.java) { forcing(deaf).apply(ForcingCommand.Mode(NrMode.NSA)) }
        assertEquals("MediaTek: the modem took the NR mode and still says SA+NSA", refused.message)
        assertTrue(store.isEmpty())
    }

    /** The bands a phone leaves out by itself are named, and are no lock. */
    @Test
    fun aBandThePhoneLeavesOutIsNoLock() {
        val modem = Dimensity()
        val forcing = forcing(modem)
        val state = forcing.read()
        assertFalse(state.forced(BandFamily.LTE))
        assertFalse(state.any)
        assertEquals(mapOf(BandFamily.LTE to setOf(71)), state.off)
        assertEquals("", state.summary())
        val own = state.open(BandFamily.LTE)
        // A lock from here is one, a single band less too; released, the phone's own list is back.
        forcing.apply(ForcingCommand.Bands(BandFamily.LTE, own - 7))
        val less = forcing(modem).read()
        assertTrue(less.forced(BandFamily.LTE))
        assertNull(less.off[BandFamily.LTE])
        forcing.apply(ForcingCommand.Bands(BandFamily.LTE, setOf(3)))
        assertEquals(own, forcing.read().open(BandFamily.LTE))
        forcing.apply(ForcingCommand.Bands(BandFamily.LTE, own))
        assertFalse(forcing.read().any)
        assertTrue(store.isEmpty())
    }

    /** «Clear all» opens every band of the modem; the phone may then leave out its own again, at its next start. */
    @Test
    fun theListThePhonePutsBackIsItsOwn() {
        val modem = Dimensity()
        val forcing = forcing(modem)
        forcing.apply(ForcingCommand.ClearAll(forcing.read()))
        assertEquals(modem.hardware, modem.lte)
        assertEquals(emptyMap<BandFamily, Set<Int>>(), forcing.read().off)
        forcing.apply(ForcingCommand.Bands(BandFamily.LTE, setOf(3)))
        assertTrue(forcing.read().forced(BandFamily.LTE))
        modem.lte = "0A0E00DF000083A000000002"
        assertFalse(forcing.read().any)
        // A few bands left by another program are a lock all the same.
        modem.lte = "000000040000000000000000"
        assertTrue(forcing.read().forced(BandFamily.LTE))
    }

    @Test
    fun aModeAllowsItsPrimaryCell() {
        assertTrue(NrMode.SA.allows(Rat.NR))
        assertFalse(NrMode.SA.allows(Rat.LTE))
        assertTrue(NrMode.NSA.allows(Rat.LTE))
        assertFalse(NrMode.NSA.allows(Rat.NR))
        // Both: a SIM left on LTE by NSA is not to be cut off for SA.
        assertTrue(NrMode.BOTH.allows(Rat.NR))
        assertTrue(NrMode.BOTH.allows(Rat.LTE))
    }
}
