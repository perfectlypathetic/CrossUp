package com.example.crossup.game

import com.example.crossup.parser.CellPos
import com.example.crossup.parser.ParsedBoard
import com.example.crossup.parser.WordSlot

data class TurnStrategySnapshot(
    val runNo: Int,
    val emptyBefore: Int,
    val filledBefore: Set<CellPos>,
    val rack: List<Char>,
    val plannedCells: List<CellPos>,
    val isPreEndgameOrEndgame: Boolean
)

data class TurnStrategyGap(
    val runNo: Int,
    val playedPts: Int,
    val bestPts: Int,
    val missedPts: Int,
    val playedCount: Int
)

data class MatchStrategyReport(
    val turnsEvaluated: Int,
    val totalPlayedPts: Int,
    val totalOptimalPts: Int,
    val totalMissedPts: Int,
    val efficiencyPct: Int,
    val gaps: List<TurnStrategyGap>
) {
    fun formatLogBlock(matchNo: Int): String = buildString {
        append("M#").append(matchNo).append(" Strateji: tur=").append(turnsEvaluated)
            .append(" puan=").append(totalPlayedPts).append('/').append(totalOptimalPts)
            .append(" (%").append(efficiencyPct).append(")")
            .append(" kaçırılan=+").append(totalMissedPts)
        for (g in gaps) {
            append("\n  A#").append(g.runNo).append(" (").append(g.playedCount).append("h): ")
                .append("oynanan=+").append(g.playedPts)
                .append(" enİyi=+").append(g.bestPts)
                .append(" fark=+").append(g.missedPts)
        }
    }
}

/**
 * Maç sonu strateji denetçisi (Chess.com "Game Review" benzeri, saf Kotlin):
 * Doğrulanmış tahta üzerinde tam-raf turlarında masada bırakılan anlık puanları ölçer.
 * Ön-Son4 / Son4 kasıtlı bekletme turları ve rakip öncesi tekrarlı kareler dışlanır.
 */
object MatchStrategyAuditor {
    private const val MAX_SEARCH_NODES = 15_000

    fun evaluate(
        board: ParsedBoard,
        snapshots: List<TurnStrategySnapshot>,
        truthBoard: Map<CellPos, Char>,
        bonus5: Int = BONUS_5_LETTERS,
        bonus6: Int = BONUS_6_LETTERS
    ): MatchStrategyReport {
        if (snapshots.isEmpty() || truthBoard.isEmpty()) {
            return MatchStrategyReport(0, 0, 0, 0, 100, emptyList())
        }
        val playCells = board.slots.flatMap { it.cells }.distinct()
        var turnsEvaluated = 0
        var totalPlayed = 0
        var totalOptimal = 0
        val gaps = ArrayList<TurnStrategyGap>()

        for (i in snapshots.indices) {
            val res = evaluateTurnSnapshot(
                board, snapshots, i, playCells, truthBoard, bonus5, bonus6
            )
            if (res != null) {
                val (playedPts, optPts) = res
                turnsEvaluated++
                totalPlayed += playedPts
                totalOptimal += optPts
                if (optPts > playedPts) {
                    val snap = snapshots[i]
                    gaps.add(TurnStrategyGap(snap.runNo, playedPts, optPts, optPts - playedPts, snap.plannedCells.size))
                }
            }
        }
        val missed = (totalOptimal - totalPlayed).coerceAtLeast(0)
        val effPct = if (totalOptimal <= 0) 100 else (totalPlayed * 100) / totalOptimal
        return MatchStrategyReport(turnsEvaluated, totalPlayed, totalOptimal, missed, effPct, gaps)
    }

    private fun evaluateTurnSnapshot(
        board: ParsedBoard,
        snapshots: List<TurnStrategySnapshot>,
        i: Int,
        playCells: List<CellPos>,
        truthBoard: Map<CellPos, Char>,
        bonus5: Int,
        bonus6: Int
    ): Pair<Int, Int>? {
        val snap = snapshots[i]
        val isDupBeforeOpp = i + 1 < snapshots.size &&
            snapshots[i + 1].filledBefore == snap.filledBefore &&
            snapshots[i + 1].rack == snap.rack
        if (isDupBeforeOpp || snap.isPreEndgameOrEndgame || snap.plannedCells.isEmpty()) return null
        val openCells = playCells.filter { it !in snap.filledBefore }
        val targetK = minOf(snap.rack.size, openCells.size)
        if (targetK <= 0 || snap.plannedCells.size < targetK) return null
        if (openCells.any { it !in truthBoard }) return null
        val plannedSet = snap.plannedCells.toSet()
        if (plannedSet.any { it in snap.filledBefore || it !in truthBoard }) return null
        val playedPts = scoreMove(board.slots, snap.filledBefore, plannedSet, bonus5, bonus6)
        val bestPts = bestFullRackScore(
            board.slots, snap.filledBefore, openCells, truthBoard, snap.rack, targetK, bonus5, bonus6
        )
        return playedPts to maxOf(playedPts, bestPts)
    }

    private fun scoreMove(
        slots: List<WordSlot>,
        filledBefore: Set<CellPos>,
        placed: Set<CellPos>,
        bonus5: Int,
        bonus6: Int
    ): Int {
        val n = placed.size
        if (n == 0) return 0
        var pts = n
        if (n >= 6) pts += bonus6 else if (n == 5) pts += bonus5
        for (slot in slots) {
            var anyPlaced = false
            var allFilled = true
            var placedInSlot = 0
            for (c in slot.cells) {
                if (c in placed) {
                    anyPlaced = true
                    placedInSlot++
                } else if (c !in filledBefore) {
                    allFilled = false
                    break
                }
            }
            if (anyPlaced && allFilled) {
                pts += placedInSlot * (FINISH_LETTER_POINTS - 1)
            }
        }
        return pts
    }

    private fun bestFullRackScore(
        slots: List<WordSlot>,
        filledBefore: Set<CellPos>,
        openCells: List<CellPos>,
        truthBoard: Map<CellPos, Char>,
        rack: List<Char>,
        targetK: Int,
        bonus5: Int,
        bonus6: Int
    ): Int {
        val byChar = HashMap<Char, MutableList<CellPos>>()
        for (c in openCells) {
            val ch = truthBoard[c]?.uppercaseChar() ?: continue
            byChar.getOrPut(ch) { ArrayList() }.add(c)
        }
        val rackCounts = LinkedHashMap<Char, Int>()
        for (ch in rack) {
            val u = ch.uppercaseChar()
            rackCounts[u] = (rackCounts[u] ?: 0) + 1
        }
        val chars = rackCounts.keys.toList()
        val counts = chars.map { rackCounts[it] ?: 0 }
        val maxAfter = IntArray(chars.size + 1)
        for (idx in chars.indices.reversed()) {
            val avail = minOf(counts[idx], byChar[chars[idx]]?.size ?: 0)
            maxAfter[idx] = maxAfter[idx + 1] + avail
        }
        if (maxAfter[0] < targetK) return 0

        val ctx = SearchContext(
            slots, filledBefore, byChar, chars, counts, maxAfter, targetK, bonus5, bonus6
        )
        dfsChar(ctx, 0)
        return ctx.best
    }

    private class SearchContext(
        val slots: List<WordSlot>,
        val filledBefore: Set<CellPos>,
        val byChar: Map<Char, List<CellPos>>,
        val chars: List<Char>,
        val counts: List<Int>,
        val maxAfter: IntArray,
        val targetK: Int,
        val bonus5: Int,
        val bonus6: Int
    ) {
        var best = 0
        var nodes = 0
        val chosen = ArrayList<CellPos>(targetK)
    }

    private fun dfsChar(ctx: SearchContext, charIdx: Int) {
        if (ctx.nodes > MAX_SEARCH_NODES) return
        val needed = ctx.targetK - ctx.chosen.size
        if (needed == 0) {
            ctx.nodes++
            val pts = scoreMove(ctx.slots, ctx.filledBefore, ctx.chosen.toSet(), ctx.bonus5, ctx.bonus6)
            if (pts > ctx.best) ctx.best = pts
            return
        }
        if (charIdx >= ctx.chars.size || ctx.maxAfter[charIdx] < needed) return
        val avail = ctx.byChar[ctx.chars[charIdx]].orEmpty()
        val maxTake = minOf(ctx.counts[charIdx], avail.size, needed)
        val minTake = maxOf(0, needed - ctx.maxAfter[charIdx + 1])
        for (k in maxTake downTo minTake) {
            pickCharPositions(ctx, charIdx, avail, 0, k)
        }
    }

    private fun pickCharPositions(
        ctx: SearchContext,
        charIdx: Int,
        avail: List<CellPos>,
        startPos: Int,
        rem: Int
    ) {
        if (ctx.nodes > MAX_SEARCH_NODES) return
        if (rem == 0) {
            dfsChar(ctx, charIdx + 1)
            return
        }
        for (pos in startPos..(avail.size - rem)) {
            ctx.chosen.add(avail[pos])
            pickCharPositions(ctx, charIdx, avail, pos + 1, rem - 1)
            ctx.chosen.removeAt(ctx.chosen.lastIndex)
            if (ctx.nodes > MAX_SEARCH_NODES) return
        }
    }
}
