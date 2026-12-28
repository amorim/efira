package com.efira.app.modem.sec

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/** Band combination files come with the Pixel firmware: elsewhere the answer is that there are none, not a missing root. */
class ShannonCombosTest {
    @Test
    fun aPhoneWithoutTheFilesIsNotAskedForRoot() {
        // Unit tests have no Build.MANUFACTURER, so this is not a Pixel.
        val failure = assertThrows(ShannonCombos.Failure::class.java) { ShannonCombos().read() }
        assertEquals(ShannonCombos.Failure.Kind.NO_FILES, failure.kind)
    }
}
