package com.example.crossup.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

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
}
