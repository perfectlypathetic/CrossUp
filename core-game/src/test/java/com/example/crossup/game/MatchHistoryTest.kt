package com.example.crossup.game

import com.example.crossup.parser.CellPos
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MatchHistoryTest {

    @Test
    fun aggregatesWinLossAndTurnOrderStatsAndRoundTripsJson() {
        val engine = MatchHistoryEngine(maxRecords = 5)
        engine.record(
            MatchRecord(
                timestampMs = 1000L,
                myScore = 58,
                oppScore = 35,
                wentFirst = true,
                myTurns = 4,
                wrongPlacements = 0,
                endgameActivations = 1,
                avgAnalysisMs = 1400L,
                rows = 9,
                cols = 7
            )
        )
        engine.record(
            MatchRecord(
                timestampMs = 2000L,
                myScore = 50,
                oppScore = 67,
                wentFirst = false,
                myTurns = 3,
                wrongPlacements = 0,
                endgameActivations = 0,
                avgAnalysisMs = 1600L,
                rows = 9,
                cols = 7
            )
        )
        engine.record(
            MatchRecord(
                timestampMs = 3000L,
                myScore = 59,
                oppScore = 51,
                wentFirst = false,
                myTurns = 4,
                wrongPlacements = 1,
                endgameActivations = 0,
                avgAnalysisMs = 1500L,
                rows = 9,
                cols = 7
            )
        )

        val stats = engine.stats()
        assertEquals(3, stats.total)
        assertEquals(2, stats.wins)
        assertEquals(1, stats.losses)
        assertEquals(0, stats.draws)
        assertEquals(66, stats.winRatePct)
        assertEquals(1, stats.firstTotal)
        assertEquals(1, stats.firstWins)
        assertEquals(2, stats.secondTotal)
        assertEquals(1, stats.secondWins)
        assertEquals(1, stats.cleanSecondLosses)
        assertTrue(engine.summaryLine().contains("3 maç: 2G 1M 0B"))

        val json = engine.toJson()
        val restored = MatchHistoryEngine(maxRecords = 5)
        restored.loadFromJson(json)
        val stats2 = restored.stats()
        assertEquals(stats, stats2)
        assertEquals(59, restored.recent(1).single().myScore)
    }

    @Test
    fun excludesIncompleteMatchesFromWinRateAndTracksPartialCount() {
        val engine = MatchHistoryEngine(maxRecords = 5)
        engine.record(
            MatchRecord(
                timestampMs = 1000L, myScore = 60, oppScore = 40, wentFirst = true,
                myTurns = 4, wrongPlacements = 0, endgameActivations = 0, avgAnalysisMs = 900L,
                rows = 9, cols = 7, complete = true
            )
        )
        engine.record(
            MatchRecord(
                timestampMs = 2000L, myScore = 0, oppScore = 13, wentFirst = false,
                myTurns = 1, wrongPlacements = 0, endgameActivations = 0, avgAnalysisMs = 900L,
                rows = 9, cols = 7, complete = false
            )
        )
        val stats = engine.stats()
        assertEquals(1, stats.total)
        assertEquals(1, stats.wins)
        assertEquals(0, stats.losses)
        assertEquals(1, stats.incompleteCount)
        assertEquals(100, stats.winRatePct)
        assertTrue(engine.summaryLine().contains("1 yarım"))

        val restored = MatchHistoryEngine(maxRecords = 5)
        restored.loadFromJson(engine.toJson())
        assertEquals(stats, restored.stats())
        assertEquals(false, restored.recent(1).single().complete)
    }

    @Test
    fun matchAuditEvaluatorMeasuresAccuracyAndReportsWrongPredictions() {
        val turns = listOf(
            TurnAuditEntry(
                runNo = 23,
                placements = listOf(
                    TurnAuditPlacement(CellPos(6, 2), 'O', 100),
                    TurnAuditPlacement(CellPos(7, 5), 'M', 100) // M#5 A#23 hatası: gerçek L
                )
            ),
            TurnAuditEntry(
                runNo = 24,
                placements = listOf(
                    TurnAuditPlacement(CellPos(1, 5), 'A', 100)
                )
            )
        )
        val truth = mapOf(
            CellPos(6, 2) to 'O',
            CellPos(7, 5) to 'L',
            CellPos(1, 5) to 'A'
        )
        val report = MatchAuditEvaluator.evaluate(turns, truth, scoreDrifts = 1, animGuards = 2)
        assertEquals(3, report.totalRecommended)
        assertEquals(2, report.correctRecommended)
        assertEquals(66, report.accuracyPct)
        assertEquals(1, report.wrongRecommendations.size)
        val wrong = report.wrongRecommendations.single()
        assertEquals(23, wrong.runNo)
        assertEquals('M', wrong.predicted)
        assertEquals('L', wrong.actual)
        val block = report.formatLogBlock(5)
        assertTrue(block.contains("M#5 Denetim: önerilen=2/3 (%66)"))
        assertTrue(block.contains("YANLIŞ A#23 (8,6): öneri=M (%100) gerçek=L"))
    }

    @Test
    fun mergeFromJsonDeduplicatesAndOrdersByTimestamp() {
        val engine = MatchHistoryEngine(maxRecords = 10)
        engine.record(
            MatchRecord(
                timestampMs = 5_000L, myScore = 58, oppScore = 52, wentFirst = true,
                myTurns = 4, wrongPlacements = 0, endgameActivations = 0, avgAnalysisMs = 900L,
                rows = 9, cols = 7
            )
        )
        val other = MatchHistoryEngine(maxRecords = 10)
        // Aynı maç (1 saniye farkla) tekilleştirilmeli
        other.record(
            MatchRecord(
                timestampMs = 5_800L, myScore = 58, oppScore = 52, wentFirst = true,
                myTurns = 4, wrongPlacements = 0, endgameActivations = 0, avgAnalysisMs = 900L,
                rows = 9, cols = 7
            )
        )
        // Daha eski ve daha yeni farklı maçlar eklenip sıralanmalı
        other.record(
            MatchRecord(
                timestampMs = 2_000L, myScore = 49, oppScore = 24, wentFirst = true,
                myTurns = 4, wrongPlacements = 0, endgameActivations = 1, avgAnalysisMs = 800L,
                rows = 9, cols = 7
            )
        )
        other.record(
            MatchRecord(
                timestampMs = 9_000L, myScore = 67, oppScore = 44, wentFirst = true,
                myTurns = 4, wrongPlacements = 0, endgameActivations = 1, avgAnalysisMs = 850L,
                rows = 9, cols = 7
            )
        )

        val added = engine.mergeFromJson(other.toJson())
        assertEquals(2, added)
        assertEquals(listOf(67, 58, 49), engine.recent(5).map { it.myScore })
    }

    @Test
    fun durationStatsComputeMinAvgMaxOverCompletedTimedMatchesOnly() {
        val engine = MatchHistoryEngine(maxRecords = 10)
        // Süresiz eski kayıt (durMs=0) istatistiğe dahil edilmemeli
        engine.record(
            MatchRecord(
                timestampMs = 1_000L, myScore = 60, oppScore = 40, wentFirst = true,
                myTurns = 4, wrongPlacements = 0, endgameActivations = 1, avgAnalysisMs = 900L,
                rows = 9, cols = 7, complete = true, durationMs = 0L
            )
        )
        // Yarım maç süresi min/ort/maks istatistiğine dahil edilmemeli
        engine.record(
            MatchRecord(
                timestampMs = 2_000L, myScore = 15, oppScore = 10, wentFirst = true,
                myTurns = 2, wrongPlacements = 0, endgameActivations = 0, avgAnalysisMs = 900L,
                rows = 9, cols = 7, complete = false, durationMs = 20_000L
            )
        )
        engine.record(
            MatchRecord(
                timestampMs = 3_000L, myScore = 66, oppScore = 42, wentFirst = true,
                myTurns = 4, wrongPlacements = 0, endgameActivations = 1, avgAnalysisMs = 900L,
                rows = 9, cols = 7, complete = true, durationMs = 90_000L
            )
        )
        engine.record(
            MatchRecord(
                timestampMs = 4_000L, myScore = 70, oppScore = 48, wentFirst = false,
                myTurns = 5, wrongPlacements = 0, endgameActivations = 1, avgAnalysisMs = 850L,
                rows = 9, cols = 7, complete = true, durationMs = 210_000L
            )
        )

        val stats = engine.stats()
        assertEquals(2, stats.durationCount)
        assertEquals(90_000L, stats.minDurationMs)
        assertEquals(150_000L, stats.avgDurationMs)
        assertEquals(210_000L, stats.maxDurationMs)
        assertEquals("45sn", formatMatchDuration(45_000L))
        assertEquals("1dk 30sn", formatMatchDuration(90_000L))
        assertEquals("1sa 05dk", formatMatchDuration(3_900_000L))

        val restored = MatchHistoryEngine(maxRecords = 10)
        restored.loadFromJson(engine.toJson())
        assertEquals(stats, restored.stats())
    }
}
