package com.efira.app.modem.shizuku

import android.os.IBinder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MotorolaServiceTest {
    private class NoService : Gate {
        override fun binder(service: String): IBinder? = null
        override fun shell(command: String, timeoutMs: Long): String = ""
        override val caller: String get() = "com.android.shell"
    }

    @Test
    fun withoutTheServiceTheReaderSaysWhy() {
        val service = MotorolaService(NoService())
        assertTrue(service.reach().orEmpty().contains("motoexttelephony"))
        val (lte, why) = service.lteData(1)
        assertNull(lte)
        assertEquals(service.reach(), why)
        assertNull(service.lteRrcState(1))
        assertNull(service.speechCodec(1))
    }
}
