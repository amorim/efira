package com.efira.app.modem.moto

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.PowerManager
import android.os.RemoteException
import android.os.SystemClock
import com.efira.app.BuildConfig
import com.efira.app.R
import com.efira.app.modem.ModemJournal
import com.efira.app.modem.mtk.MediatekSource
import com.efira.app.modem.mtk.MtkLogger
import com.efira.app.modem.shizuku.ShizukuShell
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.io.InputStream

/**
 * The modem's log of a Motorola on MediaTek without root, live, out of the archives of its feedback log service.
 *
 * REGISTER starts MediaTek's logger, which writes one growing file into a folder closed to the shell user; UNREGISTER
 * stops it. REQUEST_LOG copies that folder, in 0.1–0.2 s and with records 0.1–0.9 s old in it, and packs the copy to the
 * address given: on one thread, some 65 ms per MB, of which 10 MB are the modem's database every time. So the log is
 * behind by the time its whole file takes to be packed: 0.6 s at first, 3 s at 35 MB, 9 s at 115 MB; under load the modem
 * writes 1–2.5 MB/s. The logger begins its next file at 200 MB only, and registering again changes nothing. A stop and a
 * start do begin a new one, and take 6.5 s the modem keeps no log of: that is done when the log has fallen too far behind
 * ([anewNow]).
 *
 * Requests wait in line in the service, each packed to its end whether anyone still reads it or not: there is never more
 * than one.
 */
internal class MotoExtLog(
    private val context: Context,
    private val scope: CoroutineScope,
    /** Something goes on that the log should not be interrupted for (a call). */
    private val busy: () -> Boolean,
    /** How often the person wants a reading. */
    private val rateMs: () -> Long,
    /** New records are there to be read. */
    private val nudge: () -> Unit,
) {
    /** Bytes of the last archive. */
    @Volatile
    private var lastTree = 0L

    private val _problem = MutableStateFlow<String?>(null)

    /** Why the service gives no log; null while it does, and while it is not asked. */
    val problem: StateFlow<String?> = _problem.asStateFlow()

    private val folder get() = liveFolder(context)
    private val kept = kept(context)
    private var job: Job? = null
    private var leaving: Job? = null

    /** The one at work. */
    private var link: Link? = null
    private var wanted = false

    @Volatile
    private var tail: MotoLogTail? = null

    /** The helper has read the pieces of the log up to [piece]. */
    fun done(piece: Long) {
        tail?.done(piece)
    }

    /** Asked at every reading: whether the log is wanted. */
    @Synchronized
    fun turn(on: Boolean) {
        leaving?.cancel()
        leaving = null
        if (!on) {
            stop(tidily = true)
            return
        }
        wanted = true
        if (job?.isActive == true) return
        // The end of the one before must not come after the beginning of this one.
        val before = job
        job = scope.launch(Dispatchers.IO) {
            before?.join()
            record()
        }
    }

    /** The readings have ended; they may begin again soon. */
    @Synchronized
    fun leave() {
        if (job?.isActive != true) return
        leaving?.cancel()
        leaving = scope.launch {
            delay(LEAVE_MS)
            stop()
        }
    }

    /**
     * The logger is told before this returns: the process may be ended right after. [tidily]: the app goes on, so there is
     * time to have what was recorded deleted too, up to 100 MB of it.
     */
    @Synchronized
    fun stop(tidily: Boolean = false) {
        if (!wanted) return
        wanted = false
        _problem.value = null
        val last = link
        val long = lastTree >= LONG_BYTES
        last?.let(::end)
        job?.cancel()
        if (tidily && long && last != null) {
            val before = job
            job = scope.launch(Dispatchers.IO) {
                before?.join()
                sweep()
            }
        }
    }

    /** The logger deletes the recordings before as it begins the next, so it is given a short one. */
    private suspend fun sweep() {
        val link = Link(context)
        try {
            link.bind()
            delay(ENDED_MS)
            if (!begin(link, sweeping = true)) return
            delay(BEGUN_MS)
        } catch (failure: IOException) {
            ModemJournal.add("Motorola's log service: the last recording is not deleted: ${failure.message}")
        } finally {
            end(link)
            link.close()
        }
    }

    private suspend fun record() {
        var failures = 0
        while (true) {
            val link = Link(context)
            try {
                grant(context)
                link.bind()
                folder.deleteRecursively()
                val tail = MotoLogTail(File(folder, "active"))
                this.tail = tail
                // Whatever an earlier process left running is behind by all it has written.
                val left = kept.getBoolean(RUNS, false)
                if (left) end(link)
                if (!begin(link)) return
                // An archive of now would be of what was recorded before, up to 200 MB of it: the logger deletes that soon after.
                delay(if (left) ENDED_MS + BEGUN_MS else BEGUN_MS)
                follow(link, tail) { failures = 0; _problem.value = null }
            } catch (stopped: CancellationException) {
                throw stopped
            } catch (failure: Exception) {
                val why = failure.message?.takeIf { it.isNotBlank() } ?: failure.javaClass.simpleName
                if (_problem.value != why) ModemJournal.add("Motorola's log service: $why")
                _problem.value = why
            } finally {
                end(link)
                link.close()
                tail = null
                folder.deleteRecursively()
            }
            delay(minOf(++failures * AGAIN_MS, AGAIN_MOST_MS))
        }
    }

    /** Starts the logger, unless it has been stopped meanwhile. [RUNS] is set first: a process that dies has it ended by the next. */
    @Synchronized
    private fun begin(link: Link, sweeping: Boolean = false): Boolean {
        if (wanted == sweeping) return false
        runs = true
        kept.edit().putBoolean(RUNS, true).commit()
        link.send(ACTION_REGISTER, REGISTER_CONTENT)
        this.link = link
        lastTree = 0
        return true
    }

    @Synchronized
    private fun end(link: Link) {
        if (!kept.getBoolean(RUNS, false)) return
        runCatching { link.send(ACTION_UNREGISTER) }.onSuccess {
            kept.edit().putBoolean(RUNS, false).apply()
            runs = false
        }
        this.link = null
    }

    private suspend fun follow(link: Link, tail: MotoLogTail, came: () -> Unit) {
        var before = 0L
        var grew = SystemClock.elapsedRealtime()
        var began = true
        var offAt: Long? = null
        while (true) {
            // Without a reader (Shizuku has stopped) there is nothing to hurry for.
            while (tail.waiting > MOST_WAITING) delay(SEEN_MS)
            val asked = SystemClock.elapsedRealtime()
            val bytes = request(link, tail)
            val now = SystemClock.elapsedRealtime()
            val took = now - asked
            came()
            if (bytes > 0) {
                grew = now
                nudge()
            }
            if (MtkLogger.airplane(context)) offAt = now
            val settles = modemSettles(now, offAt)
            // The first archive of a recording waits for its start and has the end of the one before in it.
            val behind = !began && anewNow(took, bytes * 1000 / (asked - before).coerceAtLeast(1), busy())
            if (!settles && (behind || now - grew > SILENT_MS)) {
                ModemJournal.add("Motorola's log service: the recording is begun anew, " + (if (behind) "the log was $took ms behind, ${lastTree shr 20} MB${heat()}" else "nothing came for ${now - grew} ms") + "; the modem keeps no log for some 6 s")
                end(link)
                if (!begin(link)) return
                began = true
                grew = now
                continue
            }
            began = false
            before = asked
            rest(asked, took)
        }
    }

    /** Android's thermal status, for the journal: a hot phone packs slower. */
    private fun heat(): String =
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) "" else context.getSystemService(PowerManager::class.java)?.let { ", thermal status ${it.currentThermalStatus}" }.orEmpty()

    /** Until the next request; a person who comes back is not left to wait for it. */
    private suspend fun rest(asked: Long, took: Long) {
        val watched = seen(context)
        val until = asked + if (watched) maxOf(SEEN_MS, rateMs()) else (UNSEEN_SHARE * took).coerceIn(UNSEEN_MS, UNSEEN_MOST_MS)
        while (true) {
            val left = until - SystemClock.elapsedRealtime()
            if (left <= 0 || !watched && seen(context)) return
            delay(minOf(left, LOOK_MS))
        }
    }

    /** One archive, read as it is packed; the new bytes of the log in it. */
    private suspend fun request(link: Link, tail: MotoLogTail): Long {
        val uri = Uri.parse("content://${context.packageName}.$PROVIDER/${System.currentTimeMillis()}.zip")
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val job = currentCoroutineContext().job
        return MotoLogProvider.Pipe(uri).use { pipe ->
            context.grantUriPermission(EXTLOG_PACKAGE, uri, flags)
            try {
                link.bind()
                link.send(ACTION_REQUEST_LOG, path = uri.toString())
                withTimeoutOrNull(OPEN_MS) { pipe.opened.await() } ?: throw IOException(context.getString(R.string.moto_log_no_archive))
                val input = Counted(pipe.input(STALL_MS) { job.isActive })
                // The copy ends right before the address is opened.
                tail.read(input, pipe.openedAt).also { lastTree = input.bytes }
            } finally {
                runCatching { context.revokeUriPermission(uri, flags) }
            }
        }
    }

    private class Counted(private val input: InputStream) : InputStream() {
        var bytes = 0L
            private set
        override fun read(): Int = input.read().also { if (it >= 0) bytes++ }
        override fun read(into: ByteArray, offset: Int, length: Int): Int = input.read(into, offset, length).also { if (it > 0) bytes += it }
    }

    /** The service, bound to as long as it is needed; found again if its process starts over. */
    internal class Link(private val context: Context) {
        private val messenger = MutableStateFlow<Messenger?>(null)
        private var asked: CompletableDeferred<Boolean>? = null
        private val main = Handler(Looper.getMainLooper())
        private val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) { messenger.value = service?.let(::Messenger) }
            override fun onServiceDisconnected(name: ComponentName?) { messenger.value = null }
        }

        /** Waits for the service to be there. */
        suspend fun bind() {
            val bound = asked ?: CompletableDeferred<Boolean>().also { answer ->
                asked = answer
                main.post {
                    val intent = Intent().setComponent(service(context))
                    answer.complete(runCatching { context.bindService(intent, connection, Context.BIND_AUTO_CREATE) }.getOrDefault(false))
                }
            }
            if (!bound.await()) throw IOException(context.getString(R.string.moto_log_missing))
            withTimeoutOrNull(BIND_MS) { messenger.filterNotNull().first() } ?: throw IOException(context.getString(R.string.moto_log_missing))
        }

        /** What is sent is done in its order, one after the other, also when this process is gone by then. */
        fun send(action: String, content: String = CONTENT, path: String? = null) {
            val service = messenger.value ?: throw IOException(context.getString(R.string.moto_log_missing))
            val message = Message.obtain()
            message.data = Bundle().apply {
                putString(KEY_ACTION, action)
                putString(KEY_CONTENT, content)
                if (path != null) putString(KEY_PATH, path)
                putLong(KEY_ID, System.currentTimeMillis())
            }
            try {
                service.send(message)
            } catch (gone: RemoteException) {
                throw IOException(gone)
            }
        }

        /** What was sent last is still being done: a service nobody is bound to may be stopped in the middle of it. */
        fun close() {
            if (asked != null) main.postDelayed({ runCatching { context.unbindService(connection) } }, STOPPED_MS)
        }
    }

    companion object {
        private const val EXTLOG_PACKAGE = "com.motorola.help.extlog"
        private const val EXTLOG_SERVICE = "com.motorola.help.extlog.ExtLogCollectionService"
        private const val PERMISSION = "android.permission.DUMP"
        private const val PROVIDER = "motolog"

        private const val KEY_ACTION = "com.motorola.help.extlog.extra.request_action"
        private const val KEY_CONTENT = "com.motorola.help.extlog.extra.request_content"
        private const val KEY_PATH = "com.motorola.help.extlog.extra.request_path"
        private const val KEY_ID = "com.motorola.help.extlog.extra.request_id"

        internal const val ACTION_REGISTER = "com.motorola.help.extlog.action.REGISTER_LOG_COLLECTION"
        internal const val ACTION_UNREGISTER = "com.motorola.help.extlog.action.UNREGISTER_LOG_COLLECTION"
        private const val ACTION_REQUEST_LOG = "com.motorola.help.extlog.action.REQUEST_LOG"
        private const val CONTENT = "{\"type\":\"mtkModem\"}"

        /** MB of recordings kept: with the least, the ones before are deleted as a new one begins. The one being written grows past it. */
        private const val REGISTER_CONTENT = "{\"type\":\"mtkModem\",\"maxLogFileSize\":\"5\"}"

        /** A mark that a recording was begun and not ended. */
        private const val RUNS = "runs"

        private const val BIND_MS = 8_000L

        /** A stop and a start take 6.5 s, copying a long log over a second. */
        private const val OPEN_MS = 25_000L
        private const val STALL_MS = 10_000L

        /**
         * From one request to the next while the app is looked at: as fast as the archives come. Otherwise nothing is lost,
         * it only comes later; the packing, which takes a whole core, has a third of the time then at most. The helper
         * keeps the log's last 32 s by the second.
         */
        private const val SEEN_MS = 1_000L
        private const val UNSEEN_MS = 10_000L
        private const val UNSEEN_MOST_MS = 18_000L
        private const val UNSEEN_SHARE = 3
        private const val LOOK_MS = 400L

        /** Pieces of the log nobody has read. */
        private const val MOST_WAITING = 8

        /** A recording is worth deleting from this size of its archive on; 10 MB are the database. */
        private const val LONG_BYTES = 25L shl 20

        private const val AGAIN_MS = 3_000L
        private const val AGAIN_MOST_MS = 30_000L
        private const val LEAVE_MS = 5_000L
        private const val TIDY_MS = 5_000L

        /** A start takes 3.6 s; 1.2 s later the recordings before it are deleted. */
        private const val BEGUN_MS = 5_200L

        /** Stopping the logger takes 3 s; the service is left bound until it is over. */
        private const val ENDED_MS = 3_000L
        private const val STOPPED_MS = 5_000L

        /** The modem's log never rests this long: the logger was stopped, or its modem is off. */
        private const val SILENT_MS = 60_000L

        /** How far the log may fall behind: while the modem writes little, while it writes much, and in a call. */
        private const val QUIET_BYTES = 256 * 1024
        private const val QUIET_BEHIND_MS = 3_000L
        private const val BEHIND_MS = 6_000L
        private const val BUSY_BEHIND_MS = 9_000L

        /**
         * Whether the recording is begun anew: its archive took [tookMs] while the log grew by [perSecond] bytes a second. A
         * quiet modem has the least to lose in the 6.5 s, so that is done sooner then.
         */
        internal fun anewNow(tookMs: Long, perSecond: Long, busy: Boolean): Boolean = tookMs >= when {
            busy -> BUSY_BEHIND_MS
            perSecond < QUIET_BYTES -> QUIET_BEHIND_MS
            else -> BEHIND_MS
        }

        /** From airplane mode's end until the modem has started and registered. */
        private const val SETTLE_MS = 30_000L

        /**
         * Whether the logger is left alone: the modem is off in airplane mode, last seen on at [offAt], and starts after it. A
         * logger stopped and started meanwhile talks to a modem that is not up yet.
         */
        internal fun modemSettles(now: Long, offAt: Long?): Boolean = offAt != null && now - offAt < SETTLE_MS

        /** Motorola's; in a debug build a stand-in of this app's own too: `setprop debug.efira.motoservice 1` (src/debug, MotoServiceRig). */
        private fun service(context: Context): ComponentName =
            if (BuildConfig.DEBUG && MediatekSource.systemProperty("debug.efira.motoservice") == "1") ComponentName(context, "com.efira.app.modem.moto.MotoServiceRig")
            else ComponentName(EXTLOG_PACKAGE, EXTLOG_SERVICE)

        /** Whether the person looks at the app now. */
        internal fun seen(context: Context): Boolean {
            val state = ActivityManager.RunningAppProcessInfo()
            ActivityManager.getMyMemoryState(state)
            return state.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND && context.getSystemService(PowerManager::class.java)?.isInteractive != false
        }

        /** Lets this app bind to the service. */
        internal fun grant(context: Context) {
            if (context.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED) return
            ShizukuShell.exec("pm grant ${context.packageName} $PERMISSION")
            if (context.checkSelfPermission(PERMISSION) != PackageManager.PERMISSION_GRANTED) throw IOException(context.getString(R.string.moto_log_not_granted))
        }

        /** Whether this phone has Motorola's log service. */
        fun available(context: Context): Boolean = runCatching {
            context.packageManager.resolveService(Intent().setComponent(service(context)), 0) != null
        }.getOrDefault(false)

        /** A recording goes on that this process began. */
        @Volatile
        private var runs = false

        private fun kept(context: Context) = context.getSharedPreferences("moto_log", Context.MODE_PRIVATE)

        /**
         * Ends a recording whose process was killed, crashed or was updated: nothing else would. Called by the helper's
         * guard, which outlives that process ([MotoLogEnd]), and when the app starts without wanting the log.
         */
        suspend fun endLeft(context: Context) {
            if (runs || !kept(context).getBoolean(RUNS, false)) return
            val link = Link(context)
            try {
                link.bind()
                // Begun meanwhile, it is that one's to end.
                if (runs) return
                link.send(ACTION_UNREGISTER)
                kept(context).edit().putBoolean(RUNS, false).commit()
                delay(ENDED_MS)
                if (!runs) liveFolder(context).deleteRecursively()
            } catch (failure: IOException) {
                ModemJournal.add("Motorola's log service: a recording left running is not ended: ${failure.message}")
            } finally {
                link.close()
            }
        }

        internal fun liveFolder(context: Context) = File(context.externalCacheDir ?: context.cacheDir, "moto-live")
    }
}
