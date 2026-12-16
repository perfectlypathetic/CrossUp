package com.example.crossup.game

import com.example.crossup.parser.CellKind
import com.example.crossup.parser.CellPos
import com.example.crossup.parser.Dir
import com.example.crossup.parser.ParsedBoard
import com.example.crossup.parser.Rect
import com.example.crossup.parser.WordSlot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PigeonholeInferenceTest {

    private fun testBoard(
        rows: Int,
        cols: Int,
        kinds: List<List<CellKind>>,
        slots: List<WordSlot>
    ): ParsedBoard {
        val rects = List(rows) { r -> List(cols) { c -> Rect(c * 10, r * 10, (c + 1) * 10, (r + 1) * 10) } }
        return ParsedBoard(rows, cols, kinds, rects, slots)
    }

    @Test
    fun pigeonholeBlockedWhenOtherCellLowConfidenceOrSlotContradicts() {
        // S3 M#6 A#2 (4,7) F-vs-V senaryosu: tek bilgisiz hücre (uCell) var ama başka bir hücre <%90
        // güvenli (0.72) olduğunda güvercin yuvası raftaki benzersiz F harfini %100 kilitlememeli.
        val kinds = listOf(
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY),
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.CLUE)
        )
        val s1 = WordSlot(Dir.ACROSS, CellPos(0, 0), Rect(0, 0, 10, 10), listOf(CellPos(0, 1), CellPos(0, 2)))
        val uSlot = WordSlot(Dir.ACROSS, CellPos(1, 0), Rect(0, 10, 10, 20), listOf(CellPos(1, 1)))
        val uCell = CellPos(1, 1)
        val board = testBoard(2, 3, kinds, listOf(s1, uSlot))

        val stLowConf = GameState(board)
        stLowConf.cands[s1] = listOf(Candidate("AL", 0.72, fromDb = false), Candidate("AT", 0.28, fromDb = false))
        stLowConf.cands[uSlot] = emptyList()
        val planLow = Planner(stLowConf).plan(
            rack = listOf('F', 'A'),
            ctx = TurnContext(endgame = false, myMovesLeft = 99, opponentMovesAfterMe = 1, poolSize = 20)
        )
        assertTrue("Başka hücre <%90 iken güvercin yuvası çalışmamalı", planLow.guesses[uCell] == null)
        assertFalse(planLow.placements.any { it.cell == uCell && it.letter == 'F' && it.p >= 0.99 })

        // Tüm diğer hücreler %100 kesin olsa bile tahtada çelişen bir yuva varsa güvercin yuvası çalışmamalı.
        val sConflict = WordSlot(Dir.DOWN, CellPos(0, 1), Rect(0, 0, 10, 10), listOf(CellPos(0, 1)))
        val boardConflict = testBoard(
            2,
            3,
            listOf(
                listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY),
                listOf(CellKind.CLUE, CellKind.FILLED, CellKind.EMPTY)
            ),
            listOf(s1, sConflict, WordSlot(Dir.ACROSS, CellPos(1, 1), Rect(10, 10, 20, 20), listOf(CellPos(1, 2))))
        )
        val uCell2 = CellPos(1, 2)
        val stConflict = GameState(boardConflict).apply { known[CellPos(1, 1)] = 'X' }
        stConflict.cands[s1] = listOf(Candidate("AL", 1.0, fromDb = true))
        stConflict.cands[sConflict] = listOf(Candidate("Z", 1.0, fromDb = true)) // (0,1)'de 'A' ile çelişir -> 1 çelişen yuva
        val planConflict = Planner(stConflict).plan(
            rack = listOf('F', 'A', 'L'),
            ctx = TurnContext(endgame = false, myMovesLeft = 99, opponentMovesAfterMe = 1, poolSize = 20)
        )
        assertTrue("Çelişen yuva varken güvercin yuvası çalışmamalı", planConflict.guesses[uCell2] == null)
    }

    @Test
    fun pigeonholeInfersUniqueUnknownCellWhenAllOthersHighConfidenceAndDictFits() {
        val kinds = listOf(
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY),
            listOf(CellKind.CLUE, CellKind.FILLED, CellKind.EMPTY)
        )
        val sTop = WordSlot(Dir.ACROSS, CellPos(0, 0), Rect(0, 0, 10, 10), listOf(CellPos(0, 1), CellPos(0, 2)))
        val sBot = WordSlot(Dir.ACROSS, CellPos(1, 0), Rect(0, 10, 10, 20), listOf(CellPos(1, 1), CellPos(1, 2)))
        val uCell = CellPos(1, 2)
        val board = testBoard(2, 3, kinds, listOf(sTop, sBot))
        val st = GameState(board).apply { known[CellPos(1, 1)] = 'E' }
        st.cands[sTop] = listOf(Candidate("AL", 1.0, fromDb = true))
        st.cands[sBot] = emptyList()
        val dict = setOf("AL", "EF")

        val plan = Planner(st, isDictWord = { it in dict }, hasDictMatch = { true }).plan(
            rack = listOf('F', 'A', 'L'),
            ctx = TurnContext(endgame = false, myMovesLeft = 99, opponentMovesAfterMe = 1, poolSize = 20)
        )
        assertEquals('F', plan.guesses[uCell])
        assertTrue(plan.placements.any { it.cell == uCell && it.letter == 'F' && it.p >= 0.99 })
    }
}
