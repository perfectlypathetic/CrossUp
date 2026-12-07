package com.example.crossup.parser

/**
 * "Maç Özeti" ekranındaki alttaki tur puanı çubuklarından ilk başlayanı ve toplam hamle sayısını okur.
 * Yeşil çubuk = benim hamlem, turuncu/sarı çubuk = rakibin hamlesi.
 */
data class MatchSummaryBars(
    val isSummaryScreen: Boolean,
    val wentFirst: Boolean?,
    val moveCount: Int,
    val turnOwners: List<Boolean>
)

object MatchSummaryReader {
    private const val BAR_Y_START_FRAC = 0.925
    private const val BAR_Y_END_FRAC = 0.972
    private const val BAR_X_START_FRAC = 0.21
    private const val BAR_X_END_FRAC = 0.87
    private const val MIN_SPAN_DIVISOR = 240
    private const val MIN_ROW_HITS = 8

    fun read(src: PixelSource): MatchSummaryBars {
        val w = src.width
        val h = src.height
        if (w < 100 || h < 100) {
            return MatchSummaryBars(false, null, 0, emptyList())
        }
        val xStart = (w * BAR_X_START_FRAC).toInt().coerceIn(0, w - 1)
        val xEnd = (w * BAR_X_END_FRAC).toInt().coerceIn(xStart + 1, w)
        val yStart = (h * BAR_Y_START_FRAC).toInt().coerceIn(0, h - 1)
        val yEnd = (h * BAR_Y_END_FRAC).toInt().coerceIn(yStart + 1, h)

        val baselineY = findBaselineRow(src, xStart, xEnd, yStart, yEnd)
            ?: return MatchSummaryBars(false, null, 0, emptyList())

        val owners = extractBarOwners(src, xStart, xEnd, baselineY, minSpan = maxOf(4, w / MIN_SPAN_DIVISOR))
        if (owners.size < 2) {
            return MatchSummaryBars(false, null, 0, emptyList())
        }
        return MatchSummaryBars(
            isSummaryScreen = true,
            wentFirst = owners.first(),
            moveCount = owners.size,
            turnOwners = owners
        )
    }

    private fun findBaselineRow(src: PixelSource, xStart: Int, xEnd: Int, yStart: Int, yEnd: Int): Int? {
        var bestY = -1
        var bestHits = 0
        val minHits = maxOf(MIN_ROW_HITS, (xEnd - xStart) / 30)
        for (y in yStart until yEnd) {
            var hits = 0
            var x = xStart
            while (x < xEnd) {
                if (classifyBarPixel(src.rgb(x, y)) != null) hits++
                x += 3
            }
            if (hits >= minHits && hits >= bestHits) {
                bestHits = hits
                bestY = y
            }
        }
        return if (bestY >= 0) bestY else null
    }

    private fun extractBarOwners(
        src: PixelSource,
        xStart: Int,
        xEnd: Int,
        baselineY: Int,
        minSpan: Int
    ): List<Boolean> {
        val y0 = maxOf(0, baselineY - 2)
        val owners = ArrayList<Boolean>()
        var cur: Boolean? = null
        var curX0 = 0
        for (x in xStart until xEnd) {
            var gVotes = 0
            var oVotes = 0
            for (y in y0..baselineY) {
                when (classifyBarPixel(src.rgb(x, y))) {
                    true -> gVotes++
                    false -> oVotes++
                    null -> Unit
                }
            }
            val t: Boolean? = when {
                gVotes >= 2 -> true
                oVotes >= 2 -> false
                else -> null
            }
            if (t != cur) {
                val c = cur
                if (c != null && x - curX0 >= minSpan) owners.add(c)
                cur = t
                curX0 = x
            }
        }
        val last = cur
        if (last != null && xEnd - curX0 >= minSpan) owners.add(last)
        return owners
    }

    private fun classifyBarPixel(p: Int): Boolean? {
        val r = (p shr 16) and 0xFF
        val g = (p shr 8) and 0xFF
        val b = p and 0xFF
        return when {
            g > r + 25 && g > b + 15 && g > 130 -> true
            r > 195 && g > 145 && r > b + 50 && r > g + 12 -> false
            else -> null
        }
    }
}
