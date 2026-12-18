package com.example.crossup.game

import com.example.crossup.parser.CellPos
import java.util.PriorityQueue

/**
 * Normal faz tam-raf hamleleri için küçük kombinasyon uzaylarında (<=[MAX_EXACT_COMBOS])
 * global kesin tarama yaparak top-K adayları üretir.
 */
internal object PlannerExactSearch {

    private const val MAX_EXACT_COMBOS = 40_000
    private const val DIRECT_EVAL_LIMIT = 400
    private const val PREFILTER_KEEP = 96
    private const val TOP_K_RETURN = 12
    private const val MIN_CELL_P = 0.70
    private const val ONE_AWAY_PENALTY = 0.65
    private const val TWO_AWAY_PENALTY = 0.22
    private const val DOUBLE_TRAP_PENALTY = 0.40
    private const val TIME_BUDGET_MS = 100L

    internal class ExactResult(
        val topCandidates: List<List<Placement>>,
        val bestEv: Double,
        val totalCombos: Int
    )

    private class CharGroup(
        val letter: Char,
        val need: Int,
        val options: List<IndexedOption>
    )

    private class IndexedOption(
        val cellIdx: Int,
        val cell: CellPos,
        val p: Double
    )

    private class SlotMask(val mask: Long, val openCount: Int)

    private class ScoredMask(val indices: IntArray, val quickScore: Double)

    @Suppress("LongParameterList")
    fun searchFullRack(
        st: GameState,
        activeEmpties: List<CellPos>,
        rack: List<Char>,
        rackInferred: Map<CellPos, Char>,
        baseDist: Map<CellPos, Map<Char, Double>>,
        bonus5: Int,
        bonus6: Int,
        fitsDict: (CellPos, Char, Map<CellPos, Char>) -> Boolean,
        evalEv: (List<Placement>) -> Double
    ): ExactResult? {
        if (rack.size < 2 || activeEmpties.size > 62) return null
        val groups = buildCharGroups(activeEmpties, rack, rackInferred, baseDist) ?: return null
        val totalCombos = countTotalCombos(groups) ?: return null
        if (totalCombos < 2 || totalCombos > MAX_EXACT_COMBOS) return null

        val slotMasks = buildSlotMasks(st, activeEmpties)
        val t0 = System.currentTimeMillis()
        val rawCombos = collectMaskedCombos(groups, slotMasks, rack.size, bonus5, bonus6, totalCombos, t0)
        if (rawCombos.isEmpty()) return null

        val ranked = ArrayList<Pair<List<Placement>, Double>>(TOP_K_RETURN)
        val allByIdx = flattenOptions(groups)
        for (item in rawCombos) {
            val pl = item.indices.map { idx ->
                val opt = allByIdx[idx]
                Placement(groups[opt.first].letter, opt.second.cell, opt.second.p)
            }
            if (!passesDictCheck(st, pl, fitsDict)) continue
            val ev = evalEv(pl)
            ranked.add(pl to ev)
        }
        if (ranked.isEmpty()) return null
        ranked.sortByDescending { it.second }
        val top = ranked.take(TOP_K_RETURN).map { it.first }
        return ExactResult(top, ranked.first().second, totalCombos)
    }

    private fun buildCharGroups(
        activeEmpties: List<CellPos>,
        rack: List<Char>,
        rackInferred: Map<CellPos, Char>,
        baseDist: Map<CellPos, Map<Char, Double>>
    ): List<CharGroup>? {
        val counts = LinkedHashMap<Char, Int>()
        for (ch in rack) counts[ch] = (counts[ch] ?: 0) + 1
        val cellIdxMap = HashMap<CellPos, Int>(activeEmpties.size * 2)
        for (i in activeEmpties.indices) cellIdxMap[activeEmpties[i]] = i

        val groups = ArrayList<CharGroup>(counts.size)
        for ((ch, need) in counts) {
            val opts = ArrayList<IndexedOption>()
            for (i in activeEmpties.indices) {
                val c = activeEmpties[i]
                val p = rackInferred[c]?.let { if (it == ch) 1.0 else 0.0 }
                    ?: (baseDist[c]?.get(ch) ?: 0.0)
                if (p >= MIN_CELL_P) opts.add(IndexedOption(i, c, p))
            }
            if (opts.size < need) return null
            groups.add(CharGroup(ch, need, opts))
        }
        return groups
    }

    private fun countTotalCombos(groups: List<CharGroup>): Int? {
        var prod = 1L
        for (g in groups) {
            val c = combLong(g.options.size, g.need)
            if (c <= 0L || prod > MAX_EXACT_COMBOS / c + 1) return null
            prod *= c
            if (prod > MAX_EXACT_COMBOS) return null
        }
        return prod.toInt()
    }

    private fun combLong(n: Int, k: Int): Long {
        if (k < 0 || k > n) return 0L
        val kk = minOf(k, n - k)
        var r = 1L
        for (i in 1..kk) r = r * (n - kk + i) / i
        return r
    }

    fun cellSafetyScore(st: GameState, cell: CellPos): Double {
        var score = 0.0
        for (slot in st.slotsAt(cell)) {
            val rem = st.emptyIn(slot)
            score += when (rem) {
                1 -> 1.5
                2 -> -0.6
                else -> 0.1
            }
        }
        return score
    }

    private fun buildSlotMasks(st: GameState, activeEmpties: List<CellPos>): List<SlotMask> {
        val idxByCell = HashMap<CellPos, Int>(activeEmpties.size * 2)
        for (i in activeEmpties.indices) idxByCell[activeEmpties[i]] = i
        val out = ArrayList<SlotMask>(st.board.slots.size)
        for (slot in st.board.slots) {
            singleSlotMask(st, slot, idxByCell)?.let { out.add(it) }
        }
        return out
    }

    private fun singleSlotMask(
        st: GameState,
        slot: com.example.crossup.parser.WordSlot,
        idxByCell: Map<CellPos, Int>
    ): SlotMask? {
        var mask = 0L
        var open = 0
        for (c in slot.cells) {
            if (!st.isFilled(c)) {
                val idx = idxByCell[c] ?: return null
                mask = mask or (1L shl idx)
                open++
            }
        }
        return if (open > 0 && mask != 0L) SlotMask(mask, open) else null
    }

    private fun flattenOptions(groups: List<CharGroup>): List<Pair<Int, IndexedOption>> {
        val out = ArrayList<Pair<Int, IndexedOption>>()
        for (gi in groups.indices) {
            for (opt in groups[gi].options) out.add(gi to opt)
        }
        return out
    }

    private fun collectMaskedCombos(
        groups: List<CharGroup>,
        slotMasks: List<SlotMask>,
        rackSize: Int,
        bonus5: Int,
        bonus6: Int,
        totalCombos: Int,
        t0: Long
    ): List<ScoredMask> {
        val keepLimit = if (totalCombos <= DIRECT_EVAL_LIMIT) totalCombos else PREFILTER_KEEP
        val heap = PriorityQueue<ScoredMask>(keepLimit + 1, compareBy { it.quickScore })
        val offsets = IntArray(groups.size)
        var off = 0
        for (i in groups.indices) {
            offsets[i] = off
            off += groups[i].options.size
        }
        val chosenFlat = IntArray(rackSize)
        val baseBonus = rackSize + if (rackSize >= 6) bonus6 else if (rackSize == 5) bonus5 else 0
        var nodes = 0
        var timedOut = false

        fun quickEval(mask: Long): Double {
            var imm = baseBonus
            var oneAway = 0
            var twoAway = 0
            var oneAwayCellsMask = 0L
            var doubleTraps = 0
            for (sm in slotMasks) {
                val hit = java.lang.Long.bitCount(mask and sm.mask)
                val rem = sm.openCount - hit
                if (rem == 0) {
                    imm += hit
                } else if (rem == 1) {
                    oneAway++
                    val remBit = sm.mask and mask.inv()
                    if ((oneAwayCellsMask and remBit) != 0L) doubleTraps++
                    oneAwayCellsMask = oneAwayCellsMask or remBit
                } else if (rem == 2) {
                    twoAway++
                }
            }
            return imm - ONE_AWAY_PENALTY * oneAway - TWO_AWAY_PENALTY * twoAway - DOUBLE_TRAP_PENALTY * doubleTraps
        }

        fun dfs(gi: Int, optStart: Int, remInGroup: Int, depth: Int, usedMask: Long) {
            if (timedOut) return
            if (gi >= groups.size) {
                if ((++nodes and 63) == 0 && heap.size >= keepLimit && System.currentTimeMillis() - t0 > TIME_BUDGET_MS) {
                    timedOut = true
                }
                val sc = quickEval(usedMask)
                if (heap.size < keepLimit) {
                    heap.add(ScoredMask(chosenFlat.copyOf(), sc))
                } else if (sc > heap.peek().quickScore) {
                    heap.poll()
                    heap.add(ScoredMask(chosenFlat.copyOf(), sc))
                }
                return
            }
            val g = groups[gi]
            if (remInGroup == 0) {
                dfs(gi + 1, 0, if (gi + 1 < groups.size) groups[gi + 1].need else 0, depth, usedMask)
                return
            }
            val opts = g.options
            val maxI = opts.size - remInGroup
            for (i in optStart..maxI) {
                val bit = 1L shl opts[i].cellIdx
                if ((usedMask and bit) != 0L) continue
                chosenFlat[depth] = offsets[gi] + i
                dfs(gi, i + 1, remInGroup - 1, depth + 1, usedMask or bit)
            }
        }

        dfs(0, 0, groups[0].need, 0, 0L)
        return heap.sortedByDescending { it.quickScore }
    }

    private fun passesDictCheck(
        st: GameState,
        pl: List<Placement>,
        fitsDict: (CellPos, Char, Map<CellPos, Char>) -> Boolean
    ): Boolean {
        if (pl.all { it.p >= 0.999 }) return true
        val board = HashMap<CellPos, Char>(st.known.size + pl.size)
        board.putAll(st.known)
        for (p in pl) {
            if (!fitsDict(p.cell, p.letter, board)) return false
            board[p.cell] = p.letter
        }
        return true
    }
}
