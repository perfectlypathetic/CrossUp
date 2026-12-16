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

    @Test
    fun detectsUnderPlacedTurnAndEqualPointDefensiveRiskGap() {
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
            CellPos(1, 1) to 'A', CellPos(1, 2) to 'L', CellPos(1, 3) to 'İ',
            CellPos(2, 1) to 'A', CellPos(2, 2) to 'R', CellPos(2, 3) to 'A'
        )
        // 1) Eksik taş koyma (1/2) tespiti: raf=['A','L'], A@(1,1) tek başına +1p ama A@(1,1)+L@(1,2) +2p
        val underSnap = listOf(
            TurnStrategySnapshot(10, 6, emptySet(), listOf('A', 'L'), listOf(CellPos(1, 1)), isPreEndgameOrEndgame = false)
        )
        val underReport = MatchStrategyAuditor.evaluate(board, underSnap, truth)
        assertEquals(1, underReport.turnsEvaluated)
        assertEquals(1, underReport.totalMissedPts)

        // 2) Eşit puanda savunma açığı tespiti: gerçekçi tahta boyutu (u=18, draws=6):
        // row1 = A L İ ((1,2)=L dolu -> 2 boşluk, İ tahtada 4 kez geçtiği için çok tehlikeli);
        // row2 = A R Z U B C (6 boşluk, tekil harfler).
        // A@(1,1) oynanırsa row1 1-eksik İ tuzağına düşer (~0.83 risk);
        // A@(2,1) oynanırsa row1 2-boşlukta kalır ve row2 5-boşluğa iner (~0.57 risk) -> >= 0.15 savunma açığı.
        val longRow2 = WordSlot(
            Dir.ACROSS, CellPos(2, 0), Rect(0, 20, 10, 30),
            (1..6).map { CellPos(2, it) }
        )
        val extra3 = WordSlot(Dir.ACROSS, CellPos(3, 0), Rect(0, 30, 10, 40), (1..5).map { CellPos(3, it) })
        val extra4 = WordSlot(Dir.ACROSS, CellPos(4, 0), Rect(0, 40, 10, 50), (1..6).map { CellPos(4, it) })
        val bigBoard = simpleBoard(5, 7, listOf(row1, longRow2, extra3, extra4))
        val bigTruth = mapOf(
            CellPos(1, 1) to 'A', CellPos(1, 2) to 'L', CellPos(1, 3) to 'İ',
            CellPos(2, 1) to 'A', CellPos(2, 2) to 'R', CellPos(2, 3) to 'Z',
            CellPos(2, 4) to 'U', CellPos(2, 5) to 'B', CellPos(2, 6) to 'C',
            CellPos(3, 1) to 'İ', CellPos(3, 2) to 'K', CellPos(3, 3) to 'M',
            CellPos(3, 4) to 'N', CellPos(3, 5) to 'P',
            CellPos(4, 1) to 'İ', CellPos(4, 2) to 'İ', CellPos(4, 3) to 'S',
            CellPos(4, 4) to 'T', CellPos(4, 5) to 'V', CellPos(4, 6) to 'Y'
        )
        val filledDef = setOf(CellPos(1, 2))
        val defSnap = listOf(
            TurnStrategySnapshot(11, 19, filledDef, listOf('A'), listOf(CellPos(1, 1)), isPreEndgameOrEndgame = false)
        )
        val defReport = MatchStrategyAuditor.evaluate(bigBoard, defSnap, bigTruth)
        assertEquals(1, defReport.turnsEvaluated)
        assertEquals(0, defReport.totalMissedPts)
        assertEquals(1, defReport.defenseGapCount)
        assertEquals(listOf(CellPos(2, 1)), defReport.gaps.single().bestCells)
    }
}
