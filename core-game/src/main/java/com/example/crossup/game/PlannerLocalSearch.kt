package com.example.crossup.game

import com.example.crossup.logging.CoreLog
import com.example.crossup.parser.CellPos
import com.example.crossup.parser.WordSlot

/**
 * [Planner] içindeki sezgisel 2-opt yerel iyileştirme ve torba-parite değerlendirme yardımcıları.
 */
internal object PlannerLocalSearch {

    private const val MAX_TWO_OPT_EVALS = 80
    private const val TWO_OPT_MIN_P = 0.65
    private const val TWO_OPT_MAX_ALTS_PER_TILE = 3
    private const val PARITY_PENALTY = 1.5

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
            val crossHotspot = st.slotsAt(cell).any { other ->
                other != slot && other.cells.any { c -> c != cell && !st.isFilled(c) && c !in placedOrDraft }
            }
            return when {
                pMix >= 0.45 -> if (crossHotspot) 1.75 else 1.55
                crossHotspot -> 1.60
                else -> 1.45
            }
        }
        return if (rem.size == 2 && pMix >= 0.45) 1.25 else 1.0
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
        while (iter < 2 && keepGoing) {
            iter++
            val curEv = evalTotal(chosen)
            val altsByIdx = buildAlternatives(chosen, activeEmpties, rackInferred, baseDist)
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
                .sortedByDescending { it.second }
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
}
