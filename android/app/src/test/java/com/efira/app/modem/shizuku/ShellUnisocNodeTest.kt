package com.efira.app.modem.shizuku

import android.content.ContextWrapper
import com.efira.app.modem.log.DiagRecord
import com.efira.app.modem.qc.RootFailure
import com.efira.app.modem.unisoc.UnisocNodeLogTest.Companion.block
import com.efira.app.modem.unisoc.UnisocNodeLogTest.Companion.entry
import com.efira.app.modem.unisoc.UnisocNodeLogTest.Companion.version
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.Collections

/** Root's reading of the modem's own log node, and when the files of the phone's logger are followed instead. */
class ShellUnisocNodeTest {
    @get:org.junit.Rule
    val limit: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(40)

    /** Read while the reading still adds to it. */
    private val commands: MutableList<String> = java.util.concurrent.CopyOnWriteArrayList()

    /** The phone's logger: [on] by its owner, or not; it never makes a file. */
    private inner class Phone(@Volatile var on: Boolean = false, val logger: Boolean = true) : ShellRunner {
        override val available = true

        override suspend fun run(command: String): String {
            commands += command
            return when {
                "cplogctl /system/bin" in command -> if (logger) "/vendor/bin/cplogctl" else throw IOException("ended with 1")
                command.startsWith("/vendor/bin/cplogctl state modem") -> if (on) "modem: on" else "modem: off"
                command.startsWith("/vendor/bin/cplogctl setlog modem stor") -> "OK"
                else -> ""
            }
        }

        override fun start(command: Array<String>): Running = throw IOException("no file to follow")
    }

    private class Node(vararg first: ByteArray, val refusal: IOException? = null) : UnisocNode {
        val waiting = ArrayDeque(first.toList())
        @Volatile var opened = 0
        @Volatile var closed = 0
        override val more: Boolean get() = synchronized(waiting) { waiting.isNotEmpty() }

        override fun open(): String {
            refusal?.let { throw it }
            opened++
            return "/dev/slog_nr"
        }

        override fun take(): ByteArray = synchronized(waiting) { waiting.removeFirstOrNull() } ?: ByteArray(0)

        override fun close() {
            closed++
        }
    }

    private val context = object : ContextWrapper(null) {
        override fun getPackageName() = "test"
    }

    private fun until(met: () -> Boolean) = runBlocking { withTimeout(20_000) { while (!met()) delay(10) } }

    private fun reading(log: ShellUnisocLog, block: () -> Unit) = runBlocking {
        val job = CoroutineScope(Dispatchers.IO).launch { log.run() }
        try {
            block()
        } finally {
            job.cancelAndJoin()
        }
    }

    private val switchedOn get() = commands.any { "setlog modem stor" in it || "setlog modem on" in it }

    @Test
    fun theNodeIsReadWithoutTheLogger() {
        val node = Node(version, block(1_000) + block(1_010, 0xF5), block(1_100))
        val raw = Collections.synchronizedList(ArrayList<DiagRecord>())
        val log = ShellUnisocLog(context, Phone(), {}, rawDiag = { 1 }, onDiag = { raw += it }, node = node, pid = 1)
        reading(log) {
            until { log.live && log.records == 0L && !node.more }
            assertEquals("/dev/slog_nr", log.logFile)
            assertTrue(log.status!!.startsWith("UNISOC log: following /dev/slog_nr"))
        }
        assertFalse(switchedOn)
        assertEquals(1, node.opened)
        assertEquals(1, node.closed)
        assertFalse(log.live)
        // The standard raw stream leaves the physical layer's trace points out.
        fun unstamped(entries: ByteArray) = UnisocEntries.frames(entries)
        assertArrayEquals(version + block(1_000) + block(1_100), raw.map { unstamped(it.entries) }.fold(ByteArray(0), ByteArray::plus))
    }

    @Test
    fun withoutTheLoggersToolTheNodeIsReadToo() {
        val node = Node(block(1_000))
        val log = ShellUnisocLog(context, Phone(logger = false), {}, node = node, pid = 1)
        reading(log) { until { log.live } }
    }

    @Test
    fun anOwnersLoggerKeepsTheNode() {
        val node = Node(block(1_000))
        val log = ShellUnisocLog(context, Phone(on = true), {}, node = node, pid = 1)
        reading(log) { until { log.status != null } }
        assertEquals(0, node.opened)
        // Its files are followed as they are, and it is left on.
        assertFalse(commands.any { "setlog" in it && "for m in" !in it })
    }

    @Test
    fun aNodeThatIsRefusedLeavesTheFiles() {
        val log = ShellUnisocLog(context, Phone(), {}, node = Node(refusal = IOException("slog_nr in use by slogmodem")), pid = 1)
        reading(log) { until { switchedOn } }
    }

    /** Another app's helper has the node: the phone's logger would take the log from it. */
    @Test
    fun anotherAppsNodeIsLeftAlone() {
        val log = ShellUnisocLog(context, Phone(), {}, node = Node(refusal = RootFailure(RootFailure.Reason.BUSY, "another app reads the modem")), pid = 1)
        reading(log) { until { log.status == "UNISOC log: another app reads the modem" } }
        assertFalse(switchedOn)
    }

    @Test
    fun withoutANodeTheLoggerIsUsedAsBefore() {
        val log = ShellUnisocLog(context, Phone(), {}, pid = 1)
        reading(log) { until { switchedOn } }
    }

    private object UnisocEntries {
        fun frames(entries: ByteArray): ByteArray {
            var at = 0
            var out = ByteArray(0)
            while (at < entries.size) {
                val length = java.nio.ByteBuffer.wrap(entries, at + 10, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int
                out += entries.copyOfRange(at + entry(ByteArray(0)).size, at + 14 + length)
                at += 14 + length
            }
            return out
        }
    }
}
