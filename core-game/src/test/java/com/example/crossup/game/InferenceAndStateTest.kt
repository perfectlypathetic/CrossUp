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

class InferenceAndStateTest {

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
    fun turkishLetterFittingHandlesDiacritics() {
        assertEquals('O', trBase('Ö'))
        assertEquals('I', trBase('İ'))
        assertEquals('S', trBase('Ş'))
        assertTrue(boardLetterFits('O', 'Ö'))
        assertTrue(boardLetterFits('Ö', 'O'))
        assertTrue(boardLetterFits('I', 'İ'))
        assertFalse(boardLetterFits('A', 'E'))
    }

    @Test
    fun inferenceIntersectsCrossingSlots() {
        // 3x3 tahta:
        // Satır 0: (0,0) CLUE, (0,1) EMPTY, (0,2) EMPTY  -> ACROSS: "EV" veya "EL"
        // Sütun 2: (0,2) EMPTY, (1,2) EMPTY              -> DOWN:   "LA"
        // Kesişim (0,2) zorunlu olarak 'L', dolayısıyla ACROSS "EL" olur ve (0,1) = 'E'.
        val kinds = listOf(
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY),
            listOf(CellKind.CLUE, CellKind.CLUE, CellKind.EMPTY)
        )
        val across = WordSlot(Dir.ACROSS, CellPos(0, 0), Rect(0, 0, 10, 10), listOf(CellPos(0, 1), CellPos(0, 2)))
        val down = WordSlot(Dir.DOWN, CellPos(0, 1), Rect(10, 0, 20, 10), listOf(CellPos(0, 2), CellPos(1, 2)))
        val board = simpleBoard(2, 3, kinds, listOf(across, down))

        val st = GameState(board)
        st.cands[across] = listOf(Candidate("EV", 1.0, fromDb = true), Candidate("EL", 1.0, fromDb = true))
        st.cands[down] = listOf(Candidate("LA", 1.0, fromDb = true))

        val inf = Inference(st)
        val refined = inf.refine(st.known)
        assertEquals(listOf("EL"), refined[across]?.map { it.word })

        val dist02 = inf.cellDist(CellPos(0, 2), refined)
        assertEquals(1.0, dist02['L'] ?: 0.0, 1e-6)
        val dist12 = inf.cellDist(CellPos(1, 2), refined)
        assertEquals(1.0, dist12['A'] ?: 0.0, 1e-6)
    }

    @Test
    fun noteBookPrunesFilledAndOutOfBoundsCells() {
        val kinds = listOf(
            listOf(CellKind.EMPTY, CellKind.FILLED)
        )
        val board = simpleBoard(1, 2, kinds, emptyList())
        val nb = NoteBook()
        nb.put(CellPos(0, 0), 'A')
        nb.put(CellPos(0, 1), 'B')
        nb.put(CellPos(5, 5), 'C')

        val removed = nb.prune(board)
        assertEquals(2, removed)
        assertEquals(1, nb.size)
        assertEquals('A', nb.get(CellPos(0, 0)))
    }

    @Test
    fun turnTrackerTracksEndgameSequence() {
        val tt = TurnTracker()
        assertFalse(tt.endgame)

        tt.start(meFirst = false) // R, B, R, B
        assertTrue(tt.endgame)
        assertFalse(tt.nextIsMine)
        assertEquals(2, tt.myTurnsLeft)
        assertEquals(listOf(true, false, true), tt.seqFromMyNext)
        assertEquals(1, tt.oppAfterNextMine)

        assertTrue(tt.advance()) // şimdi sıra bende (idx=1)
        assertTrue(tt.nextIsMine)
        assertTrue(tt.advance()) // idx=2
        assertTrue(tt.advance()) // idx=3
        assertTrue(tt.advance()) // idx=4 -> bitti
        assertTrue(tt.finished)
        assertFalse(tt.advance())

        tt.reset()
        assertFalse(tt.endgame)
    }

    @Test
    fun forbiddenLettersEliminateCandidatesAndBlockPlacement() {
        val kinds = listOf(
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY)
        )
        val across = WordSlot(Dir.ACROSS, CellPos(0, 0), Rect(0, 0, 10, 10), listOf(CellPos(0, 1), CellPos(0, 2)))
        val board = simpleBoard(1, 3, kinds, listOf(across))

        val st = GameState(board)
        st.cands[across] = listOf(
            Candidate("EV", 1.0, fromDb = true),
            Candidate("EL", 1.0, fromDb = true)
        )
        st.forbidden[CellPos(0, 2)] = setOf('V')

        val inf = Inference(st)
        val refined = inf.refine(st.known)
        assertEquals(listOf("EL"), refined[across]?.map { it.word })

        val dist02 = inf.cellDist(CellPos(0, 2), refined)
        assertEquals(0.0, dist02['V'] ?: 0.0, 1e-6)
        assertEquals(1.0, dist02['L'] ?: 0.0, 1e-6)

        // Tüm adaylar yasaklıysa Planner yasaklı harfi (son el raf elemesiyle bile) koymamalı.
        val st2 = GameState(board)
        st2.cands[across] = listOf(Candidate("EV", 1.0, fromDb = true))
        st2.cellNotes[CellPos(0, 2)] = 'V'
        st2.forbidden[CellPos(0, 2)] = setOf('V')

        val plan = Planner(st2).plan(
            listOf('E', 'V'),
            TurnContext(endgame = false, myMovesLeft = 99, opponentMovesAfterMe = 0, poolSize = 0, oppHeld = 0)
        )
        assertTrue(plan.placements.none { it.cell == CellPos(0, 2) && it.letter == 'V' })
    }

    @Test
    fun softBeliefPropagationBoostsAgreeingUntrustedTdkSlotsWithoutZeroing() {
        // İki güvenilmez (TDK) yuva (0,2)'de kesişiyor:
        // ACROSS: "EL" (0.4), "EV" (0.6) -> pos1: L=%40, V=%60
        // DOWN:   "LA" (0.5), "LE" (0.5) -> pos0: L=%100
        // Hard pruning güvenilmez yuvaları budamaz, ancak Soft BP "EL"'yi "EV"'nin üzerine çıkarmalı.
        val kinds = listOf(
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY),
            listOf(CellKind.CLUE, CellKind.CLUE, CellKind.EMPTY)
        )
        val across = WordSlot(Dir.ACROSS, CellPos(0, 0), Rect(0, 0, 10, 10), listOf(CellPos(0, 1), CellPos(0, 2)))
        val down = WordSlot(Dir.DOWN, CellPos(0, 1), Rect(10, 0, 20, 10), listOf(CellPos(0, 2), CellPos(1, 2)))
        val board = simpleBoard(2, 3, kinds, listOf(across, down))

        val st = GameState(board)
        st.cands[across] = listOf(Candidate("EL", 0.4, fromDb = false), Candidate("EV", 0.6, fromDb = false))
        st.cands[down] = listOf(Candidate("LA", 0.5, fromDb = false), Candidate("LE", 0.5, fromDb = false))

        val inf = Inference(st)
        val refined = inf.refine(st.known)
        val acrossList = refined[across].orEmpty()
        assertEquals(2, acrossList.size) // sıfırlama yok
        val wEl = acrossList.first { it.word == "EL" }.weight
        val wEv = acrossList.first { it.word == "EV" }.weight
        assertTrue("Soft BP 'EL' ağırlığını 'EV' üzerine çıkarmalı: EL=$wEl EV=$wEv", wEl > wEv * 2.0)
    }
}
