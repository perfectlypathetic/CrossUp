package com.example.crossup.game

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BagTrackerTest {

    @Test
    fun replaysMatch4StandardSharedBagWithoutPrematureFairSplit() {
        val bt = BagTracker()

        // A#17: boş=42, benim=6, geçmiş yok
        val a17 = bt.observe(42, 6, 0, 0, 0, histKnown = false, son4Banner = false, orangeSkipped = 0, turnChanged = false)
        assertEquals("initial", a17.mode)
        assertEquals(30, a17.pool)
        assertFalse(a17.fairSplitActive)

        // A#18: rakip 5 koydu (boş=37)
        val a18 = bt.observe(37, 6, 0, 5, 0, histKnown = true, son4Banner = false, orangeSkipped = 0, turnChanged = true)
        assertEquals("shared", a18.mode)
        assertEquals(1, a18.oppHeld)
        assertEquals(30, a18.pool)
        assertEquals(25, a18.bagAfterOppDraw)

        // A#19: ben 6 koydum, rakip 6 koydu (boş=25)
        val a19 = bt.observe(25, 6, 6, 6, 0, histKnown = true, son4Banner = false, orangeSkipped = 0, turnChanged = true)
        assertEquals("shared", a19.mode)
        assertEquals(0, a19.oppHeld)
        assertEquals(19, a19.pool)
        assertEquals(13, a19.bagAfterOppDraw)

        // A#20: ben 6 koydum, rakip 6 koydu (boş=13) -> standart kural: rakip 0 elde + 6 çeker, torba=1 kalır
        val a20 = bt.observe(13, 6, 6, 6, 0, histKnown = true, son4Banner = false, orangeSkipped = 0, turnChanged = true)
        assertFalse(a20.fairSplitActive)
        assertEquals("shared", a20.mode)
        assertEquals(0, a20.oppHeld)
        assertEquals(7, a20.pool)
        assertEquals(6, a20.oppFresh)
        assertEquals(1, a20.bagAfterOppDraw)
        assertEquals(0, a20.myReserve)
        assertEquals(0, a20.oppReserve)

        // A#21: ben 6 koydum, rakip 6 koydu -> boş=1, benim=1, son el
        val a21 = bt.observe(1, 1, 6, 6, 0, histKnown = true, son4Banner = false, orangeSkipped = 0, turnChanged = true)
        assertEquals("last_hand", a21.mode)
        assertEquals(0, a21.oppHeld)
        assertEquals(0, a21.pool)
    }

    @Test
    fun replaysMatch1StandardSharedDrawWhenOppPlayedThree() {
        val bt = BagTracker()
        bt.observe(42, 6, 0, 0, 0, histKnown = false, son4Banner = false, orangeSkipped = 0, turnChanged = false)
        bt.observe(31, 6, 6, 5, 0, histKnown = true, son4Banner = false, orangeSkipped = 0, turnChanged = true)
        bt.observe(22, 6, 6, 3, 0, histKnown = true, son4Banner = false, orangeSkipped = 0, turnChanged = true)

        // M#1 A#5: boş=13, rakip 3 koydu -> elde=3, torba=4, sırası gelince 3 çeker ve 1 kalır
        val a5 = bt.observe(13, 6, 6, 3, 0, histKnown = true, son4Banner = false, orangeSkipped = 0, turnChanged = true)
        assertFalse(a5.fairSplitActive)
        assertEquals("shared", a5.mode)
        assertEquals(3, a5.oppHeld)
        assertEquals(4, a5.pool)
        assertEquals(3, a5.oppFresh)
        assertEquals(1, a5.bagAfterOppDraw)
    }

    @Test
    fun detectsObservedFairSplitOnlyWhenShortRackWithPositivePreviousBagAppears() {
        val bt = BagTracker()
        bt.observe(42, 6, 0, 0, 0, histKnown = false, son4Banner = false, orangeSkipped = 0, turnChanged = false)
        bt.observe(31, 6, 6, 5, 0, histKnown = true, son4Banner = false, orangeSkipped = 0, turnChanged = true)
        val a10 = bt.observe(19, 6, 6, 6, 0, histKnown = true, son4Banner = false, orangeSkipped = 0, turnChanged = true)
        assertEquals(7, a10.bagAfterOppDraw)

        // A#11: torba 7 iken oyun rafı 4'te bıraktı ve Son4 banner çıktı -> gözlenen kısa raf adil bölüşümü
        val a11 = bt.observe(7, 4, 6, 6, 0, histKnown = true, son4Banner = true, orangeSkipped = 0, turnChanged = true)
        assertEquals("empty_banner", a11.mode)
        assertTrue(a11.fairSplitActive)
        assertEquals(3, a11.oppHeld)
        assertEquals(0, a11.pool)
    }

    @Test
    fun idempotentWhenTurnUnchangedAndResetsCleanly() {
        val bt = BagTracker()
        bt.observe(42, 6, 0, 0, 0, histKnown = false, son4Banner = false, orangeSkipped = 0, turnChanged = false)
        val first = bt.observe(13, 6, 6, 6, 0, histKnown = true, son4Banner = false, orangeSkipped = 0, turnChanged = true)
        val repeat = bt.observe(13, 6, 6, 6, 0, histKnown = true, son4Banner = false, orangeSkipped = 0, turnChanged = false)
        assertEquals(first.oppHeld, repeat.oppHeld)
        assertEquals(first.bagAfterOppDraw, repeat.bagAfterOppDraw)

        val btLow = BagTracker()
        btLow.observe(42, 6, 0, 0, 0, histKnown = false, son4Banner = false, orangeSkipped = 0, turnChanged = false)
        btLow.observe(13, 6, 6, 6, 0, histKnown = true, son4Banner = false, orangeSkipped = 0, turnChanged = true)
        val normalExhaust = btLow.observe(9, 4, 5, 0, 0, histKnown = true, son4Banner = false, orangeSkipped = 0, turnChanged = true)
        assertEquals("empty_short_rack", normalExhaust.mode)
        assertFalse(normalExhaust.fairSplitActive)

        val btSplit = BagTracker()
        btSplit.observe(42, 6, 0, 0, 0, histKnown = false, son4Banner = false, orangeSkipped = 0, turnChanged = false)
        btSplit.observe(19, 6, 6, 6, 0, histKnown = true, son4Banner = false, orangeSkipped = 0, turnChanged = true)
        val observedSplit = btSplit.observe(9, 4, 5, 0, 0, histKnown = true, son4Banner = false, orangeSkipped = 0, turnChanged = true)
        assertEquals("empty_short_rack", observedSplit.mode)
        assertEquals(5, observedSplit.oppHeld)
        assertTrue(observedSplit.fairSplitActive)

        btSplit.reset()
        assertFalse(btSplit.fairSplitActive)
    }
}
