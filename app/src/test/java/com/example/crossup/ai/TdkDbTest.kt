package com.example.crossup.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class TdkDbTest {

    @Test
    fun foldNormalizesTurkishCharactersAndCircumflexes() {
        assertEquals("istanbul", TdkDb.fold("İSTANBUL"))
        assertEquals("isik", TdkDb.fold("IŞIK"))
        assertEquals("cagdas", TdkDb.fold("ÇAĞDAŞ"))
        assertEquals("ozgur", TdkDb.fold("ÖZGÜR"))
        assertEquals("kar", TdkDb.fold("KÂR"))
        assertEquals("milli", TdkDb.fold("MİLLÎ"))
    }

    @Test
    fun stemsFiltersStopWordsAndTruncatesToFiveChars() {
        val stems = TdkDb.stems("Bir evin içinde bulunan TABAKLI (TERAZİ) aleti")
        // "bir", "icinde" stop-word; "evin" -> "evin", "bulunan" -> "bulun", "tabakli" -> "tabak", "terazi" -> "teraz", "aleti" -> "aleti"
        assertFalse("bir" in stems)
        assertFalse("icind" in stems)
        assertTrue("evin" in stems)
        assertTrue("bulun" in stems)
        assertTrue("tabak" in stems)
        assertTrue("teraz" in stems)
        assertTrue("aleti" in stems)
    }

    @Test
    fun bm25PrefersConciseSynonymOverBloatedDefinition() {
        val db = TdkDb.fromLinesForTest(
            listOf(
                "ŞEMS\tgunes",
                "KÜRE\tgunes siste etraf donen buyuk gok cismi yildiz gezeg uzay",
                "AYNA\tyuzey isigi yansi cam",
                "YAZI\tgunes isigi duvar okuma yazma metin harf kalem kagit"
            )
        )
        val hits = db.search(4, "????", TdkDb.stems("Güneş"))
        assertEquals("ŞEMS", hits.first().word)
        assertTrue(hits[0].score > hits[1].score * 1.5)
        assertEquals("ŞEMS", db.canonicalWord("sems"))
    }

    @Test
    fun invertedIndexRewardsMultiStemCoverageAndPattern() {
        val db = TdkDb.fromLinesForTest(
            listOf(
                "TERAZİ\tolcme aleti agirl tarti",
                "METRE\tolcme aleti uzunl",
                "KANTAR\tagirl tarti buyuk olcme aleti demir",
                "CEKUL\tdikey hiza aleti"
            )
        )
        val hits = db.search(6, "T?????", TdkDb.stems("ağırlık ölçme aleti"))
        assertEquals(1, hits.size)
        assertEquals("TERAZİ", hits[0].word)
        assertEquals(3, hits[0].matched)
    }

    @Test
    fun vowelDropAndConsonantSofteningMatchBaseStems() {
        val db = TdkDb.fromLinesForTest(
            listOf(
                "HORTUM\tfil burun uzun organ",
                "ÇARIK\tayak giyil deri",
                "KALP\tkan pompa organ"
            )
        )
        // "burnu" -> "burun" ünlü düşmesi ile eşleşmeli
        val h1 = db.search(6, "??????", TdkDb.stems("Filin burnu"))
        assertEquals("HORTUM", h1.firstOrNull()?.word)
        // "ayağı" -> "ayagi" -> "ayak" ünsüz yumuşaması ile eşleşmeli
        val h2 = db.search(5, "?????", TdkDb.stems("Ayağı koruyan deri"))
        assertEquals("ÇARIK", h2.firstOrNull()?.word)
    }

    @Test
    fun adjacentBigramBoostsExactPhraseOrder() {
        val db = TdkDb.fromLinesForTest(
            listOf(
                "MARTI\tdeniz kusu beyaz kanat",
                "BALIK\tdeniz canli solun kusu"
            )
        )
        val hits = db.search(5, "?????", TdkDb.stems("Deniz kuşu"))
        assertEquals("MARTI", hits.first().word)
        assertTrue(hits[0].score > hits[1].score)
    }

    @Test
    fun binaryIndexRoundTripMatchesTextIndex() {
        val textDb = TdkDb.fromLinesForTest(
            listOf(
                "ŞEMS\tgunes",
                "MARTI\tdeniz kusu beyaz kanat",
                "TERAZİ\tolcme aleti agirl tarti",
                "KALMAK\tbulun yerles durm"
            )
        )
        val baos = ByteArrayOutputStream()
        textDb.writeBinaryIndex(baos)
        val binDb = TdkDb.fromBinaryForTest(baos.toByteArray())

        assertTrue(binDb.isLoaded)
        assertEquals(textDb.wordCount, binDb.wordCount)
        assertEquals(textDb.isWord("sems"), binDb.isWord("sems"))
        assertEquals(textDb.canonicalWord("terazi"), binDb.canonicalWord("terazi"))
        assertEquals(textDb.looksLikeWord("martilar"), binDb.looksLikeWord("martilar"))
        assertEquals(textDb.searchBlank("k", "lmak", 1, "?"), binDb.searchBlank("k", "lmak", 1, "?"))

        val tHits = textDb.search(5, "?????", TdkDb.stems("Deniz kuşu"))
        val bHits = binDb.search(5, "?????", TdkDb.stems("Deniz kuşu"))
        assertEquals(tHits.map { it.word }, bHits.map { it.word })
        assertEquals(tHits.first().score, bHits.first().score, 1e-9)
    }

    @Test
    fun matchPatternSupportsWildcardsTurkishFoldingAndLimit() {
        val db = TdkDb.fromLinesForTest(
            listOf(
                "ŞEMS\tgunes",
                "SEMT\tyore bolge",
                "SENA\tovgu",
                "SEDA\tses yank"
            )
        )
        // '_' ve '?' jokerleri aynı şekilde çalışmalı; 'S' hem 'S' hem 'Ş' ile (boardLetterFits) eşleşmeli
        val matches = db.matchPattern("S_M_", limit = 10)
        assertEquals(listOf("ŞEMS", "SEMT"), matches)
        val capped = db.matchPattern("S???", limit = 2)
        assertEquals(2, capped.size)
        assertTrue(db.matchPattern("", limit = 5).isEmpty())
    }
}
