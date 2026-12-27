package com.efira.app.modem.qc

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Shells kept open for one command after another ([LentShells]), on this machine's `sh` in place of `su`. */
class LentShellsTest {
    private val opened = Collections.synchronizedList(ArrayList<Pair<String?, Process>>())

    private val shells = LentShells { user -> start("exec sh").also { opened += user to it } }

    private fun start(command: String): Process = ProcessBuilder("sh", "-c", command).redirectErrorStream(true).start()

    @After
    fun end() = shells.close()

    private fun run(command: String, user: String? = "2000", timeoutMs: Long = 10_000) = shells.run(user, command, timeoutMs).out

    @Test
    fun commandsShareOneShell() {
        repeat(20) { assertEquals("answer $it\n", run("echo answer $it")) }
        assertEquals(1, opened.size)
    }

    @Test
    fun eachUserHasItsOwn() {
        run("echo a")
        run("echo b", user = null)
        run("echo c")
        assertEquals(listOf("2000", null), opened.map { it.first })
    }

    @Test
    fun outputComesWhole() {
        assertEquals("", run("true"))
        assertEquals("no line break\n", run("printf 'no line break'"))
        assertEquals("a\n\nb\n\n", run("printf 'a\\n\\nb\\n\\n'"))
        assertEquals("it's \"quoted\" \$HOME\n", run("echo 'it'\\''s \"quoted\" \$HOME'"))
        assertEquals("out\nerr\n", run("echo out; echo err >&2"))
        assertEquals("one\ntwo\n", run("echo one\necho two"))
        val long = run("i=0; while [ \$i -lt 20000 ]; do echo line \$i; i=\$((i+1)); done")
        assertEquals(20_000, long.lines().size - 1)
        assertEquals(1, opened.size)
    }

    @Test
    fun exitCodesComeBack() {
        assertEquals(0, shells.run(null, "true", 10_000).code)
        assertEquals(1, shells.run(null, "echo no; false", 10_000).code)
        assertEquals(3, shells.run(null, "[ -e /nowhere ] || exit 3; echo here", 10_000).code)
        assertEquals(0, shells.run(null, "sleep 5 </dev/null >/dev/null 2>&1 &", 1_000).code)
        assertEquals(1, opened.size)
    }

    @Test
    fun aCommandCannotEndOrStarveTheShell() {
        assertEquals("before\n", run("echo before; exit 3"))
        assertTrue(run("if then (").isNotEmpty())
        // Reads its input to the end: it must not wait for, or swallow, the next command.
        assertEquals("", run("cat"))
        assertEquals("after\n", run("echo after"))
        assertEquals(1, opened.size)
    }

    @Test
    fun aTimeoutClosesTheShell() {
        run("true")
        val late = shells.run("2000", "echo early; sleep 20; echo late", 500)
        assertTrue(late.late)
        assertEquals(-1, late.code)
        assertEquals("early\n", late.out)
        assertTrue(opened[0].second.waitFor(5, TimeUnit.SECONDS))
        assertEquals("next\n", run("echo next"))
        assertEquals(2, opened.size)
    }

    @Test
    fun anInterruptionClosesTheShell() {
        run("true")
        var failure: Throwable? = null
        val caller = thread { failure = runCatching { run("sleep 20") }.exceptionOrNull() }
        Thread.sleep(300)
        caller.interrupt()
        caller.join(5_000)
        assertTrue(failure is InterruptedException)
        assertTrue(opened[0].second.waitFor(5, TimeUnit.SECONDS))
    }

    @Test
    fun aShellThatDiedIsReplaced() {
        run("true")
        opened[0].second.destroyForcibly().waitFor()
        assertEquals("again\n", run("echo again"))
        assertEquals(2, opened.size)
        assertEquals("and again\n", run("echo and again"))
        assertEquals(2, opened.size)
    }

    @Test
    fun aRefusalIsReturnedAndNotKept() {
        var asked = 0
        val refusing = LentShells { asked++; start("echo Permission denied; exit 1") }
        repeat(2) {
            val answer = refusing.run("2000", "id -u", 10_000)
            assertEquals("Permission denied\n", answer.out)
            assertEquals(1, answer.code)
        }
        assertEquals(2, asked)
    }

    @Test
    fun noSuIsThrown() {
        assertThrows(IOException::class.java) { LentShells { ProcessBuilder("/nowhere/su").start() }.run(null, "true", 1_000) }
    }

    @Test
    fun commandsAtOnceDoNotWaitForEachOther() {
        val started = CountDownLatch(4)
        val answers = Collections.synchronizedList(ArrayList<String>())
        val callers = (0 until 4).map { number ->
            thread {
                started.countDown()
                started.await()
                answers += run("sleep 1; echo $number")
            }
        }
        val began = System.nanoTime()
        callers.forEach { it.join(10_000) }
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began) < 3_000)
        assertEquals(listOf("0\n", "1\n", "2\n", "3\n"), answers.sorted())
        // Two stay for the next commands, the rest are closed.
        assertTrue(opened.count { it.second.waitFor(1, TimeUnit.SECONDS) } == 2)
    }

    @Test
    fun closingEndsTheSpareAndTheOneInUse() {
        run("true")
        val caller = thread { assertEquals("done\n", run("sleep 1; echo done")) }
        Thread.sleep(300)
        shells.close()
        caller.join(5_000)
        assertTrue(opened[0].second.waitFor(5, TimeUnit.SECONDS))
        assertFalse(opened.any { it.second.isAlive })
        run("true")
        assertEquals(2, opened.size)
    }
}
