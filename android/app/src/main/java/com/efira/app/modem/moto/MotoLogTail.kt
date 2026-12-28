package com.efira.app.modem.moto

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.TreeMap
import java.util.zip.ZipInputStream

/**
 * The modem's log out of archives that each hold all of it: what is new in one is laid down as a piece for the helper, and
 * deleted once it has been read ([done]). So no copy of the log grows here.
 *
 * A piece is "<number>[n]-<when it was copied, wall ms>.piece": "n" where another file of the logger's begins. Its files'
 * names are times, so a later one is the logger's next.
 */
internal class MotoLogTail(private val directory: File) {
    private var current: String? = null

    /** How much of [current] has been handed over. */
    private var taken = 0L
    private var number = 0L
    private val buffer = ByteArray(64 * 1024)

    /** Pieces nobody has read yet. */
    val waiting: Int get() = directory.list { _, name -> name.endsWith(PIECE) }?.size ?: 0

    /** Reads an archive of [copiedAt] to its end; the bytes that are new in it. */
    fun read(input: InputStream, copiedAt: Long): Long {
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Cannot create the modem log folder")
        val zip = ZipInputStream(input)
        // The files' order in the archive is the folder's: a later log may come before the end of the one at hand.
        val later = TreeMap<String, File>()
        val more = File(directory, "more.part")
        var added = 0L
        try {
            while (true) {
                val entry = zip.nextEntry ?: break
                val name = entry.name
                val log = name.removeSuffix(".tmp").takeIf { !entry.isDirectory && LOG.matches(it) }
                val now = current
                when {
                    log != null && log == now -> added = if (skip(zip, taken)) lay(zip, more) else 0
                    // Of what lies there at the beginning only the log being written is of now.
                    log != null && (if (now == null) name.endsWith(".tmp") && later.keys.none { it > log } else log > now) ->
                        later[log] = File(directory, "later${later.size}.part").also { lay(zip, it) }
                    !entry.isDirectory && DATABASE.matches(name.substringAfterLast('/')) -> database(zip)
                }
            }
            // The archive's directory is left: closed on, the service would take it for a failure.
            while (input.read(buffer) >= 0) Unit
            if (current == null) while (later.size > 1) later.pollFirstEntry()?.value?.delete()
            if (added > 0) {
                hand(more, "", copiedAt)
                taken += added
            }
            for ((log, part) in later) {
                val size = part.length()
                hand(part, "n", copiedAt)
                current = log
                taken = size
                added += size
            }
        } finally {
            // Of an archive that broke off nothing is kept: the next one has it all.
            more.delete()
            later.values.forEach { it.delete() }
        }
        return added
    }

    /** The helper is through with the pieces up to [last]. */
    fun done(last: Long) {
        directory.listFiles { _, name -> name.endsWith(PIECE) }?.forEach { piece ->
            if ((piece.name.takeWhile(Char::isDigit).toLongOrNull() ?: 0) <= last) piece.delete()
        }
    }

    private fun hand(part: File, kind: String, copiedAt: Long) {
        // Whole as soon as it has the name.
        if (!part.renameTo(File(directory, "${++number}$kind-$copiedAt$PIECE"))) throw IOException("Cannot keep the modem log")
    }

    private fun skip(zip: ZipInputStream, size: Long): Boolean {
        var left = size
        while (left > 0) {
            val n = zip.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
            if (n < 0) return false
            left -= n
        }
        return true
    }

    private fun lay(zip: ZipInputStream, into: File): Long = into.outputStream().use { zip.copyTo(it, buffer.size) }

    /** The modem's database, 8 MB: the same in every archive, kept once. */
    private fun database(zip: ZipInputStream) {
        val kept = File(directory, "MDDB_PHONE.EDB")
        if (kept.isFile) return
        val part = File(directory, "database.part")
        lay(zip, part)
        if (!part.renameTo(kept)) throw IOException("Cannot keep the modem database")
    }

    private companion object {
        const val PIECE = ".piece"

        // Not the dump of a modem that stopped ("…_data.muxz") nor "Bootup_…", which lie beside them.
        val LOG = Regex("""(?:[^/]+/)*mdlog1/MDLog1_[0-9_]+/MDLog1_[0-9_]+\.muxz""")
        val DATABASE = Regex("""MDDB_[^/]+\.EDB""")
    }
}
