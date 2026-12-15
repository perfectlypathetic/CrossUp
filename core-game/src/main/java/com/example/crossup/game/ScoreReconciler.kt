package com.example.crossup.game

import com.example.crossup.logging.CoreLog
import com.example.crossup.parser.CellPos

internal class ReconcileContext(
    val st: GameState,
    val mine: MutableSet<CellPos>,
    val opp: MutableSet<CellPos>,
    val plannedCells: Set<CellPos>,
    val prevRack: String,
    val actualMyDelta: Int,
    val actualOppDelta: Int?,
    val evalDeltas: (Set<CellPos>, Set<CellPos>) -> Pair<Int, Int>
)

internal object ScoreReconciler {

    private class SwapMatch(
        val pair: Pair<CellPos, CellPos>,
        val totalErr: Int,
        val myErr: Int,
        val oppErr: Int
    )

    fun reconcileAll(inp: ReconcileContext, tryRedrawn: Boolean) {
        if (tryRedrawn) {
            reconcileRedrawnMineCells(inp)
        }
        if (inp.mine.isNotEmpty() && inp.opp.isNotEmpty()) {
            reconcileSameLetterSwaps(inp)
        }
    }

    private fun errorPair(
        inp: ReconcileContext,
        mineSet: Set<CellPos>,
        oppSet: Set<CellPos>
    ): Pair<Int, Int> {
        val (dMine, dOpp) = inp.evalDeltas(mineSet, oppSet)
        val myErr = kotlin.math.abs(dMine - inp.actualMyDelta)
        val oppErr = inp.actualOppDelta?.let { kotlin.math.abs(dOpp - it) } ?: 0
        return myErr to oppErr
    }

    private fun reconcileRedrawnMineCells(inp: ReconcileContext) {
        val (curMyErr, curOppErr) = errorPair(inp, inp.mine, inp.opp)
        val curErr = curMyErr + curOppErr
        val oppReliable = inp.actualOppDelta != null
        if (curMyErr < 2 && (!oppReliable || curErr < 2)) return

        val remPool = remainingRackPool(inp.prevRack, inp.mine, inp.st)
        val candidates = inp.opp.filter { c ->
            val ch = inp.st.known[c]?.uppercaseChar()
            ch != null && (remPool[ch] ?: 0) > 0
        }
        if (candidates.isEmpty()) return

        val (bestPick, bestErr) = findBestRedrawnPick(inp, candidates, remPool, curErr)
        if (bestPick.isEmpty()) return
        val pickSet = bestPick.toSet()
        val (bestMyErr, _) = errorPair(inp, inp.mine + pickSet, inp.opp - pickSet)
        val accept = bestMyErr <= curMyErr &&
            (oppReliable || bestMyErr < curMyErr) &&
            (bestErr <= 1 || curErr - bestErr >= 4)
        if (accept) {
            inp.mine.addAll(pickSet)
            inp.opp.removeAll(pickSet)
            val joined = bestPick.joinToString(" ") {
                "${inp.st.known[it] ?: '?'}@(${it.r + 1},${it.c + 1})"
            }
            CoreLog.i("Score", "ekran skoru farkıyla sahiplik düzeltildi (torbadan aynı harf): $joined (hata $curErr → $bestErr)")
            CoreLog.event(
                "score_reconciled",
                mapOf(
                    "moved" to joined,
                    "errBefore" to curErr,
                    "errAfter" to bestErr,
                    "myDelta" to inp.actualMyDelta,
                    "oppDelta" to (inp.actualOppDelta ?: -1)
                )
            )
        }
    }

    private fun remainingRackPool(prevRack: String, mine: Set<CellPos>, st: GameState): Map<Char, Int> {
        val remPool = HashMap<Char, Int>()
        for (ch in prevRack) remPool[ch] = (remPool[ch] ?: 0) + 1
        for (c in mine) {
            val ch = st.known[c]?.uppercaseChar() ?: continue
            val v = remPool[ch] ?: 0
            if (v > 1) remPool[ch] = v - 1 else remPool.remove(ch)
        }
        return remPool
    }

    private fun findBestRedrawnPick(
        inp: ReconcileContext,
        candidates: List<CellPos>,
        remPool: Map<Char, Int>,
        curErr: Int
    ): Pair<List<CellPos>, Int> {
        val maxPick = minOf(2, 6 - inp.mine.size, candidates.size)
        var bestPick: List<CellPos> = emptyList()
        var bestErr = curErr

        fun trySubset(pick: List<CellPos>) {
            val pickSet = pick.toSet()
            val (myErr, oppErr) = errorPair(inp, inp.mine + pickSet, inp.opp - pickSet)
            val err = myErr + oppErr
            if (err < bestErr) {
                bestErr = err
                bestPick = pick
            }
        }

        for (i in candidates.indices) {
            trySubset(listOf(candidates[i]))
            val c1 = if (maxPick >= 2) inp.st.known[candidates[i]]?.uppercaseChar() else null
            if (c1 != null) {
                for (j in i + 1 until candidates.size) {
                    val c2 = inp.st.known[candidates[j]]?.uppercaseChar()
                    if (c2 != null && (c1 != c2 || (remPool[c1] ?: 0) >= 2)) {
                        trySubset(listOf(candidates[i], candidates[j]))
                    }
                }
            }
        }
        return bestPick to bestErr
    }

    private fun reconcileSameLetterSwaps(inp: ReconcileContext) {
        val (curMyErr, curOppErr) = errorPair(inp, inp.mine, inp.opp)
        val curErr = curMyErr + curOppErr
        val oppReliable = inp.actualOppDelta != null
        if (curMyErr < 2 && (!oppReliable || curErr < 2)) return

        val swap = findBestSameLetterSwap(inp, curErr, curMyErr) ?: return
        val movesPlannedCell = swap.pair.first in inp.plannedCells
        val strictOk = if (movesPlannedCell && curMyErr == 0) {
            oppReliable && swap.myErr == 0 && swap.oppErr == 0 && curOppErr >= 2
        } else {
            swap.totalErr < curErr &&
                swap.myErr <= curMyErr &&
                (oppReliable || swap.myErr < curMyErr) &&
                (swap.totalErr <= 1 || curErr - swap.totalErr >= 2)
        }
        if (strictOk) {
            inp.mine.remove(swap.pair.first)
            inp.mine.add(swap.pair.second)
            inp.opp.remove(swap.pair.second)
            inp.opp.add(swap.pair.first)
            val ch = inp.st.known[swap.pair.second]?.uppercaseChar() ?: '?'
            val desc = "$ch@(${swap.pair.first.r + 1},${swap.pair.first.c + 1})↔" +
                "(${swap.pair.second.r + 1},${swap.pair.second.c + 1})"
            CoreLog.i("Score", "ekran skoru farkıyla aynı-harf sahiplik takası: $desc (hata $curErr → ${swap.totalErr})")
            CoreLog.event(
                "score_reconciled",
                mapOf(
                    "swapped" to desc,
                    "errBefore" to curErr,
                    "errAfter" to swap.totalErr,
                    "myDelta" to inp.actualMyDelta,
                    "oppDelta" to (inp.actualOppDelta ?: -1)
                )
            )
        }
    }

    private fun findBestSameLetterSwap(
        inp: ReconcileContext,
        curErr: Int,
        curMyErr: Int
    ): SwapMatch? {
        var best: SwapMatch? = null
        var bestErr = curErr
        var bestMyErr = curMyErr
        for (mCell in inp.mine) {
            val mCh = inp.st.known[mCell]?.uppercaseChar() ?: continue
            for (oCell in inp.opp) {
                val oCh = inp.st.known[oCell]?.uppercaseChar()
                if (oCh == mCh) {
                    val (myErr, oppErr) =
                        errorPair(inp, inp.mine - mCell + oCell, inp.opp - oCell + mCell)
                    val err = myErr + oppErr
                    if (err < bestErr || (err == bestErr && myErr < bestMyErr)) {
                        bestErr = err
                        bestMyErr = myErr
                        best = SwapMatch(mCell to oCell, err, myErr, oppErr)
                    }
                }
            }
        }
        return best
    }
}
