package com.efira.app.modem.shizuku

import android.os.IBinder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** UNISOC AT through the shell bridge beside the Binder radio tools ([OemAt]). */
class OemAtTest {
    private class NoServices : Gate {
        override fun binder(service: String): IBinder? = null
        override fun shell(command: String, timeoutMs: Long): String = ""
        override val caller: String get() = SHELL_PACKAGE
    }

    @Test
    fun atGoesThroughTheLogServiceBridgeAndKeepsItsLines() {
        val sent = ArrayList<Pair<Int, String>>()
        val bridge = UnisocAtBridge { slot, command ->
            sent += slot to command
            if (command == "AT") "\r\nOK\r\n" else "\r\n+SPENGMD: 3-1850\r\n\r\nOK\r\n"
        }
        val at = OemAt(NoServices(), mediatek = false, subscription = { -1 }, unisocShell = bridge)
        assertTrue(at.available)
        assertEquals("log_service.sendAt", at.name)
        assertTrue(at.namesSim)
        assertEquals(listOf(0 to "AT"), sent)

        assertEquals("+SPENGMD: 3-1850\nOK", at.send(1, "AT+SPENGMD=0,6,0"))
        assertEquals(listOf(0 to "AT", 1 to "AT+SPENGMD=0,6,0"), sent)
    }

    @Test
    fun aBridgeThatRefusesAtIsNotKept() {
        val logs = ArrayList<String>()
        val at = OemAt(NoServices(), mediatek = false, subscription = { -1 }, log = { logs += it }, unisocShell = UnisocAtBridge { _, _ -> "ERROR" })
        assertFalse(at.available)
        assertTrue(logs.any { "log_service.sendAt" in it && "ERROR" in it })
        assertTrue(runCatching { at.send(0, "AT") }.exceptionOrNull() is IOException)
    }

    @Test
    fun unisocVendorServicesAreLookedUpAsTheShell() {
        val found = ArrayList<String>()
        val gate = object : Gate {
            override fun binder(service: String): IBinder? = null
            override fun found(service: String): IBinder? {
                found += service
                return null
            }
            override fun shell(command: String, timeoutMs: Long): String =
                "Found 1 services:\n384\tvendor.sprd.hardware.tool.IToolControl/default: []"
            override val caller: String get() = SHELL_PACKAGE
        }
        val logs = ArrayList<String>()
        val at = OemAt(gate, mediatek = false, subscription = { -1 }, log = { logs += it })
        assertFalse(at.available)
        assertTrue("vendor.sprd.hardware.tool.IToolControl/default" in found)
        assertTrue(logs.any { "vendor.sprd.hardware.tool.IToolControl/default" in it && "not found" in it })
    }

    @Test
    fun vendorTelephonyAndExtRadioAreLookedUpAsTheShell() {
        val found = ArrayList<String>()
        val gate = object : Gate {
            override fun binder(service: String): IBinder? = null
            override fun found(service: String): IBinder? {
                found += service
                return null
            }
            override fun shell(command: String, timeoutMs: Long): String =
                "Found 2 services:\n17\tVendorTelephonyService: [com.android.vts.IVendorTelephony]\n404\tvendor.unisoc.hardware.radio.modem.IExtRadioModem/slot2: []"
            override val caller: String get() = SHELL_PACKAGE
        }
        val at = OemAt(gate, mediatek = false, subscription = { -1 })
        assertFalse(at.available)
        assertTrue("VendorTelephonyService" in found)
        assertTrue("vendor.unisoc.hardware.radio.modem.IExtRadioModem/slot2" in found)
    }
}
