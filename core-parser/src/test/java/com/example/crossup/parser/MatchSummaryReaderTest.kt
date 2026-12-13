package com.example.crossup.parser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MatchSummaryReaderTest {

    private class ArrayPixelSource(
        override val width: Int,
        override val height: Int,
        bgColor: Int
    ) : PixelSource {
        private val px = IntArray(width * height) { bgColor }

        override fun rgb(x: Int, y: Int): Int {
            if (x !in 0 until width || y !in 0 until height) return 0
            return px[y * width + x]
        }

        fun fillRect(x0: Int, y0: Int, x1: Int, y1: Int, color: Int) {
            for (y in maxOf(0, y0) until minOf(height, y1)) {
                for (x in maxOf(0, x0) until minOf(width, x1)) {
                    px[y * width + x] = color
                }
            }
        }
    }

    @Test
    fun detectsFirstMoverAndMoveCountFromOpponentFirstBars() {
        val w = 720
        val h = 1152
        val src = ArrayPixelSource(w, h, 0xF7FAF8)
        val greenBar = 0x6EC48A
        val orangeBar = 0xF4C167
        val baseY = (h * 0.95).toInt()
        val owners = listOf(false, true, false, true, false, true, false, true)
        val barWidth = 44
        val gap = 12
        val startX = (w * 0.24).toInt()
        for ((idx, isMine) in owners.withIndex()) {
            val x0 = startX + idx * (barWidth + gap)
            val barH = if (idx == 0) 8 else 18
            src.fillRect(x0, baseY - barH, x0 + barWidth, baseY + 1, if (isMine) greenBar else orangeBar)
        }

        val info = MatchSummaryReader.read(src)
        assertTrue(info.isSummaryScreen)
        assertEquals(false, info.wentFirst)
        assertEquals(8, info.moveCount)
        assertEquals(owners, info.turnOwners)
    }

    @Test
    fun detectsSingleTurnForfeitSummaryBar() {
        val w = 720
        val h = 1152
        val src = ArrayPixelSource(w, h, 0xF7FAF8)
        val greenBar = 0x6EC48A
        val baseY = (h * 0.95).toInt()
        val startX = (w * 0.22).toInt()
        val endX = (w * 0.85).toInt()
        src.fillRect(startX, baseY - 18, endX, baseY + 1, greenBar)

        val info = MatchSummaryReader.read(src)
        assertTrue(info.isSummaryScreen)
        assertEquals(true, info.wentFirst)
        assertEquals(1, info.moveCount)
        assertEquals(listOf(true), info.turnOwners)
    }

    @Test
    fun returnsNonSummaryWhenNoTurnBarsExist() {
        val src = ArrayPixelSource(720, 1152, 0xEEF5EF)
        val info = MatchSummaryReader.read(src)
        assertFalse(info.isSummaryScreen)
        assertNull(info.wentFirst)
        assertEquals(0, info.moveCount)
    }
}
