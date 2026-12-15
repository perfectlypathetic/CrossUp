package com.example.crossup.game

/**
 * Ön-Son4 (Pre-Endgame) kesin Expectimax çözücüsü.
 *
 * Torbada rakibin çekilişinden sonra yalnızca 1 veya 2 harf kaldığı durumlarda
 * (ör. 13 boş hücre = 6 benim rafım + 6 rakip eli + 1 torba), oyuncunun koyduğu
 * her geçerli alt küme için:
 *  - rakibe 6 rastgele harflik el kalma olasılıklarını ağırlıklandırır,
 *  - oyuncunun torbadan çekeceği harf(ler)i simüle ederek torbayı 0'a indirir,
 *  - ardından oluşan tam bilgili Son 4 (EndgameSolver) ağacını kesin olarak çözer.
 *
 * Böylece "6 harf koyup son tura 1 harfle girmek ve rakibe +22 vermek" yerine
 * "1 harf koyup 6'lı final elini korumak" gibi +15..+20 puanlık hamleleri yakalar.
 */
@Suppress("LongParameterList")
class PreEndgameSolver(
    private val letterOf: CharArray,
    private val slotMasks: IntArray,
    private val slotLens: IntArray,
    private val myTiles: List<Char>,
    private val bagAfterOppDraw: Int,
    private val diffNow: Int,
    private val bonus5: Int,
    private val bonus6: Int,
    private val timeBudgetMs: Long = TIME_BUDGET_MS,
    private val postSeq: BooleanArray = SON4_OPP_FIRST_SEQ
) {
    data class CandidateMove(
        val taken: Int,
        val n: Int,
        val gain: Int,
        val expectedValue: Double,
        val worstValue: Int,
        val winCount: Int,
        val totalWeight: Int
    ) {
        val winRate: Double
            get() = if (totalWeight == 0) 0.0 else winCount.toDouble() / totalWeight
    }

    data class SolveResult(
        val best: CandidateMove,
        val bestFullRack: CandidateMove?,
        val topMoves: List<CandidateMove>,
        val evaluatedMoves: Int = topMoves.size,
        val totalMoves: Int = topMoves.size,
        val timedOut: Boolean = false,
        val bagOutcomeCount: Int = 0,
        val elapsedMs: Long = 0L
    )

    companion object {
        private const val MAX_TILES_PER_TURN = 6
        private const val MAX_BAG_OUTCOMES = 28
        private const val MAX_BAG_OUTCOMES_BAG3 = 14
        private const val MAX_INTERMEDIATE_PER_N = 8
        private const val MAX_INTERMEDIATE_BAG3 = 4
        private const val MAX_PRIMARY_PER_N = 16
        private const val MAX_PRIMARY_BAG3 = 10
        private const val TIME_BUDGET_MS = 1800L
        private val SON4_OPP_FIRST_SEQ = booleanArrayOf(false, true, false, true)
    }

    private val nc = letterOf.size
    private val fullMask = (1 shl nc) - 1
    private val letters: List<Char> = letterOf.toList().distinct()
    private val nl = letters.size
    private val lidx = IntArray(nc) { letters.indexOf(letterOf[it]) }

    fun solve(): SolveResult? {
        if (nc !in 13..15 || bagAfterOppDraw !in 1..3 || myTiles.isEmpty()) return null
        val unseenPool = buildUnseenPool() ?: return null
        if (unseenPool.size != nc - myTiles.size) return null
        val bagOutcomes = buildBagOutcomes(unseenPool, bagAfterOppDraw)
        if (bagOutcomes.isEmpty()) return null

        val myMoves = generateMyMoves()
        if (myMoves.isEmpty()) return null

        val suffixWeight = IntArray(bagOutcomes.size + 1)
        for (i in bagOutcomes.indices.reversed()) {
            suffixWeight[i] = suffixWeight[i + 1] + bagOutcomes[i].second
        }
        val fullN = myTiles.size.coerceAtMost(MAX_TILES_PER_TURN)
        val t0 = System.currentTimeMillis()
        val evaluated = ArrayList<CandidateMove>(myMoves.size)
        var timedOut = false
        var bestWinsSoFar = -1
        var bestEvForFullWin = Double.NEGATIVE_INFINITY
        var processedMoves = 0
        for ((taken, n, remRack) in myMoves) {
            if (System.currentTimeMillis() - t0 > timeBudgetMs && evaluated.isNotEmpty()) {
                timedOut = true
                break
            }
            processedMoves++
            val pruneWins = if (n != fullN && bestWinsSoFar > 0) bestWinsSoFar else -1
            val pruneEv = if (n != fullN && bestWinsSoFar == suffixWeight[0] && bestEvForFullWin.isFinite()) bestEvForFullWin else Double.NEGATIVE_INFINITY
            val cand = evaluateMove(taken, n, remRack, bagOutcomes, suffixWeight, pruneWins, pruneEv)
            if (cand != null) {
                evaluated.add(cand)
                if (cand.winCount > bestWinsSoFar) {
                    bestWinsSoFar = cand.winCount
                    bestEvForFullWin = cand.expectedValue
                } else if (cand.winCount == bestWinsSoFar && cand.expectedValue > bestEvForFullWin) {
                    bestEvForFullWin = cand.expectedValue
                }
            }
        }
        val elapsedMs = System.currentTimeMillis() - t0
        if (evaluated.isEmpty()) return null

        evaluated.sortWith(
            compareByDescending<CandidateMove> { it.winRate }
                .thenByDescending { it.expectedValue }
                .thenByDescending { it.worstValue }
                .thenByDescending { it.gain }
        )
        val best = evaluated.first()
        val bestFull = evaluated.firstOrNull { it.n == fullN }
        return SolveResult(
            best = best,
            bestFullRack = bestFull,
            topMoves = evaluated.take(6),
            evaluatedMoves = processedMoves,
            totalMoves = myMoves.size,
            timedOut = timedOut,
            bagOutcomeCount = bagOutcomes.size,
            elapsedMs = elapsedMs
        )
    }

    private fun buildUnseenPool(): List<Char>? {
        val counts = IntArray(nl)
        for (i in 0 until nc) counts[lidx[i]]++
        for (ch in myTiles) {
            val k = letters.indexOf(ch)
            if (k < 0 || counts[k] <= 0) return null
            counts[k]--
        }
        val pool = ArrayList<Char>(nc - myTiles.size)
        for (k in 0 until nl) {
            repeat(counts[k]) { pool.add(letters[k]) }
        }
        return pool
    }

    private fun buildBagOutcomes(pool: List<Char>, bagCount: Int): List<Pair<List<Char>, Int>> {
        val grouped = LinkedHashMap<List<Char>, Int>()
        when (bagCount) {
            1 -> {
                for (ch in pool) {
                    val key = listOf(ch)
                    grouped[key] = (grouped[key] ?: 0) + 1
                }
            }
            2 -> {
                for (i in pool.indices) {
                    for (j in (i + 1) until pool.size) {
                        val a = pool[i]
                        val b = pool[j]
                        val key = if (a <= b) listOf(a, b) else listOf(b, a)
                        grouped[key] = (grouped[key] ?: 0) + 1
                    }
                }
            }
            else -> {
                for (i in pool.indices) {
                    for (j in (i + 1) until pool.size) {
                        for (k in (j + 1) until pool.size) {
                            val triple = listOf(pool[i], pool[j], pool[k]).sorted()
                            grouped[triple] = (grouped[triple] ?: 0) + 1
                        }
                    }
                }
            }
        }
        val cap = if (bagCount >= 3) MAX_BAG_OUTCOMES_BAG3 else MAX_BAG_OUTCOMES
        return grouped.entries
            .sortedByDescending { it.value }
            .take(cap)
            .map { it.key to it.value }
    }

    private data class RootChoice(val taken: Int, val n: Int, val remRack: List<Char>, val gain: Int)

    private fun generateMyMoves(): List<RootChoice> {
        val rackCounts = IntArray(nl)
        for (ch in myTiles) {
            val k = letters.indexOf(ch)
            if (k >= 0) rackCounts[k]++
        }
        val fullN = myTiles.size.coerceAtMost(MAX_TILES_PER_TURN)
        val moves = ArrayList<RootChoice>()
        fun dfs(pos: Int, taken: Int, n: Int) {
            if (pos == nc || n == MAX_TILES_PER_TURN) {
                if (n >= bagAfterOppDraw) {
                    val rem = ArrayList<Char>()
                    for (k in 0 until nl) repeat(rackCounts[k]) { rem.add(letters[k]) }
                    moves.add(RootChoice(taken, n, rem, points(taken, n, fullMask)))
                }
                return
            }
            val li = lidx[pos]
            if (rackCounts[li] > 0) {
                rackCounts[li]--
                dfs(pos + 1, taken or (1 shl pos), n + 1)
                rackCounts[li]++
            }
            dfs(pos + 1, taken, n)
        }
        dfs(0, 0, 0)
        // Sıralama: önce en iyi tam raf hamle (ilk win budaması için), ardından torba boşaltan minimum n,
        // ardından kalan tam raf hamleler ve ara n değerleri.
        val maxPrimary = if (bagAfterOppDraw >= 3) MAX_PRIMARY_BAG3 else MAX_PRIMARY_PER_N
        val maxInter = if (bagAfterOppDraw >= 3) MAX_INTERMEDIATE_BAG3 else MAX_INTERMEDIATE_PER_N
        val byN = moves.groupBy { it.n }
        val pruned = ArrayList<RootChoice>(moves.size)
        val fullSorted = byN[fullN]?.sortedByDescending { it.gain }?.take(maxPrimary).orEmpty()
        fullSorted.firstOrNull()?.let { pruned.add(it) }
        if (bagAfterOppDraw != fullN) {
            byN[bagAfterOppDraw]?.sortedByDescending { it.gain }?.take(maxPrimary)?.let {
                pruned.addAll(it)
            }
        }
        if (fullSorted.size > 1) pruned.addAll(fullSorted.subList(1, fullSorted.size))
        for ((nVal, group) in byN.entries.sortedBy { it.key }) {
            if (nVal == fullN || nVal == bagAfterOppDraw) continue
            pruned.addAll(group.sortedByDescending { it.gain }.take(maxInter))
        }
        return pruned
    }

    private fun evaluateMove(
        taken: Int,
        n: Int,
        remRack: List<Char>,
        bagOutcomes: List<Pair<List<Char>, Int>>,
        suffixWeight: IntArray,
        pruneWinsTarget: Int,
        pruneEvForFullWin: Double = Double.NEGATIVE_INFINITY
    ): CandidateMove? {
        val gain = points(taken, n, fullMask)
        val nextMask = fullMask and taken.inv()
        val oldToSub = IntArray(nc) { -1 }
        val subLettersList = ArrayList<Char>(nc - n)
        for (i in 0 until nc) {
            if (((nextMask shr i) and 1) == 1) {
                oldToSub[i] = subLettersList.size
                subLettersList.add(letterOf[i])
            }
        }
        val subNc = subLettersList.size
        val subLetterOf = subLettersList.toCharArray()
        val subFullMask = (1 shl subNc) - 1
        val subSlotMasksList = ArrayList<Int>(slotMasks.size)
        val subSlotLensList = ArrayList<Int>(slotMasks.size)
        for (s in slotMasks.indices) {
            val sm = slotMasks[s]
            var subSm = 0
            for (i in 0 until nc) {
                if (((sm shr i) and 1) == 1) {
                    val subIdx = oldToSub[i]
                    if (subIdx >= 0) subSm = subSm or (1 shl subIdx)
                }
            }
            if (subSm != 0) {
                subSlotMasksList.add(subSm)
                subSlotLensList.add(slotLens[s])
            }
        }
        val subSlotMasks = subSlotMasksList.toIntArray()
        val subSlotLens = subSlotLensList.toIntArray()

        var weightedSum = 0.0
        var totalWeight = 0
        var worst = Int.MAX_VALUE
        var wins = 0

        val solver = EndgameSolver(
            subLetterOf, subSlotMasks, subSlotLens, postSeq, emptyList(), bonus5, bonus6,
            allowPass = true, ttBits = 12
        )
        val myRemMax = minOf(MAX_TILES_PER_TURN, remRack.size + bagAfterOppDraw)
        val maxFinalRemaining = myRemMax * (1 + 2 * (FINISH_LETTER_POINTS - 1)) + bonus6
        for (oi in bagOutcomes.indices) {
            val (drawn, w) = bagOutcomes[oi]
            val myAfter = ArrayList<Char>(remRack.size + drawn.size)
            myAfter.addAll(remRack)
            myAfter.addAll(drawn)
            val v = gain + solver.solveAtWithHand(subFullMask, myAfter)
            weightedSum += v.toDouble() * w
            totalWeight += w
            if (v < worst) worst = v
            if (diffNow + v > 0) wins += w
            if (pruneWinsTarget > 0 && wins + suffixWeight[oi + 1] < pruneWinsTarget) {
                return null
            }
            if (pruneEvForFullWin.isFinite() && wins == totalWeight &&
                (weightedSum + suffixWeight[oi + 1].toDouble() * (gain + maxFinalRemaining)) / suffixWeight[0] < pruneEvForFullWin - 1e-6
            ) {
                return null
            }
        }
        val expected = if (totalWeight == 0) 0.0 else weightedSum / totalWeight
        return CandidateMove(taken, n, gain, expected, worst, wins, totalWeight)
    }

    private fun points(taken: Int, n: Int, mask: Int): Int {
        if (n == 0) return 0
        var pts = n
        val after = mask and taken.inv()
        var finCount = 0
        for (s in slotMasks.indices) {
            val sm = slotMasks[s]
            if ((sm and taken) != 0 && (sm and after) == 0) {
                finCount += (sm and taken).countOneBits()
            }
        }
        pts += finCount * (FINISH_LETTER_POINTS - 1)
        if (n >= 6) pts += bonus6 else if (n == 5) pts += bonus5
        return pts
    }
}
