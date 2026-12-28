package com.efira.app.modem.moto

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MotoLogTailTest {
    @get:Rule val folder = TemporaryFolder()
    private val directory by lazy { File(folder.root, "active") }
    private val tail by lazy { MotoLogTail(directory) }
    private val root = "mtkModemLogs/mdlog1"
    private val first = "$root/MDLog1_2026_0101_100000/MDLog1_2026_0101_100000.muxz"
    private val next = "$root/MDLog1_2026_0101_100000/MDLog1_2026_0101_100500.muxz"
    private val anew = "$root/MDLog1_2026_0101_101000/MDLog1_2026_0101_101000.muxz"
    private val database = "$root/MDLog1_2026_0101_100000/MDDB_PHONE_x.EDB"
    /** What the pieces hold together, in their order; [kinds] what each is: "n" where another log begins. */
    private fun pieces() = directory.listFiles()!!.filter { it.name.endsWith(".piece") }.sortedBy { it.name.takeWhile(Char::isDigit).toInt() }
    private val kinds get() = pieces().map { it.name.dropWhile(Char::isDigit).substringBefore('-') }
    private val laid get() = pieces().fold(ByteArray(0)) { all, piece -> all + piece.readBytes() }

    private fun zip(vararg entries: Pair<String, ByteArray>): ByteArray = ByteArrayOutputStream().also { bytes ->
        ZipOutputStream(bytes).use { out ->
            for ((path, content) in entries) {
                out.putNextEntry(ZipEntry(path))
                out.write(content)
                out.closeEntry()
            }
        }
    }.toByteArray()

    private fun read(vararg entries: Pair<String, ByteArray>) = tail.read(ByteArrayInputStream(zip(*entries)), 1_700_000_000_000)

    @Test fun onlyTheLogBeingWrittenIsTakenUp() {
        assertEquals(0L, read(first to bytes(3), "$root/MDLog1_2026_0101_100000/Bootup_1.muxz.tmp" to bytes(3), "${root}_config/filter_config" to bytes(1)))
        assertEquals(4L, read("$next.tmp" to bytes(2), "$anew.tmp" to bytes(4), first to bytes(9), "$first.tmp" to bytes(5)))
        assertArrayEquals(bytes(4), laid)
        assertEquals(listOf("1n-1700000000000.piece"), directory.list()!!.toList())
    }

    @Test fun theDatabaseIsKeptOnce() {
        read(database to bytes(7), "$first.tmp" to bytes(1))
        read(database to bytes(2), "$first.tmp" to bytes(1))
        assertArrayEquals(bytes(7), File(directory, "MDDB_PHONE.EDB").readBytes())
    }

    @Test fun eachPieceHasOnlyWhatIsNew() {
        assertEquals(131_077L, read("$first.tmp" to bytes(131_077)))
        assertEquals(0L, read("$first.tmp" to bytes(131_077)))
        assertEquals(2L, read("$first.tmp" to bytes(131_079)))
        // Closed, it has lost its ending; so it may have the rest in it.
        assertEquals(70_000L, read(first to bytes(201_079)))
        assertArrayEquals(bytes(201_079), laid)
        assertEquals(listOf("n", "", ""), kinds)
    }

    /** What the helper has read is not kept. */
    @Test fun readPiecesAreDeleted() {
        read("$first.tmp" to bytes(10))
        read("$first.tmp" to bytes(20))
        read("$first.tmp" to bytes(30))
        assertEquals(3, tail.waiting)
        tail.done(2)
        assertEquals(1, tail.waiting)
        assertArrayEquals(bytes(30).copyOfRange(20, 30), laid)
        tail.done(3)
        assertEquals(1L, read("$first.tmp" to bytes(31)))
        assertEquals(listOf("4-1700000000000.piece"), directory.list()!!.toList())
    }

    /** Whichever comes first in the archive, the old log is ended before the next one is there. */
    @Test fun aNewRecordingComesAfterTheEndOfTheOldOne() {
        for (newFirst in listOf(false, true)) {
            directory.deleteRecursively()
            val tail = MotoLogTail(directory)
            tail.read(ByteArrayInputStream(zip("$first.tmp" to bytes(10))), 1)
            val entries = listOf(first to bytes(15), "$anew.tmp" to bytes(4)).let { if (newFirst) it.reversed() else it }
            assertEquals(9L, tail.read(ByteArrayInputStream(zip(*entries.toTypedArray())), 2))
            assertEquals(listOf("n", "", "n"), kinds)
            assertArrayEquals(bytes(15) + bytes(4), laid)
            // The old recording is of no interest any more.
            assertEquals(1L, tail.read(ByteArrayInputStream(zip(first to bytes(15), "$anew.tmp" to bytes(5))), 3))
        }
    }

    /** Of an archive that broke off nothing is kept, and the next one brings it all. */
    @Test fun anArchiveThatBreaksOff() {
        read("$first.tmp" to bytes(100))
        val whole = zip("$first.tmp" to bytes(400_000))
        assertThrows(IOException::class.java) { tail.read(Cut(whole, whole.size / 2), 1) }
        assertArrayEquals(bytes(100), laid)
        assertEquals(1, directory.list()!!.size)
        assertEquals(399_900L, read("$first.tmp" to bytes(400_000)))
        assertArrayEquals(bytes(400_000), laid)
    }

    @Test fun begunAnewSoonerWhileTheModemIsQuiet() {
        assertFalse(MotoExtLog.anewNow(2_900, 100_000, busy = false))
        assertTrue(MotoExtLog.anewNow(3_000, 100_000, busy = false))
        assertFalse(MotoExtLog.anewNow(5_900, 1_500_000, busy = false))
        assertTrue(MotoExtLog.anewNow(6_000, 1_500_000, busy = false))
        assertFalse(MotoExtLog.anewNow(8_900, 100_000, busy = true))
        assertTrue(MotoExtLog.anewNow(9_000, 100_000, busy = true))
    }

    @Test fun leftAloneWhileTheModemStarts() {
        assertFalse(MotoExtLog.modemSettles(1_000_000, null))
        assertTrue(MotoExtLog.modemSettles(1_000_000, 1_000_000))
        assertTrue(MotoExtLog.modemSettles(1_029_999, 1_000_000))
        assertFalse(MotoExtLog.modemSettles(1_030_000, 1_000_000))
    }

    /** The same from the beginning whatever the size: a log that grows. */
    private fun bytes(size: Int) = ByteArray(size) { i -> ((i * 31 + (i ushr 8) * 17 + (i.toLong() * i ushr 5).toInt()) xor 0x5A).toByte() }

    private class Cut(private val whole: ByteArray, private val at: Int) : InputStream() {
        private var next = 0
        override fun read(): Int = if (next < at) whole[next++].toInt() and 0xFF else throw IOException("broke off")
    }
}
