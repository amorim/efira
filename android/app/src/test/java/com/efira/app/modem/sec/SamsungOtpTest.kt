package com.efira.app.modem.sec

import com.efira.app.modem.sec.SamsungOtp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SamsungOtpTest {
    @Test
    fun codesMatchTheServiceModeAlgorithm() {
        assertEquals("939146", SamsungOtp.code("01123456", 1_798_243_740_000L))
        assertEquals("890661", SamsungOtp.code("01123456", 1_798_240_788_000L))
        assertEquals("883213", SamsungOtp.code("01000000", 1_798_243_740_000L))
        assertEquals("932264", SamsungOtp.code("01989230", 1_798_243_740_000L))
        assertEquals("1157837243", SamsungOtp.code("abc12", 1_798_243_740_000L))
    }

    @Test
    fun malformedKeysGiveNoCode() {
        assertNull(SamsungOtp.code("", 1_798_243_740_000L))
        assertNull(SamsungOtp.code("01abc123", 1_798_243_740_000L))
        assertNull(SamsungOtp.code("0112345", 1_798_243_740_000L))
        assertNull(SamsungOtp.code("011234567", 1_798_243_740_000L))
        assertNull(SamsungOtp.code("abc1", 1_798_243_740_000L))
        assertNull(SamsungOtp.code("ab-12", 1_798_243_740_000L))
    }
}
