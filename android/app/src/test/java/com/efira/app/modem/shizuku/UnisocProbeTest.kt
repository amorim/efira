package com.efira.app.modem.shizuku

import android.os.IBinder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/** The UNISOC debug-archive probe: shell sections and the readable tool service copy. */
class UnisocProbeTest {
    private class FakeGate(private val answer: (String) -> String) : Gate {
        val commands = ArrayList<String>()
        override fun binder(service: String): IBinder? = null
        override fun shell(command: String, timeoutMs: Long): String {
            commands += command
            return answer(command)
        }
        override val caller: String get() = SHELL_PACKAGE
    }

    @Test
    fun readsServicesSocketsAndCopiesTheToolService() {
        val binary = "ELF-test".toByteArray()
        val gate = FakeGate { command ->
            when {
                command.contains("| base64") -> Base64.getEncoder().encodeToString(binary)
                command.contains("service list") -> "Found 1 services:\n0 irit: []"
                command.contains("/proc/net/unix") -> "Num RefCount\n0 @hidl_common_socket"
                else -> "ok"
            }
        }
        val result = UnisocProbe(gate).run()
        assertTrue("== Services" in result.text)
        assertTrue("Found 1 services" in result.text)
        assertTrue("@hidl_common_socket" in result.text)
        assertTrue("Copied tool_service: ${binary.size} B" in result.text)
        assertArrayEquals(binary, result.files["unisoc-tool_service.bin"])
        assertTrue(gate.commands.any { "service list" in it })
        assertTrue(gate.commands.any { "/proc/net/unix" in it })
        assertTrue(gate.commands.any { "lshal" in it })
    }

    @Test
    fun anUnreadableToolServiceIsNotedAndNoEmptyFileKept() {
        val gate = FakeGate { command -> if (command.contains("| base64")) "" else "ok" }
        val result = UnisocProbe(gate).run()
        assertTrue("tool_service not readable" in result.text)
        assertFalse(result.files.containsKey("unisoc-tool_service.bin"))
    }
}
