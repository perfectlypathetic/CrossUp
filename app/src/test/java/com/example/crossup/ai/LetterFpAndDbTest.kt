package com.example.crossup.ai

import org.junit.Assert.assertEquals
import org.junit.Test

class LetterFpAndDbTest {

    @Test
    fun fixDiacriticAddsMarksWhenDetectedAboveOrBelow() {
        val aboveOnly = LetterFp.Marks(above = 1, below = 0, roomAbove = true)
        val belowOnly = LetterFp.Marks(above = 0, below = 1, roomAbove = true)

        assertEquals('Ö', LetterFp.fixDiacritic('O', aboveOnly))
        assertEquals('Ü', LetterFp.fixDiacritic('U', aboveOnly))
        assertEquals('İ', LetterFp.fixDiacritic('I', aboveOnly))
        assertEquals('Ğ', LetterFp.fixDiacritic('G', aboveOnly))
        assertEquals('Ç', LetterFp.fixDiacritic('C', belowOnly))
        assertEquals('Ş', LetterFp.fixDiacritic('S', belowOnly))
        assertEquals('A', LetterFp.fixDiacritic('A', aboveOnly))
    }

    @Test
    fun fixDiacriticRemovesUpperMarksOnlyWhenRoomAboveExists() {
        val noMarksWithRoom = LetterFp.Marks(above = 0, below = 0, roomAbove = true)
        val noMarksNoRoom = LetterFp.Marks(above = 0, below = 0, roomAbove = false)

        assertEquals('O', LetterFp.fixDiacritic('Ö', noMarksWithRoom))
        assertEquals('U', LetterFp.fixDiacritic('Ü', noMarksWithRoom))
        assertEquals('I', LetterFp.fixDiacritic('İ', noMarksWithRoom))
        assertEquals('G', LetterFp.fixDiacritic('Ğ', noMarksWithRoom))

        assertEquals('Ö', LetterFp.fixDiacritic('Ö', noMarksNoRoom))
        assertEquals('Ü', LetterFp.fixDiacritic('Ü', noMarksNoRoom))
        assertEquals('İ', LetterFp.fixDiacritic('İ', noMarksNoRoom))
        assertEquals('Ğ', LetterFp.fixDiacritic('Ğ', noMarksNoRoom))

        assertEquals('Ö', LetterFp.fixDiacritic('Ö', null))
    }

    @Test
    fun letterDbDistCombinesHammingAndAspectPenalty() {
        val zeros = "0".repeat(256)
        val threeOnes = "111" + "0".repeat(253)

        val a = Fp(zeros, 0.70f)
        val b = Fp(zeros, 0.70f)
        val c = Fp(threeOnes, 0.70f)
        val d = Fp(zeros, 0.95f)

        assertEquals(0, LetterDb.dist(a, b))
        assertEquals(3, LetterDb.dist(a, c))
        // |0.95 - 0.70| * 40 = 10
        assertEquals(10, LetterDb.dist(a, d))
        assertEquals(13, LetterDb.dist(c, d))
    }
}
