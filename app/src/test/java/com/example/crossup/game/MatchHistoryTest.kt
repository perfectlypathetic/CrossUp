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
}
