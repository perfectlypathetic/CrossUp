package com.example.crossup.game

import com.example.crossup.logging.CoreLog
import com.example.crossup.parser.CellPos
import com.example.crossup.parser.WordSlot

internal object PlannerEvalHelper {

    internal class SeedSummary(
        val chosen: List<Placement>,
        val assumed: Map<CellPos, Char>
    )

    internal class PairSeedResult(
        val chosen: List<Placement>,
        val assumed: Map<CellPos, Char>,
        val remain: MutableList<Char>,
        val ev: Double,
        val logEntry: String
    )

    fun evalSlotFinishBonus(
        st: GameState,
        baseRefined: Map<WordSlot, List<Candidate>>,
        occupiedDraftCells: Set<CellPos>,
        cells: Map<CellPos, Placement>,
        finishedSlots: MutableList<String>,
        jointProbOf: (List<Placement>) -> Double,
        slotLabel: (WordSlot) -> String
    ): Double {
        var finishBonus = 0.0
        for (slot in st.board.slots) {
            val before = st.emptyIn(slot)
            if (before == 0) continue
            val slotPlacements = ArrayList<Placement>(before)
            var coveredByDraft = 0
            for (c in slot.cells) {
                val x = cells[c]
                if (x != null) slotPlacements.add(x) else if (c in occupiedDraftCells) coveredByDraft++
            }
            val mineCount = slotPlacements.size
            if (mineCount + coveredByDraft == before) {
                val domWord =
                    PlannerLocalSearch.dominantCandidateWord(baseRefined[slot] ?: st.cands[slot])
                val prod = when {
                    mineCount == 0 -> 1.0
                    domWord != null -> slotPlacements.minOf { it.p }
                    else -> jointProbOf(slotPlacements)
                }
                val bonusLetters = mineCount + coveredByDraft
                finishBonus += (FINISH_LETTER_POINTS - 1) * bonusLetters * prod
                finishedSlots.add("${slotLabel(slot)}(+${bonusLetters}h,%${(prod * 100).toInt()})")
            }
        }
        return finishBonus
    }

    fun endgameTransitionAdjustment(
        ctx: TurnContext,
        emptiesCount: Int,
        placedCount: Int,
        draftCount: Int,
        rackSize: Int,
        evNow: Double,
        leadEntryBonus: Double
    ): Double {
        if (ctx.endgame || placedCount == 0) return 0.0
        var adj = 0.0
        if (emptiesCount >= ENDGAME_EMPTY_LIMIT && emptiesCount - placedCount < ENDGAME_EMPTY_LIMIT) {
            val leadAfter = ctx.myScore - ctx.oppScore + evNow
            if (leadAfter > 0) adj += leadEntryBonus else if (leadAfter < 0) adj -= leadEntryBonus
        }
        adj -= PlannerLocalSearch.endgameParityPenalty(emptiesCount, placedCount, draftCount, rackSize, ctx.oppRackSize)
        return adj
    }

    fun buildPairSeedCombos(
        singles: List<SeedSummary>,
        rack: List<Char>,
        maxSeedLen: Int,
        evalEv: (List<Placement>) -> Double,
        cellLabel: (CellPos) -> String
    ): List<PairSeedResult> {
        val out = ArrayList<PairSeedResult>()
        val seenPairs = HashSet<Set<CellPos>>()
        for (i in singles.indices) {
            val a = singles[i]
            for (j in (i + 1) until singles.size) {
                val b = singles[j]
                val combined = a.chosen + b.chosen
                val mergedRack = rack.toMutableList()
                val valid = combined.size <= maxSeedLen &&
                    a.chosen.none { it.cell in b.assumed } &&
                    combined.all { mergedRack.remove(it.letter) }
                if (valid && seenPairs.add(combined.mapTo(HashSet(combined.size)) { it.cell })) {
                    val evVal = evalEv(combined)
                    val minP = combined.minOf { it.p }
                    val tag =
                        "[2-tohum:${combined.joinToString("+") { "${it.letter}→${cellLabel(it.cell)}" }}]"
                    val logEntry =
                        "#${combined.size}:$tag(%${(minP * 100).toInt()},EV=${CoreLog.f(evVal)})"
                    out.add(PairSeedResult(combined, a.assumed + b.assumed, mergedRack, evVal, logEntry))
                }
            }
        }
        return out
    }
}
