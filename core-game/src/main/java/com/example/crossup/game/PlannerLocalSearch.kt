package com.example.crossup.game

import com.example.crossup.logging.CoreLog
import com.example.crossup.parser.CellPos
import com.example.crossup.parser.Dir
import com.example.crossup.parser.WordSlot

/**
 * [Planner] içindeki sezgisel 2-opt yerel iyileştirme ve torba-parite değerlendirme yardımcıları.
 */
internal object PlannerLocalSearch {

    private const val MAX_TWO_OPT_EVALS = 240
    private const val TWO_OPT_MIN_P = 0.65
    private const val TWO_OPT_MAX_ALTS_PER_TILE = 10
    private const val PARITY_PENALTY = 1.5
    private const val SAFETY_PROB_BUCKET = 0.02

    fun dominantCandidateWord(cands: List<Candidate>?): String? {
        if (cands.isNullOrEmpty()) return null
        if (cands.size == 1) return cands[0].word.uppercase(TR)
        var total = 0.0
        var best = cands[0]
        for (c in cands) {
            total += c.weight
            if (c.weight > best.weight) best = c
        }
        return if (total > 0.0 && best.weight >= total * 0.85) best.word.uppercase(TR) else null
    }

    fun jointProbOf(
        st: GameState,
        baseRefined: Map<WordSlot, List<Candidate>>,
        items: List<Placement>
    ): Double {
        if (items.isEmpty()) return 1.0
        if (items.size == 1) return items[0].p
        val groupCounts = HashMap<WordSlot, Int>()
        val supportingSlots = Array(items.size) { i ->
            collectSupportingSlots(st, baseRefined, items[i], groupCounts)
        }
        return aggregateJointProb(items, supportingSlots, groupCounts)
    }

    private fun collectSupportingSlots(
        st: GameState,
        baseRefined: Map<WordSlot, List<Candidate>>,
        x: Placement,
        groupCounts: MutableMap<WordSlot, Int>
    ): List<WordSlot>? {
        if (x.p >= 0.999) return null
        var list: MutableList<WordSlot>? = null
        for (s in st.slotsAt(x.cell)) {
            val w = dominantCandidateWord(baseRefined[s] ?: st.cands[s])
            val idx = s.cells.indexOf(x.cell)
            if (w != null && idx in w.indices && boardLetterFits(w[idx], x.letter)) {
                if (list == null) list = ArrayList(2)
                list.add(s)
                groupCounts[s] = (groupCounts[s] ?: 0) + 1
            }
        }
        return list
    }

    private fun aggregateJointProb(
        items: List<Placement>,
        supportingSlots: Array<List<WordSlot>?>,
        groupCounts: Map<WordSlot, Int>
    ): Double {
        val groupMin = HashMap<WordSlot, Double>()
        var prod = 1.0
        for (i in items.indices) {
            val x = items[i]
            if (x.p >= 0.999) continue
            val bestSlot = supportingSlots[i]
                ?.filter { (groupCounts[it] ?: 0) >= 2 }
                ?.maxByOrNull { groupCounts[it] ?: 0 }
            if (bestSlot != null) {
                val prev = groupMin[bestSlot]
                if (prev == null || x.p < prev) groupMin[bestSlot] = x.p
            } else {
                prod *= x.p
            }
        }
        for (p in groupMin.values) prod *= p
        return prod
    }

    fun slotThreatMultiplier(
        st: GameState,
        slot: WordSlot,
        rem: List<CellPos>,
        placedOrDraft: Set<CellPos>,
        pMix: Double
    ): Double {
        if (rem.size == 1) {
            val cell = rem[0]
            var crossHotspot = false
            var doubleTrap = false
            for (other in st.slotsAt(cell)) {
                if (other != slot) {
                    val otherRem = other.cells.count { c -> !st.isFilled(c) && c !in placedOrDraft }
                    if (otherRem == 1) doubleTrap = true else if (otherRem >= 2) crossHotspot = true
                }
            }
            return when {
                doubleTrap -> if (pMix >= 0.45) 1.95 else 1.80
                crossHotspot -> if (pMix >= 0.45) 1.75 else 1.60
                pMix >= 0.45 -> 1.55
                else -> 1.45
            }
        }
        if (rem.size == 2) {
            val crossOneCell = rem.any { cell ->
                st.slotsAt(cell).any { other ->
                    other != slot && other.cells.count { c -> !st.isFilled(c) && c !in placedOrDraft } == 1
                }
            }
            return when {
                crossOneCell -> if (pMix >= 0.45) 1.40 else 1.20
                pMix >= 0.45 -> 1.25
                else -> 1.0
            }
        }
        return 1.0
    }

    fun endgameParityPenalty(
        e0: Int,
        plSize: Int,
        occupiedDraftCount: Int,
        rackSize: Int,
        oppRackSize: Int
    ): Double {
        if (e0 !in (ENDGAME_EMPTY_LIMIT + 1)..PRE_ENDGAME_EMPTY_LIMIT || plSize !in 4..5) return 0.0
        val remAfterPlay = e0 - plSize - occupiedDraftCount
        val poolAfterOpp = maxOf(0, e0 - rackSize - oppRackSize)
        val myNextHandSize = (rackSize - plSize) + minOf(plSize, poolAfterOpp)
        return if (remAfterPlay <= ENDGAME_EMPTY_LIMIT && myNextHandSize < 6) PARITY_PENALTY else 0.0
    }

    fun runTwoOptRefinement(
        st: GameState,
        chosen: MutableList<Placement>,
        base: Map<CellPos, Char>,
        activeEmpties: List<CellPos>,
        rackInferred: Map<CellPos, Char>,
        baseDist: Map<CellPos, Map<Char, Double>>,
        fitsDict: (CellPos, Char, Map<CellPos, Char>) -> Boolean,
        recomputeChainProbs: (List<Placement>, Int) -> List<Placement>,
        evalTotal: (List<Placement>) -> Double
    ) {
        if (chosen.size < 2) return
        var evals = 0
        var iter = 0
        var keepGoing = true
        while (iter < 3 && keepGoing) {
            iter++
            val curEv = evalTotal(chosen)
            val altsByIdx = buildAlternatives(st, chosen, activeEmpties, rackInferred, baseDist)
            val step = findBestPairSwap(chosen, base, altsByIdx, curEv, evals, fitsDict, recomputeChainProbs, evalTotal)
            evals = step.evalsUsed
            if (step.improvedChain == null) {
                keepGoing = false
            } else {
                chosen.clear()
                chosen.addAll(step.improvedChain)
                if (evals >= MAX_TWO_OPT_EVALS) keepGoing = false
            }
        }
    }

    private data class TwoOptStep(val evalsUsed: Int, val improvedChain: List<Placement>?)

    private fun buildAlternatives(
        st: GameState,
        chosen: List<Placement>,
        activeEmpties: List<CellPos>,
        rackInferred: Map<CellPos, Char>,
        baseDist: Map<CellPos, Map<Char, Double>>
    ): List<List<Pair<CellPos, Double>>> {
        val chosenCells = chosen.mapTo(HashSet(chosen.size)) { it.cell }
        return chosen.map { pl ->
            activeEmpties.asSequence()
                .filter { c -> c !in chosenCells }
                .mapNotNull { c ->
                    val p = rackInferred[c]?.let { if (it == pl.letter) 1.0 else 0.0 }
                        ?: (baseDist[c]?.get(pl.letter) ?: 0.0)
                    if (p >= TWO_OPT_MIN_P) c to p else null
                }
                .sortedWith(
                    compareByDescending<Pair<CellPos, Double>> { (it.second / SAFETY_PROB_BUCKET).toInt() }
                        .thenByDescending { PlannerExactSearch.cellSafetyScore(st, it.first) }
                        .thenByDescending { it.second }
                )
                .take(TWO_OPT_MAX_ALTS_PER_TILE)
                .toList()
        }
    }

    private fun findBestPairSwap(
        chosen: List<Placement>,
        base: Map<CellPos, Char>,
        altsByIdx: List<List<Pair<CellPos, Double>>>,
        curEv: Double,
        startEvals: Int,
        fitsDict: (CellPos, Char, Map<CellPos, Char>) -> Boolean,
        recomputeChainProbs: (List<Placement>, Int) -> List<Placement>,
        evalTotal: (List<Placement>) -> Double
    ): TwoOptStep {
        var evals = startEvals
        for (i in 0 until chosen.size - 1) {
            val altsI = altsByIdx[i]
            if (altsI.isEmpty()) continue
            for (j in i + 1 until chosen.size) {
                val altsJ = altsByIdx[j]
                if (altsJ.isEmpty()) continue
                val res = tryPairAlternatives(
                    chosen, i, j, base, altsI, altsJ, curEv, evals, fitsDict, recomputeChainProbs, evalTotal
                )
                evals = res.evalsUsed
                if (res.improvedChain != null) return res
                if (evals >= MAX_TWO_OPT_EVALS) return TwoOptStep(evals, null)
            }
        }
        return TwoOptStep(evals, null)
    }

    private fun tryPairAlternatives(
        chosen: List<Placement>,
        i: Int,
        j: Int,
        base: Map<CellPos, Char>,
        altsI: List<Pair<CellPos, Double>>,
        altsJ: List<Pair<CellPos, Double>>,
        curEv: Double,
        startEvals: Int,
        fitsDict: (CellPos, Char, Map<CellPos, Char>) -> Boolean,
        recomputeChainProbs: (List<Placement>, Int) -> List<Placement>,
        evalTotal: (List<Placement>) -> Double
    ): TwoOptStep {
        var evals = startEvals
        val boardWithoutIJ = HashMap<CellPos, Char>(base)
        for (k in chosen.indices) if (k != i && k != j) boardWithoutIJ[chosen[k].cell] = chosen[k].letter
        for ((altI, pI) in altsI) {
            for ((altJ, pJ) in altsJ) {
                if (altI == altJ) continue
                if (++evals > MAX_TWO_OPT_EVALS) return TwoOptStep(evals, null)
                val ev = evaluatePairCandidate(
                    chosen, i, j, boardWithoutIJ, altI, pI, altJ, pJ, fitsDict, recomputeChainProbs, evalTotal
                )
                if (ev != null && ev.first > curEv + 1e-4) {
                    val cI = chosen[i]
                    val cJ = chosen[j]
                    val msg = "yerel iyileştirme (2-opt): " +
                        "${cI.letter} (${cI.cell.r + 1},${cI.cell.c + 1})→(${altI.r + 1},${altI.c + 1}) & " +
                        "${cJ.letter} (${cJ.cell.r + 1},${cJ.cell.c + 1})→(${altJ.r + 1},${altJ.c + 1}) " +
                        "(EV ${CoreLog.f(curEv)} → ${CoreLog.f(ev.first)})"
                    CoreLog.i("Planner", msg)
                    return TwoOptStep(evals, ev.second)
                }
            }
        }
        return TwoOptStep(evals, null)
    }

    private fun evaluatePairCandidate(
        chosen: List<Placement>,
        i: Int,
        j: Int,
        boardWithoutIJ: Map<CellPos, Char>,
        altI: CellPos,
        pI: Double,
        altJ: CellPos,
        pJ: Double,
        fitsDict: (CellPos, Char, Map<CellPos, Char>) -> Boolean,
        recomputeChainProbs: (List<Placement>, Int) -> List<Placement>,
        evalTotal: (List<Placement>) -> Double
    ): Pair<Double, List<Placement>>? {
        val tempBoard = HashMap<CellPos, Char>(boardWithoutIJ)
        if (!fitsDict(altI, chosen[i].letter, tempBoard)) return null
        tempBoard[altI] = chosen[i].letter
        if (!fitsDict(altJ, chosen[j].letter, tempBoard)) return null
        val rawTrial = chosen.toMutableList()
        rawTrial[i] = Placement(chosen[i].letter, altI, pI)
        rawTrial[j] = Placement(chosen[j].letter, altJ, pJ)
        val trial = recomputeChainProbs(rawTrial, 0)
        if (trial.any { it.p <= 0.05 }) return null
        return evalTotal(trial) to trial
    }

    class ExactDataRef(
        val letterOf: CharArray,
        val slotMasks: IntArray,
        val slotLens: IntArray,
        val have: Map<Char, Int>
    )

    class SingleUncertainInput(
        val empties: List<CellPos>,
        val guess: Map<CellPos, Char>,
        val guessP: Map<CellPos, Double>,
        val baseDist: Map<CellPos, Map<Char, Double>>,
        val rack: List<Char>,
        val ctx: TurnContext,
        val cfg: PlannerConfig,
        val buildData: (CharArray, String, Boolean, Int) -> ExactDataRef?
    )

    private fun cellLab(c: CellPos): String = "(${c.r + 1},${c.c + 1})"

    fun solveSingleUncertainEndgame(inp: SingleUncertainInput): Plan? {
        val e = inp.empties.size
        val uncertain = (0 until e).filter { i ->
            val c = inp.empties[i]
            inp.guess[c] == null || (inp.guessP[c] ?: 0.0) < ENDGAME_MIN_GUESS_P
        }
        if (uncertain.size != 1) return null
        val uIdx = uncertain[0]
        val uCell = inp.empties[uIdx]
        val baseLetters = CharArray(e) { i ->
            if (i == uIdx) '*' else (inp.guess[inp.empties[i]] ?: return null)
        }
        val distU = inp.baseDist[uCell].orEmpty()
        return solveWildcardBranch(inp, uIdx, uCell, baseLetters, distU)
            ?: solveTwoBranchEndgame(inp, uIdx, uCell, baseLetters, distU)
    }

    fun formatPreEndgameCompareNote(
        bestWinRate: Double,
        fullWinRate: Double?,
        fullFinal: Double?,
        swing: Double
    ): String {
        if (fullFinal == null) return ""
        val fullWinPct = ((fullWinRate ?: 1.0) * 100.0).toInt()
        return when {
            bestWinRate >= 0.999 && (fullWinRate ?: 1.0) < 0.5 ->
                " (⚠️ 6h oynarsan %$fullWinPct kazanma, +${CoreLog.f(swing)}p avantaj)"
            swing >= 1.0 -> " (6h oynamak=${CoreLog.f(fullFinal)}, +${CoreLog.f(swing)}p avantaj)"
            else -> ""
        }
    }

    private fun solveWildcardBranch(
        inp: SingleUncertainInput,
        uIdx: Int,
        uCell: CellPos,
        baseLetters: CharArray,
        distU: Map<Char, Double>
    ): Plan? {
        val rackSet = inp.rack.toSet()
        if (distU.any { (ch, p) -> p >= 0.10 && ch in rackSet }) return null
        val bd = inp.buildData(baseLetters, "Son4-wildcard", inp.ctx.endgame, uIdx) ?: return null
        val solver = EndgameSolver(
            bd.letterOf, bd.slotMasks, bd.slotLens, inp.ctx.seq.toBooleanArray(),
            inp.rack, inp.cfg.bonus5, inp.cfg.bonus6, allowPass = true
        )
        solver.solveRoot((1 shl inp.empties.size) - 1)
        val best = solver.bestRoot() ?: return null
        val placements = placementsFromMask(best.taken, bd.letterOf, inp.empties)
        val held = buildEndgameHeld(inp.empties, inp.guess, bd.have, placements) { altIdx ->
            solver.valueOf(best.taken or (1 shl altIdx))?.let { best.value - it }
        }
        val finalDiff = (inp.ctx.myScore - inp.ctx.oppScore) + best.value
        val lines =
            formatExactLines(inp.ctx.seq.size, "${cellLab(uCell)} rakip joker", finalDiff.toDouble(), false, placements.isEmpty(), held)
        val plan =
            Plan(placements, best.value.toDouble(), placements.isEmpty(), emptyList(), held, emptyList(), lines, HashMap(inp.guess))
        CoreLog.i("Planner", "SON4 wildcard kesin hesap (${cellLab(uCell)}=*): $plan")
        return plan
    }

    private fun solveTwoBranchEndgame(
        inp: SingleUncertainInput,
        uIdx: Int,
        uCell: CellPos,
        baseLetters: CharArray,
        distU: Map<Char, Double>
    ): Plan? {
        val top2 = distU.entries.sortedByDescending { it.value }.take(2)
        if (top2.isEmpty() || top2.sumOf { it.value } < 0.80) return null
        val branches = ArrayList<Triple<Char, Double, EndgameSolver>>(2)
        val branchArrays = ArrayList<CharArray>(2)
        for ((ch, prob) in top2.filter { it.value >= 0.15 }) {
            val arr = baseLetters.copyOf().apply { this[uIdx] = ch }
            val bd = inp.buildData(arr, "Son4-dal($ch)", false, uIdx)
            if (bd != null) {
                val solver = EndgameSolver(
                    bd.letterOf, bd.slotMasks, bd.slotLens, inp.ctx.seq.toBooleanArray(),
                    inp.rack, inp.cfg.bonus5, inp.cfg.bonus6, allowPass = true
                )
                solver.solveRoot((1 shl inp.empties.size) - 1)
                if (solver.bestRoot() != null) {
                    branches.add(Triple(ch, prob, solver))
                    branchArrays.add(arr)
                }
            }
        }
        return when (branches.size) {
            1 -> buildSingleBranchPlan(inp, uIdx, uCell, branches[0], branchArrays[0])
            2 -> buildCombinedBranchPlan(inp, uIdx, uCell, baseLetters, branches[0], branches[1])
            else -> null
        }
    }

    private fun buildSingleBranchPlan(
        inp: SingleUncertainInput,
        uIdx: Int,
        uCell: CellPos,
        branch: Triple<Char, Double, EndgameSolver>,
        arr: CharArray
    ): Plan? {
        val (ch, _, solver) = branch
        val best = solver.bestRoot() ?: return null
        val bd = inp.buildData(arr, "Son4-tekDal($ch)", inp.ctx.endgame, uIdx) ?: return null
        val placements = placementsFromMask(best.taken, arr, inp.empties)
        val held = buildEndgameHeld(inp.empties, inp.guess, bd.have, placements) { altIdx ->
            solver.valueOf(best.taken or (1 shl altIdx))?.let { best.value - it }
        }
        val finalDiff = (inp.ctx.myScore - inp.ctx.oppScore) + best.value
        val lines =
            formatExactLines(inp.ctx.seq.size, "${cellLab(uCell)}=$ch kesinleşti", finalDiff.toDouble(), false, placements.isEmpty(), held)
        val outGuesses = HashMap(inp.guess).apply { put(uCell, ch) }
        val plan = Plan(
            placements = placements,
            expectedValue = best.value.toDouble(),
            pass = placements.isEmpty(),
            swap = emptyList(),
            held = held,
            unknownCells = emptyList(),
            lines = lines,
            guesses = outGuesses,
            endgameDiff = finalDiff.toDouble(),
            phaseTag = HudBadgeFormatter.PHASE_ENDGAME
        )
        CoreLog.i("Planner", "SON4 tek-dal kesin hesap (${cellLab(uCell)}=$ch): $plan")
        return plan
    }

    private fun buildCombinedBranchPlan(
        inp: SingleUncertainInput,
        uIdx: Int,
        uCell: CellPos,
        baseLetters: CharArray,
        b1: Triple<Char, Double, EndgameSolver>,
        b2: Triple<Char, Double, EndgameSolver>
    ): Plan? {
        val (c1, w1, s1) = b1
        val (c2, w2, s2) = b2
        val wSum = w1 + w2
        var bestTaken = -1
        var bestEv = Double.NEGATIVE_INFINITY
        var bestGain = -1
        var bestN = -1
        for (m1 in s1.rootMoves.filter { ((it.taken shr uIdx) and 1) == 0 }) {
            val v2 = s2.valueOf(m1.taken)
            if (v2 != null) {
                val ev = (w1 * m1.value + w2 * v2) / wSum
                val tieBetter = kotlin.math.abs(ev - bestEv) <= 1e-9 &&
                    (m1.gain > bestGain || (m1.gain == bestGain && m1.n > bestN))
                if (ev > bestEv + 1e-9 || tieBetter) {
                    bestEv = ev; bestTaken = m1.taken; bestGain = m1.gain; bestN = m1.n
                }
            }
        }
        if (bestTaken < 0) return null
        val placements = placementsFromMask(bestTaken, baseLetters, inp.empties)
        val have = HashMap<Char, Int>()
        for (ch in inp.rack) have[ch] = (have[ch] ?: 0) + 1
        val held = buildEndgameHeld(inp.empties, inp.guess, have, placements) { null }
        val expectedFinal = (inp.ctx.myScore - inp.ctx.oppScore) + bestEv
        val bDesc = "$c1:%${(w1 * 100).toInt()}/$c2:%${(w2 * 100).toInt()}"
        val lines =
            formatExactLines(inp.ctx.seq.size, "${cellLab(uCell)} 2-dal $bDesc", expectedFinal, true, placements.isEmpty(), held)
        val plan = Plan(
            placements = placements,
            expectedValue = bestEv,
            pass = placements.isEmpty(),
            swap = emptyList(),
            held = held,
            unknownCells = emptyList(),
            lines = lines,
            guesses = HashMap(inp.guess),
            endgameDiff = expectedFinal,
            phaseTag = HudBadgeFormatter.PHASE_ENDGAME
        )
        CoreLog.i("Planner", "SON4 2-dal Expectimax (${cellLab(uCell)} $bDesc): $plan")
        return plan
    }

    private fun placementsFromMask(taken: Int, letterOf: CharArray, empties: List<CellPos>): List<Placement> =
        (empties.indices).filter { ((taken shr it) and 1) == 1 }
            .map { Placement(letterOf[it], empties[it], 1.0) }

    @Suppress("LongParameterList")
    private fun formatExactLines(
        seqSize: Int,
        tag: String,
        finalDiff: Double,
        isDecimal: Boolean,
        isPass: Boolean,
        held: List<HeldLetter>
    ): List<String> {
        val sign = if (finalDiff > 0) "+" else ""
        val verdict = if (finalDiff > 0) "KAZANIRSIN" else if (finalDiff < 0) "GERİDE KALIRSIN" else "BERABERE"
        val diffText = if (isDecimal) CoreLog.f(finalDiff) else finalDiff.toInt().toString()
        val lines = ArrayList<String>()
        lines.add("SON4 KESİN HESAP ($seqSize tur, $tag):")
        lines.add("  Beklenen son fark: $sign$diffText → $verdict")
        if (isPass) lines.add("  Bu tur PAS en iyisi (rakibi harf oynamaya zorla).")
        for (h in held) lines.add("  ${h.letter}: ${h.reason}")
        return lines
    }

    private fun buildEndgameHeld(
        empties: List<CellPos>,
        guess: Map<CellPos, Char>,
        have: Map<Char, Int>,
        placements: List<Placement>,
        deltaLookup: (Int) -> Int?
    ): List<HeldLetter> {
        val usedBy = HashMap<Char, Int>()
        for (pl in placements) usedBy[pl.letter] = (usedBy[pl.letter] ?: 0) + 1
        val placedSet = placements.mapTo(HashSet(placements.size)) { it.cell }
        val held = ArrayList<HeldLetter>()
        for ((ch, n) in have) {
            val left = n - (usedBy[ch] ?: 0)
            if (left <= 0) continue
            val bestAlt = empties.indices
                .filter { i -> (guess[empties[i]] ?: '*') == ch && empties[i] !in placedSet }
                .mapNotNull { i -> deltaLookup(i)?.let { i to it } }
                .minByOrNull { it.second }
            val reason = if (bestAlt == null) {
                "STRATEJİK SAKLA: bir sonraki tur / güvenlik için tutuluyor"
            } else {
                val rc = cellLab(empties[bestAlt.first])
                if (bestAlt.second > 0) "STRATEJİK SAKLA: $rc hücresine koyarsan son fark ${bestAlt.second} puan düşer"
                else "SAKLA: $rc hücresine koysan da fark değişmez, saklamak daha güvenli"
            }
            repeat(left) { held.add(HeldLetter(ch, reason)) }
        }
        return held
    }

    fun trimLowConfidenceMarginalTiles(
        initial: List<Placement>,
        currentDrafts: Int,
        evalTotal: (List<Placement>) -> Double,
        recomputeProbs: (List<Placement>) -> List<Placement>
    ): List<Placement> {
        val cur = initial.toMutableList()
        var droppedAny = true
        while (cur.size >= 2 && droppedAny) {
            val curTotal = evalTotal(cur)
            val curTurnTiles = cur.size + currentDrafts
            var dropIdx = -1
            var bestAfterEv = curTotal
            for (i in cur.indices) {
                val pl = cur[i]
                val remTurnTiles = cur.size - 1 + currentDrafts
                if (pl.p < 0.65 && !(curTurnTiles >= 6 && remTurnTiles < 6)) {
                    val without = cur.filterIndexed { idx, _ -> idx != i }
                    val withoutEv = evalTotal(recomputeProbs(without))
                    if (curTotal - withoutEv < 0.40 && withoutEv >= bestAfterEv - 0.40) {
                        dropIdx = i
                        bestAfterEv = withoutEv
                    }
                }
            }
            if (dropIdx >= 0) {
                val dropped = cur.removeAt(dropIdx)
                val recomputed = recomputeProbs(cur)
                cur.clear()
                cur.addAll(recomputed)
                CoreLog.i(
                    "Planner",
                    "düşük güvenli marjinal taş elendi: ${dropped.letter}→${cellLab(dropped.cell)} " +
                        "(%${(dropped.p * 100).toInt()}, +${CoreLog.f(curTotal - bestAfterEv)} EV)"
                )
            } else {
                droppedAny = false
            }
        }
        return cur
    }

    fun solveSingleUncertainPreEndgame(
        inp: SingleUncertainInput,
        bagAfterOpp: Int
    ): Plan? = PreEndgameUncertainHelper.solve(inp, bagAfterOpp)

    fun boostCrossValidatedUnsolvedSlots(
        st: GameState,
        baseRefined: Map<WordSlot, List<Candidate>>,
        baseDist: MutableMap<CellPos, Map<Char, Double>>,
        guess: MutableMap<CellPos, Char>,
        guessP: MutableMap<CellPos, Double>,
        isDictWord: ((String) -> Boolean)?
    ) = CrossWordSlotBooster.boost(st, baseRefined, baseDist, guess, guessP, isDictWord)
}

private object CrossWordSlotBooster {
    fun boost(
        st: GameState,
        baseRefined: Map<WordSlot, List<Candidate>>,
        baseDist: MutableMap<CellPos, Map<Char, Double>>,
        guess: MutableMap<CellPos, Char>,
        guessP: MutableMap<CellPos, Double>,
        isDictWord: ((String) -> Boolean)?
    ) {
        val dictCheck = isDictWord ?: return
        for (slot in st.board.slots) {
            if (slot.length >= 3 && st.emptyIn(slot) > 0 && baseRefined[slot].isNullOrEmpty()) {
                val candidate = buildCrossValidatedSlotWord(st, slot, baseDist)
                if (candidate != null && dictCheck(candidate.first)) {
                    for ((c, ch) in candidate.second) {
                        val updated = LinkedHashMap(baseDist[c].orEmpty())
                        val lifted = maxOf(updated[ch] ?: 0.0, 0.94)
                        updated[ch] = lifted
                        baseDist[c] = updated
                        guess[c] = ch
                        guessP[c] = lifted
                    }
                    val arrow = if (slot.dir == Dir.ACROSS) "→" else "↓"
                    CoreLog.i(
                        "Planner",
                        "çapraz sözlük doğrulaması: (${slot.clueCell.r + 1},${slot.clueCell.c + 1})$arrow${slot.length}=\"${candidate.first}\""
                    )
                }
            }
        }
    }

    private fun buildCrossValidatedSlotWord(
        st: GameState,
        slot: WordSlot,
        baseDist: Map<CellPos, Map<Char, Double>>
    ): Pair<String, List<Pair<CellPos, Char>>>? {
        val wordChars = CharArray(slot.length)
        val liftCells = ArrayList<Pair<CellPos, Char>>()
        for (i in slot.cells.indices) {
            val c = slot.cells[i]
            val knownCh = st.known[c]
            if (knownCh != null) {
                wordChars[i] = knownCh
            } else {
                val top = strongUniqueTopLetter(baseDist[c]) ?: return null
                if (st.isForbidden(c, top.first)) return null
                wordChars[i] = top.first
                if (top.second < 0.94) liftCells.add(c to top.first)
            }
        }
        return if (liftCells.isEmpty()) null else String(wordChars) to liftCells
    }

    private fun strongUniqueTopLetter(dist: Map<Char, Double>?): Pair<Char, Double>? {
        if (dist.isNullOrEmpty()) return null
        var topCh = ' '
        var topP = 0.0
        var secondP = 0.0
        for ((ch, p) in dist) {
            if (p > topP) {
                secondP = topP
                topP = p
                topCh = ch
            } else if (p > secondP) {
                secondP = p
            }
        }
        return if (topP >= 0.70 && secondP <= 0.15) topCh to topP else null
    }
}

private object PreEndgameUncertainHelper {
    private const val BUDGET_PER_BRANCH_MS = 800L

    fun solve(inp: PlannerLocalSearch.SingleUncertainInput, bagAfterOpp: Int): Plan? {
        if (bagAfterOpp !in 1..3 || inp.empties.size !in 13..15) return null
        val uncertain = inp.empties.indices.filter { i ->
            val c = inp.empties[i]
            inp.guess[c] == null || (inp.guessP[c] ?: 0.0) < ENDGAME_MIN_GUESS_P
        }
        if (uncertain.size != 1) return null
        val uIdx = uncertain[0]
        val uCell = inp.empties[uIdx]
        val sorted = inp.baseDist[uCell].orEmpty().entries.sortedByDescending { it.value }
        if (sorted.isEmpty()) return null
        val baseLetters = CharArray(inp.empties.size) { i ->
            if (i == uIdx) '*' else (inp.guess[inp.empties[i]] ?: return null)
        }
        val diffNow = inp.ctx.myScore - inp.ctx.oppScore
        val postSeq = if (inp.ctx.wentFirst == true) {
            booleanArrayOf(false, true, false, true, false)
        } else {
            booleanArrayOf(false, true, false, true)
        }
        if (sorted.size >= 2 && (sorted[0].value + sorted[1].value) >= 0.70 && sorted[1].value >= 0.15) {
            val branches = sorted.take(2).mapNotNull { (ch, prob) ->
                val arr = baseLetters.copyOf().apply { this[uIdx] = ch }
                val bd = inp.buildData(arr, "Ön-Son4-dal($ch)", false, -1) ?: return@mapNotNull null
                val res = PreEndgameSolver(
                    bd.letterOf, bd.slotMasks, bd.slotLens, inp.rack, bagAfterOpp, diffNow,
                    inp.cfg.bonus5, inp.cfg.bonus6, timeBudgetMs = BUDGET_PER_BRANCH_MS, postSeq = postSeq
                ).solve() ?: return@mapNotNull null
                Triple(ch, prob, res)
            }
            if (branches.size == 2) {
                combineBranches(inp, bagAfterOpp, uIdx, uCell, baseLetters, diffNow, branches[0], branches[1])?.let { return it }
            }
        }
        if (sorted[0].value >= 0.45) {
            return solveDominantSingleUncertain(
                inp, bagAfterOpp, uIdx, uCell, baseLetters, diffNow, postSeq, sorted[0].key, sorted[0].value
            )
        }
        return null
    }

    @Suppress("LongParameterList")
    private fun solveDominantSingleUncertain(
        inp: PlannerLocalSearch.SingleUncertainInput,
        bagAfterOpp: Int,
        uIdx: Int,
        uCell: CellPos,
        baseLetters: CharArray,
        diffNow: Int,
        postSeq: BooleanArray,
        topCh: Char,
        topProb: Double
    ): Plan? {
        val arr = baseLetters.copyOf().apply { this[uIdx] = topCh }
        val bd = inp.buildData(arr, "Ön-Son4-tekBelirsiz($topCh)", false, uIdx) ?: return null
        val res = PreEndgameSolver(
            bd.letterOf, bd.slotMasks, bd.slotLens, inp.rack, bagAfterOpp, diffNow,
            inp.cfg.bonus5, inp.cfg.bonus6, timeBudgetMs = BUDGET_PER_BRANCH_MS, postSeq = postSeq
        ).solve() ?: return null
        val chosen = res.topMoves.firstOrNull { ((it.taken shr uIdx) and 1) == 0 } ?: return null
        val placements = inp.empties.indices.filter { ((chosen.taken shr it) and 1) == 1 }
            .map { Placement(arr[it], inp.empties[it], 1.0) }
        val usedBy = HashMap<Char, Int>()
        for (pl in placements) usedBy[pl.letter] = (usedBy[pl.letter] ?: 0) + 1
        val held = ArrayList<HeldLetter>()
        for ((ch, n) in bd.have) {
            val left = n - (usedBy[ch] ?: 0)
            repeat(left.coerceAtLeast(0)) {
                held.add(HeldLetter(ch, "STRATEJİK SAKLA: son turda 6'lı bonus (+6) ve kelime bitirme dalgası için saklanıyor"))
            }
        }
        val bestFinal = diffNow + chosen.expectedValue
        val winPct = (chosen.winRate * 100.0).toInt()
        val topPct = (topProb * 100.0).toInt()
        val sign = if (bestFinal > 0) "+" else ""
        val verdict = if (bestFinal > 0) "KAZANIRSIN" else if (bestFinal < 0) "GERİDE" else "BERABERE"
        val cellRc = "(${uCell.r + 1},${uCell.c + 1})"
        val lines = ArrayList<String>()
        lines.add(
            "ÖN-SON4 KESİN HESAP (torbada $bagAfterOpp harf, $cellRc≈$topCh %$topPct): " +
                "${chosen.n} harf koy → ort. fark $sign${CoreLog.f(bestFinal)} (%$winPct kazanma → $verdict)"
        )
        for (h in held) lines.add("  ${h.letter}: ${h.reason}")
        CoreLog.i(
            "Planner",
            "ÖN-SON4 tek-belirsiz ($cellRc≈$topCh %$topPct): ${chosen.n}h EV=${CoreLog.f(chosen.expectedValue)} win=%$winPct"
        )
        return Plan(
            placements = placements,
            expectedValue = chosen.expectedValue,
            pass = placements.isEmpty(),
            swap = emptyList(),
            held = held,
            unknownCells = emptyList(),
            lines = lines,
            guesses = HashMap(inp.guess),
            winProbabilityPct = winPct,
            endgameDiff = bestFinal,
            phaseTag = HudBadgeFormatter.PHASE_PRE_ENDGAME
        )
    }

    @Suppress("LongParameterList")
    private fun combineBranches(
        inp: PlannerLocalSearch.SingleUncertainInput,
        bagAfterOpp: Int,
        uIdx: Int,
        uCell: CellPos,
        baseLetters: CharArray,
        diffNow: Int,
        b1: Triple<Char, Double, PreEndgameSolver.SolveResult>,
        b2: Triple<Char, Double, PreEndgameSolver.SolveResult>
    ): Plan? {
        val (c1, w1, r1) = b1
        val (c2, w2, r2) = b2
        val wSum = w1 + w2
        val map2 = r2.topMoves.associateBy { it.taken }
        var bestM1: PreEndgameSolver.CandidateMove? = null
        var bestEv = Double.NEGATIVE_INFINITY
        var bestWin = -1.0
        for (m1 in r1.topMoves) {
            val m2 = if (((m1.taken shr uIdx) and 1) == 0) map2[m1.taken] else null
            if (m2 != null) {
                val wWin = (w1 * m1.winRate + w2 * m2.winRate) / wSum
                val wEv = (w1 * m1.expectedValue + w2 * m2.expectedValue) / wSum
                if (wWin > bestWin + 1e-6 || (kotlin.math.abs(wWin - bestWin) <= 1e-6 && wEv > bestEv)) {
                    bestWin = wWin; bestEv = wEv; bestM1 = m1
                }
            }
        }
        val chosen = bestM1 ?: return null
        val placements = inp.empties.indices.filter { ((chosen.taken shr it) and 1) == 1 }
            .map { Placement(baseLetters[it], inp.empties[it], 1.0) }
        val desc = "$c1:%${(w1 * 100).toInt()}/$c2:%${(w2 * 100).toInt()}"
        val cellRc = "(${uCell.r + 1},${uCell.c + 1})"
        val lines = listOf(
            "ÖN-SON4 KESİN HESAP (torbada $bagAfterOpp harf, $cellRc 2-dal $desc): " +
                "${chosen.n} harf koy → ort. fark ${CoreLog.f(diffNow + bestEv)} (%${(bestWin * 100).toInt()} kazanma)"
        )
        CoreLog.i("Planner", "ÖN-SON4 2-dal Expectimax ($cellRc $desc): ${chosen.n}h EV=${CoreLog.f(bestEv)} win=%${(bestWin * 100).toInt()}")
        return Plan(
            placements = placements,
            expectedValue = bestEv,
            pass = placements.isEmpty(),
            swap = emptyList(),
            held = emptyList(),
            unknownCells = emptyList(),
            lines = lines,
            guesses = HashMap(inp.guess),
            winProbabilityPct = (bestWin * 100.0).toInt(),
            endgameDiff = diffNow + bestEv,
            phaseTag = HudBadgeFormatter.PHASE_PRE_ENDGAME
        )
    }
}
