package com.example.crossup.service

import com.example.crossup.ai.TR_ALPHABET
import com.example.crossup.service.NoteOverlayController.KbSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NoteOverlayKeyboardTest {

    @Test
    fun keyboardRowsCoverTurkishAlphabetWithoutDuplicates() {
        val allLetters = NoteOverlayController.KEYBOARD_ROWS.joinToString("")
        assertEquals(29, allLetters.length)
        assertEquals(allLetters.length, allLetters.toSet().size)
        assertEquals(TR_ALPHABET.toSet(), allLetters.toSet())
    }

    @Test
    fun keyboardRowsStayWideWithAtMostNineKeysPerRow() {
        assertTrue(NoteOverlayController.KEYBOARD_ROWS.all { it.length <= 9 })
    }

    @Test
    fun kbSizeFromPrefDefaultsToLargeAndRoundTrips() {
        assertEquals(KbSize.LARGE, KbSize.fromPref(-1))
        assertEquals(KbSize.LARGE, KbSize.fromPref(99))
        for (size in KbSize.entries) {
            assertEquals(size, KbSize.fromPref(size.prefValue))
        }
    }

    @Test
    fun kbSizeCyclesAndMonotonicallyIncreases() {
        assertEquals(KbSize.XLARGE, KbSize.LARGE.next())
        assertEquals(KbSize.COMPACT, KbSize.XLARGE.next())
        assertEquals(KbSize.LARGE, KbSize.COMPACT.next())

        assertTrue(KbSize.COMPACT.keyHeightDp < KbSize.LARGE.keyHeightDp)
        assertTrue(KbSize.LARGE.keyHeightDp < KbSize.XLARGE.keyHeightDp)
        assertTrue(KbSize.COMPACT.keySp < KbSize.LARGE.keySp)
        assertTrue(KbSize.LARGE.keySp < KbSize.XLARGE.keySp)
    }
}
