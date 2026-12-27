package com.efira.app.modem.shizuku

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.io.File

/** Restoring the allowed network types when a capability refresh run was killed. */
class RadioGuardTest {
    private fun maskOf(bits: String): Long = bits.fold(0L) { mask, c -> (mask shl 1) or if (c == '1') 1L else 0L }

    @Test
    fun theMaskIsWrittenForCmdAndRestoredAfterAGoneRun() {
        val folder = File.createTempFile("radio", "").apply { delete(); mkdir() }
        val calls = File(folder, "calls")
        val cmd = File(folder, "cmd").apply { writeText("#!/bin/sh\necho \"$@\" >> $calls\n"); setExecutable(true) }
        val mark = File(folder, "mark")
        val bits = "10001101001110000111"
        val mask = maskOf(bits)
        assertEquals(bits, RadioGuard.bitString(mask))
        fun run(script: String) = assertEquals(0, ProcessBuilder("/bin/sh", "-c", script).start().waitFor())

        val gone = RadioGuard(mark.path, 99_999_999, slot = 0, command = cmd.path)
        run(gone.arm(mask))
        assertEquals(listOf("99999999", "0 $bits"), mark.readLines())

        // A previous run that no longer exists: its mask goes back and the mark clears.
        run(RadioGuard(mark.path, 5, slot = 0, command = cmd.path).recover())
        assertEquals("phone set-allowed-network-types-for-users -s 0 $bits", calls.readText().trim())
        assertFalse(mark.exists())

        // Asked before another change: what a run now gone left goes back first.
        fun said(script: String) = ProcessBuilder("/bin/sh", "-c", script).start().inputStream.bufferedReader().readText().trim()
        val next = RadioGuard(mark.path, 5, slot = 0, command = cmd.path)
        assertEquals(RadioGuard.FREE, said(next.busy()))
        calls.delete()
        run(gone.arm(mask))
        assertEquals(RadioGuard.FREE, said(next.busy()))
        assertFalse(mark.exists())
        assertEquals("phone set-allowed-network-types-for-users -s 0 $bits", calls.readText().trim())

        // A normal restore disarms the waiter; without a mark recover does nothing.
        run(gone.arm(mask))
        run(gone.disarm())
        assertFalse(mark.exists())
        run(RadioGuard(mark.path, 5, slot = 0, command = cmd.path).recover())
        assertEquals(1, calls.readLines().size)
        folder.deleteRecursively()
    }
}
