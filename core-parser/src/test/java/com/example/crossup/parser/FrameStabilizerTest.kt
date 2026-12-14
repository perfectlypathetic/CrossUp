package com.example.crossup.parser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameStabilizerTest {

    private class ArrayPx(
        override val width: Int,
        override val height: Int,
        bg: Int = 0xFEFEFE
    ) : PixelSource {
        private val data = IntArray(width * height) { bg }

        override fun rgb(x: Int, y: Int): Int =
            if (x in 0 until width && y in 0 until height) data[y * width + x] else 0

        fun fillRect(x0: Int, y0: Int, x1: Int, y1: Int, color: Int) {
            for (y in maxOf(0, y0) until minOf(height, y1)) {
                for (x in maxOf(0, x0) until minOf(width, x1)) {
                    data[y * width + x] = color
                }
            }
        }
    }

    @Test
    fun identicalFramesAreStableAndAnimatedBoardIsUnstable() {
        val a = ArrayPx(400, 600, 0xDCE8DC)
        val b = ArrayPx(400, 600, 0xDCE8DC)
        val diffSame = FrameStabilizer.computeDiff(a, b, stride = 4)
        assertTrue(FrameStabilizer.isStable(diffSame))
        assertEquals(0.0, diffSame.boardDiffRatio, 1e-6)

        // Tahta bölgesinde büyük bir animasyon / kare kayması simüle et
        b.fillRect(60, 180, 340, 420, 0xE6AD55)
        val diffAnim = FrameStabilizer.computeDiff(a, b, stride = 4)
        assertFalse(FrameStabilizer.isStable(diffAnim))
        assertTrue(diffAnim.boardDiffRatio > 0.1)
    }

    @Test
    fun reconcileScoresAcceptsConsensusAndRejectsFlicker() {
        val ok = FrameStabilizer.reconcileScores(18 to 14, 18 to 14, prevMy = 12, prevOpp = 14)
        assertTrue(ok.stable)
        assertEquals(18, ok.myScore)
        assertEquals(14, ok.oppScore)

        val flicker = FrameStabilizer.reconcileScores(188 to 14, 18 to 14, prevMy = 12, prevOpp = 14)
        assertFalse(flicker.stable)
        assertNull(flicker.myScore)
        assertEquals(14, flicker.oppScore)

        val progressing = FrameStabilizer.reconcileScores(22 to 14, 12 to 14, prevMy = 12, prevOpp = 14)
        assertFalse(progressing.stable)
        assertEquals(22, progressing.myScore)
    }

    @Test
    fun detectsGreenBadgeAndOpponentBalloonOcclusion() {
        val px = ArrayPx(200, 200, 0xDFD9CE)
        val cleanRect = Rect(10, 10, 90, 90)
        assertFalse(FrameStabilizer.detectTransientOcclusion(px, cleanRect).occluded)

        // Yeşil +1 rozeti
        val badgeRect = Rect(100, 10, 180, 90)
        px.fillRect(150, 12, 178, 38, 0x2EAD5B)
        val badgeOcc = FrameStabilizer.detectTransientOcclusion(px, badgeRect)
        assertTrue(badgeOcc.occluded)
        assertEquals("rozet", badgeOcc.kind)

        // Rakip konuşma / avatar balonu (mavi)
        val balloonRect = Rect(10, 100, 90, 180)
        px.fillRect(30, 105, 85, 145, 0x2E86DE)
        val balloonOcc = FrameStabilizer.detectTransientOcclusion(px, balloonRect)
        assertTrue(balloonOcc.occluded)
        assertEquals("rakip_balonu", balloonOcc.kind)
    }

    @Test
    fun detectsSon4BannerTextFromRealOcrSamplesAndIgnoresScoreBars() {
        assertTrue(FrameStabilizer.isSon4BannerText("rT navuzunaa na nleler bitince en)", "II, SOn 4 namie! ni alan kazanır."))
        assertTrue(FrameStabilizer.isSon4BannerText("nleler bitince eny", "II, SOII 4 IlaIIIIe: ini alan kazanır."))
        assertTrue(FrameStabilizer.isSon4BannerText("Harf havuzunda harf kalmadı", "son 4 hamle!"))
        assertFalse(FrameStabilizer.isSon4BannerText("Sen 20", "25 mutikok"))
        assertFalse(FrameStabilizer.isSon4BannerText("Sen 47", "42 abc"))
    }

    @Test
    fun parsesExactRemainingTurnsFromSonKBannerTexts() {
        assertEquals(4, FrameStabilizer.parseSon4Remaining("Harf havuzunda harf kalmadı, son 4 hamle!"))
        assertEquals(3, FrameStabilizer.parseSon4Remaining("Harf havuzunda harf kalmadı, son 3 hamle!"))
        assertEquals(2, FrameStabilizer.parseSon4Remaining("Harf havuzunda harf kalmadı, son 2 hamle!"))
        assertEquals(1, FrameStabilizer.parseSon4Remaining("Harf havuzunda harf kalmadı, son 1 hamle!"))
        assertEquals(4, FrameStabilizer.parseSon4Remaining("II, SOn 4 naMie! ni alan kazanır."))
        assertEquals(1, FrameStabilizer.parseSon4Remaining("II, Son l hamle!"))
        assertEquals(1, FrameStabilizer.parseSon4Remaining("II, Soninamie! ni alan kazanır."))
        assertEquals(null, FrameStabilizer.parseSon4Remaining("Sen 20 25 mutikok"))
        assertEquals(null, FrameStabilizer.parseSon4Remaining("sonra gider"))
    }

    @Test
    fun parsesTurnTimerAndDetectsDoublePassTurnAdvance() {
        assertEquals(38, FrameStabilizer.parseTurnTimerSec("38"))
        assertEquals(40, FrameStabilizer.parseTurnTimerSec(" 40 "))
        assertEquals(0, FrameStabilizer.parseTurnTimerSec("0"))
        assertNull(FrameStabilizer.parseTurnTimerSec("99"))
        assertNull(FrameStabilizer.parseTurnTimerSec(""))

        // Aynı tur içinde normal geri sayım -> yeni tur değil
        assertFalse(FrameStabilizer.isTurnAdvancedByTimer(38, 10_000L, 30, 18_000L))
        // 2 sn altı hızlı tekrar -> gürültüye karşı yeni tur değil
        assertFalse(FrameStabilizer.isTurnAdvancedByTimer(38, 10_000L, 38, 11_500L))
        // Çift Pas sonrası sayaç yeniden 40/38'e sıçradı -> yeni tur
        assertTrue(FrameStabilizer.isTurnAdvancedByTimer(35, 10_000L, 38, 17_000L))
        // Sayaç neredeyse aynı değerde ama gerçek süre > fark + 5s -> yeni tur
        assertTrue(FrameStabilizer.isTurnAdvancedByTimer(38, 10_000L, 36, 28_000L))
    }
}
