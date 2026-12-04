package com.example.crossup.game

import com.example.crossup.parser.CellKind
import com.example.crossup.parser.CellPos
import com.example.crossup.parser.Dir
import com.example.crossup.parser.ParsedBoard
import com.example.crossup.parser.Rect
import com.example.crossup.parser.WordSlot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BoardNoteManagerTest {

    private fun makeBoard(rows: Int, cols: Int, filled: Set<CellPos>, slots: List<WordSlot>): ParsedBoard {
        val kinds = List(rows) { r ->
            List(cols) { c ->
                when {
                    r == 0 || c == 0 -> CellKind.CLUE
                    CellPos(r, c) in filled -> CellKind.FILLED
                    else -> CellKind.EMPTY
                }
            }
        }
        val rects = List(rows) { r ->
            List(cols) { c -> Rect(c * 10, r * 10, (c + 1) * 10, (r + 1) * 10) }
        }
        return ParsedBoard(rows, cols, kinds, rects, slots)
    }

    @Test
    fun dismissedSolvedIsSkippedUntilUserWritesNewNote() {
        val mgr = BoardNoteManager()
        val p1 = CellPos(1, 1)
        val p2 = CellPos(1, 2)
        val board = makeBoard(2, 3, emptySet(), emptyList())

        mgr.applyPlanGuesses(board, mapOf(p1 to 'A', p2 to 'B'))
        assertEquals('A', mgr.solvedNotes.get(p1))
        assertEquals('B', mgr.solvedNotes.get(p2))

        // Kullanıcı 'A' tahminini sildi → reddedildi, bir sonraki planda geri gelmemeli
        mgr.removeNoteOrSolved(p1)
        assertNull(mgr.solvedNotes.get(p1))
        assertTrue(mgr.isRejected(p1, 'A'))

        mgr.applyPlanGuesses(board, mapOf(p1 to 'A', p2 to 'B'))
        assertNull(mgr.solvedNotes.get(p1))
        assertEquals('B', mgr.solvedNotes.get(p2))

        // Kullanıcı elle not yazdığında eski reddetme temizlenir ve tahmin notunun yerini alır
        mgr.putUserNote(p1, 'K')
        assertEquals('K', mgr.notes.get(p1))
        assertFalse(mgr.isRejected(p1, 'A'))

        // Kullanıcı notu varsa plan tahmini üstüne yazmaz
        mgr.applyPlanGuesses(board, mapOf(p1 to 'Z'))
        assertNull(mgr.solvedNotes.get(p1))
    }

    @Test
    fun recordWrongPlacementsMarksUnplacedUncertainCellsAndRespectsThresholds() {
        val mgr = BoardNoteManager()
        val tracker = ScoreTracker()
        val turns = TurnTracker()

        val pPlaced = CellPos(1, 1)
        val pWrong = CellPos(1, 2)
        val pCertain = CellPos(1, 3)

        val b0 = makeBoard(2, 4, emptySet(), emptyList())
        tracker.track(b0, GameState(b0), listOf('A', 'B', 'C', 'D', 'E', 'F'))

        val prevPlan = Plan(
            placements = listOf(
                Placement('A', pPlaced, 0.8),
                Placement('B', pWrong, 0.7),
                Placement('C', pCertain, 0.99)
            ),
            expectedValue = 5.0,
            pass = false
        )
        tracker.recordPlan(prevPlan)

        // pPlaced doldu, pWrong ve pCertain boş kaldı
        val b1 = makeBoard(2, 4, setOf(pPlaced), emptyList())
        val st1 = GameState(b1).apply { known[pPlaced] = 'A' }
        tracker.track(b1, st1, listOf('X', 'Y', 'Z', 'K', 'L', 'M'))

        val newlyWrong = mgr.recordWrongPlacementsFromPlan(
            b1, setOf(pPlaced), listOf('X', 'Y', 'Z', 'K', 'L', 'M'),
            prevPlan, tracker, turns, st1
        )
        assertEquals(listOf(pWrong to 'B'), newlyWrong)
        assertTrue(st1.isForbidden(pWrong, 'B'))
        assertFalse(st1.isForbidden(pCertain, 'C'))
    }

    @Test
    fun filterCandidatesRespectsForbiddenForAllAndRejectedForNonDbOnly() {
        val mgr = BoardNoteManager()
        val p1 = CellPos(1, 1)
        val p2 = CellPos(1, 2)
        val slot = WordSlot(Dir.ACROSS, CellPos(1, 0), Rect(0, 10, 10, 20), listOf(p1, p2))
        val board = makeBoard(2, 3, emptySet(), listOf(slot))

        // p1'de 'E' çözümden reddedilmiş olsun
        mgr.applyPlanGuesses(board, mapOf(p1 to 'E'))
        mgr.removeNoteOrSolved(p1)

        val st = GameState(board)
        st.forbidden[p2] = setOf('L')
        st.cands[slot] = listOf(
            Candidate("EL", 1.0, fromDb = true),   // forbidden p2='L' → elenir
            Candidate("EV", 1.0, fromDb = true),   // fromDb=true, sadece rejected 'E' → KORUNUR
            Candidate("ET", 1.0, fromDb = false),  // fromDb=false, rejected 'E' → elenir
            Candidate("AT", 1.0, fromDb = false)   // temiz → KORUNUR
        )

        mgr.filterCandidatesByForbiddenAndRejected(st, board) { "…" }
        assertEquals(listOf("EV", "AT"), st.cands[slot]?.map { it.word })
    }
}
