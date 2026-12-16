package com.example.crossup.game

/**
 * Tek analiz adımı için torba, rakip eli ve adil bölüşüm rezervi kestirimi.
 */
data class BagEstimate(
    val oppHeld: Int,
    val pool: Int,
    val oppFresh: Int,
    val bagAfterOppDraw: Int,
    val myReserve: Int,
    val oppReserve: Int,
    val fairSplitActive: Boolean,
    val mode: String
)

/**
 * CrossUp torba ve rakip eli kestirimi.
 *
 * Varsayılan kuralda torbada harf bitene dek sırası gelen her oyuncu rafını 6'ya tamamlar (`shared`).
 * Bölüşüm bayrağı (`fairSplitActive`) yalnızca oyunun gerçekten tam 6 harf vermeyip kısa raf dağıtımı
 * yaptığı (ör. `son4Banner` veya `myTiles < 6` ve `rest > 0`) turlar gözlemlendiğinde işaretlenir.
 */
class BagTracker {
    var fairSplitActive: Boolean = false
        private set
    private var prevSharedBag: Int? = null
    private var lastSnapshot: BagEstimate? = null
    private var lastKey: String? = null

    fun reset() {
        fairSplitActive = false
        prevSharedBag = null
        lastSnapshot = null
        lastKey = null
    }

    @Suppress("LongParameterList")
    fun observe(
        emptyCount: Int,
        myTiles: Int,
        myPlayed: Int,
        oppPlayed: Int,
        oppSwapped: Int,
        histKnown: Boolean,
        son4Banner: Boolean,
        orangeSkipped: Int,
        turnChanged: Boolean
    ): BagEstimate {
        val rest = (emptyCount - myTiles).coerceAtLeast(0)
        val key = "$emptyCount|$myTiles|$myPlayed|$oppPlayed|$oppSwapped|$histKnown|$son4Banner|$orangeSkipped|$turnChanged"
        if (!turnChanged && lastKey == key && lastSnapshot != null) {
            return lastSnapshot!!
        }
        val est = computeEstimate(
            emptyCount = emptyCount,
            myTiles = myTiles,
            rest = rest,
            oppPlayed = oppPlayed.coerceAtLeast(0),
            oppSwapped = oppSwapped.coerceAtLeast(0),
            histKnown = histKnown,
            son4Banner = son4Banner,
            orangeSkipped = orangeSkipped,
            turnChanged = turnChanged
        )
        lastKey = key
        lastSnapshot = est
        return est
    }

    @Suppress("LongParameterList")
    private fun computeEstimate(
        emptyCount: Int,
        myTiles: Int,
        rest: Int,
        oppPlayed: Int,
        oppSwapped: Int,
        histKnown: Boolean,
        son4Banner: Boolean,
        orangeSkipped: Int,
        turnChanged: Boolean
    ): BagEstimate {
        if (rest == 0) {
            prevSharedBag = 0
            return BagEstimate(0, 0, 0, 0, 0, 0, fairSplitActive, "last_hand")
        }
        if (son4Banner) {
            if (!fairSplitActive && myTiles in 1 until FULL_RACK_SIZE && (prevSharedBag ?: 0) >= FULL_RACK_SIZE) {
                fairSplitActive = true
            }
            prevSharedBag = 0
            return BagEstimate(rest, 0, 0, 0, 0, 0, fairSplitActive, "empty_banner")
        }
        if (myTiles < FULL_RACK_SIZE && orangeSkipped == 0) {
            if (!fairSplitActive && (prevSharedBag ?: 0) >= FULL_RACK_SIZE) {
                fairSplitActive = true
            }
            prevSharedBag = 0
            return BagEstimate(rest, 0, 0, 0, 0, 0, fairSplitActive, "empty_short_rack")
        }
        if (!histKnown) {
            val pool = (rest - FULL_RACK_SIZE).coerceAtLeast(0)
            val fresh = minOf(FULL_RACK_SIZE, rest)
            prevSharedBag = pool
            return BagEstimate(0, pool, fresh, pool, 0, 0, false, "initial")
        }

        val oppLeftBeforeDraw = (FULL_RACK_SIZE - oppPlayed - oppSwapped).coerceIn(0, FULL_RACK_SIZE)
        val isSharedBagEmpty = rest <= FULL_RACK_SIZE && emptyCount <= ENDGAME_EMPTY_LIMIT && (prevSharedBag ?: 0) == 0
        if (isSharedBagEmpty) {
            prevSharedBag = 0
            return BagEstimate(rest, 0, 0, 0, 0, 0, false, "empty_low_rest")
        }
        val oppHeld = minOf(oppLeftBeforeDraw, rest)
        val pool = rest - oppHeld
        val oppFresh = minOf(FULL_RACK_SIZE - oppHeld, pool)
        val bagAfterOpp = (pool - oppFresh).coerceAtLeast(0)
        if (turnChanged || prevSharedBag == null) {
            prevSharedBag = bagAfterOpp
        }
        return BagEstimate(oppHeld, pool, oppFresh, bagAfterOpp, 0, 0, false, "shared")
    }

    companion object {
        private const val FULL_RACK_SIZE = 6
    }
}
