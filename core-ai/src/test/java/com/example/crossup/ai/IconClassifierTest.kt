package com.example.crossup.ai

import com.example.crossup.parser.PixelSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs

class IconClassifierTest {

    private class IconCanvas(
        override val width: Int = 96,
        override val height: Int = 96,
        bg: Int = 0xDBEDDE
    ) : PixelSource {
        private val px = IntArray(width * height) { bg }

        override fun rgb(x: Int, y: Int): Int =
            if (x in 0 until width && y in 0 until height) px[y * width + x] else 0

        fun fillRect(x0: Int, y0: Int, x1: Int, y1: Int, color: Int) {
            for (y in maxOf(0, y0) until minOf(height, y1)) {
                for (x in maxOf(0, x0) until minOf(width, x1)) {
                    px[y * width + x] = color
                }
            }
        }

        fun fillCircle(cx: Int, cy: Int, r: Int, color: Int) {
            val r2 = r * r
            for (y in maxOf(0, cy - r)..minOf(height - 1, cy + r)) {
                for (x in maxOf(0, cx - r)..minOf(width - 1, cx + r)) {
                    val dx = x - cx; val dy = y - cy
                    if (dx * dx + dy * dy <= r2) px[y * width + x] = color
                }
            }
        }

        fun drawDiagBand(thickness: Int, color: Int) {
            for (y in 18 until 78) {
                for (x in 18 until 78) {
                    if (abs(x - y) <= thickness) px[y * width + x] = color
                }
            }
        }
    }

    private fun loadClassifier(): IconClassifier {
        val candidates = listOf(
            File("src/main/assets/icon_prototypes.json"),
            File("../app/src/main/assets/icon_prototypes.json"),
            File("app/src/main/assets/icon_prototypes.json")
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: error("icon_prototypes.json not found in test working directory")
        return IconClassifier.fromFile(file)
    }

    @Test
    fun blankCellReturnsNoPrediction() {
        val clf = loadClassifier()
        val blank = IconCanvas()
        assertNull(IconFeatureExtractor.extract(blank))
        assertTrue(clf.classify(blank, 6, "??????").isEmpty())
    }

    @Test
    fun classifiesSyntheticWatermelonGearRopeAndFewShotIcon() {
        val clf = loadClassifier()
        assertTrue(clf.prototypeCount() >= 40)

        // 1) Karpuz dilimi: kırmızı iç + yeşil kabuk + siyah çekirdekler
        val karpuz = IconCanvas()
        karpuz.fillRect(16, 48, 80, 62, 0x27AE60)
        karpuz.fillRect(20, 26, 76, 52, 0xE74C3C)
        karpuz.fillRect(36, 34, 40, 39, 0x1E272E)
        karpuz.fillRect(54, 34, 58, 39, 0x1E272E)
        val karpuzPreds = clf.classify(karpuz, targetLength = 6, pattern = "K????Z")
        assertTrue("Expected KARPUZ in $karpuzPreds", karpuzPreds.any { it.word == "KARPUZ" })

        // 2) Dişli çark: simetrik gri halka + merkez delik
        val disli = IconCanvas()
        disli.fillCircle(48, 48, 28, 0x6C757D)
        disli.fillCircle(48, 48, 12, 0xDBEDDE)
        disli.fillRect(44, 14, 52, 24, 0x495057)
        disli.fillRect(44, 72, 52, 82, 0x495057)
        disli.fillRect(14, 44, 24, 52, 0x495057)
        disli.fillRect(72, 44, 82, 52, 0x495057)
        val disliPreds = clf.classify(disli, targetLength = 5, pattern = "D????")
        assertTrue("Expected DİŞLİ in $disliPreds", disliPreds.any { it.word == "DİŞLİ" })

        // 3) Halat: çapraz kahve/hardal şerit
        val halat = IconCanvas()
        halat.drawDiagBand(thickness = 6, color = 0xC68B3C)
        val halatPreds = clf.classify(halat, targetLength = 5, pattern = "H????")
        assertTrue("Expected HALAT in $halatPreds", halatPreds.any { it.word == "HALAT" })

        // 4) Few-shot öğrenilmiş örnek eşleşmesi
        val custom = IconCanvas()
        custom.fillRect(20, 20, 72, 72, 0x8E44AD)
        clf.registerLearnedExample(custom, "PATLICAN")
        assertEquals(1, clf.learnedCount())
        val learnedPreds = clf.classify(custom, targetLength = 8, pattern = "????????")
        assertEquals("PATLICAN", learnedPreds.firstOrNull()?.word)
        assertEquals("few_shot", learnedPreds.firstOrNull()?.source)

        // 5) includeBuiltInProtos = false iken öğrenilmemiş ikonlarda yanlış prototip tahmini üretilmez
        assertTrue(clf.classify(karpuz, targetLength = 6, pattern = "K????Z", includeBuiltInProtos = false).isEmpty())
        assertEquals(
            "PATLICAN",
            clf.classify(custom, targetLength = 8, pattern = "????????", includeBuiltInProtos = false).firstOrNull()?.word
        )
    }
}
