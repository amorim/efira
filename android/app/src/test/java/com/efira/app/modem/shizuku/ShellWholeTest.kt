package com.efira.app.modem.shizuku

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/** A command read to its end ([ShellRunner.whole]), with processes of this computer's shell. */
class ShellWholeTest {
    private class Local : ShellRunner {
        lateinit var process: Process
        override val available = true
        override suspend fun run(command: String): String = throw UnsupportedOperationException()
        override fun start(command: Array<String>): Running {
            // The phone's shell stands elsewhere here.
            process = ProcessBuilder(listOf("/bin/sh") + command.drop(1)).start()
            return Running(process.inputStream, process::isAlive, process::destroy)
        }
    }

    @Test
    fun theWholeOutputComes() = runBlocking {
        val lines = Local().whole("i=0; while [ \$i -lt 3000 ]; do echo \"line \$i of a long answer\"; i=\$((i+1)); done; sleep 0.2; echo end").trim().lines()
        assertEquals(3_001, lines.size)
        assertEquals("end", lines.last())
        assertEquals("", Local().whole("grep nothing /dev/null | tail -n 1"))
    }

    @Test
    fun aCommandNotWaitedForEnds() = runBlocking {
        val shell = Local()
        assertNull(withTimeoutOrNull(300) { shell.whole("exec sleep 30") })
        shell.process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)
        assertFalse(shell.process.isAlive)
    }
}
