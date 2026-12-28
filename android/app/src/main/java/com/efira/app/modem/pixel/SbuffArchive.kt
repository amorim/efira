package com.efira.app.modem.pixel

import java.io.RandomAccessFile

/** The modem log files (`sbuff_<time>.sdm`) in the tar a Pixel's vendor side makes for a bug report. */
internal object SbuffArchive {
    class Entry(val name: String, val offset: Long, val size: Long)

    private const val BLOCK = 512
    private const val NAME = 100
    private const val SIZE_AT = 124
    private const val SIZE = 12
    private const val TYPE_AT = 156
    private val LOG = Regex("""sbuff_\d{14}\.sdm""")

    /** By name, oldest first; null while the tar is not whole: its end is a block of zeros. */
    fun logs(tar: RandomAccessFile): List<Entry>? {
        val head = ByteArray(BLOCK)
        val length = tar.length()
        val found = ArrayList<Entry>()
        var at = 0L
        while (true) {
            if (at + BLOCK > length) return null
            tar.seek(at)
            tar.readFully(head)
            if (head.all { it.toInt() == 0 }) return found.sortedBy { it.name }
            val size = octal(head, SIZE_AT, SIZE) ?: return null
            val name = String(head, 0, NAME, Charsets.ISO_8859_1).substringBefore('\u0000').substringAfterLast('/')
            val data = at + BLOCK
            if (data + size > length) return null
            val type = head[TYPE_AT].toInt()
            if ((type == 0 || type == '0'.code) && LOG.matches(name)) found += Entry(name, data, size)
            at = data + (size + BLOCK - 1) / BLOCK * BLOCK
        }
    }

    private fun octal(bytes: ByteArray, from: Int, count: Int): Long? {
        val text = String(bytes, from, count, Charsets.ISO_8859_1).trim { it == ' ' || it == '\u0000' }
        return if (text.isEmpty()) 0 else text.toLongOrNull(8)
    }
}
