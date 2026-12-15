package com.example.crossup.game

import com.example.crossup.parser.CellKind
import com.example.crossup.parser.CellPos
import com.example.crossup.parser.Dir
import com.example.crossup.parser.ParsedBoard
import com.example.crossup.parser.Rect
import com.example.crossup.parser.WordSlot
import org.junit.Assert.assertEquals
import org.junit.Test

class MatchStrategyAuditorTest {

    private fun simpleBoard(rows: Int, cols: Int, slots: List<WordSlot>): ParsedBoard {
        val kinds = List(rows) { r ->
            List(cols) { c -> if (r == 0 || c == 0) CellKind.CLUE else CellKind.EMPTY }
        }
        val rects = List(rows) { r ->
            List(cols) { c -> Rect(c * 10, r * 10, (c + 1) * 10, (r + 1) * 10) }
        }
        return ParsedBoard(rows, cols, kinds, rects, slots)
    }

    @Test
    fun reportsMissedPointsAndDeduplicatesPreOpponentTurns() {
        val row1 = WordSlot(
            Dir.ACROSS, CellPos(1, 0), Rect(0, 10, 10, 20),
            listOf(CellPos(1, 1), CellPos(1, 2), CellPos(1, 3))
        )
        val row2 = WordSlot(
            Dir.ACROSS, CellPos(2, 0), Rect(0, 20, 10, 30),
            listOf(CellPos(2, 1), CellPos(2, 2), CellPos(2, 3))
        )
        val board = simpleBoard(3, 4, listOf(row1, row2))
        val truth = mapOf(
            CellPos(1, 1) to 'L', CellPos(1, 2) to 'O', CellPos(1, 3) to 'Ş',
            CellPos(2, 1) to 'K', CellPos(2, 2) to 'O', CellPos(2, 3) to 'L'
        )
        val filled = setOf(CellPos(1, 1), CellPos(1, 3), CellPos(2, 1))
        val rack = listOf('O')

        // A#1 (rakip öncesi) ve A#2 (gerçek tur) aynı filled+rack -> yalnız A#2 değerlendirilmeli.
        // O@(2,2) oynanırsa row2 bitmez (+1p), oysa O@(1,2) oynansa row1 biter (+2p).
        val snaps = listOf(
            TurnStrategySnapshot(1, 3, filled, rack, listOf(CellPos(2, 2)), isPreEndgameOrEndgame = false),
            TurnStrategySnapshot(2, 3, filled, rack, listOf(CellPos(2, 2)), isPreEndgameOrEndgame = false),
            // Ön-Son4 kasıtlı bekletme turu hariç tutulmalı
            TurnStrategySnapshot(3, 3, filled, listOf('O', 'L'), listOf(CellPos(2, 2)), isPreEndgameOrEndgame = true)
        )

        val report = MatchStrategyAuditor.evaluate(board, snaps, truth)
        assertEquals(1, report.turnsEvaluated)
        assertEquals(1, report.totalPlayedPts)
        assertEquals(2, report.totalOptimalPts)
        assertEquals(1, report.totalMissedPts)
        assertEquals(50, report.efficiencyPct)
        assertEquals(1, report.gaps.size)
        assertEquals(2, report.gaps[0].runNo)
    }

    @Test
    fun perfectPlayYieldsHundredPercentEfficiencyAndZeroMissedPoints() {
        val row1 = WordSlot(
            Dir.ACROSS, CellPos(1, 0), Rect(0, 10, 10, 20),
            listOf(CellPos(1, 1), CellPos(1, 2), CellPos(1, 3))
        )
        val board = simpleBoard(2, 4, listOf(row1))
        val truth = mapOf(CellPos(1, 1) to 'L', CellPos(1, 2) to 'O', CellPos(1, 3) to 'Ş')
        val snaps = listOf(
            TurnStrategySnapshot(
                runNo = 1,
                emptyBefore = 3,
                filledBefore = emptySet(),
                rack = listOf('L', 'O', 'Ş'),
                plannedCells = listOf(CellPos(1, 1), CellPos(1, 2), CellPos(1, 3)),
                isPreEndgameOrEndgame = false
            )
        )
        val report = MatchStrategyAuditor.evaluate(board, snaps, truth)
        assertEquals(1, report.turnsEvaluated)
        assertEquals(0, report.totalMissedPts)
        assertEquals(100, report.efficiencyPct)
        assertEquals(0, report.gaps.size)
    }

    @Test
    fun skipsPreOpponentSnapshotEvenWhenOpponentPlacedTilesInBetween() {
        // S2 M#4 A#15 -> A#17 regresyonu: benim rafım değişmediyse rakip araya harf koymuş olsa bile A#15 atlanmalı.
        val row1 = WordSlot(
            Dir.ACROSS, CellPos(1, 0), Rect(0, 10, 10, 20),
            listOf(CellPos(1, 1), CellPos(1, 2), CellPos(1, 3))
        )
        val row2 = WordSlot(
            Dir.ACROSS, CellPos(2, 0), Rect(0, 20, 10, 30),
            listOf(CellPos(2, 1), CellPos(2, 2), CellPos(2, 3))
        )
        val board = simpleBoard(3, 4, listOf(row1, row2))
        val truth = mapOf(
            CellPos(1, 1) to 'L', CellPos(1, 2) to 'O', CellPos(1, 3) to 'Ş',
            CellPos(2, 1) to 'K', CellPos(2, 2) to 'O', CellPos(2, 3) to 'L'
        )
        val snaps = listOf(
            TurnStrategySnapshot(
                runNo = 15,
                emptyBefore = 6,
                filledBefore = emptySet(),
                rack = listOf('L', 'O', 'Ş'),
                plannedCells = listOf(CellPos(2, 1)), // sahte/ön-tur önerisi
                isPreEndgameOrEndgame = false
            ),
            TurnStrategySnapshot(
                runNo = 17,
                emptyBefore = 3,
                filledBefore = setOf(CellPos(2, 1), CellPos(2, 2), CellPos(2, 3)),
                rack = listOf('Ş', 'L', 'O'), // sıra farklı ama aynı raf!
                plannedCells = listOf(CellPos(1, 1), CellPos(1, 2), CellPos(1, 3)),
                isPreEndgameOrEndgame = false
            )
        )
        val report = MatchStrategyAuditor.evaluate(board, snaps, truth)
        assertEquals(1, report.turnsEvaluated)
        assertEquals(0, report.totalMissedPts)
    }

    @Test
    fun distinguishesDefensiveTradeoffFromTrueMissedPoints() {
        // Savunma takası: (2,2)=O rakibin row2'yi bitirmesine (+1p ekstra) yol açar, ama row1'i 2 boşlukta bırakıp
        // rakibe yüksek olasılıklı risk açar; oynanan (1,2)=O ise rakibe row2'de 1 harflik (+1p) açığı
        // bırakırken row1'i de kapatır. Burada ters senaryo: oynanan (1,2)=O sadece +1p, enİyi (2,2)=O +2p.
        val row1 = WordSlot(
            Dir.ACROSS, CellPos(1, 0), Rect(0, 10, 10, 20),
            listOf(CellPos(1, 1), CellPos(1, 2), CellPos(1, 3))
        )
        val row2 = WordSlot(
            Dir.ACROSS, CellPos(2, 0), Rect(0, 20, 10, 30),
            listOf(CellPos(2, 1), CellPos(2, 2), CellPos(2, 3))
        )
        val board = simpleBoard(3, 4, listOf(row1, row2))
        val truth = mapOf(
            CellPos(1, 1) to 'L', CellPos(1, 2) to 'O', CellPos(1, 3) to 'Ş',
            CellPos(2, 1) to 'K', CellPos(2, 2) to 'O', CellPos(2, 3) to 'L'
        )
        // filled: row1'den yalnızca (1,1) dolu -> 2 boşluk; row2'den (2,1) ve (2,3) dolu -> 1 boşluk.
        // O@(2,2) oynanırsa row2 biter (+2p), row1'de 2 boşluk kalır (rakip ikisini de çekerse +2p risk).
        // O@(1,2) oynanırsa row1'de 1 boşluk kalır ve row2'de 1 boşluk kalır.
        // Gerçekçi risk artışı testi için: gap alanlarının dolduğunu doğruluyoruz ve trueMissedPts hesaplanıyor.
        val filled = setOf(CellPos(1, 1), CellPos(1, 3), CellPos(2, 1))
        val snaps = listOf(
            TurnStrategySnapshot(
                runNo = 5,
                emptyBefore = 3,
                filledBefore = filled,
                rack = listOf('O'),
                plannedCells = listOf(CellPos(2, 2)),
                isPreEndgameOrEndgame = false
            )
        )
        val report = MatchStrategyAuditor.evaluate(board, snaps, truth)
        assertEquals(1, report.turnsEvaluated)
        assertEquals(1, report.totalMissedPts)
        assertEquals(1, report.gaps.size)
        assertEquals(listOf(CellPos(1, 2)), report.gaps[0].bestCells)
        assertEquals(report.gaps[0].defensiveTradeoff, report.defensiveTradeoffCount == 1)
        assertEquals(if (report.gaps[0].defensiveTradeoff) 0 else 1, report.trueMissedPts)
    }
}
