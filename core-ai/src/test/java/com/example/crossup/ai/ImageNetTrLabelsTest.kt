package com.example.crossup.ai

import com.example.crossup.parser.PixelSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ImageNetTrLabelsTest {

    private class SolidBox(
        override val width: Int = 64,
        override val height: Int = 64
    ) : PixelSource {
        override fun rgb(x: Int, y: Int): Int = if (x in 16..48 && y in 16..48) 0xE74C3C else 0xFFFFFF
    }

    @Test
    fun parsesCommentsTurkishUppercasingAndValidRange() {
        val raw = """
            # Başlık yorumu

            151	köpek,it
            281	kedi
            954	muz
            1000	gecersiz
            -1	gecersiz
            notnum	yok
            5	a
        """.trimIndent()
        val labels = ImageNetTrLabels.parse(raw)
        assertEquals(3, labels.classCount)
        assertEquals(4, labels.wordCount)
    }

    @Test
    fun sumsFineGrainedBreedProbabilitiesAndMapsConfidence() {
        val labels = ImageNetTrLabels.parse(
            """
            151	köpek
            152	köpek
            153	köpek
            281	kedi
            954	muz
            """.trimIndent()
        )
        val probs = FloatArray(1000)
        // Three dog breeds split probability mass; combined = 0.27 > cat's 0.15
        probs[151] = 0.10f
        probs[152] = 0.09f
        probs[153] = 0.08f
        probs[281] = 0.15f
        probs[954] = 0.02f // below DEFAULT_MIN_PROB (0.08)

        val hits = labels.predictFromProbabilities(probs, topK = 5)
        assertEquals(2, hits.size)
        assertEquals("KÖPEK", hits[0].first)
        assertEquals("KEDİ", hits[1].first)
        assertTrue(hits[0].second > hits[1].second)
        assertTrue(hits[0].second in 0.60..0.92)
        assertTrue(hits[1].second in 0.60..0.92)
    }

    @Test
    fun integratesWithIconClassifierPatternAndDictFilter() {
        val labels = ImageNetTrLabels.parse(
            """
            281	kedi
            948	elma
            954	muz
            """.trimIndent()
        )
        val probs = FloatArray(1000)
        probs[948] = 0.60f
        probs[281] = 0.30f

        val embedder = object : ExternalIconEmbedder {
            override fun predict(src: PixelSource) = labels.predictFromProbabilities(probs)
        }
        val protoFile = listOf(
            File("src/main/assets/icon_prototypes.json"),
            File("../app/src/main/assets/icon_prototypes.json"),
            File("app/src/main/assets/icon_prototypes.json")
        ).first { it.isFile }
        val clf = IconClassifier.fromFile(protoFile, embedder)

        val preds = clf.classify(
            src = SolidBox(),
            targetLength = 4,
            pattern = "E??A",
            isDictWord = { it == "ELMA" || it == "KEDİ" },
            includeBuiltInProtos = false
        )
        assertEquals(1, preds.size)
        assertEquals("ELMA", preds[0].word)
        assertEquals("embedder", preds[0].source)
    }

    @Test
    fun assetTsvIsValidAndComprehensive() {
        val tsv = listOf(
            File("src/main/assets/imagenet_tr.tsv"),
            File("../app/src/main/assets/imagenet_tr.tsv"),
            File("app/src/main/assets/imagenet_tr.tsv")
        ).first { it.isFile }
        val labels = tsv.inputStream().use { ImageNetTrLabels.load(it) }
        assertTrue("Expected >= 500 mapped classes, got ${labels.classCount}", labels.classCount >= 500)
        assertTrue("Expected >= 150 distinct Turkish words, got ${labels.wordCount}", labels.wordCount >= 150)

        val probs = FloatArray(ImageNetTrLabels.CLASS_COUNT)
        probs[948] = 0.85f // Granny Smith -> ELMA
        val hits = labels.predictFromProbabilities(probs)
        assertTrue("Expected ELMA in $hits", hits.any { it.first == "ELMA" })
    }
}
