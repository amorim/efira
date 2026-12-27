package com.efira.app.modem.qc

import com.efira.app.modem.PlmnLock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the selection preference (GET 0x0034) says of an app-set PLMN lock, as a Snapdragon 750G replies. */
class PlmnKeeperTest {
    private fun tlv(tag: Int, vararg value: Int) =
        byteArrayOf(tag.toByte(), (value.size and 0xFF).toByte(), (value.size shr 8).toByte()) + ByteArray(value.size) { value[it].toByte() }

    private fun answer(vararg tlvs: ByteArray, result: Int = 0): QmiReply {
        val body = tlv(0x02, result, 0, if (result == 0) 0 else 3, 0) + tlvs.fold(ByteArray(0)) { a, b -> a + b }
        return QmiReply.parse(byteArrayOf(2, 1, 0, 0x34, 0, (body.size and 0xFF).toByte(), (body.size shr 8).toByte()) + body)
    }

    private val lock = PlmnLock(true, 262, 23)

    /** 262 23 as TLV 0x1B: mcc, mnc (little-endian), no three-digit MNC. */
    private val network = tlv(0x1B, 0x06, 0x01, 0x17, 0x00, 0x00)

    @Test
    fun theLockHolds() {
        assertEquals(PlmnKeeper.Held.KEPT, PlmnKeeper.held(lock, answer(tlv(0x16, 1), network)))
    }

    @Test
    fun aRadioRestartKeepsManualWithoutTheNetwork() {
        // Low power and back (airplane mode): TLV 0x16 still 1, TLV 0x1B gone.
        assertEquals(PlmnKeeper.Held.FORGOTTEN, PlmnKeeper.held(lock, answer(tlv(0x16, 1))))
    }

    @Test
    fun changedElsewhereIsLetGo() {
        assertEquals(PlmnKeeper.Held.CHANGED, PlmnKeeper.held(lock, answer(tlv(0x16, 0))))
        // Another network locked (262 03).
        assertEquals(PlmnKeeper.Held.CHANGED, PlmnKeeper.held(lock, answer(tlv(0x16, 1), tlv(0x1B, 0x06, 0x01, 0x03, 0x00, 0x00))))
    }

    @Test
    fun aLockJustSetIsNotLetGo() {
        // Read before the modem was asked for the lock: still automatic.
        val held = PlmnKeeper.held(lock, answer(tlv(0x16, 0)))
        assertFalse(PlmnKeeper.gone(held, 0L))
        assertFalse(PlmnKeeper.gone(held, PlmnKeeper.NEW_MS - 1))
        // Later, or set in an earlier run: changed elsewhere, or never taken.
        assertTrue(PlmnKeeper.gone(held, PlmnKeeper.NEW_MS))
        assertTrue(PlmnKeeper.gone(held, null))
        for (other in PlmnKeeper.Held.entries - PlmnKeeper.Held.CHANGED) assertFalse(PlmnKeeper.gone(other, null))
    }

    @Test
    fun anAnswerWithoutTheSelectionSaysNothing() {
        assertEquals(PlmnKeeper.Held.UNKNOWN, PlmnKeeper.held(lock, answer(network)))
        assertEquals(PlmnKeeper.Held.UNKNOWN, PlmnKeeper.held(lock, answer(tlv(0x16, 1), result = 1)))
    }
}
