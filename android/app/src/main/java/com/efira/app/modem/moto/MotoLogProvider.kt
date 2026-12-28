package com.efira.app.modem.moto

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import kotlinx.coroutines.CompletableDeferred
import java.io.Closeable
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream

/** Takes the archives of Motorola's log service: one address per request, a pipe behind it. */
class MotoLogProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
        synchronized(pending) { pending.remove(uri) }?.take() ?: throw FileNotFoundException("No pending log")

    /**
     * The archive is read while it is packed: its last bytes, the newest of the log, are there as soon as they are packed,
     * and no copy of it is kept. The service stops packing when the reading end is closed.
     */
    internal class Pipe(private val uri: Uri) : Closeable {
        private val ends = ParcelFileDescriptor.createPipe()

        /** The service has the address open, since [openedAt], wall ms. */
        val opened = CompletableDeferred<Unit>()

        @Volatile
        var openedAt = 0L
            private set

        init {
            // 64 KB by default: 4 ms of packing.
            if (Build.VERSION.SDK_INT >= 30) runCatching { Os.fcntlInt(ends[0].fileDescriptor, F_SETPIPE_SZ, PIPE_BYTES) }
            synchronized(pending) { pending[uri] = this }
        }

        /** The writing end; the framework closes this process's copy once it is handed over. */
        fun take(): ParcelFileDescriptor {
            openedAt = System.currentTimeMillis()
            opened.complete(Unit)
            return ends[1]
        }

        /** What is written, to its end; [alive] is asked while nothing comes, for [stallMs] at most. */
        fun input(stallMs: Long, alive: () -> Boolean): InputStream = Input(ends[0], stallMs, alive)

        override fun close() {
            val untaken = synchronized(pending) { pending.remove(uri, this) }
            runCatching { ends[0].close() }
            if (untaken) runCatching { ends[1].close() }
        }
    }

    /**
     * The service writes 512 bytes at a time, and a reader waiting for them would be woken for each: that takes both of them
     * longer than the packing. So nobody waits: what has gathered is taken every [REST_MS].
     */
    private class Input(private val end: ParcelFileDescriptor, private val stallMs: Long, private val alive: () -> Boolean) : InputStream() {
        private val poll = arrayOf(StructPollfd().apply { fd = end.fileDescriptor; events = OsConstants.POLLIN.toShort() })
        private val one = ByteArray(1)
        private val gathered = ByteArray(PIPE_BYTES)
        private var at = 0
        private var until = 0

        override fun read(): Int = if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF

        override fun read(into: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (at == until && !gather()) return -1
            val n = minOf(length, until - at)
            gathered.copyInto(into, offset, at, at + n)
            at += n
            return n
        }

        /** False at the end. */
        private fun gather(): Boolean {
            val since = SystemClock.elapsedRealtime()
            try {
                do {
                    if (!alive()) throw IOException("No longer wanted")
                    if (SystemClock.elapsedRealtime() - since > stallMs) throw IOException("Motorola's log service stopped in the middle of the archive")
                    Thread.sleep(REST_MS)
                } while (Os.poll(poll, 0) == 0)
                at = 0
                until = Os.read(end.fileDescriptor, gathered, 0, gathered.size)
                return until > 0
            } catch (failure: ErrnoException) {
                throw IOException(failure)
            }
        }
    }

    override fun getType(uri: Uri): String = "application/zip"
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    private companion object {
        val pending = mutableMapOf<Uri, Pipe>()

        /** fcntl.h; not in OsConstants. */
        const val F_SETPIPE_SZ = 1031
        const val PIPE_BYTES = 1 shl 20
        const val REST_MS = 8L
    }
}
