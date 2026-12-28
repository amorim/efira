package com.efira.app.modem.shizuku

import android.content.Context
import com.efira.app.modem.qc.HelperInput
import com.efira.app.modem.qc.HelperLink
import com.efira.app.modem.qc.helperReply
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * A native helper (modemd/) run as the shell user through Shizuku and spoken to over its stdin and stdout: the policy
 * lets no app into the shell user's sockets. The shell user can't run a file of the app's either, so the helper is
 * copied to /data/local/tmp, under a name of this app's own. It leaves by itself when the app stops asking, or goes.
 */
internal class ShellHelper(
    private val context: Context,
    /** The file in the APK's assets. */
    private val asset: String,
    private val process: String,
    /** The version bundled with the app: a copy that reports another is replaced. */
    private val version: String,
    /** Worked out at each start. */
    private val arguments: () -> List<String>,
) : HelperLink {
    private val path get() = "/data/local/tmp/$process.${context.packageName}"

    private var session: ShellSession? = null
    private var reader: HelperInput? = null

    /** How often it was started: each new one counts its messages from the beginning. */
    @Volatile
    var starts = 0
        private set

    /** Whether it runs now. */
    val running: Boolean get() = session?.alive == true

    @Synchronized
    override fun ensure() {
        if (running) return
        close()
        if (!ShizukuAccess.allowed()) throw IOException("Shizuku is not running or has not allowed the app")
        install(again = false)
        if (begin() != version) {
            close()
            install(again = true)
            val told = begin()
            if (told != version) {
                close()
                throw IOException("$process answered as version ${told.ifEmpty { "?" }}")
            }
        }
        starts++
    }

    /** Starts the copy; the version it reports. */
    private fun begin(): String {
        val started = ShizukuShell.open((listOf(path) + arguments()).toTypedArray())
        session = started
        reader = HelperInput(started.output)
        return request(JSONObject().put("cmd", "version")).optString("version")
    }

    @Synchronized
    override fun request(body: JSONObject): JSONObject = exchange(body) { input -> line(input) }

    @Synchronized
    override fun requestBytes(body: JSONObject): Pair<JSONObject, ByteArray> = exchange(body) { input ->
        val line = line(input)
        val size = line.optLong("bytes", 0)
        if (size < 0 || size > MOST_BYTES) throw IOException("$process announced $size bytes")
        line to input.readBytes(size.toInt())
    }

    private fun line(input: HelperInput): JSONObject = helperReply(process, input.readLine() ?: throw IOException("$process closed the connection"))

    /** A pipe has no read timeout: a helper that doesn't answer in time is ended, which ends the read. */
    private fun <T> exchange(body: JSONObject, read: (HelperInput) -> T): T {
        val now = session ?: throw IOException("$process not connected")
        val input = reader ?: throw IOException("$process not connected")
        val late = WATCH.schedule({ now.stop() }, TIMEOUT_MS, TimeUnit.MILLISECONDS)
        try {
            now.input.write((body.toString() + "\n").toByteArray())
            now.input.flush()
            return read(input)
        } catch (failure: Exception) {
            close()
            throw if (failure is IOException) failure else IOException(failure)
        } finally {
            late.cancel(false)
        }
    }

    @Synchronized
    override fun close() {
        session?.stop()
        session = null
        reader = null
    }

    override fun stop() = close()

    /** Runs it once for a task of its own, with [more] before its arguments, where files beginning with [beside] lie; what it says. Blocks. */
    fun once(more: String, beside: String, timeoutMs: Long): String {
        if (ShizukuShell.exec("ls -d $beside* 2>/dev/null; true").isEmpty()) return ""
        // A copy of another build may not know the task.
        synchronized(this) { install(again = false) }
        return ShizukuShell.exec((listOf(path, more) + arguments()).joinToString(" ") { it.asShellWord() }, timeoutMs)
    }

    /** Copies the helper there when it is missing or of another build. */
    private fun install(again: Boolean) {
        val stamp = "$version ${context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime}"
        val file = path.asShellWord()
        if (!again && ShizukuShell.exec("[ -x $file ] && cat $file.stamp 2>/dev/null; true") == stamp) return
        // Beside it and renamed over it: a copy still running keeps its file.
        val copy = ShizukuShell.open(arrayOf("/system/bin/sh", "-c", "cat > $file.new && chmod 700 $file.new && mv -f $file.new $file && echo ${stamp.asShellWord()} > $file.stamp && echo done"))
        val late = WATCH.schedule({ copy.stop() }, TIMEOUT_MS, TimeUnit.MILLISECONDS)
        val said = try {
            context.assets.open(asset).use { it.copyTo(copy.input) }
            copy.input.close()
            copy.output.reader().readText().trim()
        } finally {
            late.cancel(false)
            copy.stop()
        }
        if (said != "done") throw IOException("$process could not be copied to /data/local/tmp")
    }

    private companion object {
        /** An NVRAM exchange without root restarts the logger (3 s) and waits for its confirm (up to 15 s). */
        const val TIMEOUT_MS = 25_000L
        const val MOST_BYTES = 16L shl 20
        val WATCH: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { task -> Thread(task, "efira-shell-helper").apply { isDaemon = true } }
    }
}
