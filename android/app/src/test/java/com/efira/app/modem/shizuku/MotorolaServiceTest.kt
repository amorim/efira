package com.efira.app.modem.shizuku

import android.os.IBinder
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MotorolaServiceTest {
    private class NoService : Gate {
        override fun binder(service: String): IBinder? = null
        override fun shell(command: String, timeoutMs: Long): String = ""
        override val caller: String get() = "com.android.shell"
    }

    @Test
    fun withoutTheServiceTheProbeSaysWhyAndChangesNothing() {
        val service = MotorolaService(NoService())
        assertFalse(service.available)
        assertTrue(service.problem.orEmpty().contains("motoexttelephony"))
        val report = service.probe(1)
        assertTrue(report.contains("unavailable:"))
        assertTrue(report.contains("motoexttelephony"))
    }

    @Test
    fun theEcholocateIndicesAreTheOnesTheVendorRilMapsToCommands() {
        val expected = listOf(1, 2, 3, 4, 5, 6, 7, 8, 10, 11, 12, 13, 14, 15, 16, 100, 101, 102, 103, 104, 201, 301, 302, 303)
        assertTrue(MotorolaService.ECHOLOCATE_INDICES.contentEquals(expected.toIntArray()))
    }

    private class Fielded {
        @JvmField val band = 3
        @JvmField val rsrp = -95
        override fun toString(): String = "ignored when fields are shown"
    }

    @Test
    fun valuesAreDescribedForTheArchive() {
        assertTrue(describeValue(null) == "null")
        assertTrue(describeValue("a\nb") == "a\\nb")
        assertTrue(describeValue(byteArrayOf(0x41, 0x42)) == "41 42")
        assertTrue(describeValue(intArrayOf(1, 2)) == "[1, 2]")
        assertTrue(describeValue(listOf("x", "y")) == "x | y")
        assertTrue(describeValue(Fielded()) == "band=3, rsrp=-95")
        assertTrue(clip("abcdef", 3).startsWith("abc…"))
    }
}
