package com.efira.app.ui.components

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import org.junit.Assert.assertEquals
import org.junit.Test

class SheetPeekTest {
    private val sheet = Size(1000f, 800f)
    private val row = Rect(0f, 100f, 1000f, 300f)

    @Test
    fun theGlassGoesFromTheSheetToTheRowThatStays() {
        assertEquals(Rect(0f, 0f, 1000f, 800f), peekGlass(sheet, row, side = 20f, part = 0f))
        assertEquals(Rect(10f, 50f, 990f, 550f), peekGlass(sheet, row, side = 20f, part = 0.5f))
        assertEquals(Rect(20f, 100f, 980f, 300f), peekGlass(sheet, row, side = 20f, part = 1f))
    }

    @Test
    fun aRowScrolledPartlyOutKeepsItsPartInSight() {
        assertEquals(Rect(20f, 0f, 980f, 150f), peekGlass(sheet, Rect(0f, -50f, 1000f, 150f), side = 20f, part = 1f))
    }

    @Test
    fun withoutARowTheSheetStaysWhole() {
        assertEquals(Rect(0f, 0f, 1000f, 800f), peekGlass(sheet, Rect.Zero, side = 20f, part = 1f))
        assertEquals(Rect(0f, 0f, 1000f, 800f), peekGlass(sheet, Rect(0f, 900f, 1000f, 1000f), side = 20f, part = 1f))
    }
}
