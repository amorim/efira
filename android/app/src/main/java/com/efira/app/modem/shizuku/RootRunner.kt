package com.efira.app.modem.shizuku

import com.efira.app.modem.qc.RootAccess
import com.efira.app.modem.qc.RootShell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import java.io.IOException

/** The shell user's commands run by root, on a rooted phone whose modem is read the way the shell user reads it (UNISOC). */
internal object RootRunner : ShellRunner {
    override val available: Boolean get() = RootShell.access.value == RootAccess.GRANTED

    /** As [ShizukuShell.run]: the output with the errors in it; one that ends with an error is an [IOException] with them. */
    override suspend fun run(command: String): String = runInterruptible(Dispatchers.IO) {
        val answer = RootShell.run(command, PATIENCE_MS) ?: throw IOException("no su on this phone")
        val said = answer.out.trim()
        if (answer.code != 0) throw IOException(said.ifEmpty { "`$command` ended with ${answer.code}" })
        said
    }

    override fun start(command: Array<String>): Running = RootShell.stream(command)

    private const val PATIENCE_MS = 10_000L
}
