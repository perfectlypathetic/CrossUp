package com.example.crossup.game

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BagTrackerTest {

    @Test
    fun replaysMatch1FairSplitWithExactReserves() {
        val bt = BagTracker()

        // A#1: boş=42, benim=6, geçmiş yok
        val a1 = bt.observe(42, 6, 0, 0, 0, histKnown = false, son4Banner = false, orangeSkipped = 0, turnChanged = false)
        assertEquals("initial", a1.mode)
        assertEquals(30, a1.pool)
        assertFalse(a1.fairSplitActive)

        // A#2: rakip 5 koydu (boş=37)
        val a2 = bt.observe(37, 6, 0, 5, 0, histKnown = true, son4Banner = false, orangeSkipped = 0, turnChanged = true)
        assertEquals("shared", a2.mode)
        assertEquals(1, a2.oppHeld)
        assertEquals(30, a2.pool)
        assertEquals(25, a2.bagAfterOppDraw)

        // A#3: ben 6 koydum, rakip 6 koydu (boş=25)
        val a3 = bt.observe(25, 6, 6, 6, 0, histKnown = true, son4Banner = false, orangeSkipped = 0, turnChanged = true)
        assertEquals("shared", a3.mode)
        assertEquals(0, a3.oppHeld)
        assertEquals(19, a3.pool)
        assertEquals(13, a3.bagAfterOppDraw)

        // A#4: ben 6 koydum, rakip 6 koydu (boş=13) -> torba 7 iken adil bölüşüm: rakip 4, benim rezerv 3
        val a4 = bt.observe(13, 6, 6, 6, 0, histKnown = true, son4Banner = false, orangeSkipped = 0, turnChanged = true)
        assertTrue(a4.fairSplitActive)
        assertEquals("fair_split", a4.mode)
        assertEquals(4, a4.oppHeld)
        assertEquals(3, a4.myReserve)
        assertEquals(0, a4.oppReserve)
        assertEquals(3, a4.pool)

        // A#5: ben 1 koydum, rakip 1 koydu (boş=11) -> rakip 3 elde, benim rezerv 2
        val a5 = bt.observe(11, 6, 1, 1, 0, histKnown = true, son4Banner = false, orangeSkipped = 0, turnChanged = true)
        assertTrue(a5.fairSplitActive)
        assertEquals("fair_split", a5.mode)
        assertEquals(3, a5.oppHeld)
        assertEquals(2, a5.myReserve)
        assertEquals(0, a5.oppReserve)
        assertEquals(2, a5.pool)

        // A#6: ben 0 (PAS), rakip 1 koydu (boş=10) -> rakip 2 elde, benim rezerv 2
        val a6 = bt.observe(10, 6, 0, 1, 0, histKnown = true, son4Banner = false, orangeSkipped = 0, turnChanged = true)
        assertTrue(a6.fairSplitActive)
        assertEquals(2, a6.oppHeld)
        assertEquals(2, a6.myReserve)
        assertEquals(2, a6.pool)

        // A#7: ben 6 koydum (rezerv 2'yi çektim), rakip 2 koydu -> boş=2, benim=2, son el
        val a7 = bt.observe(2, 2, 6, 2, 0, histKnown = true, son4Banner = false, orangeSkipped = 0, turnChanged = true)
        assertEquals("last_hand", a7.mode)
        assertEquals(0, a7.oppHeld)
        assertEquals(0, a7.pool)
        assertEquals(0, a7.myReserve)
    }

    @Test
    fun replaysMatch2FairSplitWithBannerAndShortRack() {
        val bt = BagTracker()
        bt.observe(42, 6, 0, 0, 0, histKnown = false, son4Banner = false, orangeSkipped = 0, turnChanged = false)
        bt.observe(31, 6, 6, 5, 0, histKnown = true, son4Banner = false, orangeSkipped = 0, turnChanged = true)
        val a10 = bt.observe(19, 6, 6, 6, 0, histKnown = true, son4Banner = false, orangeSkipped = 0, turnChanged = true)
        assertEquals(7, a10.bagAfterOppDraw)

        // A#11: torba 7 iken ben 6 koydum (4 çektim), rakip 6 koydu (3 çekti) -> banner son 4, raf=4, boş=7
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
        assertEquals(first.myReserve, repeat.myReserve)

        val shortNoBanner = bt.observe(9, 4, 5, 0, 0, histKnown = true, son4Banner = false, orangeSkipped = 0, turnChanged = true)
        assertEquals("empty_short_rack", shortNoBanner.mode)
        assertEquals(5, shortNoBanner.oppHeld)

        bt.reset()
        assertFalse(bt.fairSplitActive)
    }
}
