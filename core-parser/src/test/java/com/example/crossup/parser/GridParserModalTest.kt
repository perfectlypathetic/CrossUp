package com.example.crossup.parser

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GridParserModalTest {

    private class SolidPixelSource(
        override val width: Int,
        override val height: Int,
        private val color: Int
    ) : PixelSource {
        override fun rgb(x: Int, y: Int): Int = color
    }

    @Test
    fun isTopRimDimmedDistinguishesModalBackdropFromNormalBoardBackground() {
        val parser = GridParser()
        val dimmedModalBackdrop = SolidPixelSource(width = 1440, height = 2304, color = 0xA5A9AD)
        val normalBrightBoard = SolidPixelSource(width = 1440, height = 2304, color = 0xE8F2F1)

        assertTrue(parser.isTopRimDimmed(dimmedModalBackdrop))
        assertFalse(parser.isTopRimDimmed(normalBrightBoard))
    }
}
