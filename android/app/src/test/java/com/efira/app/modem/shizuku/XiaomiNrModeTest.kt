package com.efira.app.modem.shizuku

import android.os.IBinder
import com.efira.app.modem.NrMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** A Xiaomi's 5G setting and Android's EN-DC switch as one NR mode. */
class XiaomiNrModeTest {
    /** The phone's settings, as its `settings` command keeps them. */
    private class Phone(vararg kept: Pair<String, String>) : Gate {
        val settings = hashMapOf(*kept)

        override val caller = SHELL_PACKAGE
        override fun binder(service: String): IBinder? = null
        override fun shell(command: String, timeoutMs: Long): String {
            val words = command.split(' ')
            val key = words[2] + "/" + words[3]
            when (words[1]) {
                "get" -> return settings[key] ?: "null"
                "put" -> settings[key] = words[4].trim('\'')
                "delete" -> settings.remove(key)
                else -> error(command)
            }
            return ""
        }
    }

    private class Notes : Memory {
        val kept = HashMap<String, String>()
        override fun get(key: String) = kept[key]
        override fun set(key: String, value: String?) {
            if (value == null) kept.remove(key) else kept[key] = value
        }

        override fun keys(): Set<String> = kept.keys
    }

    private val sim = Sim(0, 1)
    private val radio = FakeRadio()
    private val notes = Notes()
    private var told = 0

    /** The telephony service's own call; none unless a test gives it. */
    private var direct: ((Boolean, Int) -> Unit)? = null

    private fun mode(phone: Phone) = XiaomiNrMode(phone, radio, notes, direct, {}) { told++ }
    private fun state(setting: Int?, enDc: Boolean?) = XiaomiNrMode.told(setting, enDc).takeIf { it.text == null }?.mode

    @Test
    fun theThreeModes() {
        assertEquals(NrMode.BOTH, state(2, true))
        assertEquals(NrMode.BOTH, state(2, null))
        assertEquals(NrMode.SA, state(2, false))
        assertEquals(NrMode.NSA, state(1, true))
        // The older list's "Auto" does not let SA in either.
        assertEquals(NrMode.NSA, state(0, true))
    }

    @Test
    fun whatIsNoneOfThemIsNamed() {
        for ((setting, enDc) in listOf(-1 to true, null to true, 1 to false, null to false)) {
            assertNull(state(setting, enDc))
            assertNotNull(XiaomiNrMode.told(setting, enDc).text)
        }
        assertEquals(false, XiaomiNrMode.told(null, true).forced)
        assertTrue(XiaomiNrMode.told(null, false).forced)
        assertTrue(XiaomiNrMode.told(1, false).forced)
    }

    @Test
    fun eachModeIsReadBackAndTheClearedPhoneIsAsItWas() {
        val phone = Phone(SETTING to "-1")
        val mode = mode(phone)
        for (wanted in listOf(NrMode.NSA, NrMode.SA, NrMode.BOTH, NrMode.SA)) {
            mode.set(sim, 1, wanted, radio.dual)
            assertEquals(wanted, mode.read(sim, 1, radio.dual)?.takeIf { it.text == null }?.mode)
        }
        assertEquals(4, told)
        assertEquals("1", phone.settings[SHOWN])
        mode.clear(sim, 1, radio.dual)
        assertEquals(5, told)
        assertEquals(true, radio.dual)
        assertEquals(mapOf(SETTING to "-1"), phone.settings)
        assertTrue(notes.kept.isEmpty())
    }

    @Test
    fun theServiceIsToldAtOnceAndTheSettingsOnlyForThePhonesOwnChoice() {
        val given = ArrayList<Pair<Boolean, Int>>()
        for ((before, last) in listOf("2" to 0, "-1" to 1)) {
            given.clear()
            told = 0
            val phone = Phone(SETTING to before)
            // The phone app writes its own numbers.
            direct = { sa, slot ->
                given += sa to slot
                phone.settings[SETTING] = if (sa) "2" else "0"
            }
            val mode = mode(phone)
            for (wanted in listOf(NrMode.NSA, NrMode.BOTH, NrMode.NSA)) {
                mode.set(sim, 1, wanted, true)
                assertEquals(wanted, mode.read(sim, 1, true)?.mode)
            }
            assertEquals(listOf(false to 0, true to 0, false to 0), given)
            assertEquals(0, told)
            mode.clear(sim, 1, true)
            assertEquals(last, told)
            assertEquals(4 - last, given.size)
            assertEquals(mapOf(SETTING to before), phone.settings)
        }
    }

    @Test
    fun aCallThatDoesNothingIsNotTrustedNorRepeated() {
        for (call in listOf<(Boolean, Int) -> Unit>({ _, _ -> }, { _, _ -> throw IOException("no such call") })) {
            var made = 0
            told = 0
            direct = { sa, slot ->
                made++
                call(sa, slot)
            }
            val phone = Phone(SETTING to "2")
            val mode = mode(phone)
            mode.set(sim, 1, NrMode.NSA, true)
            assertEquals("1", phone.settings[SETTING])
            mode.set(sim, 1, NrMode.BOTH, true)
            assertEquals("2", phone.settings[SETTING])
            assertEquals(2, told)
            assertEquals(1, made)
        }
    }

    @Test
    fun aModeSetOutsideTheAppIsClearedToBoth() {
        val phone = Phone(SETTING to "1")
        val mode = mode(phone)
        mode.set(sim, 1, NrMode.SA, true)
        mode.clear(sim, 1, radio.dual)
        assertEquals(NrMode.BOTH, mode.read(sim, 1, radio.dual)?.mode)
        assertEquals("2", phone.settings[SETTING])
    }

    @Test
    fun withoutTheEnDcSwitchThereIsNoSaAlone() {
        val phone = Phone(SETTING to "2")
        val mode = mode(phone)
        assertEquals(listOf(NrMode.BOTH, NrMode.NSA), mode.offered(null))
        assertThrows(Refusal::class.java) { mode.set(sim, 1, NrMode.SA, null) }
        assertEquals(mapOf(SETTING to "2"), phone.settings)
        assertEquals(0, told)
    }

    @Test
    fun theOtherSimHasNoModeOfItsOwn() {
        val mode = mode(Phone(SETTING to "2"))
        assertNull(mode.read(Sim(1, 2), 1, true))
        assertThrows(Refusal::class.java) { mode.set(Sim(1, 2), 1, NrMode.NSA, true) }
    }

    @Test
    fun whatThePhoneWasNotToldIsPutBack() {
        val phone = Phone(SETTING to "2")
        val mode = XiaomiNrMode(phone, radio, notes) { throw IOException("no") }
        assertThrows(IOException::class.java) { mode.set(sim, 1, NrMode.NSA, true) }
        assertEquals(mapOf(SETTING to "2"), phone.settings)
        assertTrue(notes.kept.isEmpty())
    }

    private companion object {
        const val SETTING = "global/fiveg_network_mode"
        const val SHOWN = "system/5g_network_mode_selection_visiable"
    }
}
