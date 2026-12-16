package com.example.crossup.game

import com.example.crossup.parser.CellKind
import com.example.crossup.parser.CellPos
import com.example.crossup.parser.Dir
import com.example.crossup.parser.ParsedBoard
import com.example.crossup.parser.Rect
import com.example.crossup.parser.WordSlot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlannerExactSearchTest {

    private fun simpleBoard(
        rows: Int,
        cols: Int,
        kinds: List<List<CellKind>>,
        slots: List<WordSlot>
    ): ParsedBoard {
        val rects = List(rows) { r ->
            List(cols) { c -> Rect(c * 10, r * 10, (c + 1) * 10, (r + 1) * 10) }
        }
        return ParsedBoard(rows, cols, kinds, rects, slots)
    }

    @Test
    fun oneLetterSlotUntrustedAffixDoesNotBlockConfidentCrossingWord() {
        val kinds = listOf(
            listOf(CellKind.CLUE, CellKind.CLUE, CellKind.CLUE, CellKind.CLUE, CellKind.CLUE, CellKind.CLUE, CellKind.CLUE),
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY)
        )
        val across = WordSlot(Dir.ACROSS, CellPos(1, 0), Rect(0, 10, 10, 20), (1..6).map { CellPos(1, it) })
        val downOne = WordSlot(Dir.DOWN, CellPos(0, 2), Rect(20, 0, 30, 10), listOf(CellPos(1, 2)))
        val board = simpleBoard(2, 7, kinds, listOf(across, downOne))
        val st = GameState(board)
        st.cands[across] = listOf(Candidate("MÜSPET", 1.0, fromDb = true))
        st.cands[downOne] = listOf("A", "E", "I", "Ö").map { Candidate(it, 0.80, fromDb = false) }

        val plan = Planner(st, isDictWord = { it == "MÜSPET" }, hasDictMatch = { true }).plan(
            rack = listOf('M', 'Ü', 'S', 'P', 'E', 'T'),
            ctx = TurnContext(endgame = false, myMovesLeft = 99, opponentMovesAfterMe = 1, poolSize = 20)
        )
        assertEquals(6, plan.placements.size)
        assertTrue(plan.placements.any { it.cell == CellPos(1, 2) && it.letter == 'Ü' })
    }

    @Test
    fun exactGlobalSearchFindsLowerRiskPlacementWhenManyCellsShareCertainty() {
        val kinds = List(5) { r ->
            List(5) { c -> if (r == 0 || c == 0) CellKind.CLUE else CellKind.EMPTY }
        }
        val r1 = WordSlot(
            Dir.ACROSS, CellPos(1, 0), Rect(0, 10, 10, 20),
            listOf(CellPos(1, 1), CellPos(1, 2), CellPos(1, 3), CellPos(1, 4))
        )
        val r2 = WordSlot(
            Dir.ACROSS, CellPos(2, 0), Rect(0, 20, 10, 30),
            listOf(CellPos(2, 1), CellPos(2, 2), CellPos(2, 3), CellPos(2, 4))
        )
        val r3 = WordSlot(
            Dir.ACROSS, CellPos(3, 0), Rect(0, 30, 10, 40),
            listOf(CellPos(3, 1), CellPos(3, 2), CellPos(3, 3), CellPos(3, 4))
        )
        val r4 = WordSlot(
            Dir.ACROSS, CellPos(4, 0), Rect(0, 40, 10, 50),
            listOf(CellPos(4, 1), CellPos(4, 2), CellPos(4, 3), CellPos(4, 4))
        )
        val board = simpleBoard(5, 5, kinds, listOf(r1, r2, r3, r4))
        val st = GameState(board)
        st.known[CellPos(1, 1)] = 'A'
        st.known[CellPos(1, 2)] = 'A'
        st.cands[r1] = listOf(Candidate("AAAB", 1.0, fromDb = true))
        st.known[CellPos(2, 1)] = 'A'
        st.known[CellPos(2, 2)] = 'B'
        st.cands[r2] = listOf(Candidate("ABAC", 1.0, fromDb = true))
        st.cands[r3] = listOf(Candidate("ACCC", 1.0, fromDb = true))
        st.cands[r4] = listOf(Candidate("ADDD", 1.0, fromDb = true))

        val plan = Planner(st).plan(
            rack = listOf('A', 'D'),
            ctx = TurnContext(endgame = false, myMovesLeft = 99, opponentMovesAfterMe = 1, poolSize = 6)
        )
        assertEquals(2, plan.placements.size)
        val aCell = plan.placements.first { it.letter == 'A' }.cell
        assertTrue("A 1-boşluklu tuzak açmamalı, seçilen=$aCell", aCell.r >= 2)
    }
}
