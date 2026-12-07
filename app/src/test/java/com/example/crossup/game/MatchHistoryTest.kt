package com.example.crossup.game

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
    fun correctsProvisionalFirstTurnWhenOpponentMovesBeforeUs() {
        val tracker = MatchSessionTracker()
        // İlk analizde tahta boşken kullanıcı Analiz'e basar -> geçici olarak true
        tracker.onTurnObserved(
            filledCount = 0, lastIPlayed = false, oppCellsNow = 0, wrongAdded = 0
        )
        // İkinci analizde kullanıcı oynamamış ama rakip 6 harf koymuş -> ilk sıra rakibinmiş!
        tracker.onTurnObserved(
            filledCount = 6, lastIPlayed = false, oppCellsNow = 6, wrongAdded = 0
        )
        val field = MatchSessionTracker::class.java.getDeclaredField("wentFirst")
        field.isAccessible = true
        assertEquals(false, field.get(tracker))
    }
}
