package com.example.crossup.game

import com.example.crossup.logging.CoreLog

/**
 * Maç içi dinamik rakip profili kestiricisi (saf Kotlin).
 * Rakibin oynadığı taş sayısı, bitirdiği kelime harfleri ve tur puanına göre
 * Bayesçi büzülme (shrinkage) ile `oppKnows` çarpanını [0.55, 0.98] aralığında günceller.
 */
class OpponentProfile {

    companion object {
        const val DEFAULT_OPP_KNOWS = 0.85
        private const val MIN_OPP_KNOWS = 0.55
        private const val MAX_OPP_KNOWS = 0.98
        private const val PRIOR_WEIGHT = 2.0
    }

    var turnsObserved: Int = 0
        private set

    var totalTiles: Int = 0
        private set

    var totalFinishLetters: Int = 0
        private set

    var totalPoints: Int = 0
        private set

    var totalWrongGuesses: Int = 0
        private set

    private var strengthSum: Double = 0.0

    fun observeTurn(tilesPlayed: Int, finishLetters: Int, turnPoints: Int, wrongGuesses: Int = 0) {
        val t = tilesPlayed.coerceIn(0, 6)
        val fin = finishLetters.coerceIn(0, 4)
        val pts = turnPoints.coerceIn(0, 16)
        val wg = wrongGuesses.coerceIn(0, 6)
        val tileRatio = t / 6.0
        val finishRatio = fin / 4.0
        val scoreRatio = pts / 16.0
        val turnStrength = 0.50 * tileRatio + 0.30 * finishRatio + 0.20 * scoreRatio
        val rawKnows = (0.45 + 0.55 * turnStrength - wg * 0.06).coerceIn(0.45, MAX_OPP_KNOWS)
        turnsObserved++
        totalTiles += t
        totalFinishLetters += fin
        totalPoints += pts
        totalWrongGuesses += wg
        strengthSum += rawKnows
    }

    fun effectiveOppKnows(base: Double = DEFAULT_OPP_KNOWS): Double {
        if (turnsObserved <= 0) return base.coerceIn(MIN_OPP_KNOWS, MAX_OPP_KNOWS)
        val post = (base * PRIOR_WEIGHT + strengthSum) / (PRIOR_WEIGHT + turnsObserved)
        return post.coerceIn(MIN_OPP_KNOWS, MAX_OPP_KNOWS)
    }

    fun labelTr(base: Double = DEFAULT_OPP_KNOWS): String {
        if (turnsObserved == 0) return "varsayılan"
        val k = effectiveOppKnows(base)
        return when {
            k >= 0.90 -> "güçlü"
            k <= 0.72 -> "zayıf"
            else -> "dengeli"
        }
    }

    fun summary(base: Double = DEFAULT_OPP_KNOWS): String {
        val k = effectiveOppKnows(base)
        val avgTiles = if (turnsObserved == 0) 0.0 else totalTiles.toDouble() / turnsObserved
        val avgPts = if (turnsObserved == 0) 0.0 else totalPoints.toDouble() / turnsObserved
        return "oppKnows=${CoreLog.f(k)} (${labelTr(base)}, tur=$turnsObserved, " +
            "ortTaş=${CoreLog.f(avgTiles, 1)}, ortPuan=${CoreLog.f(avgPts, 1)}" +
            (if (totalWrongGuesses > 0) ", yanlış=$totalWrongGuesses" else "") + ")"
    }

    fun revertWrongGuess(count: Int) {
        if (count <= 0 || totalWrongGuesses <= 0) return
        val reverted = minOf(count, totalWrongGuesses)
        totalWrongGuesses -= reverted
        strengthSum = (strengthSum + reverted * 0.06).coerceAtMost(turnsObserved * MAX_OPP_KNOWS)
    }

    fun reset() {
        turnsObserved = 0
        totalTiles = 0
        totalFinishLetters = 0
        totalPoints = 0
        totalWrongGuesses = 0
        strengthSum = 0.0
    }
}
