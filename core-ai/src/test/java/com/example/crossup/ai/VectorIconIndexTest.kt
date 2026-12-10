package com.example.crossup.ai

import com.example.crossup.parser.PixelSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.abs

class VectorIconIndexTest {

    private class SolidCanvas(
        private val color: Int,
        override val width: Int = 64,
        override val height: Int = 64
    ) : PixelSource {
        override fun rgb(x: Int, y: Int): Int {
            val inner = x in 12 until (width - 12) && y in 12 until (height - 12)
            return if (inner) color else 0xFFFFFF
        }
    }

    @Test
    fun binaryRoundTripAndCosineRankingWork() {
        val index = VectorIconIndex()
        assertTrue(index.add("elma", floatArrayOf(3f, 0f, 0f, 0f)))
        assertTrue(index.add("ARMUT", floatArrayOf(0f, 4f, 0f, 0f)))
        assertTrue(index.add("ÜZÜM", floatArrayOf(2f, 2f, 0f, 0f)))

        val baos = ByteArrayOutputStream()
        index.writeBinary(baos)

        val restored = VectorIconIndex()
        val loaded = restored.loadBinary(ByteArrayInputStream(baos.toByteArray()))
        assertEquals(3, loaded)
        assertEquals(4, restored.dim)

        val hits = restored.search(floatArrayOf(0.95f, 0.25f, 0f, 0f), topK = 3, minScore = 0.5)
        assertEquals(listOf("ELMA", "ÜZÜM"), hits.map { it.first })
        assertTrue(abs(hits[0].second - 0.967) < 0.01)
    }

    @Test
    fun jsonRoundTripPreservesLabelsAndCapsPerLabelHistory() {
        val index = VectorIconIndex(maxPerLabel = 2)
        index.add("kedi", floatArrayOf(1f, 0f, 0f))
        index.add("kedi", floatArrayOf(0.9f, 0.1f, 0f))
        index.add("kedi", floatArrayOf(0.8f, 0.2f, 0f))
        index.add("kuş", floatArrayOf(0f, 0f, 1f))
        assertEquals(3, index.size)

        val json = index.toJson()
        val restored = VectorIconIndex(maxPerLabel = 2)
        assertEquals(3, restored.loadJson(json))
        val hits = restored.search(floatArrayOf(0f, 0f, 1f), topK = 2, minScore = 0.9)
        assertEquals("KUŞ", hits.single().first)
    }

    @Test
    fun learnableEmbedderIntegratesWithIconClassifier() {
        val base = File("../app/src/main/assets/icon_prototypes.json")
            .takeIf { it.isFile } ?: File("app/src/main/assets/icon_prototypes.json")
        val fakeEmbedder = object : LearnableIconEmbedder {
            val learned = VectorIconIndex()
            private fun feat(src: PixelSource): FloatArray {
                val rgb = src.rgb(src.width / 2, src.height / 2)
                return floatArrayOf(
                    ((rgb ushr 16) and 0xFF) / 255f,
                    ((rgb ushr 8) and 0xFF) / 255f,
                    (rgb and 0xFF) / 255f
                )
            }

            override fun learn(src: PixelSource, label: String) {
                learned.add(label, feat(src))
            }

            override fun predict(src: PixelSource): List<Pair<String, Double>> =
                learned.search(feat(src), topK = 4, minScore = 0.95)
        }

        val clf = if (base.isFile) IconClassifier.fromFile(base, fakeEmbedder) else IconClassifier.empty(fakeEmbedder)
        val pinkCrystal = SolidCanvas(0xD850C0)
        clf.registerLearnedExample(pinkCrystal, "KUVARS")

        val preds = clf.classify(pinkCrystal, 6, "K?V?RS")
        assertTrue(preds.any { it.word == "KUVARS" })
        assertTrue(fakeEmbedder.learned.size == 1)
    }

    @Test
    fun linearJsonParserHandlesLargeVectorsAndMergeDeduplicates() {
        val index = VectorIconIndex()
        val v1 = FloatArray(1000) { i -> if (i == 0) 1f else 0.001f }
        val v2 = FloatArray(1000) { i -> if (i == 10) 1f else 0f }
        assertTrue(index.add("a\"b\\c", v1))
        assertTrue(index.add("elma", v2))

        val json = index.toJson()
        val restored = VectorIconIndex()
        assertEquals(2, restored.loadJson(json))
        assertEquals(1000, restored.dim)

        // Neredeyse özdeş vektör yinelenmemeli, yeni vektör eklenmeli
        val other = VectorIconIndex()
        val v1Near = FloatArray(1000) { i -> if (i == 0) 1f else 0.0011f }
        val v3 = FloatArray(1000) { i -> if (i == 25) 1f else 0f }
        other.add("elma", v2)
        other.add("a\"b\\c", v1Near)
        other.add("armut", v3)

        val merged = restored.mergeJson(other.toJson())
        assertEquals(1, merged)
        assertEquals(3, restored.size)
    }
}
