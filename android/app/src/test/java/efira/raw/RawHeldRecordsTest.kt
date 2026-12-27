package efira.raw

import com.efira.app.modem.asn1.MessageDecoder
import com.efira.app.modem.log.ModemSession
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assume.assumeFalse
import org.junit.Test

/**
 * A MediaTek logger's files (.muxz) begin with what the modem had held from before the recording: its messages keep their own
 * time, the readings begin with the recording, and the parts after it stay where their heads put them. Files are built in
 * a temporary folder.
 */
class RawHeldRecordsTest {
    private val start = 1_760_000_000L

    private fun bytes(hex: String) = ByteArray(hex.length / 2) { hex.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

    private fun le(v: Long, n: Int) = ByteArray(n) { (v shr 8 * it).toByte() }

    private fun join(vararg parts: ByteArray) = ByteArrayOutputStream().also { out -> parts.forEach(out::write) }.toByteArray()

    /** The logger's request; the counter (64 µs) [ms] after the recording began. */
    private val request = bytes("17080000acdbcfe5")

    private fun count(ms: Long, from: Long) = join(bytes("151000000005f8fd0101"), le(from + ms * 1000 / 64, 6))

    /** An LTE MIB as the text trace carries it: header, trace id, 0F, module 732, PEER, channel 700; its frame number is [n]. */
    private fun message(n: Int): ByteArray {
        val pdu = byteArrayOf((n shr 8).toByte(), n.toByte(), 0)
        val body = join(le(0x2DC00000, 4), byteArrayOf(0x0F, 0), le(732, 2), PEER, le(0, 2), le(700, 4), le(pdu.size.toLong(), 2), pdu)
        return join(byteArrayOf(0x15), le(body.size + 8L, 3), bytes("0001f8f9"), body)
    }

    /** A serving LTE cell's levels, stamped with the modem's own ms, whose scale is another. */
    private fun cell(ms: Long): ByteArray {
        val record = bytes("113c0000180a017029460170b6249c6e8201c01003ef0000390700082b482303b5ffb5ffa4fff3f3f300c0ffc0ffafff0d0b0d000000000000000000")
        le(900_000_000 + ms, 4).copyInto(record, 12)
        return record
    }

    private fun frame(body: ByteArray): ByteArray {
        val magic = 0x10EFCAACL
        return join(le(magic, 4), le(body.size.toLong(), 4), le(0x10, 4), le(magic xor body.size.toLong() xor 0x10, 4), body)
    }

    /** A file begun at [at] (unix s): its head, then the frames as blocks of Snappy literals. */
    private fun muxz(at: Long, frames: List<ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        val magic = byteArrayOf('M'.code.toByte(), 'U'.code.toByte(), 'Z'.code.toByte(), 0x1A)
        fun tag(id: Int, value: ByteArray) { out.write(id); out.write(le(value.size.toLong(), 2)); out.write(value) }
        out.write(magic)
        tag(0xA0, "MT6899\u0000".toByteArray())
        tag(0xA1, "MOLY.NR17.R2\u0000".toByteArray())
        tag(3, join(le(at, 4), le(3600, 4)))
        tag(0, magic)
        for (block in frames.map(::frame)) {
            var n = block.size
            val packed = ByteArrayOutputStream()
            while (n >= 0x80) { packed.write(n and 0x7F or 0x80); n = n shr 7 }
            packed.write(n)
            for (at0 in block.indices step 60_000) {
                val part = block.copyOfRange(at0, minOf(at0 + 60_000, block.size))
                packed.write(61 shl 2); packed.write(le(part.size - 1L, 2)); packed.write(part)
            }
            out.write(le(block.size.toLong(), 3)); out.write(le(packed.size().toLong(), 3)); out.write(packed.toByteArray())
        }
        return out.toByteArray()
    }

    /** What the modem logged over [span] ms of its counter: a cell ten times a second from 0 on, and [said] at their times. */
    private fun logged(span: LongRange, from: Long, said: Map<Long, Int>, cells: Boolean = true) =
        join(*(span step 100).flatMap { ms -> listOfNotNull(count(ms, from), if (cells) cell(ms) else null, said[ms]?.let(::message)) }.toTypedArray())

    /** The messages' times (s from [start]) and numbers, and those of the first and last reading, of a log of [parts]. */
    private fun opened(vararg parts: ByteArray): Pair<List<Pair<Double, Int>>, Pair<Double, Double>> {
        val dir = Files.createTempDirectory("rawheld")
        try {
            hostReader("efira-muxread", dir)
            val folder = Files.createDirectory(dir.resolve("MDLog1"))
            parts.forEachIndexed { i, part -> Files.write(folder.resolve("MDLog1_$i.muxz"), part) }
            val said = ByteArrayOutputStream()
            val out = dir.resolve("out.mlog")
            assertNull(Open.make(arrayOf(folder.toString(), out.toString(), "--tools", dir.toString(), "--keep", dir.resolve("kept").toString()), PrintStream(said)))
            val told = Files.readAllLines(dir.resolve("kept/mediatek.lines")).filter { it.startsWith("O ") }.flatMap { line ->
                val list = JSONObject(line.substring(2)).getJSONArray("msgs")
                (0 until list.length()).map(list::getJSONObject)
            }.map { (it.getLong("t") - start * 1000) / 1000.0 to it.getString("hex").substring(0, 4).toInt(16) }
            val session = ModemSession.load(out.toFile(), MessageDecoder { File("src/main/assets/$it").inputStream() }, null) { }
            fun at(ms: Long?) = (ms!! - start * 1000) / 1000.0
            return told.distinct() to (at(session.firstReadingAt) to at(session.lastReadingAt))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    /** A recording of a minute after 200 s the modem had held (its cells of the first 3 s only), in one part or two. */
    private fun recording(from: Long, second: Boolean): List<ByteArray> {
        val held = listOf(
            request, logged(-200_000L..-197_000L, from, mapOf(-199_000L to 1)), logged(-196_900L..-1_000L, from, mapOf(-100_000L to 2, -50_000L to 3), cells = false),
            request, logged(-900L..500L, from, mapOf(0L to 4), cells = false), request,
        )
        val own = (600L until 30_000L step 1000).map { logged(it until it + 1000, from, mapOf(20_600L to 5)) }
        val rest = (30_600L until 60_000L step 1000).map { logged(it until it + 1000, from, mapOf(40_600L to 6)) }
        return if (second) listOf(muxz(start, held + own), muxz(start + 30, rest)) else listOf(muxz(start, held + own + rest))
    }

    private fun wellPlaced(said: List<Pair<Double, Int>>, readings: Pair<Double, Double>) {
        assertEquals(listOf(1, 2, 3, 4, 5, 6), said.map { it.second })
        for ((told, meant) in said.map { it.first }.zip(listOf(-199.0, -100.0, -50.0, 0.0, 20.6, 40.6))) assertEquals(meant, told, 0.7)
        assertEquals(1.0, readings.first, 1.5)
        assertEquals(60.0, readings.second, 2.0)
    }

    @Test
    fun whatTheModemHadHeldComesBeforeTheRecording() {
        assumeFalse(Open.WINDOWS)
        val (said, readings) = opened(*recording(1_000_000, second = false).toTypedArray())
        wellPlaced(said, readings)
    }

    @Test
    fun andTheNextPartGoesOnAfterIt() {
        assumeFalse(Open.WINDOWS)
        val (said, readings) = opened(*recording(4_294_500_000, second = true).toTypedArray())   // the counter goes round meanwhile
        wellPlaced(said, readings)
    }

    /** Another recording right after: what the modem had held is partly in the one before, and is not told twice. */
    @Test
    fun aRecordingAfterAnotherRepeatsNothing() {
        assumeFalse(Open.WINDOWS)
        val from = 1_000_000L
        val first = muxz(start, listOf(request, logged(0L..100L, from, mapOf()), request, logged(200L..600L, from, mapOf()), request) +
            (700L until 20_000L step 1000).map { logged(it until it + 1000, from, mapOf(10_700L to 7, 18_700L to 8)) })
        val next = muxz(start + 60, listOf(request, logged(18_000L..21_000L, from, mapOf(18_700L to 8, 20_900L to 9)), logged(21_100L..59_000L, from, mapOf(40_100L to 10), cells = false), request,
            logged(59_100L..60_500L, from, mapOf(60_000L to 11)), request) + (60_600L until 70_000L step 1000).map { logged(it until it + 1000, from, mapOf()) })
        val (said, _) = opened(first, next)
        assertEquals(listOf(7, 8, 9, 10, 11), said.map { it.second })
        for ((told, meant) in said.map { it.first }.zip(listOf(10.7, 18.7, 20.9, 40.1, 60.0))) assertEquals(meant, told, 0.7)
    }

    /** The modem was started over between two recordings: its counter begins anew, the wall time goes on. */
    @Test
    fun aModemStartedOverGoesOnByTheHeads() {
        assumeFalse(Open.WINDOWS)
        val first = muxz(start, listOf(request, logged(0L..100L, 90_000_000, mapOf()), request, logged(200L..600L, 90_000_000, mapOf()), request) +
            (700L until 20_000L step 1000).map { logged(it until it + 1000, 90_000_000, mapOf(10_700L to 7)) })
        val next = muxz(start + 300, listOf(request, logged(-40_000L..-1_000L, 1_000_000, mapOf(-30_000L to 8), cells = false), request,
            logged(-900L..500L, 1_000_000, mapOf(0L to 9)), request) + (600L until 9_000L step 1000).map { logged(it until it + 1000, 1_000_000, mapOf()) })
        val (said, _) = opened(first, next)
        assertEquals(listOf(7, 8, 9), said.map { it.second })
        for ((told, meant) in said.map { it.first }.zip(listOf(10.7, 270.0, 300.0))) assertEquals(meant, told, 0.7)
    }

    private companion object {
        val PEER = byteArrayOf(0x8F.toByte(), 0x9A.toByte(), 0x9A.toByte(), 0x8D.toByte())
    }
}
