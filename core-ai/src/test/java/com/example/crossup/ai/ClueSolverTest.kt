package com.example.crossup.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClueSolverTest {

    private fun testDb(): TdkDb = TdkDb.fromLinesForTest(
        listOf(
            "KROM\tkimya eleme simge cr",
            "ŞEMS\tgunes",
            "KÜRE\tgunes siste etraf donen buyuk gok cismi yildiz gezeg uzay",
            "KALMAK\tbulun yerles durm",
            "KILMAK\tyapma etmek",
            "MARTI\tdeniz kus",
            "SAYGI\thurmet deger",
            "SAYI\tadet rakam",
            "AR\tutanm haya siki",
            "SICAK\tisi yuksek ates",
            "SOĞUK\tdusuk isi buz",
            "ÇİZGİ\that cizik",
            "HAT\tcizgi ince yol",
            "İĞ\tyun bukm ekir",
            "PİJAMA\tgecelik giysi",
            "ÇAĞMAK\tgun gibi asikar",
            "IŞIMAK\tgun gibi aydin",
            "EŞELEMEK\tkaris esmek",
            "MARANGOZ\tagac isler ustas",
            "ERİŞTE\tcesit ev hamur"
        ) + (1..120).map { idx -> "KEL$idx\tdolgu tanim$idx ornek$idx" } +
            (1..8).map { idx -> "DEN$idx\tbulunca gorulur $idx" }
    )

    @Test
    fun solvesRuleBasedCluesDeterministically() {
        val solver = ClueSolver(testDb())

        assertEquals("O", solver.solve("OKSİJENİN SİMGESİ", 1, "?").candidates?.single()?.word)
        assertEquals("KROM", solver.solve("SİMGESİ CR", 4, "K???").candidates?.single()?.word)
        assertEquals("KE", solver.solve("K'NİN ADI", 2, "??").candidates?.single()?.word)
        assertEquals("L", solver.solve("50 (ROMEN)", 1, "?").candidates?.single()?.word)
        assertEquals("L", solver.solve("ELLİ (ROMEN)", 1, "?").candidates?.single()?.word)
        assertEquals("M", solver.solve("BİN (ROMEN)", 1, "?").candidates?.single()?.word)
        assertEquals("FA", solver.solve("4. NOTA", 2, "??").candidates?.single()?.word)
        assertEquals("DO", solver.solve("İLK NOTA", 2, "??").candidates?.single()?.word)
        assertEquals("F", solver.solve("7. HARF", 1, "?").candidates?.single()?.word)
        assertEquals("Z", solver.solve("SON HARF", 1, "?").candidates?.single()?.word)
        assertEquals("K", solver.solve("KUZEY (KIS.)", 1, "?").candidates?.single()?.word)
    }

    @Test
    fun handlesNegatedAntonymsAndRejectsUnknownNegatives() {
        val solver = ClueSolver(testDb())

        val knownNeg = solver.solve("SOĞUK DEĞİL", 5, "?????")
        assertEquals(listOf("SICAK"), knownNeg.candidates?.map { it.word })

        val unknownNeg = solver.solve("BİLİNMEYEN DEĞİL", 5, "?????")
        assertNull(unknownNeg.candidates)
        assertTrue(unknownNeg.reason.contains("DEĞİL"))
    }

    @Test
    fun solvesBlankFillAndBm25CluesStatelessly() {
        val solver = ClueSolver(testDb())

        // searchBlank(prefix, suffix, length, pattern) kelime içindeki boşluğa gelen harf(ler)i döndürür.
        val blank = solver.solve("K_LMAK", 1, "?")
        val blankWords = blank.candidates?.map { it.word }.orEmpty()
        assertTrue("A" in blankWords)
        assertTrue("I" in blankWords)

        val hyphenAsBlank = solver.solve("-ALMAK", 1, "?")
        assertEquals(listOf("K"), hyphenAsBlank.candidates?.map { it.word })

        val bm25 = solver.solve("Güneş", 4, "????")
        assertNotNull(bm25.candidates)
        assertEquals("ŞEMS", bm25.candidates!!.first().word)
        assertEquals(1.0, bm25.candidates!!.first().weight, 1e-6)
    }

    @Test
    fun rejectsShortOrUnreadablePictureClues() {
        val solver = ClueSolver(testDb())
        val pic = solver.solve("AB", 4, "????")
        assertNull(pic.candidates)
        assertTrue(pic.reason.contains("okunamadı"))
    }

    @Test
    fun solvesTabletMissesMonthSequenceCurrencyDroppedUnderscoreAndPicAffix() {
        val solver = ClueSolver(testDb())

        assertEquals("NİSAN", solver.solve("MARTTAN SONRAKİ", 5, "?????").candidates?.single()?.word)
        assertEquals("ARALIK", solver.solve("OCAKTAN ÖNCEKİ", 6, "??????").candidates?.single()?.word)
        assertEquals("KR", solver.solve("100'Ü 1LİRA", 2, "??").candidates?.single()?.word)
        assertEquals("KR", solver.solve("KURUŞ (KIS.)", 2, "??").candidates?.single()?.word)
        assertEquals("AR", solver.solve("UTANMA", 2, "??").candidates?.single()?.word)

        val droppedLeadingAyg = solver.solve("AYGI", 1, "?").candidates?.map { it.word }.orEmpty()
        assertTrue("S" in droppedLeadingAyg)
        val droppedLeadingAyi = solver.solve("AYI", 1, "?").candidates?.map { it.word }.orEmpty()
        assertTrue("S" in droppedLeadingAyi)

        val picAffix = solver.solvePicAffix("MA_Tİ", 1, "?")
        assertEquals(listOf("R"), picAffix.candidates?.map { it.word })

        // Yeni kural + zıt anlam + meta-stopword + belirsiz tek kök koruması + OCR düzeltmesi
        assertEquals("E", solver.solve("İKİNCİ ÜNLÜ", 1, "?").candidates?.single()?.word)
        assertEquals("S", solver.solve("VİRAJ BİÇİMİ", 1, "?").candidates?.single()?.word)
        assertEquals("I", solver.solve("TUZA KATILAN", 1, "?").candidates?.single()?.word)
        assertEquals("K", solver.solve("AİTLİK EKİ", 1, "?").candidates?.single()?.word)
        assertEquals(listOf("BURA", "ŞURA"), solver.solve("ORA KARŞITI", 4, "????").candidates?.map { it.word })
        assertEquals(listOf("SÖKME", "DOĞAL"), solver.solve("TAKMA KARŞITI", 5, "?????").candidates?.map { it.word })
        assertEquals("İĞ", solver.solve("YÜN BÜKER", 2, "??").candidates?.single()?.word)
        assertEquals(listOf("İJ"), solver.solvePicAffix("P_AMA", 2, "??").candidates?.map { it.word })
        assertNull(solver.solve("BULUNCA DENEN", 4, "????").candidates)
        assertEquals("HAT", solver.solve("ÇİZCİ", 3, "???").candidates?.firstOrNull()?.word)

        // Alfabe komşuluk ve 1-2 harflik CrossUp kural ipuçları
        assertEquals("GE", solver.solve("F'DEN SONRA", 2, "??").candidates?.single()?.word)
        assertEquals("KE", solver.solve("J'DEN SONRA", 2, "??").candidates?.single()?.word)
        assertEquals("K", solver.solve("J'DEN SONRA", 1, "?").candidates?.single()?.word)
        assertEquals("LE", solver.solve("ME'DEN ÖNCE", 2, "??").candidates?.single()?.word)
        assertEquals("M", solver.solve("N'DEN ÖNCE", 1, "?").candidates?.single()?.word)
        assertEquals("K", solver.solve("JİLE L ARASI", 1, "?").candidates?.single()?.word)
        assertEquals("K", solver.solve("J İLE L ARASI", 1, "?").candidates?.single()?.word)
        assertEquals("N", solver.solve("KUVVET BİRİMİ", 1, "?").candidates?.single()?.word)
        assertEquals("P", solver.solve("BASINÇ HARFİ", 1, "?").candidates?.single()?.word)
        assertEquals("Z", solver.solve("ÜÇÜNCÜ EKSEN", 1, "?").candidates?.single()?.word)
        assertEquals("H", solver.solve("RAGBİ KALESİ", 1, "?").candidates?.single()?.word)
        assertEquals("E", solver.solve("CİLT VİTAMİNİ", 1, "?").candidates?.single()?.word)
        assertEquals("HG", solver.solve("100 GRAM", 2, "??").candidates?.single()?.word)
        assertEquals("PR", solver.solve("LANSMAN İŞİ", 2, "??").candidates?.single()?.word)

        // ADB oturumu gerçek kaçan ipuçları: PRATİK KARŞITI, SAHTE DEĞİL, 21. HARF (2h), UYKU HARFİ, DE'NİN SERTİ, sıkı desen EŞELEM?K & desen yedeği
        assertEquals("TEORİ", solver.solve("PRATİK KARŞITI", 5, "?????").candidates?.firstOrNull()?.word)
        assertEquals("HAS", solver.solve("SAHTE DEĞİL", 3, "???").candidates?.single()?.word)
        assertEquals("RE", solver.solve("21. HARF", 2, "??").candidates?.single()?.word)
        assertEquals("Z", solver.solve("UYKU HARFİ", 1, "?").candidates?.single()?.word)
        assertEquals("TE", solver.solve("DE'NİN SERTİ", 2, "??").candidates?.single()?.word)
        assertEquals("T", solver.solve("DE'NİN SERTİ", 1, "?").candidates?.single()?.word)
        assertEquals("GE", solver.solve("KE'NİN YUMUŞAĞI", 2, "??").candidates?.single()?.word)
        assertEquals("EŞELEMEK", solver.solve("KARIŞTIRMAK", 8, "EŞELEM?K").candidates?.single()?.word)

        assertEquals("MARANGOZ", solver.solveByPatternOnly(8, "M??A?GOZ").candidates?.single()?.word)
        assertEquals("ERİŞTE", solver.solveByPatternOnly(6, "?R?ŞTE").candidates?.single()?.word)
        assertNull(solver.solveByPatternOnly(6, "??????").candidates)
        assertNull(solver.solveByPatternOnly(5, "K????").candidates)
    }

    @Test
    fun blankFillKeepsAllTiedCandidatesBeyondTenAndMarksMultiCandidateUntrusted() {
        val db = TdkDb.fromLinesForTest(
            listOf(
                "ŞARAÇ\tdin", "ŞARAP\tic", "ŞARBA\tx", "ŞARCI\tx",
                "ŞARDA\tx", "ŞAREN\tx", "ŞARFA\tx", "ŞARGA\tx",
                "ŞARHA\tx", "ŞARIK\tx", "ŞARİL\tx", "ŞARKI\tmuzik"
            )
        )
        val solver = ClueSolver(db)
        val res = solver.solve("ŞAR_", 2, "??")
        val cands = res.candidates
        assertNotNull(cands)
        assertTrue("12 aday arasından KI da korunmalı, gelen=${cands!!.map { it.word }}", cands.any { it.word == "KI" })
        assertTrue(cands.size >= 11)
        assertFalse("Çoklu blankFill sonucu fromDb=true olmamalı", cands.first().fromDb)
    }

    @Test
    fun solvesOcrDiacriticsSiUnitsAntonymsAndStopWordClues() {
        assertEquals("mahcubiyet", TdkDb.fold("MAHCUBÌYET"))
        assertEquals("mekan", TdkDb.fold("MEKÂN"))
        val db = TdkDb().apply {
            loadFromText(
                "ALIM\tbir malı satın alma işi\n" +
                    "ELMA\tamasya meyvesi gülgillerden tatlı meyve\n" +
                    "UTANMA\tmahcubiyet duyma durumu\n"
            )
        }
        val solver = ClueSolver(db)
        assertEquals("ALIM", solver.solve("SATIM KARŞITI", 4, "????").candidates?.first()?.word)
        assertEquals("MV", solver.solve("MİLYON VOLT", 2, "??").candidates?.first()?.word)
        assertEquals("YAHUT", solver.solve("YA DA", 5, "?????").candidates?.first()?.word)
        assertEquals("UTANMA", solver.solve("MAHCUBÌYET", 6, "??????").candidates?.first()?.word)
        assertEquals("ELMA", solver.solve("AMASYA MEYVESSİ", 4, "????").candidates?.first()?.word)
    }
}
