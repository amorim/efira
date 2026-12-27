package com.efira.app.modem.unisoc

import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** The times of a UNISOC log's blocks: a file's head gives them up to a second late, and live none is from the future. */
class UnisocTraceClockTest {
    private val now = 1_800_000_000_000L
    private val heard = ArrayList<Long>()
    private val trace = UnisocTrace { heard += it.at }

    private fun bytes(size: Int, fill: ByteBuffer.() -> Unit): ByteArray = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN).apply(fill).array()

    /** A block at [tick] with one message, a Registration Complete. */
    private fun block(tick: Int, stream: Int = 0xFF): ByteArray {
        val words = (56 + 16 + 4 + 4) / 4
        return bytes(32 + 8 + 4 * words) {
            putShort(4, capacity().toShort()).put(6, 0xF8.toByte()).put(7, stream.toByte()).putInt(12, 1_000).putInt(16, tick)
            putInt(32, 0x20F).putInt(36, words)
            put(40 + 16, 0xC9.toByte()).putShort(40 + 18, 0x67).putShort(40 + 22, 16).putInt(40 + 44, tick)
            position(40 + 56 + 16)
            putShort(0x28).putShort(3).put(0x7E).put(0).put(0x43)
        }
    }

    private fun take(tick: Int): Long {
        trace.frame(0, 0, block(tick)) {}
        return heard.last()
    }

    @Test
    fun aBootsHeadsGiveTheEarliestTime() {
        trace.clock(100_111, now + 600)
        assertEquals(now + 600 + 889, take(101_000))
        // The next file's head is nearer; one less near changes nothing.
        trace.clock(130_111, now + 30_000 + 160)
        assertEquals(now + 30_000 + 160 + 889, take(131_000))
        trace.clock(150_111, now + 50_000 + 770)
        assertEquals(now + 50_000 + 160 + 889, take(151_000))
        // The modem started anew.
        trace.clock(9_111, now + 60_000)
        assertEquals(now + 60_000 + 889, take(10_000))
    }

    @Test
    fun aBlockIsNeverFromTheFuture() {
        trace.clock(100_111, now + 700)
        trace.arrived(now + 1_000)
        assertEquals(now + 1_000, take(101_000))
        // The clock went back with it, for the blocks after too.
        trace.arrived(now + 2_500)
        assertEquals(now + 2_000, take(102_000))
    }
}
