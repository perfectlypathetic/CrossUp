package com.example.crossup.game

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HudBadgeTest {

    private fun basePlan(
        winPct: Int? = null,
        diff: Double? = null,
        phaseTag: String = ""
    ) = Plan(
        placements = emptyList(),
        expectedValue = 0.0,
        pass = false,
        winProbabilityPct = winPct,
        endgameDiff = diff,
        phaseTag = phaseTag
    )

    @Test
    fun fairSplitOnlyShowsReserveBadgeWithNeutralTone() {
        val badge = HudBadgeFormatter.build(
            fairSplitActive = true,
            myReserve = 2,
            oppReserve = 0,
            plan = basePlan()
        )
        assertFalse(badge.isEmpty)
        assertEquals("Rezerv: Sen 2 · Rakip 0", badge.reserveText)
        assertEquals("", badge.outcomeText)
        assertEquals(HudTone.NEUTRAL, badge.tone)
        assertEquals("Rezerv: Sen 2 · Rakip 0", badge.formatCompact())
    }

    @Test
    fun preEndgamePopulatesWinPercentageDiffAndToneThresholds() {
        val high = HudBadgeFormatter.build(
            fairSplitActive = true,
            myReserve = 1,
            oppReserve = 1,
            plan = basePlan(winPct = 74, diff = 5.4, phaseTag = HudBadgeFormatter.PHASE_PRE_ENDGAME)
        )
        assertEquals(HudTone.POSITIVE, high.tone)
        assertEquals("Rezerv: Sen 1 · Rakip 1   ·   Ön-Son4 %74 (+5.4)", high.formatCompact())

        val mid = HudBadgeFormatter.build(
            fairSplitActive = false,
            myReserve = 0,
            oppReserve = 0,
            plan = basePlan(winPct = 45, diff = -1.0, phaseTag = HudBadgeFormatter.PHASE_PRE_ENDGAME)
        )
        assertEquals(HudTone.WARNING, mid.tone)
        assertEquals("Ön-Son4 %45 (-1)", mid.formatCompact())

        val low = HudBadgeFormatter.build(
            fairSplitActive = false,
            myReserve = 0,
            oppReserve = 0,
            plan = basePlan(winPct = 22, diff = -6.2, phaseTag = HudBadgeFormatter.PHASE_PRE_ENDGAME)
        )
        assertEquals(HudTone.DANGER, low.tone)
        assertEquals("Ön-Son4 %22 (-6.2)", low.formatCompact())
    }

    @Test
    fun endgamePopulatesExactVerdictAndSuppressedDuringOppPreview() {
        val win = HudBadgeFormatter.build(
            fairSplitActive = true,
            myReserve = 2,
            oppReserve = 0,
            plan = basePlan(diff = 4.0, phaseTag = HudBadgeFormatter.PHASE_ENDGAME)
        )
        assertEquals(HudTone.POSITIVE, win.tone)
        assertEquals("Rezerv: Sen 2 · Rakip 0   ·   Son4 +4 KAZANIRSIN", win.formatCompact())

        val draw = HudBadgeFormatter.build(
            fairSplitActive = false,
            myReserve = 0,
            oppReserve = 0,
            plan = basePlan(diff = 0.0, phaseTag = HudBadgeFormatter.PHASE_ENDGAME)
        )
        assertEquals(HudTone.WARNING, draw.tone)
        assertEquals("Son4 0 BERABERE", draw.formatCompact())

        val loss = HudBadgeFormatter.build(
            fairSplitActive = false,
            myReserve = 0,
            oppReserve = 0,
            plan = basePlan(diff = -3.0, phaseTag = HudBadgeFormatter.PHASE_ENDGAME)
        )
        assertEquals(HudTone.DANGER, loss.tone)
        assertEquals("Son4 -3 GERİDE", loss.formatCompact())

        val preview = HudBadgeFormatter.build(
            fairSplitActive = true,
            myReserve = 2,
            oppReserve = 0,
            plan = basePlan(diff = 4.0, phaseTag = HudBadgeFormatter.PHASE_ENDGAME),
            oppLivePreview = true
        )
        assertTrue(preview.isEmpty)
    }
}
