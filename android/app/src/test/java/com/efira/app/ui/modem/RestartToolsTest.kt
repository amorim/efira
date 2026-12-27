package com.efira.app.ui.modem

import com.efira.app.modem.SourceKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Radio off / on, EFS sync and the platform reload are offered only to their own modem family. */
class RestartToolsTest {
    @Test
    fun onlyQualcommAndShannonGetTheirTools() {
        assertEquals(SourceKind.QUALCOMM, restartTools(rooted = true, family = SourceKind.QUALCOMM, viaAndroid = false))
        assertEquals(SourceKind.SHANNON, restartTools(rooted = true, family = SourceKind.SHANNON, viaAndroid = false))
        assertNull(restartTools(rooted = true, family = SourceKind.UNISOC, viaAndroid = false))
        assertNull(restartTools(rooted = true, family = SourceKind.MEDIATEK, viaAndroid = false))
    }

    @Test
    fun noToolsWithoutRootOrThroughAndroid() {
        assertNull(restartTools(rooted = false, family = SourceKind.QUALCOMM, viaAndroid = false))
        assertNull(restartTools(rooted = true, family = SourceKind.QUALCOMM, viaAndroid = true))
        assertNull(restartTools(rooted = true, family = SourceKind.SHANNON, viaAndroid = true))
    }

    @Test
    fun dataAloneIsReattachedWithRoot() {
        for (family in listOf(SourceKind.QUALCOMM, SourceKind.MEDIATEK)) assertEquals(true, canReattach(rooted = true, family, viaAndroid = false, pixel = false))
        // The AT channel is a Pixel's; a Galaxy's Exynos has another.
        assertEquals(true, canReattach(rooted = true, SourceKind.SHANNON, viaAndroid = false, pixel = true))
        assertEquals(false, canReattach(rooted = true, SourceKind.SHANNON, viaAndroid = false, pixel = false))
        assertEquals(false, canReattach(rooted = true, SourceKind.UNISOC, viaAndroid = false, pixel = false))
        assertEquals(false, canReattach(rooted = false, SourceKind.SHANNON, viaAndroid = false, pixel = true))
        assertEquals(false, canReattach(rooted = true, SourceKind.MEDIATEK, viaAndroid = true, pixel = false))
    }
}
