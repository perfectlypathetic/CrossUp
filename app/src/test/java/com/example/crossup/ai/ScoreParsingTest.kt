package com.example.crossup.ai

import com.example.crossup.game.AnalysisFrameHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ScoreParsingTest {

    @Test
    fun extractScoreNumberIgnoresTrailingTriangleDigitArtifactOnLeftSide() {
        assertEquals(52, TdkMatcher.extractScoreNumber("Sen 52 2", isLeft = true))
        assertEquals(48, TdkMatcher.extractScoreNumber("Sen 48", isLeft = true))
        assertEquals(2, TdkMatcher.extractScoreNumber("Sen 2", isLeft = true))
        assertEquals(0, TdkMatcher.extractScoreNumber("Sen O", isLeft = true))
        assertEquals(47, TdkMatcher.extractScoreNumber("47 Freq", isLeft = false))
        assertNull(TdkMatcher.extractScoreNumber("Sen", isLeft = true))
    }

    @Test
    fun guardSummaryScorePreservesTrackedScoreOnSevereDrop() {
        assertEquals(32, AnalysisFrameHelper.guardSummaryScore(screenScore = 2, trackedScore = 32, side = "ben"))
        assertEquals(52, AnalysisFrameHelper.guardSummaryScore(screenScore = 52, trackedScore = 32, side = "ben"))
        assertEquals(47, AnalysisFrameHelper.guardSummaryScore(screenScore = null, trackedScore = 47, side = "rakip"))
        assertEquals(1, AnalysisFrameHelper.guardSummaryScore(screenScore = 1, trackedScore = 4, side = "ben"))
    }
}
