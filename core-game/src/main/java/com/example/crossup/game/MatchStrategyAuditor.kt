package com.example.crossup.game

import com.example.crossup.logging.CoreLog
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
    val playedCount: Int,
    val bestCells: List<CellPos> = emptyList(),
    val playedOppRisk: Double = 0.0,
    val bestOppRisk: Double = 0.0,
    val defensiveTradeoff: Boolean = false,
    val defenseOnlyGap: Boolean = false
)

data class MatchStrategyReport(
    val turnsEvaluated: Int,
    val totalPlayedPts: Int,
    val totalOptimalPts: Int,
    val totalMissedPts: Int,
    val efficiencyPct: Int,
    val gaps: List<TurnStrategyGap>,
    val trueMissedPts: Int = totalMissedPts,
    val defensiveTradeoffCount: Int = 0,
    val endgameTurnsSkipped: Int = 0,
    val defenseGapCount: Int = 0,
    val totalMissedDefenseRisk: Double = 0.0
) {
    fun formatLogBlock(matchNo: Int): String = buildString {
        append("M#").append(matchNo).append(" Strateji: tur=").append(turnsEvaluated)
            .append(" puan=").append(totalPlayedPts).append('/').append(totalOptimalPts)
            .append(" (%").append(efficiencyPct).append(")")
            .append(" kaçırılan=+").append(totalMissedPts)
        if (endgameTurnsSkipped > 0) {
            append(" (son4Atlanan=").append(endgameTurnsSkipped).append(')')
        }
        if (defensiveTradeoffCount > 0) {
            append(" (gerçek=+").append(trueMissedPts).append(", savunma=").append(defensiveTradeoffCount).append(")")
        }
        if (defenseGapCount > 0) {
            append(" (savunmaAçığı=").append(defenseGapCount)
                .append(", -").append(CoreLog.f(totalMissedDefenseRisk)).append("p risk)")
        }
        for (g in gaps) {
            append("\n  A#").append(g.runNo).append(" (").append(g.playedCount).append("h): ")
                .append("oynanan=+").append(g.playedPts)
                .append(" enİyi=+").append(g.bestPts)
                .append(" fark=+").append(g.missedPts)
            if (g.bestCells.isNotEmpty()) {
                append(" alternatif=[").append(g.bestCells.joinToString(",") { "(${it.r + 1},${it.c + 1})" }).append("]")
            }
            when {
                g.defenseOnlyGap -> append(" [savunma fırsatı: rakip riski -").append(CoreLog.f(g.playedOppRisk - g.bestOppRisk)).append("]")
                g.defensiveTradeoff -> append(" [savunma takası: rakip riski +").append(CoreLog.f(g.bestOppRisk - g.playedOppRisk)).append("]")
                g.missedPts > 0 -> append(" [gerçek fırsat]")
            }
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
        var endgameSkipped = 0
        val gaps = ArrayList<TurnStrategyGap>()

        for (i in snapshots.indices) {
            if (snapshots[i].isPreEndgameOrEndgame) endgameSkipped++
            val res = evaluateTurnSnapshot(
                board, snapshots, i, playCells, truthBoard, bonus5, bonus6
            )
            if (res != null) {
                val playedPts = res.playedPts
                val optPts = res.bestPts
                val optCells = res.bestCells
                val minRiskOptCells = res.minRiskCells
                val minRiskOpt = res.minRisk
                turnsEvaluated++
                totalPlayed += playedPts
                totalOptimal += optPts
                val snap = snapshots[i]
                val playedSet = snap.plannedCells.toSet()
                if (optPts > playedPts) {
                    val optSet = optCells.toSet()
                    val playedRisk =
                        estimateTrueBoardOppRisk(board.slots, snap.filledBefore, playedSet, truthBoard, playCells)
                    val optRisk =
                        estimateTrueBoardOppRisk(board.slots, snap.filledBefore, optSet, truthBoard, playCells)
                    val missed = optPts - playedPts
                    val isDef = (optRisk - playedRisk) >= missed * 0.65
                    gaps.add(
                        TurnStrategyGap(
                            runNo = snap.runNo,
                            playedPts = playedPts,
                            bestPts = optPts,
                            missedPts = missed,
                            playedCount = snap.plannedCells.size,
                            bestCells = optCells,
                            playedOppRisk = playedRisk,
                            bestOppRisk = optRisk,
                            defensiveTradeoff = isDef
                        )
                    )
                } else if (minRiskOptCells.isNotEmpty() && minRiskOptCells.toSet() != playedSet) {
                    val playedRisk =
                        estimateTrueBoardOppRisk(board.slots, snap.filledBefore, playedSet, truthBoard, playCells)
                    if (playedRisk - minRiskOpt >= DEFENSE_GAP_THRESHOLD) {
                        gaps.add(
                            TurnStrategyGap(
                                runNo = snap.runNo,
                                playedPts = playedPts,
                                bestPts = optPts,
                                missedPts = 0,
                                playedCount = snap.plannedCells.size,
                                bestCells = minRiskOptCells,
                                playedOppRisk = playedRisk,
                                bestOppRisk = minRiskOpt,
                                defensiveTradeoff = false,
                                defenseOnlyGap = true
                            )
                        )
                    }
                }
            }
        }
        val missed = (totalOptimal - totalPlayed).coerceAtLeast(0)
        val effPct = if (totalOptimal <= 0) 100 else (totalPlayed * 100) / totalOptimal
        val trueMissed = gaps.filter { !it.defensiveTradeoff && !it.defenseOnlyGap }.sumOf { it.missedPts }
        val defCount = gaps.count { it.defensiveTradeoff }
        val defGaps = gaps.filter { it.defenseOnlyGap }
        val defGapRisk = defGaps.sumOf { (it.playedOppRisk - it.bestOppRisk).coerceAtLeast(0.0) }
        return MatchStrategyReport(
            turnsEvaluated, totalPlayed, totalOptimal, missed, effPct, gaps,
            trueMissed, defCount, endgameSkipped, defGaps.size, defGapRisk
        )
    }

    private const val DEFENSE_GAP_THRESHOLD = 0.15

    private data class TurnEvalResult(
        val playedPts: Int,
        val bestPts: Int,
        val bestCells: List<CellPos>,
        val minRiskCells: List<CellPos>,
        val minRisk: Double
    )

    private fun evaluateTurnSnapshot(
        board: ParsedBoard,
        snapshots: List<TurnStrategySnapshot>,
        i: Int,
        playCells: List<CellPos>,
        truthBoard: Map<CellPos, Char>,
        bonus5: Int,
        bonus6: Int
    ): TurnEvalResult? {
        val snap = snapshots[i]
        val isDupBeforeOpp = i + 1 < snapshots.size &&
            snapshots[i + 1].rack.sorted() == snap.rack.sorted()
        if (isDupBeforeOpp || snap.isPreEndgameOrEndgame || snap.plannedCells.isEmpty()) return null
        val openCells = playCells.filter { it !in snap.filledBefore }
        val targetK = minOf(snap.rack.size, openCells.size)
        if (targetK <= 0) return null
        if (openCells.any { it !in truthBoard }) return null
        val plannedSet = snap.plannedCells.toSet()
        if (plannedSet.any { it in snap.filledBefore || it !in truthBoard }) return null
        val playedPts = scoreMove(board.slots, snap.filledBefore, plannedSet, bonus5, bonus6)
        val bestRes = bestFullRackScore(
            board.slots, snap.filledBefore, openCells, truthBoard, snap.rack, targetK, playCells, bonus5, bonus6
        )
        return if (bestRes.bestPts >= playedPts) {
            TurnEvalResult(playedPts, bestRes.bestPts, bestRes.bestCells, bestRes.minRiskCells, bestRes.minRisk)
        } else {
            TurnEvalResult(playedPts, playedPts, snap.plannedCells, emptyList(), Double.POSITIVE_INFINITY)
        }
    }

    private fun estimateTrueBoardOppRisk(
        slots: List<WordSlot>,
        filledBefore: Set<CellPos>,
        placed: Set<CellPos>,
        truthBoard: Map<CellPos, Char>,
        playCells: List<CellPos>
    ): Double {
        val unseen = HashMap<Char, Int>()
        var u = 0
        for (c in playCells) {
            if (c !in filledBefore && c !in placed) {
                truthBoard[c]?.uppercaseChar()?.let { ch ->
                    unseen[ch] = (unseen[ch] ?: 0) + 1
                    u++
                }
            }
        }
        if (u <= 0) return 0.0
        val draws = minOf(6, u)
        var risk = 0.0
        for (slot in slots) {
            val rem = slot.cells.filter { it !in filledBefore && it !in placed }
            if (rem.isEmpty() || rem.size > draws) continue
            val p = oppSlotProb(rem, unseen, truthBoard, u, draws)
            risk += rem.size * (FINISH_LETTER_POINTS - 1) * p
        }
        return risk
    }

    private fun oppSlotProb(
        rem: List<CellPos>,
        unseen: Map<Char, Int>,
        truthBoard: Map<CellPos, Char>,
        u: Int,
        draws: Int
    ): Double {
        val need = HashMap<Char, Int>()
        for (c in rem) {
            val ch = truthBoard[c]?.uppercaseChar() ?: return 0.0
            need[ch] = (need[ch] ?: 0) + 1
        }
        var p = 1.0
        for ((ch, k) in need) {
            val avail = unseen[ch] ?: 0
            if (avail < k) return 0.0
            p *= atLeastHyper(u, avail, draws, k)
        }
        return p.coerceIn(0.0, 1.0)
    }

    private fun atLeastHyper(u: Int, c: Int, draws: Int, need: Int): Double {
        if (need <= 0) return 1.0
        val d = minOf(draws, u)
        if (c < need || d < need) return 0.0
        val total = comb(u, d)
        if (total <= 0.0) return 0.0
        var s = 0.0
        for (k in need..minOf(c, d)) s += comb(c, k) * comb(u - c, d - k) / total
        return s.coerceIn(0.0, 1.0)
    }

    private fun comb(n: Int, k: Int): Double {
        if (k < 0 || k > n) return 0.0
        val kk = minOf(k, n - k)
        var r = 1.0
        for (i in 1..kk) r = r * (n - kk + i) / i
        return r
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

    private class BestRackResult(
        val bestPts: Int,
        val bestCells: List<CellPos>,
        val minRiskCells: List<CellPos>,
        val minRisk: Double
    )

    @Suppress("LongParameterList")
    private fun bestFullRackScore(
        slots: List<WordSlot>,
        filledBefore: Set<CellPos>,
        openCells: List<CellPos>,
        truthBoard: Map<CellPos, Char>,
        rack: List<Char>,
        targetK: Int,
        playCells: List<CellPos>,
        bonus5: Int,
        bonus6: Int
    ): BestRackResult {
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
        if (maxAfter[0] < targetK) return BestRackResult(0, emptyList(), emptyList(), Double.POSITIVE_INFINITY)

        val ctx = SearchContext(
            slots, filledBefore, truthBoard, playCells, byChar, chars, counts, maxAfter, targetK, bonus5, bonus6
        )
        dfsChar(ctx, 0)
        return BestRackResult(ctx.best, ctx.bestChosen.toList(), ctx.minRiskChosen.toList(), ctx.minRisk)
    }

    @Suppress("LongParameterList")
    private class SearchContext(
        val slots: List<WordSlot>,
        val filledBefore: Set<CellPos>,
        val truthBoard: Map<CellPos, Char>,
        val playCells: List<CellPos>,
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
        var bestChosen: List<CellPos> = emptyList()
        var minRisk = Double.POSITIVE_INFINITY
        var minRiskChosen: List<CellPos> = emptyList()
    }

    private fun dfsChar(ctx: SearchContext, charIdx: Int) {
        if (ctx.nodes > MAX_SEARCH_NODES) return
        val needed = ctx.targetK - ctx.chosen.size
        if (needed == 0) {
            ctx.nodes++
            val set = ctx.chosen.toSet()
            val pts = scoreMove(ctx.slots, ctx.filledBefore, set, ctx.bonus5, ctx.bonus6)
            if (pts > ctx.best) {
                ctx.best = pts
                ctx.bestChosen = ctx.chosen.toList()
                ctx.minRisk = estimateTrueBoardOppRisk(ctx.slots, ctx.filledBefore, set, ctx.truthBoard, ctx.playCells)
                ctx.minRiskChosen = ctx.bestChosen
            } else if (pts == ctx.best && pts > 0) {
                val r = estimateTrueBoardOppRisk(ctx.slots, ctx.filledBefore, set, ctx.truthBoard, ctx.playCells)
                if (r < ctx.minRisk - 1e-6) {
                    ctx.minRisk = r
                    ctx.minRiskChosen = ctx.chosen.toList()
                }
            }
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
