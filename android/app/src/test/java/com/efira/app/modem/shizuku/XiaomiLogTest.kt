package com.efira.app.modem.shizuku

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream

class XiaomiLogTest {
    /** Gives its bytes [step] at a time, as an archive does. */
    private class Slowly(private val bytes: ByteArray, private val step: Int) : InputStream() {
        private var at = 0
        override fun read(): Int = if (at < bytes.size) bytes[at++].toInt() and 0xFF else -1
        override fun read(into: ByteArray, from: Int, most: Int): Int {
            if (at >= bytes.size) return -1
            val n = minOf(step, most, bytes.size - at)
            bytes.copyInto(into, from, at, at + n)
            at += n
            return n
        }
    }

    @Test
    fun theRequestIsFoundWhereverItIsInTheCode() {
        val name = "DIAG_LOG_STATUS_SET"
        for (before in listOf(0, 1, 65_530, 65_536, 200_000)) {
            val code = ByteArray(before) { 'D'.code.toByte() } + name.toByteArray() + ByteArray(100)
            assertTrue("after $before", XiaomiLog.has(ByteArrayInputStream(code), name))
            assertTrue("after $before, in pieces", XiaomiLog.has(Slowly(code, 7), name))
        }
        assertFalse(XiaomiLog.has(ByteArrayInputStream("DIAG_LOG_STATUS_GET".toByteArray()), name))
        assertFalse(XiaomiLog.has(ByteArrayInputStream(ByteArray(0)), name))
    }

    @Test
    fun theReportIsACommandAShellTakes() {
        val shell = ProcessBuilder("sh", "-n", "-c", XiaomiLog.REPORT).redirectErrorStream(true).start()
        assertEquals("", shell.inputStream.bufferedReader().readText())
        assertEquals(0, shell.waitFor())
    }
}
