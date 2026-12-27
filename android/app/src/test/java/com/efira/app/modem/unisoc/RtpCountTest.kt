package com.efira.app.modem.unisoc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class RtpCountTest {
    private val count = RtpCount()

    private fun packet(number: Int, stamp: Int, payload: Int, type: Int = 98, ssrc: Int = 7, first: Int = 0x80): ByteArray =
        ByteBuffer.allocate(12 + payload).put(first.toByte()).put(type.toByte()).putShort(number.toShort()).putInt(stamp).putInt(ssrc).array()

    private fun take(at: Long, b: ByteArray, clock: Int? = 16_000) = count.take(b, 0, b.size, b.size, at, at) { clock }

    @Test
    fun aStreamNeedsTwoPacketsInARow() {
        assertTrue(take(0, packet(10, 0, 33)))
        assertNull(count.stream(0))
        // Other UDP that looks like RTP: its numbers do not follow.
        take(5, packet(900, 77, 40, ssrc = 99))
        take(9, packet(17, 5, 21, ssrc = 98))
        assertNull(count.stream(9))
        take(20, packet(11, 320, 33))
        take(40, packet(12, 640, 33))
        assertEquals(2L, count.stream(40)!!.total)
    }

    @Test
    fun notRtp() {
        assertFalse(take(0, ByteArray(40)))
        assertFalse(take(0, packet(1, 0, 20, type = 200 and 0x7F)))
        assertFalse(take(0, packet(1, 0, 0).copyOf(8)))
        // Contributing sources that the packet has no room for.
        assertFalse(take(0, packet(1, 0, 4, first = 0x8F)))
    }

    @Test
    fun lossLatenessAndTheNumbersWrap() {
        for (i in 0 until 10) if (i != 6) take(20L * i, packet(65_531 + i, 320 * i, 33))
        assertEquals(9L to 1L, count.stream(180)!!.let { it.total to it.totalLost })
        // The missing one after all.
        take(185, packet(65_537, 1_920, 33))
        assertEquals(10L to 0L, count.stream(185)!!.let { it.total to it.totalLost })
        assertEquals(0, count.stream(185)!!.lost)
    }

    @Test
    fun jitterIsRfc3550s() {
        take(0, packet(0, 0, 33))
        take(20, packet(1, 320, 33))
        assertEquals(0.0, count.stream(20)!!.jitterMs, 1e-9)
        // 16 ms late: a sixteenth of it.
        take(56, packet(2, 640, 33))
        assertEquals(1.0, count.stream(56)!!.jitterMs, 1e-9)
    }

    @Test
    fun speechIsHeldThroughSilence() {
        for (i in 0 until 3) take(20L * i, packet(i, 320 * i, 61))
        for (i in 0 until 5) take(60 + 160L * i, packet(3 + i, 960 + 2_560 * i, 7))
        val stream = count.stream(700)!!
        assertEquals(61 to 7, stream.speechBytes to stream.payloadBytes)
        assertNotNull(count.stream(2_600))
        assertNull(count.stream(2_800))
    }

    @Test
    fun theClockIsMeasuredWithoutAnSdp() {
        for (i in 0..49) take(20L * i, packet(i, 160 * i, 32), clock = null)
        assertNull(count.stream(980))
        take(1_000, packet(50, 8_000, 32), clock = null)
        assertEquals(8_000, count.stream(1_000)!!.clockHz)
    }

    @Test
    fun telephoneEventsAreNotTheSpeechsType() {
        for (i in 0 until 3) take(20L * i, packet(i, 320 * i, 33))
        val b = packet(3, 960, 4, type = 101)
        count.take(b, 0, b.size, b.size, 60, 60) { 0 }
        val stream = count.stream(60)!!
        assertEquals(listOf<Any?>(98, 33, 4L), listOf(stream.payloadType, stream.payloadBytes, stream.total))
    }
}
