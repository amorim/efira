package com.efira.app.modem.qc

import com.efira.app.modem.shizuku.Running
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Collections

/** Long commands in shells kept open ([RootStreams]), on this machine's `sh` in place of `su`. */
class RootStreamsTest {
    @get:org.junit.Rule
    val limit: org.junit.rules.Timeout = org.junit.rules.Timeout.seconds(30)

    private val opened = Collections.synchronizedList(ArrayList<Process>())
    private val streams = RootStreams(
        { ProcessBuilder("sh", "-c", "exec sh 2>/dev/null").start().also { opened += it } },
        { pid -> ProcessBuilder("kill", pid).start().waitFor() },
    )

    @After
    fun end() {
        streams.close()
        opened.forEach { it.destroy() }
    }

    private fun start(vararg words: String) = streams.start(arrayOf(*words))

    private fun until(what: String, met: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!met()) {
            check(System.currentTimeMillis() < end) { what }
            Thread.sleep(10)
        }
    }

    @Test
    fun bytesComeAsTheyAre() {
        val file = File.createTempFile("stream", ".bin")
        // Every byte value, line breaks and beginnings of a mark among them, over more than one buffer.
        val bytes = ByteArray(300_000) { ((it * 31) xor (it shr 7)).toByte() } + "\nefira-end-\nefira-end-1\nefi".toByteArray()
        file.writeBytes(bytes)
        repeat(3) { assertArrayEquals(bytes, start("cat", file.path).output.readBytes()) }
        assertEquals(1, opened.size)
        file.delete()
    }

    @Test
    fun aCommandThatEndsIsOver() {
        val run = start("sh", "-c", "printf 'no line break'")
        assertEquals("no line break", String(run.output.readBytes()))
        assertFalse(run.alive)
        assertEquals("", String(start("true").output.readBytes()))
        assertEquals("", String(start("no-such-command").output.readBytes()))
        assertEquals(1, opened.size)
    }

    @Test
    fun aFileIsFollowedAndTheNextInTheSameShell() {
        fun followed(run: Running, file: File, text: String) {
            file.appendText(text)
            val got = ByteArray(text.length)
            var n = 0
            while (n < got.size) n += run.output.read(got, n, got.size - n)
            assertEquals(text, String(got))
        }
        repeat(4) { round ->
            val file = File.createTempFile("follow", ".log")
            val run = start("tail", "-c", "+1", "-f", file.path)
            followed(run, file, "first $round\n")
            followed(run, file, "second $round")
            assertTrue(run.alive)
            run.stop()
            until("the command ends") { !run.alive }
            assertEquals(-1, run.output.read())
            file.delete()
        }
        // The shell of one that was stopped may be read out a moment later than the next begins.
        assertTrue(opened.size <= 2)
    }

    @Test
    fun oneNeverReadEndsToo() {
        val run = start("sh", "-c", "while :; do echo endless; done")
        run.stop()
        until("the command ends") { !run.alive }
        until("its shell is free") { runCatching { String(start("echo", "next").output.readBytes()) == "next\n" }.getOrDefault(false) && opened.size <= 2 }
    }

    /** A loop of pipelines, told to end in the middle of one: nothing of it may come into the shell's next command. */
    @Test
    fun aLoopEndsAfterItsPipeline() {
        repeat(4) {
            val run = start("sh", "-c", "trap exit TERM; while true; do echo begun; (sleep 0.2; echo late) | grep late; done")
            val lines = run.output.bufferedReader()
            assertEquals("begun", lines.readLine())
            run.stop()
            until("the loop ends") { !run.alive }
            Thread.sleep(300)
            assertEquals("next\n", String(start("echo", "next").output.readBytes()))
        }
        assertEquals(1, opened.size)
    }

    @Test
    fun twoAtATimeHaveAShellEach() {
        val one = start("cat", "/dev/zero")
        val other = start("echo", "beside")
        assertEquals("beside\n", String(other.output.readBytes()))
        assertEquals(0, one.output.read())
        assertEquals(2, opened.size)
        one.stop()
    }

    @Test
    fun aShellThatIsGoneIsReplaced() {
        assertEquals("a\n", String(start("echo", "a").output.readBytes()))
        opened.single().destroyForcibly().waitFor()
        assertEquals("b\n", String(start("echo", "b").output.readBytes()))
        assertEquals(2, opened.size)
        val run = start("sleep", "60")
        assertTrue(run.alive)
        opened.last().destroyForcibly().waitFor()
        assertFalse(run.alive)
    }
}
