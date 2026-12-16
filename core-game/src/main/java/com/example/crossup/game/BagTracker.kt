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
 * CrossUp torba ve "adil bölüşüm" (fair-split) durum makinesi.
 *
 * Oyun sonuna doğru ortak torba 12'nin altına düştüğünde ve bir oyuncu `(bag + 1) / 2` veya
 * daha fazla harf çekmek istediğinde, oyun kalan torbayı iki oyuncu arasında bölüştürür:
 * çeken taraf `ceil(bag / 2)` harf alır, kalan `floor(bag / 2)` harf ise diğer oyuncunun
 * kişisel rezervi olarak ayrılır ve ilk oyuncu sonraki turlarda bu rezerve dokunamaz.
 */
class BagTracker {
    var fairSplitActive: Boolean = false
        private set
    private var myReserve: Int = 0
    private var oppReserve: Int = 0
    private var trackedOppRack: Int = 0
    private var prevSharedBag: Int? = null
    private var lastSnapshot: BagEstimate? = null
    private var lastKey: String? = null

    fun reset() {
        fairSplitActive = false
        myReserve = 0
        oppReserve = 0
        trackedOppRack = 0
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
            myPlayed = myPlayed.coerceAtLeast(0),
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
        myPlayed: Int,
        oppPlayed: Int,
        oppSwapped: Int,
        histKnown: Boolean,
        son4Banner: Boolean,
        orangeSkipped: Int,
        turnChanged: Boolean
    ): BagEstimate {
        if (rest == 0) {
            myReserve = 0
            oppReserve = 0
            trackedOppRack = 0
            prevSharedBag = 0
            return BagEstimate(0, 0, 0, 0, 0, 0, fairSplitActive, "last_hand")
        }
        if (son4Banner) {
            if (!fairSplitActive && myTiles in 1 until FULL_RACK_SIZE && (prevSharedBag ?: 0) >= FULL_RACK_SIZE) {
                fairSplitActive = true
            }
            myReserve = 0
            oppReserve = 0
            trackedOppRack = rest.coerceAtMost(FULL_RACK_SIZE)
            prevSharedBag = 0
            return BagEstimate(rest, 0, 0, 0, 0, 0, fairSplitActive, "empty_banner")
        }
        if (myTiles < FULL_RACK_SIZE && orangeSkipped == 0) {
            if (!fairSplitActive && (prevSharedBag ?: 0) >= FULL_RACK_SIZE) {
                fairSplitActive = true
            }
            myReserve = 0
            oppReserve = 0
            trackedOppRack = rest.coerceAtMost(FULL_RACK_SIZE)
            prevSharedBag = 0
            return BagEstimate(rest, 0, 0, 0, 0, 0, fairSplitActive, "empty_short_rack")
        }
        if (fairSplitActive) {
            return updateFairSplit(rest, myPlayed, oppPlayed, oppSwapped, turnChanged)
        }
        if (!histKnown) {
            val pool = (rest - FULL_RACK_SIZE).coerceAtLeast(0)
            val fresh = minOf(FULL_RACK_SIZE, rest)
            prevSharedBag = pool
            return BagEstimate(0, pool, fresh, pool, 0, 0, false, "initial")
        }

        val oppLeftBeforeDraw = (FULL_RACK_SIZE - oppPlayed - oppSwapped).coerceIn(0, FULL_RACK_SIZE)
        if (turnChanged && prevSharedBag != null && tryActivateFairSplit(
                bag = prevSharedBag!!,
                rest = rest,
                myPlayed = myPlayed,
                oppPlayed = oppPlayed,
                oppSwapped = oppSwapped,
                oppLeftBeforeDraw = oppLeftBeforeDraw
            )
        ) {
            return finalizeFairSplit(rest)
        }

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

    private fun tryActivateFairSplit(
        bag: Int,
        rest: Int,
        myPlayed: Int,
        oppPlayed: Int,
        oppSwapped: Int,
        oppLeftBeforeDraw: Int
    ): Boolean {
        if (myPlayed > 0 && bag in 2 until FAIR_SPLIT_THRESHOLD && myPlayed >= (bag + 1) / 2) {
            val myGot = minOf(myPlayed, (bag + 1) / 2)
            fairSplitActive = true
            myReserve = 0
            oppReserve = (bag - myGot).coerceAtLeast(0)
            trackedOppRack = oppLeftBeforeDraw
            if (oppPlayed > 0 || oppSwapped > 0) {
                val oppDraw = minOf(FULL_RACK_SIZE - trackedOppRack, oppReserve)
                oppReserve -= oppDraw
                trackedOppRack += oppDraw
            }
            clampFairSplitToRest(rest)
            return true
        }
        val bagAfterMyDraw = (bag - myPlayed).coerceAtLeast(0)
        if (oppPlayed > 0 && bagAfterMyDraw in 2 until FAIR_SPLIT_THRESHOLD && oppPlayed >= (bagAfterMyDraw + 1) / 2) {
            val oppGot = (bagAfterMyDraw + 1) / 2
            fairSplitActive = true
            myReserve = (bagAfterMyDraw - oppGot).coerceAtLeast(0)
            oppReserve = 0
            trackedOppRack = (oppLeftBeforeDraw + oppGot).coerceIn(0, FULL_RACK_SIZE)
            clampFairSplitToRest(rest)
            return true
        }
        return false
    }

    private fun updateFairSplit(
        rest: Int,
        myPlayed: Int,
        oppPlayed: Int,
        oppSwapped: Int,
        turnChanged: Boolean
    ): BagEstimate {
        if (turnChanged) {
            if (myPlayed > 0) {
                myReserve = (myReserve - myPlayed).coerceAtLeast(0)
            }
            if (oppPlayed > 0 || oppSwapped > 0) {
                val oppAfterPlay = (trackedOppRack - oppPlayed).coerceAtLeast(0)
                val oppDraw = minOf(FULL_RACK_SIZE - oppAfterPlay, oppReserve)
                oppReserve -= oppDraw
                trackedOppRack = oppAfterPlay + oppDraw
            }
        }
        clampFairSplitToRest(rest)
        return finalizeFairSplit(rest)
    }

    private fun clampFairSplitToRest(rest: Int) {
        val rawPool = (myReserve + oppReserve).coerceAtMost(rest)
        myReserve = minOf(myReserve, rawPool)
        oppReserve = (rawPool - myReserve).coerceAtLeast(0)
        trackedOppRack = (rest - myReserve - oppReserve).coerceIn(0, FULL_RACK_SIZE)
    }

    private fun finalizeFairSplit(rest: Int): BagEstimate {
        val poolNow = (myReserve + oppReserve).coerceAtMost(rest)
        val oppHeldNow = (rest - poolNow).coerceIn(0, FULL_RACK_SIZE)
        val oppFresh = minOf(FULL_RACK_SIZE - oppHeldNow, oppReserve)
        val bagAfterOpp = (poolNow - oppFresh).coerceAtLeast(0)
        prevSharedBag = bagAfterOpp
        return BagEstimate(
            oppHeld = oppHeldNow,
            pool = poolNow,
            oppFresh = oppFresh,
            bagAfterOppDraw = bagAfterOpp,
            myReserve = myReserve,
            oppReserve = oppReserve,
            fairSplitActive = true,
            mode = "fair_split"
        )
    }

    companion object {
        private const val FULL_RACK_SIZE = 6
        private const val FAIR_SPLIT_THRESHOLD = 12
    }
}
