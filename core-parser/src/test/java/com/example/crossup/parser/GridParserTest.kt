package com.example.crossup.parser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GridParserTest {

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

        fun set(x: Int, y: Int, color: Int) {
            if (x in 0 until width && y in 0 until height) px[y * width + x] = color
        }

        fun fillRect(x0: Int, y0: Int, x1: Int, y1: Int, color: Int) {
            for (y in maxOf(0, y0) until minOf(height, y1)) {
                for (x in maxOf(0, x0) until minOf(width, x1)) {
                    px[y * width + x] = color
                }
            }
        }

        fun drawGreenRightArrow(rc: Rect, color: Int = 0x6C9A78) {
            val midY = (rc.y0 + rc.y1) / 2
            for (dx in 1..6) {
                val half = 7 - dx
                for (dy in -half..half) {
                    set(rc.x1 + dx, midY + dy, color)
                }
            }
        }

        fun drawGreenDownArrow(rc: Rect, color: Int = 0x6C9A78) {
            val midX = (rc.x0 + rc.x1) / 2
            for (dy in 1..6) {
                val half = 7 - dy
                for (dx in -half..half) {
                    set(midX + dx, rc.y1 + dy, color)
                }
            }
        }
    }

    @Test
    fun blankScreenReturnsNull() {
        val src = ArrayPixelSource(700, 1200, 0xFFFFFF)
        assertNull(GridParser().parse(src))
    }

    @Test
    fun parsesSyntheticModernBoardAndExtractsSlots() {
        val src = ArrayPixelSource(700, 1200, 0xEEF5EF)
        val border = 0xADC4B2
        val clueGreen = 0xDBEDDE
        val emptyWhite = 0xFEFEFE
        val filledTile = 0xDFD9CE

        val left = 35
        val top = 200
        val cell = 90
        val rows = 5
        val cols = 7
        val right = left + cols * cell   // 665
        val bottom = top + rows * cell   // 650

        fun cellRect(r: Int, c: Int) = Rect(
            left + c * cell, top + r * cell,
            left + (c + 1) * cell, top + (r + 1) * cell
        )

        // Hücre dolguları: 0. satır ve 0. sütun ipucu, (2,1) orta ipucu, (1,1) dolu karo, kalanlar boş
        for (r in 0 until rows) {
            for (c in 0 until cols) {
                val rc = cellRect(r, c)
                val color = when {
                    r == 0 || c == 0 -> clueGreen
                    r == 2 && c == 1 -> clueGreen
                    r == 1 && c == 1 -> filledTile
                    else -> emptyWhite
                }
                src.fillRect(rc.x0, rc.y0, rc.x1, rc.y1, color)
            }
        }

        // Izgara çizgileri (dış + iç yatay/dikey çizgiler)
        for (r in 0..rows) {
            val y = if (r == 0) top - 1 else top + r * cell
            src.fillRect(left - 1, y, right + 1, y + 1, border)
        }
        for (c in 0..cols) {
            val x = if (c == 0) left - 1 else if (c == cols) right else left + c * cell
            src.fillRect(x, top - 1, x + 1, bottom + 1, border)
        }

        // Oklar:
        // (1,0) → sağa 6 harf (1,1..1,6)
        src.drawGreenRightArrow(cellRect(1, 0))
        // (0,1) ↓ aşağı 1 harf (1,1) -> (2,1) CLUE olduğu için 1 hücre
        src.drawGreenDownArrow(cellRect(0, 1))
        // (0,2) ↓ aşağı 4 harf (1,2..4,2)
        src.drawGreenDownArrow(cellRect(0, 2))
        // (2,1) → sağa 5 harf (2,2..2,6)
        src.drawGreenRightArrow(cellRect(2, 1))

        val board = GridParser().parse(src)
        assertNotNull(board)
        board!!

        assertEquals(rows, board.rows)
        assertEquals(cols, board.cols)
        assertEquals(CellKind.CLUE, board.kinds[0][0])
        assertEquals(CellKind.CLUE, board.kinds[2][1])
        assertEquals(CellKind.FILLED, board.kinds[1][1])
        assertEquals(CellKind.EMPTY, board.kinds[1][2])

        val across10 = board.slots.firstOrNull { it.dir == Dir.ACROSS && it.clueCell == CellPos(1, 0) }
        assertNotNull(across10)
        assertEquals(6, across10!!.length)
        assertEquals(CellPos(1, 1), across10.cells.first())
        assertEquals(CellPos(1, 6), across10.cells.last())

        val down02 = board.slots.firstOrNull { it.dir == Dir.DOWN && it.clueCell == CellPos(0, 2) }
        assertNotNull(down02)
        assertEquals(4, down02!!.length)
        assertEquals(listOf(CellPos(1, 2), CellPos(2, 2), CellPos(3, 2), CellPos(4, 2)), down02.cells)

        val across21 = board.slots.firstOrNull { it.dir == Dir.ACROSS && it.clueCell == CellPos(2, 1) }
        assertNotNull(across21)
        assertEquals(5, across21!!.length)

        val dump = board.dump(mapOf(CellPos(1, 1) to 'A'))
        assertTrue(dump.contains("[#]"))
        assertTrue(dump.contains(" A "))
        assertTrue(board.describeSlots().contains("uzunluk=6"))
    }

    @Test
    fun recoversFullWidthWhenOrangeDraftTilesOccludeRightColumn() {
        val w = 1440
        val h = 2304
        val src = ArrayPixelSource(w, h, 0xDCE8DC)
        val border = 0xADC4B2
        val clueGreen = 0xDBEDDE
        val emptyWhite = 0xFEFEFE
        val orangeTile = 0xE6AD55

        val left = 230
        val top = 427
        val cell = 140
        val rows = 9
        val cols = 7
        val right = left + cols * cell   // 1210
        val bottom = top + rows * cell   // 1687

        fun cellRect(r: Int, c: Int) = Rect(
            left + c * cell, top + r * cell,
            left + (c + 1) * cell, top + (r + 1) * cell
        )

        for (r in 0 until rows) {
            for (c in 0 until cols) {
                val rc = cellRect(r, c)
                val color = if (r == 0 || c == 0) clueGreen else emptyWhite
                src.fillRect(rc.x0, rc.y0, rc.x1, rc.y1, color)
            }
        }
        for (r in 0..rows) {
            val y = if (r == 0) top - 1 else top + r * cell
            src.fillRect(left - 1, y, right + 1, y + 1, border)
        }
        for (c in 0..cols) {
            val x = if (c == 0) left - 1 else if (c == cols) right else left + c * cell
            src.fillRect(x, top - 1, x + 1, bottom + 1, border)
        }

        // Son sütundaki 4 hücrede turuncu taslak karolar yatay çizgilerin sağ ucunu örtsün (5+ yatay çizgi 6. sütunda kesilir).
        for (r in listOf(1, 2, 4, 8)) {
            val rc = cellRect(r, 6)
            src.fillRect(rc.x0 - 2, rc.y0 - 2, rc.x1 + 2, rc.y1 + 2, orangeTile)
        }
        src.drawGreenRightArrow(cellRect(1, 0))
        src.drawGreenDownArrow(cellRect(0, 1))

        val board = GridParser().parse(src)
        assertNotNull(board)
        assertEquals(rows, board!!.rows)
        assertEquals(cols, board.cols)
        assertTrue(board.cellRects[0][6].x1 >= right - 4)
    }

    @Test
    fun recoversTopRowWhenTopBorderOccludedAndLeftEdgeShiftedInward() {
        val w = 1440
        val h = 2304
        val src = ArrayPixelSource(w, h, 0xDCE8DC)
        val border = 0xADC4B2
        val clueGreen = 0xDBEDDE
        val emptyWhite = 0xFEFEFE

        val left = 230
        val top = 427
        val cell = 140
        val rows = 9
        val cols = 7
        val right = left + cols * cell
        val bottom = top + rows * cell

        fun cellRect(r: Int, c: Int) = Rect(
            left + c * cell, top + r * cell,
            left + (c + 1) * cell, top + (r + 1) * cell
        )

        for (r in 0 until rows) {
            for (c in 0 until cols) {
                val rc = cellRect(r, c)
                src.fillRect(rc.x0, rc.y0, rc.x1, rc.y1, if (r == 0 || c == 0) clueGreen else emptyWhite)
            }
        }
        for (r in 0..rows) {
            val y = if (r == 0) top - 1 else top + r * cell
            src.fillRect(left - 1, y, right + 1, y + 1, border)
        }
        for (c in 0..cols) {
            val x = if (c == 0) left - 1 else if (c == cols) right else left + c * cell
            src.fillRect(x, top - 1, x + 1, bottom + 1, border)
        }
        // Dış kenarlığın 4px içinde orta satırda ek kenar pikseli -> left içeri kayar, dış kenarlık left-1'de kalır.
        src.set(left + 4, (top + bottom) / 2, border)
        // Sağ üstte "+12 Tüm harfleri koydu" balonu 0. satırın üst sınırını ortadan kapatır.
        src.fillRect(left + 300, top - 20, right + 20, top + 60, 0x1E1E1E)
        src.drawGreenRightArrow(cellRect(1, 0))
        src.drawGreenDownArrow(cellRect(0, 1))

        val board = GridParser().parse(src)
        assertNotNull(board)
        assertEquals(rows, board!!.rows)
        assertEquals(cols, board.cols)
        assertEquals(left, board.cellRects[0][0].x0)
        assertEquals(right, board.cellRects[0][cols - 1].x1)
        assertEquals(2, board.slots.size)
    }

    @Test
    fun skipsOpponentLiveOrangeBorderedTilesAsEmptyDrafts() {
        val w = 800
        val h = 1100
        val src = ArrayPixelSource(w, h, 0xDCE8DC)
        val border = 0xADC4B2
        val clueGreen = 0xDBEDDE
        val emptyWhite = 0xFEFEFE
        val liveOrangeBorder = 0xE68A1E

        val left = 80
        val top = 120
        val cell = 90
        val rows = 4
        val cols = 7
        val right = left + cols * cell
        val bottom = top + rows * cell

        fun cellRect(r: Int, c: Int) = Rect(
            left + c * cell, top + r * cell,
            left + (c + 1) * cell, top + (r + 1) * cell
        )

        for (r in 0 until rows) {
            for (c in 0 until cols) {
                val rc = cellRect(r, c)
                src.fillRect(rc.x0, rc.y0, rc.x1, rc.y1, if (r == 0 || c == 0) clueGreen else emptyWhite)
            }
        }
        for (r in 0..rows) {
            val y = if (r == 0) top - 1 else top + r * cell
            src.fillRect(left - 1, y, right + 1, y + 1, border)
        }
        for (c in 0..cols) {
            val x = if (c == 0) left - 1 else if (c == cols) right else left + c * cell
            src.fillRect(x, top - 1, x + 1, bottom + 1, border)
        }
        src.drawGreenRightArrow(cellRect(1, 0))
        src.drawGreenDownArrow(cellRect(0, 1))

        val normalRc = cellRect(1, 1)
        src.fillRect(normalRc.x0 + 30, normalRc.y0 + 25, normalRc.x0 + 60, normalRc.y0 + 65, 0x202020)

        for (c in 1..2) {
            val rc = cellRect(2, c)
            src.fillRect(rc.x0 + 1, rc.y0 + 1, rc.x1 - 1, rc.y0 + 5, liveOrangeBorder)
            src.fillRect(rc.x0 + 1, rc.y1 - 5, rc.x1 - 1, rc.y1 - 1, liveOrangeBorder)
            src.fillRect(rc.x0 + 30, rc.y0 + 25, rc.x0 + 60, rc.y0 + 65, 0x202020)
        }

        val board = GridParser().parse(src)
        assertNotNull(board)
        assertEquals(CellKind.FILLED, board!!.kinds[1][1])
        assertEquals(CellKind.EMPTY, board.kinds[2][1])
        assertEquals(CellKind.EMPTY, board.kinds[2][2])
        assertEquals(0, board.orangeSkipped)
        assertEquals(setOf(CellPos(2, 1), CellPos(2, 2)), board.oppLiveCells)
    }

    @Test
    fun distinguishesMyWoodenDraftFromOpponentLiveTile() {
        val w = 800
        val h = 1100
        val src = ArrayPixelSource(w, h, 0xDCE8DC)
        val border = 0xADC4B2
        val clueGreen = 0xDBEDDE
        val emptyWhite = 0xFEFEFE
        val woodDraft = 0xFFE0B9
        val oppCream = 0xFEF1DF
        val oppEdge = 0xF1AF2E

        val left = 80
        val top = 120
        val cell = 90
        val rows = 4
        val cols = 7
        val right = left + cols * cell
        val bottom = top + rows * cell

        fun cellRect(r: Int, c: Int) = Rect(
            left + c * cell, top + r * cell,
            left + (c + 1) * cell, top + (r + 1) * cell
        )

        for (r in 0 until rows) {
            for (c in 0 until cols) {
                val rc = cellRect(r, c)
                src.fillRect(rc.x0, rc.y0, rc.x1, rc.y1, if (r == 0 || c == 0) clueGreen else emptyWhite)
            }
        }
        for (r in 0..rows) {
            val y = if (r == 0) top - 1 else top + r * cell
            src.fillRect(left - 1, y, right + 1, y + 1, border)
        }
        for (c in 0..cols) {
            val x = if (c == 0) left - 1 else if (c == cols) right else left + c * cell
            src.fillRect(x, top - 1, x + 1, bottom + 1, border)
        }
        src.drawGreenRightArrow(cellRect(1, 0))
        src.drawGreenDownArrow(cellRect(0, 1))

        val draftRc = cellRect(1, 1)
        src.fillRect(draftRc.x0 + 2, draftRc.y0 + 2, draftRc.x1 - 2, draftRc.y1 - 2, woodDraft)
        src.fillRect(draftRc.x0 + 30, draftRc.y0 + 25, draftRc.x0 + 60, draftRc.y0 + 65, 0x202020)

        val oppRc = cellRect(2, 2)
        src.fillRect(oppRc.x0 + 2, oppRc.y0 + 2, oppRc.x1 - 2, oppRc.y1 - 2, oppCream)
        src.fillRect(oppRc.x0 + 1, oppRc.y0 + 1, oppRc.x1 - 1, oppRc.y0 + 5, oppEdge)
        src.fillRect(oppRc.x0 + 1, oppRc.y1 - 5, oppRc.x1 - 1, oppRc.y1 - 1, oppEdge)
        src.fillRect(oppRc.x0 + 30, oppRc.y0 + 25, oppRc.x0 + 60, oppRc.y0 + 65, 0x202020)

        val board = GridParser().parse(src)!!
        assertEquals(CellKind.EMPTY, board.kinds[1][1])
        assertEquals(CellKind.EMPTY, board.kinds[2][2])
        assertEquals(1, board.orangeSkipped)
        assertEquals(setOf(CellPos(1, 1)), board.orangeCells)
        assertEquals(setOf(CellPos(2, 2)), board.oppLiveCells)
    }

    @Test
    fun matchSummaryKeepsOrangeOpponentTilesAsFilled() {
        val w = 800
        val h = 1100
        val src = ArrayPixelSource(w, h, 0xEEF5EF)
        val border = 0xADC4B2
        val clueGreen = 0xDBEDDE
        val summaryGreen = 0x40B069
        val summaryOrange = 0xF5A623

        val left = 80
        val top = 120
        val cell = 90
        val rows = 4
        val cols = 7
        val right = left + cols * cell
        val bottom = top + rows * cell

        fun cellRect(r: Int, c: Int) = Rect(
            left + c * cell, top + r * cell,
            left + (c + 1) * cell, top + (r + 1) * cell
        )

        for (r in 0 until rows) {
            for (c in 0 until cols) {
                val rc = cellRect(r, c)
                val color = when {
                    r == 0 || c == 0 -> clueGreen
                    r == 1 && c == 1 -> summaryGreen
                    else -> summaryOrange
                }
                src.fillRect(rc.x0, rc.y0, rc.x1, rc.y1, color)
                if (r > 0 && c > 0) {
                    val inkColor = if (r == 1 && c == 1) 0xFFFFFF else 0x202020
                    src.fillRect(rc.x0 + 30, rc.y0 + 25, rc.x0 + 60, rc.y0 + 65, inkColor)
                }
            }
        }
        for (r in 0..rows) {
            val y = if (r == 0) top - 1 else top + r * cell
            src.fillRect(left - 1, y, right + 1, y + 1, border)
        }
        for (c in 0..cols) {
            val x = if (c == 0) left - 1 else if (c == cols) right else left + c * cell
            src.fillRect(x, top - 1, x + 1, bottom + 1, border)
        }
        src.drawGreenRightArrow(cellRect(1, 0))
        src.drawGreenRightArrow(cellRect(2, 0))
        src.drawGreenDownArrow(cellRect(0, 1))

        val autoBoard = GridParser().parse(src)
        assertNotNull(autoBoard)
        assertEquals(0, autoBoard!!.orangeSkipped)
        assertEquals(CellKind.FILLED, autoBoard.kinds[1][1])
        assertEquals(CellKind.FILLED, autoBoard.kinds[2][1])
        assertEquals(CellKind.FILLED, autoBoard.kinds[2][2])
        assertTrue(autoBoard.slots.any { it.dir == Dir.ACROSS && it.clueCell == CellPos(2, 0) && it.length == 6 })

        val forcedBoard = GridParser().parse(src, includeOrangeAsFilled = true)
        assertNotNull(forcedBoard)
        assertEquals(0, forcedBoard!!.orangeSkipped)
        assertEquals(CellKind.FILLED, forcedBoard.kinds[2][1])
    }

    @Test
    fun emptyCellWithGreenAnimBadgeIsClassifiedAsEmpty() {
        val w = 720
        val h = 1100
        val src = ArrayPixelSource(w, h, 0xEEF5EF)
        val border = 0xADC4B2
        val clueGreen = 0xDBEDDE
        val badgeGreen = 0x32A852

        val left = 60; val top = 120; val cell = 84
        val rows = 3; val cols = 7
        val right = left + cols * cell; val bottom = top + rows * cell
        fun cellRect(r: Int, c: Int) = Rect(left + c * cell, top + r * cell, left + (c + 1) * cell, top + (r + 1) * cell)

        for (r in 0 until rows) {
            for (c in 0 until cols) {
                val rc = cellRect(r, c)
                src.fillRect(rc.x0, rc.y0, rc.x1, rc.y1, if (r == 0 || c == 0) clueGreen else 0xFEFEFE)
            }
        }
        for (r in 0..rows) {
            val y = if (r == 0) top - 1 else top + r * cell
            src.fillRect(left - 1, y, right + 1, y + 1, border)
        }
        for (c in 0..cols) {
            val x = if (c == 0) left - 1 else if (c == cols) right else left + c * cell
            src.fillRect(x, top - 1, x + 1, bottom + 1, border)
        }
        src.drawGreenRightArrow(cellRect(1, 0))
        src.drawGreenDownArrow(cellRect(0, 1))
        // Hücre (1,1)'in üst-sağ iç bölgesine "+1" yeşil rozet + beyaz metin anti-alias çiz
        val target = cellRect(1, 1)
        src.fillRect(target.x0 + 46, target.y0 + 18, target.x0 + 68, target.y0 + 40, badgeGreen)
        src.fillRect(target.x0 + 52, target.y0 + 24, target.x0 + 60, target.y0 + 34, 0xFFFFFF)

        val board = GridParser().parse(src)
        assertNotNull(board)
        assertEquals(CellKind.EMPTY, board!!.kinds[1][1])
        assertTrue(board.hasAnimBadge)
    }

    @Test
    fun detectModalOverlayMatchesCenteredDialogOverDimmedBackdrop() {
        val w = 720
        val h = 1152
        val dimmed = ArrayPixelSource(w, h, 0x8F9491)
        dimmed.fillRect((w * 0.12).toInt(), (h * 0.25).toInt(), (w * 0.88).toInt(), (h * 0.78).toInt(), 0xFFFFFF)
        assertTrue(GridParser().detectModalOverlay(dimmed))

        val normal = ArrayPixelSource(w, h, 0xDCEEE2)
        assertFalse(GridParser().detectModalOverlay(normal))
    }

    @Test
    fun summaryScreenWhiteMarginedGreenTileIsClassifiedAsFilledAndNoAnimBadge() {
        val w = 720
        val h = 1100
        val src = ArrayPixelSource(w, h, 0xFFFFFF)
        val border = 0xADC4B2
        val clueGreen = 0xDBEDDE
        val summaryGreen = 0x40B069
        val summaryOrange = 0xF29F24

        val left = 60; val top = 120; val cell = 84
        val rows = 3; val cols = 7
        val right = left + cols * cell; val bottom = top + rows * cell
        fun cellRect(r: Int, c: Int) = Rect(left + c * cell, top + r * cell, left + (c + 1) * cell, top + (r + 1) * cell)

        for (r in 0 until rows) {
            for (c in 0 until cols) {
                val rc = cellRect(r, c)
                if (r == 0 || c == 0) {
                    src.fillRect(rc.x0, rc.y0, rc.x1, rc.y1, clueGreen)
                } else {
                    // Gerçek Maç Özeti karolarında dış kenarda ~7px beyaz boşluk bulunur.
                    src.fillRect(rc.x0, rc.y0, rc.x1, rc.y1, 0xFEFEFE)
                    val tileColor = if ((r + c) % 2 == 0) summaryGreen else summaryOrange
                    src.fillRect(rc.x0 + 7, rc.y0 + 7, rc.x1 - 7, rc.y1 - 7, tileColor)
                    val inkColor = if (tileColor == summaryGreen) 0xFFFFFF else 0x202020
                    src.fillRect(rc.x0 + 30, rc.y0 + 25, rc.x0 + 54, rc.y0 + 60, inkColor)
                }
            }
        }
        for (r in 0..rows) {
            val y = if (r == 0) top - 1 else top + r * cell
            src.fillRect(left - 1, y, right + 1, y + 1, border)
        }
        for (c in 0..cols) {
            val x = if (c == 0) left - 1 else if (c == cols) right else left + c * cell
            src.fillRect(x, top - 1, x + 1, bottom + 1, border)
        }
        src.drawGreenRightArrow(cellRect(1, 0))
        src.drawGreenRightArrow(cellRect(2, 0))
        src.drawGreenDownArrow(cellRect(0, 1))

        val board = GridParser().parse(src)
        assertNotNull(board)
        for (r in 1 until rows) {
            for (c in 1 until cols) {
                assertEquals("($r,$c) FILLED olmalı", CellKind.FILLED, board!!.kinds[r][c])
            }
        }
        assertFalse("Maç Özeti yeşil karoları rozet sayılmamalı", board!!.hasAnimBadge)
    }

    @Test
    fun cleanEmptyBoardWithGreenClueArrowsHasNoAnimBadge() {
        val w = 720
        val h = 1100
        val src = ArrayPixelSource(w, h, 0xEEF5EF)
        val border = 0xADC4B2
        val clueGreen = 0xDBEDDE
        val arrowGreen = 0x6C9A78

        val left = 60; val top = 120; val cell = 84
        val rows = 3; val cols = 7
        val right = left + cols * cell; val bottom = top + rows * cell
        fun cellRect(r: Int, c: Int) = Rect(left + c * cell, top + r * cell, left + (c + 1) * cell, top + (r + 1) * cell)

        for (r in 0 until rows) {
            for (c in 0 until cols) {
                val rc = cellRect(r, c)
                src.fillRect(rc.x0, rc.y0, rc.x1, rc.y1, if (r == 0 || c == 0) clueGreen else 0xFEFEFE)
            }
        }
        for (r in 0..rows) {
            val y = if (r == 0) top - 1 else top + r * cell
            src.fillRect(left - 1, y, right + 1, y + 1, border)
        }
        for (c in 0..cols) {
            val x = if (c == 0) left - 1 else if (c == cols) right else left + c * cell
            src.fillRect(x, top - 1, x + 1, bottom + 1, border)
        }
        src.drawGreenRightArrow(cellRect(1, 0))
        src.drawGreenDownArrow(cellRect(0, 1))
        // Hücre sınırına taşan yeşil üçgen pikselleri (gerçek ekranlardaki #6C9A78 ok taşması)
        val target = cellRect(1, 1)
        src.fillRect(target.x0 + 2, target.y0 + 36, target.x0 + 10, target.y0 + 48, arrowGreen)

        val board = GridParser().parse(src)
        assertNotNull(board)
        assertEquals(CellKind.EMPTY, board!!.kinds[1][1])
        assertFalse("İpucu ok üçgeni animasyon rozeti sanılmamalı", board.hasAnimBadge)
    }

    @Test
    fun fullWidthPaleGreenCountdownScreenIsRejected() {
        // M#2 "Maç başlıyor 3" (18_ogren.jpg) regresyonu: sol=0 sağ=width tam genişlikte
        // soluk yeşil geri sayım ekranı sahte ızgara olarak kabul edilmemeli.
        val w = 720
        val h = 1100
        val src = ArrayPixelSource(w, h, 0xDCEFE0)
        // Ortada büyük beyaz daire ve koyu yeşil çerçeve (geri sayım sayacı gibi)
        src.fillRect(210, 380, 510, 680, 0xFFFFFF)
        src.fillRect(210, 380, 510, 392, 0x3A9E56)
        src.fillRect(210, 668, 510, 680, 0x3A9E56)

        val board = GridParser().parse(src)
        assertNull("Tam genişlikteki soluk yeşil arka plan ızgara sanılmamalı", board)
    }

    @Test
    fun detectsScoreBarAnimBadgeWithoutTriggeringOnActivePlayerBorder() {
        val w = 1440
        val h = 2304
        val src = ArrayPixelSource(w, h, 0xE6F2EC)
        val border = 0xADC4B2
        val clueGreen = 0xDBEDDE
        val activeGreen = 0x22A84E

        val left = 220; val top = 421; val cell = 140
        val rows = 3; val cols = 7
        val right = left + cols * cell; val bottom = top + rows * cell
        fun cellRect(r: Int, c: Int) = Rect(left + c * cell, top + r * cell, left + (c + 1) * cell, top + (r + 1) * cell)

        for (r in 0 until rows) {
            for (c in 0 until cols) {
                val rc = cellRect(r, c)
                src.fillRect(rc.x0, rc.y0, rc.x1, rc.y1, if (r == 0 || c == 0) clueGreen else 0xFEFEFE)
            }
        }
        for (r in 0..rows) {
            val y = if (r == 0) top - 1 else top + r * cell
            src.fillRect(left - 1, y, right + 1, y + 1, border)
        }
        for (c in 0..cols) {
            val x = if (c == 0) left - 1 else if (c == cols) right else left + c * cell
            src.fillRect(x, top - 1, x + 1, bottom + 1, border)
        }
        src.drawGreenRightArrow(cellRect(1, 0))
        src.drawGreenDownArrow(cellRect(0, 1))

        // Aktif oyuncu sol skor kutusu çerçevesi (y=340..396) ve ortadaki saat halkası (x=660..780) rozet sayılmamalı
        src.fillRect(240, 392, 578, 396, activeGreen)
        src.fillRect(670, 370, 770, 412, activeGreen)
        val cleanBoard = GridParser().parse(src)
        assertNotNull(cleanBoard)
        assertFalse("Aktif oyuncu çerçevesi ve saat rozet sanılmamalı", cleanBoard!!.hasAnimBadge)

        // Sağ skor kutusunun altında kompakt +1 yeşil animasyon rozeti (y=399..417, x=848..882)
        src.fillRect(848, 399, 882, 417, activeGreen)
        val animBoard = GridParser().parse(src)
        assertNotNull(animBoard)
        assertTrue("Skor barı altındaki +1 animasyon rozeti algılanmalı", animBoard!!.hasAnimBadge)
    }
}
