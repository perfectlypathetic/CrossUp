package com.example.crossup.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClueTextJoinerTest {

    private fun testDb(): TdkDb = TdkDb.fromLinesForTest(
        listOf(
            "KUYRUKLU\tuzun kuyruk",
            "HİLAL\tyeni ay",
            "YAPILAN\tedilen is",
            "İŞ\tcalisma ugras",
            "YÖNETİCİ\tidare eden",
            "Sİ\tnota birimi",
            "KATIŞIKSIZ\tsaf ari",
            "AKTİVİTE\tetkinlik islem",
            "ÖLÇÜ\tbirim olcme"
        )
    )

    @Test
    fun joinsHyphenatedAndSplitTurkishWordsAcrossLines() {
        val joiner = ClueTextJoiner(testDb())

        val hyphenated = joiner.joinLines(
            listOf(
                ClueLine("KUYRUK-", 10, 30, 10, 0.85f),
                ClueLine("LU HİLAL", 40, 60, 10, 0.50f)
            )
        )
        assertEquals("KUYRUKLU HİLAL", hyphenated.text)

        val split = joiner.joinLines(
            listOf(
                ClueLine("KUYRUKL", 10, 30, 10, 0.85f),
                ClueLine("U HİLAL", 40, 60, 10, 0.50f)
            )
        )
        assertEquals("KUYRUKLU HİLAL", split.text)
        assertTrue(split.joins.contains("KUYRUKL+U"))
    }

    @Test
    fun doesNotJoinTwoValidSeparateTurkishWords() {
        val joiner = ClueTextJoiner(testDb())
        val res = joiner.joinLines(
            listOf(
                ClueLine("YAPILAN", 10, 30, 10, 0.85f),
                ClueLine("İŞ", 40, 60, 10, 0.30f)
            )
        )
        assertEquals("YAPILAN İŞ", res.text)
        assertEquals("", res.joins)
    }

    @Test
    fun joinsFullLinePossessiveSuffixDespiteNoteCollisionAndFixesSingleChar() {
        val joiner = ClueTextJoiner(testDb())

        val possessive = joiner.joinLines(
            listOf(
                ClueLine("YÖNETİCİ", 10, 30, 10, 0.90f),
                ClueLine("Sİ", 40, 60, 10, 0.20f)
            )
        )
        assertEquals("YÖNETİCİSİ", possessive.text)

        val singleFixed = joiner.joinLines(
            listOf(
                ClueLine("KATIŞIKSI", 10, 30, 10, 0.90f),
                ClueLine("N", 40, 60, 10, 0.10f)
            )
        )
        assertEquals("KATIŞIKSIZ", singleFixed.text)
        assertEquals("KATIŞIKSI+N→Z", singleFixed.joins)
    }

    @Test
    fun splitsGluedPrefixAndCleansOcrArtifacts() {
        val joiner = ClueTextJoiner(testDb())

        val glued = joiner.joinLines(
            listOf(
                ClueLine("AKTİVİT", 10, 30, 10, 0.90f),
                ClueLine("EÖLÇÜ", 40, 60, 10, 0.50f)
            )
        )
        assertEquals("AKTİVİTE ÖLÇÜ", glued.text)

        assertEquals("O_DU", ClueTextJoiner.fixZeroAsO("0_DU"))
        assertEquals("22. HARF", ClueTextJoiner.fixZeroAsO("22. HARF"))
        assertEquals("İZ", ClueTextJoiner.collapseDoubledOcr("İİZZ", clusters = 2))
        assertEquals("İİZZ", ClueTextJoiner.collapseDoubledOcr("İİZZ", clusters = 4))
    }

    @Test
    fun deduplicatesOverlappingLinesAndDetectsPictureSubClues() {
        val deduped = ClueTextJoiner.dedupOverlappingLines(
            listOf(
                ClueLine("K", top = 10, bottom = 30, left = 10, fill = 0.2f, right = 25),
                ClueLine("K_LMAK", top = 10, bottom = 32, left = 10, fill = 0.7f, right = 90)
            )
        )
        assertEquals(1, deduped.size)
        assertEquals("K_LMAK", deduped[0].text)

        assertTrue(ClueTextJoiner.isPicSubText(listOf(ClueLine("-LE", 0, 10, 0, 0.2f)), "-LE", greenBg = true))
        assertTrue(ClueTextJoiner.isPicSubText(listOf(ClueLine("rak", 0, 10, 0, 0.2f)), "RAK", greenBg = true))
        assertFalse(ClueTextJoiner.isPicSubText(listOf(ClueLine("DENİZ", 0, 10, 0, 0.5f)), "DENİZ", greenBg = true))

        assertEquals(
            "MA_Tİ",
            ClueTextJoiner.extractPicAffixPattern(
                listOf(ClueLine("ma-", 0, 10, 0, 0.2f), ClueLine("-tı", 20, 30, 0, 0.2f)),
                "MA- -Tİ"
            )
        )
        assertEquals(
            "P_STA",
            ClueTextJoiner.extractPicAffixPattern(
                listOf(ClueLine("p-", 0, 10, 0, 0.2f), ClueLine("-sta", 20, 30, 0, 0.2f)),
                "P- -STA"
            )
        )
        assertEquals(
            "LA_",
            ClueTextJoiner.extractPicAffixPattern(
                listOf(ClueLine("LA-C", 0, 10, 0, 0.2f), ClueLine("A", 20, 30, 0, 0.2f)),
                "LA-C A"
            )
        )
        assertEquals(
            "_RAL",
            ClueTextJoiner.extractPicAffixPattern(
                listOf(ClueLine("-ral", 0, 10, 0, 0.2f)),
                "-RAL"
            )
        )
        assertEquals(
            "DEV_",
            ClueTextJoiner.extractPicAffixPattern(
                listOf(ClueLine("dev-", 0, 10, 0, 0.2f)),
                "DEV-"
            )
        )
        assertEquals(
            listOf("P_AMA", "_AMA"),
            ClueTextJoiner.extractPicAffixCandidates(
                listOf(ClueLine("P PZ -AMA", 0, 10, 0, 0.2f)),
                "P PZ -AMA"
            )
        )
        assertEquals(
            listOf("DÜ_ÜK", "_ÜK"),
            ClueTextJoiner.extractPicAffixCandidates(
                listOf(ClueLine("DÜ, -ÜK", 0, 10, 0, 0.2f)),
                "DÜ, -ÜK"
            )
        )
        assertEquals(
            listOf("Ç_UK", "_UK"),
            ClueTextJoiner.extractPicAffixCandidates(
                listOf(ClueLine("Ç. -UK", 0, 10, 0, 0.2f)),
                "Ç. -UK"
            )
        )
        // M#3 regresyonu: "-rk" alt satırda veya sıralamada önce gelse bile üstteki "k" ile "K_RK" birleştirilmeli
        assertEquals(
            listOf("K_RK", "_RK"),
            ClueTextJoiner.extractPicAffixCandidates(
                listOf(ClueLine("-rk", 20, 30, 5, 0.2f), ClueLine("k", 2, 12, 2, 0.2f)),
                "-RK K"
            )
        )
    }
}
