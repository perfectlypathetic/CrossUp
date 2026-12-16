package com.example.crossup.game

import com.example.crossup.parser.CellPos
import java.util.Random

internal data class RolloutEval(
    val immediateEv: Double,
    val staticNetRisk: Double,
    val staticTotal: Double
)

internal data class RolloutInput(
    val st: GameState,
    val empties: List<CellPos>,
    val activeEmpties: List<CellPos>,
    val guess: Map<CellPos, Char>,
    val rackInferred: Map<CellPos, Char>,
    val baseDist: Map<CellPos, Map<Char, Double>>,
    val occupiedDraftCells: Set<CellPos>,
    val rack: List<Char>,
    val ctx: TurnContext,
    val cfg: PlannerConfig,
    val riskMul: Double
)

internal data class RolloutResult(
    val bestPlacements: List<Placement>,
    val switched: Boolean,
    val candidateCount: Int,
    val samples: Int,
    val baseOppAvg: Double,
    val chosenOppAvg: Double,
    val elapsedMs: Long
)

/**
 * 15+ boşluklu açılış ve orta oyun için en iyi ilk K aday hamle üzerinde
 * ortak rastgele sayılarla (CRN) hızlı 1-katlı rakip en-iyi-yanıt mini-taraması.
 */
internal object OpeningRolloutEvaluator {

    private const val MIN_EMPTY_FOR_ROLLOUT = 15
    private const val TOP_K = 12
    private const val ROLLOUT_SAMPLES = 96
    private const val MAX_ALT_PER_TILE = 8
    private const val MIN_ALT_P = 0.70
    private const val MAX_STATIC_GAP = 2.0
    private const val OVERRIDE_MARGIN = 0.15
    private const val DEFENSIVE_OVERRIDE_MARGIN = 0.08
    private const val ROLLOUT_WEIGHT = 0.55
    private const val TIME_BUDGET_MS = 180L
    private const val MAX_PAIR_TRIALS = 20
    private const val MIN_GUESS_COVERAGE_PCT = 70
    private const val PROB_BUCKET = 0.02

    private data class CandidateChain(
        val placements: List<Placement>,
        val eval: RolloutEval
    )

    private class IndexedSlot(
        val cellMask: Long,
        val size: Int,
        val touchSum: Int,
        val cellIndices: IntArray,
        val letterIdx: IntArray
    )

    private class BoardOppSetup(
        val openSlots: List<IndexedSlot>,
        val orderShort: List<IndexedSlot>,
        val orderSynergy: List<IndexedSlot>,
        val orderDensity: List<IndexedSlot>,
        val openCellCount: Int,
        val openCellLetterIdx: IntArray,
        val alphabet: CharArray
    )

    fun refineTopK(
        input: RolloutInput,
        baseChoice: List<Placement>,
        fitsDict: (CellPos, Char, Map<CellPos, Char>) -> Boolean,
        recomputeChainProbs: (List<Placement>, Int) -> List<Placement>,
        evalCandidate: (List<Placement>) -> RolloutEval,
        extraCandidates: List<List<Placement>> = emptyList()
    ): RolloutResult? {
        if (input.ctx.endgame || input.empties.size < MIN_EMPTY_FOR_ROLLOUT) return null
        if (input.ctx.opponentMovesAfterMe <= 0 || baseChoice.size < 2) return null
        if (input.guess.size * 100 < input.empties.size * MIN_GUESS_COVERAGE_PCT) return null

        val t0 = System.currentTimeMillis()
        val candidates = buildTopCandidates(
            input, baseChoice, fitsDict, recomputeChainProbs, evalCandidate, extraCandidates
        )
        if (candidates.size < 2) return null

        val unseenPool = buildUnseenPool(input)
        if (unseenPool.isEmpty()) return null
        val oppHandSize = minOf(input.ctx.oppRackSize, unseenPool.size).coerceAtLeast(1)
        val oppHands = sampleOppHands(input, unseenPool, oppHandSize)
        val setups = candidates.map { buildBoardOppSetup(input, it.placements) }

        val tSampleStart = System.currentTimeMillis()
        val oppSums = DoubleArray(candidates.size)
        var usedSamples = 0
        for (s in oppHands.indices) {
            if (s >= 4 && System.currentTimeMillis() - tSampleStart > TIME_BUDGET_MS) break
            val hand = oppHands[s]
            for (ci in candidates.indices) {
                oppSums[ci] += estimateOppBestScore(setups[ci], hand, input.cfg)
            }
            usedSamples++
        }
        if (usedSamples == 0) return null

        val avgOpp = DoubleArray(candidates.size) { oppSums[it] / usedSamples }
        val baseOpp = avgOpp[0]
        val baseImm = candidates[0].eval.immediateEv
        val baseBlended = blendedScore(candidates[0].eval, 0.0, input.riskMul)
        var bestIdx = 0
        var bestBlended = baseBlended
        for (i in 1 until candidates.size) {
            val sc = blendedScore(candidates[i].eval, avgOpp[i] - baseOpp, input.riskMul)
            if (sc > bestBlended) {
                bestBlended = sc
                bestIdx = i
            }
        }
        val reqMargin = if (bestIdx != 0 && candidates[bestIdx].eval.immediateEv >= baseImm - 1e-6) {
            DEFENSIVE_OVERRIDE_MARGIN
        } else {
            OVERRIDE_MARGIN
        }
        val switched = bestIdx != 0 && bestBlended > baseBlended + reqMargin
        val chosenIdx = if (switched) bestIdx else 0
        return RolloutResult(
            bestPlacements = candidates[chosenIdx].placements,
            switched = switched,
            candidateCount = candidates.size,
            samples = usedSamples,
            baseOppAvg = baseOpp,
            chosenOppAvg = avgOpp[chosenIdx],
            elapsedMs = System.currentTimeMillis() - t0
        )
    }

    private fun blendedScore(eval: RolloutEval, oppDelta: Double, riskMul: Double): Double {
        val adjRisk = ROLLOUT_WEIGHT * oppDelta + (1.0 - ROLLOUT_WEIGHT) * eval.staticNetRisk
        return eval.immediateEv - riskMul * adjRisk
    }

    private fun buildTopCandidates(
        input: RolloutInput,
        baseChoice: List<Placement>,
        fitsDict: (CellPos, Char, Map<CellPos, Char>) -> Boolean,
        recomputeChainProbs: (List<Placement>, Int) -> List<Placement>,
        evalCandidate: (List<Placement>) -> RolloutEval,
        extraCandidates: List<List<Placement>> = emptyList()
    ): List<CandidateChain> {
        val baseEval = evalCandidate(baseChoice)
        val baseCand = CandidateChain(baseChoice, baseEval)
        val minStatic = baseEval.staticTotal - MAX_STATIC_GAP
        val chosenCells = baseChoice.mapTo(HashSet()) { it.cell }
        val singles = ArrayList<Pair<Int, CandidateChain>>()
        val seenKeys = HashSet<Set<CellPos>>()
        seenKeys.add(chosenCells)

        val variants = ArrayList<CandidateChain>(TOP_K + MAX_PAIR_TRIALS)
        for (extra in extraCandidates) {
            if (extra.isNotEmpty()) {
                val key = extra.mapTo(HashSet()) { it.cell }
                if (seenKeys.add(key)) {
                    val ev = evalCandidate(extra)
                    if (ev.staticTotal >= minStatic) {
                        variants.add(CandidateChain(extra, ev))
                    }
                }
            }
        }

        for (i in baseChoice.indices) {
            val pl = baseChoice[i]
            val others = HashMap<CellPos, Char>(input.st.known)
            for (j in baseChoice.indices) if (j != i) others[baseChoice[j].cell] = baseChoice[j].letter
            for ((altCell, altP) in findCellAlternatives(input, pl.letter, chosenCells)) {
                val cand = trySingleAlt(
                    baseChoice, i, pl, altCell, altP, others, minStatic,
                    seenKeys, fitsDict, recomputeChainProbs, evalCandidate
                )
                if (cand != null) singles.add(i to cand)
            }
        }
        singles.sortByDescending { it.second.eval.staticTotal }

        for ((_, c) in singles) variants.add(c)
        addPairVariants(input, baseChoice, singles, minStatic, seenKeys, fitsDict, recomputeChainProbs, evalCandidate, variants)

        val maxTopK = if (input.empties.size >= 36) 8 else TOP_K
        variants.sortByDescending { it.eval.staticTotal }
        val out = ArrayList<CandidateChain>(maxTopK)
        out.add(baseCand)
        for (v in variants) {
            if (out.size >= maxTopK) break
            out.add(v)
        }
        return out
    }

    @Suppress("LongParameterList")
    private fun trySingleAlt(
        baseChoice: List<Placement>,
        i: Int,
        pl: Placement,
        altCell: CellPos,
        altP: Double,
        others: Map<CellPos, Char>,
        minStatic: Double,
        seenKeys: MutableSet<Set<CellPos>>,
        fitsDict: (CellPos, Char, Map<CellPos, Char>) -> Boolean,
        recomputeChainProbs: (List<Placement>, Int) -> List<Placement>,
        evalCandidate: (List<Placement>) -> RolloutEval
    ): CandidateChain? {
        if (!fitsDict(altCell, pl.letter, others)) return null
        val raw = baseChoice.toMutableList().also { it[i] = Placement(pl.letter, altCell, altP) }
        val trial = recomputeChainProbs(raw, 0)
        if (trial.any { it.p <= 0.05 }) return null
        val key = trial.mapTo(HashSet()) { it.cell }
        if (!seenKeys.add(key)) return null
        val ev = evalCandidate(trial)
        return if (ev.staticTotal >= minStatic) CandidateChain(trial, ev) else null
    }

    private fun findCellAlternatives(
        input: RolloutInput,
        letter: Char,
        chosenCells: Set<CellPos>
    ): List<Pair<CellPos, Double>> =
        input.activeEmpties.asSequence()
            .filter { it !in chosenCells }
            .mapNotNull { c ->
                val p = input.rackInferred[c]?.let { if (it == letter) 1.0 else 0.0 }
                    ?: (input.baseDist[c]?.get(letter) ?: 0.0)
                if (p >= MIN_ALT_P) c to p else null
            }
            .sortedWith(
                compareByDescending<Pair<CellPos, Double>> { (it.second / PROB_BUCKET).toInt() }
                    .thenByDescending { PlannerExactSearch.cellSafetyScore(input.st, it.first) }
                    .thenByDescending { it.second }
            )
            .take(MAX_ALT_PER_TILE)
            .toList()

    @Suppress("LongParameterList")
    private fun addPairVariants(
        input: RolloutInput,
        baseChoice: List<Placement>,
        singles: List<Pair<Int, CandidateChain>>,
        minStatic: Double,
        seenKeys: MutableSet<Set<CellPos>>,
        fitsDict: (CellPos, Char, Map<CellPos, Char>) -> Boolean,
        recomputeChainProbs: (List<Placement>, Int) -> List<Placement>,
        evalCandidate: (List<Placement>) -> RolloutEval,
        out: MutableList<CandidateChain>
    ) {
        val topSingles = singles.take(TOP_K)
        var pairs = 0
        var a = 0
        while (a < topSingles.size && pairs < MAX_PAIR_TRIALS) {
            val (ia, ca) = topSingles[a]
            var b = a + 1
            while (b < topSingles.size && pairs < MAX_PAIR_TRIALS) {
                val (ib, cb) = topSingles[b]
                b++
                val pA = ca.placements[ia]
                val pB = cb.placements[ib]
                if (ia != ib && pA.cell != pB.cell) {
                    pairs++
                    tryPairAlt(
                        input, baseChoice, ia, ib, pA, pB, minStatic,
                        seenKeys, fitsDict, recomputeChainProbs, evalCandidate
                    )?.let { out.add(it) }
                }
            }
            a++
        }
    }

    @Suppress("LongParameterList")
    private fun tryPairAlt(
        input: RolloutInput,
        baseChoice: List<Placement>,
        ia: Int,
        ib: Int,
        pA: Placement,
        pB: Placement,
        minStatic: Double,
        seenKeys: MutableSet<Set<CellPos>>,
        fitsDict: (CellPos, Char, Map<CellPos, Char>) -> Boolean,
        recomputeChainProbs: (List<Placement>, Int) -> List<Placement>,
        evalCandidate: (List<Placement>) -> RolloutEval
    ): CandidateChain? {
        val tempBoard = HashMap<CellPos, Char>(input.st.known)
        for (k in baseChoice.indices) if (k != ia && k != ib) tempBoard[baseChoice[k].cell] = baseChoice[k].letter
        if (!fitsDict(pA.cell, pA.letter, tempBoard)) return null
        tempBoard[pA.cell] = pA.letter
        if (!fitsDict(pB.cell, pB.letter, tempBoard)) return null
        val raw = baseChoice.toMutableList().also { it[ia] = pA; it[ib] = pB }
        val trial = recomputeChainProbs(raw, 0)
        if (trial.any { it.p <= 0.05 }) return null
        val key = trial.mapTo(HashSet()) { it.cell }
        if (!seenKeys.add(key)) return null
        val ev = evalCandidate(trial)
        return if (ev.staticTotal >= minStatic) CandidateChain(trial, ev) else null
    }

    private fun buildUnseenPool(input: RolloutInput): List<Char> {
        val counts = HashMap<Char, Int>()
        for (c in input.empties) {
            val ch = input.guess[c]?.uppercaseChar() ?: continue
            counts[ch] = (counts[ch] ?: 0) + 1
        }
        for (r in input.rack) {
            val u = r.uppercaseChar()
            val cur = counts[u] ?: 0
            if (cur <= 1) counts.remove(u) else counts[u] = cur - 1
        }
        val pool = ArrayList<Char>()
        for ((ch, n) in counts) repeat(n) { pool.add(ch) }
        return pool
    }

    private fun sampleOppHands(input: RolloutInput, unseenPool: List<Char>, handSize: Int): List<List<Char>> {
        var seed = input.empties.size.toLong() * 31L + input.rack.joinToString("").hashCode()
        for ((c, ch) in input.guess) seed = seed * 131L + (c.r * 17 + c.c) * 37L + ch.code
        val rng = Random(seed)
        val hands = ArrayList<List<Char>>(ROLLOUT_SAMPLES)
        val work = unseenPool.toMutableList()
        repeat(ROLLOUT_SAMPLES) {
            for (i in 0 until handSize) {
                val j = i + rng.nextInt(work.size - i)
                val tmp = work[i]
                work[i] = work[j]
                work[j] = tmp
            }
            hands.add(work.subList(0, handSize).toList())
        }
        return hands
    }

    private fun buildBoardOppSetup(input: RolloutInput, placed: List<Placement>): BoardOppSetup {
        val blocked = HashSet<CellPos>(input.occupiedDraftCells.size + placed.size)
        blocked.addAll(input.occupiedDraftCells)
        for (p in placed) blocked.add(p.cell)

        val openCells = input.empties.filter { it !in blocked && it in input.guess }
        val cellIndexMap = HashMap<CellPos, Int>(openCells.size * 2)
        val charSet = LinkedHashSet<Char>()
        for (i in openCells.indices) {
            cellIndexMap[openCells[i]] = i
            charSet.add(input.guess[openCells[i]]!!.uppercaseChar())
        }
        val alphabet = charSet.toCharArray()
        val alphaIdx = HashMap<Char, Int>(alphabet.size * 2)
        for (i in alphabet.indices) alphaIdx[alphabet[i]] = i
        val openCellLetterIdx = IntArray(openCells.size) { i ->
            alphaIdx[input.guess[openCells[i]]!!.uppercaseChar()] ?: 0
        }

        val cellSlotCount = IntArray(openCells.size)
        val rawSlots = ArrayList<Pair<IntArray, IntArray>>()
        for (slot in input.st.board.slots) {
            val idxList = ArrayList<Int>(slot.length)
            var allGuessed = true
            for (c in slot.cells) {
                if (!input.st.isFilled(c) && c !in blocked) {
                    val ci = cellIndexMap[c]
                    if (ci == null) {
                        allGuessed = false
                        break
                    }
                    idxList.add(ci)
                }
            }
            if (idxList.isNotEmpty() && allGuessed && idxList.size <= input.ctx.oppRackSize) {
                val cArr = idxList.toIntArray()
                val lArr = IntArray(cArr.size) { openCellLetterIdx[cArr[it]] }
                rawSlots.add(cArr to lArr)
                for (ci in cArr) cellSlotCount[ci]++
            }
        }
        val openSlots = rawSlots.map { (cArr, lArr) ->
            var mask = 0L
            var touch = 0
            for (ci in cArr) {
                if (ci < 64) mask = mask or (1L shl ci)
                touch += cellSlotCount[ci].coerceAtLeast(1)
            }
            IndexedSlot(mask, cArr.size, touch, cArr, lArr)
        }
        val orderShort = openSlots.sortedWith(
            compareBy<IndexedSlot> { it.size }.thenByDescending { it.touchSum }
        )
        val orderSynergy = openSlots.sortedWith(
            compareByDescending<IndexedSlot> { it.touchSum }.thenBy { it.size }
        )
        val orderDensity = openSlots.sortedWith(
            compareByDescending<IndexedSlot> { (it.touchSum.toDouble() + it.size) / it.size }
                .thenBy { it.size }
        )
        return BoardOppSetup(
            openSlots, orderShort, orderSynergy, orderDensity, openCells.size, openCellLetterIdx, alphabet
        )
    }

    private fun estimateOppBestScore(
        setup: BoardOppSetup,
        oppHand: List<Char>,
        cfg: PlannerConfig
    ): Double {
        val maxPlace = minOf(6, oppHand.size, setup.openCellCount)
        if (maxPlace <= 0) return 0.0
        val handCounts = IntArray(setup.alphabet.size)
        for (ch in oppHand) {
            val u = ch.uppercaseChar()
            val idx = setup.alphabet.indexOf(u)
            if (idx >= 0) handCounts[idx]++
        }
        val s1 = packGreedyOppScore(setup.orderShort, setup, handCounts, maxPlace, cfg)
        val s2 = packGreedyOppScore(setup.orderSynergy, setup, handCounts, maxPlace, cfg)
        val s3 = packGreedyOppScore(setup.orderDensity, setup, handCounts, maxPlace, cfg)
        return maxOf(s1, maxOf(s2, s3))
    }

    private fun packGreedyOppScore(
        orderedSlots: List<IndexedSlot>,
        setup: BoardOppSetup,
        initialCounts: IntArray,
        maxPlace: Int,
        cfg: PlannerConfig
    ): Double {
        val rem = initialCounts.copyOf()
        val needTmp = IntArray(rem.size)
        var usedMask = 0L
        var usedCount = 0

        for (slot in orderedSlots) {
            if (usedCount >= maxPlace) break
            val added = canCompleteSlot(slot, usedMask, rem, needTmp, usedCount, maxPlace)
            if (added > 0) {
                for (i in slot.cellIndices.indices) {
                    val ci = slot.cellIndices[i]
                    val bit = 1L shl ci
                    if ((usedMask and bit) == 0L) {
                        usedMask = usedMask or bit
                        rem[slot.letterIdx[i]]--
                    }
                }
                usedCount += added
            }
        }
        if (usedCount < maxPlace) {
            var ci = 0
            while (ci < setup.openCellCount && usedCount < maxPlace) {
                val bit = 1L shl ci
                if ((usedMask and bit) == 0L) {
                    val li = setup.openCellLetterIdx[ci]
                    if (rem[li] > 0) {
                        rem[li]--
                        usedMask = usedMask or bit
                        usedCount++
                    }
                }
                ci++
            }
        }
        if (usedCount == 0) return 0.0
        var finLetters = 0
        for (slot in setup.openSlots) {
            if ((usedMask and slot.cellMask) == slot.cellMask) finLetters += slot.size
        }
        val rackBonus = when {
            usedCount >= 6 -> cfg.bonus6
            usedCount == 5 -> cfg.bonus5
            else -> 0
        }
        return usedCount + (finLetters * (FINISH_LETTER_POINTS - 1) + rackBonus) * cfg.oppKnows
    }

    private fun canCompleteSlot(
        slot: IndexedSlot,
        usedMask: Long,
        rem: IntArray,
        needTmp: IntArray,
        usedCount: Int,
        maxPlace: Int
    ): Int {
        var neededCount = 0
        for (i in slot.cellIndices.indices) {
            val ci = slot.cellIndices[i]
            if ((usedMask and (1L shl ci)) == 0L) {
                neededCount++
                needTmp[slot.letterIdx[i]]++
            }
        }
        var ok = neededCount > 0 && usedCount + neededCount <= maxPlace
        if (ok) {
            for (i in slot.letterIdx.indices) {
                val li = slot.letterIdx[i]
                if (needTmp[li] > rem[li]) {
                    ok = false
                    break
                }
            }
        }
        for (i in slot.letterIdx.indices) needTmp[slot.letterIdx[i]] = 0
        return if (ok) neededCount else 0
    }
}
