package com.efira.app.modem.unisoc

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** The modem's log node through the root helper: the stream's entries as frames, and the old end of the session before left out. */
class UnisocNodeLogTest {
    private val asked = ArrayList<String>()
    private val told = ArrayList<String>()
    private val replies = ArrayDeque<Pair<JSONObject, ByteArray>>()
    private var now = 1_000L
    private val node = UnisocNodeLog({ "/dev/slog_nr" }, { asked += it.toString(); replies.removeFirst() }, { told += it.toString() }, { now })

    private fun reply(last: Long, vararg entries: ByteArray, more: Boolean = false) {
        val bytes = entries.fold(ByteArray(0), ByteArray::plus)
        replies += JSONObject().put("ok", true).put("last", last).put("more", more).put("lost", 0).put("bytes", bytes.size) to bytes
    }

    companion object {
        private fun bytes(size: Int, fill: ByteBuffer.() -> Unit): ByteArray = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN).apply(fill).array()

        fun smp(channel: Int, type: Int, payload: ByteArray): ByteArray {
            val length = payload.size + 8
            var sum = length + (channel or (type shl 8)) + 0x5A5A
            sum = (sum and 0xFFFF) + (sum ushr 16)
            sum = (sum and 0xFFFF) + (sum ushr 16)
            return bytes(12) { putInt(0x7E7E7E7E).putShort(length.toShort()).put(channel.toByte()).put(type.toByte()).putShort(0x5A5A).putShort(sum.inv().toShort()) } + payload
        }

        /** An empty block of a stream at [tick]: 0xFF the stack's, 0xF5 the physical layer's. */
        fun block(tick: Int, stream: Int = 0xFF): ByteArray =
            smp(0, 0, bytes(32) { putInt(0, tick).putShort(4, 32).put(6, 0xF8.toByte()).put(7, stream.toByte()).putInt(12, 1_000).putInt(16, tick) })

        val version = smp(1, 0x9D, ByteArray(8) + "\nPlatform Version: TEST".toByteArray())

        fun entry(frame: ByteArray, kind: Int = 0x74): ByteArray = bytes(14) { put(kind.toByte()).put(0).putLong(1).putInt(frame.size) } + frame
    }

    @Test
    fun framesComeOutOfTheirEntries() {
        assertEquals(listOf(block(1), block(2)).map { it.toList() }, UnisocNodeLog.framesOf(entry(block(1)) + entry(byteArrayOf(1, 2), 0x75) + entry(block(2))).map { it.toList() })
        // One cut short at the end is no frame.
        assertEquals(1, UnisocNodeLog.framesOf(entry(block(1)) + entry(block(2)).copyOf(30)).size)
        assertEquals(0, UnisocNodeLog.framesOf(ByteArray(0)).size)
    }

    @Test
    fun theOldEndOfTheSessionBeforeIsLeftOut() {
        reply(3, entry(version), entry(block(5_000)), entry(block(5_020)))
        assertEquals("/dev/slog_nr", node.open())
        reply(6, entry(block(4_990, 0xF5)), entry(block(56_640)), entry(block(56_650)))
        // Nothing is shown before it is known what is old.
        assertEquals(0, node.take().size)
        now += 1_000
        reply(7, entry(block(56_700)))
        assertArrayEquals(version + block(56_640) + block(56_650) + block(56_700), node.take())
        reply(8, entry(block(56_800)), more = true)
        assertArrayEquals(block(56_800), node.take())
        assertTrue(node.more)
        assertEquals(listOf(0L, 3L, 6L, 7L), asked.map { JSONObject(it).getLong("since") })
    }

    @Test
    fun withoutAnOldEndNothingIsLost() {
        reply(2, entry(block(100)), entry(block(130)))
        node.open()
        now += 1_000
        reply(2)
        assertArrayEquals(block(100) + block(130), node.take())
        node.close()
        assertEquals(false, JSONObject(told.single()).getBoolean("on"))
    }

    @Test
    fun theHelpersReasonIsSaid() {
        replies += JSONObject().put("ok", false).put("error", "slog_nr in use by slogmodem") to ByteArray(0)
        assertEquals("slog_nr in use by slogmodem", assertThrows(IOException::class.java) { node.open() }.message)
        val none = UnisocNodeLog({ null }, { error("asked") }, {})
        assertThrows(IOException::class.java) { none.open() }
    }
}
