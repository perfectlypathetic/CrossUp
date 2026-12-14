package com.example.crossup.game

import com.example.crossup.parser.CellKind
import com.example.crossup.parser.CellPos
import com.example.crossup.parser.Dir
import com.example.crossup.parser.ParsedBoard
import com.example.crossup.parser.Rect
import com.example.crossup.parser.WordSlot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Gerçek doğrulanmış CrossUp altın tahtaları üzerinde `Planner` + `MatchStrategyAuditor`
 * verimlilik eşik testi (CI kalite kapısı).
 */
class GoldenStrategyEfficiencyTest {

    private data class GoldenSpec(
        val board: ParsedBoard,
        val truth: Map<CellPos, Char>,
        val wordOfSlot: Map<WordSlot, String>
    )

    private fun buildGridSpec(rows: List<String>, rawSlots: List<Pair<Dir, CellPos>>): GoldenSpec {
        val rCount = 9
        val cCount = 7
        val truth = HashMap<CellPos, Char>(42)
        val kinds = List(rCount) { r ->
            List(cCount) { c ->
                when {
                    r == 0 || c == 0 -> CellKind.CLUE
                    rows[r - 1][c - 1] == '#' -> CellKind.CLUE
                    else -> {
                        truth[CellPos(r, c)] = rows[r - 1][c - 1]
                        CellKind.EMPTY
                    }
                }
            }
        }
        val slots = rawSlots.map { (dir, clue) ->
            val cells = ArrayList<CellPos>()
            var rr = clue.r + if (dir == Dir.DOWN) 1 else 0
            var cc = clue.c + if (dir == Dir.ACROSS) 1 else 0
            while (rr in 1 until rCount && cc in 1 until cCount && kinds[rr][cc] != CellKind.CLUE) {
                cells.add(CellPos(rr, cc))
                if (dir == Dir.DOWN) rr++ else cc++
            }
            WordSlot(dir, clue, Rect(clue.c * 10, clue.r * 10, (clue.c + 1) * 10, (clue.r + 1) * 10), cells)
        }
        val wordOfSlot = slots.associateWith { s -> s.cells.map { truth[it]!! }.joinToString("") }
        val rects = List(rCount) { r -> List(cCount) { c -> Rect(c * 10, r * 10, (c + 1) * 10, (r + 1) * 10) } }
        return GoldenSpec(ParsedBoard(rCount, cCount, kinds, rects, slots), truth, wordOfSlot)
    }

    private fun boardWithFilled(base: ParsedBoard, filled: Set<CellPos>): ParsedBoard {
        val kinds = List(base.rows) { r ->
            List(base.cols) { c ->
                val p = CellPos(r, c)
                when {
                    base.kinds[r][c] == CellKind.CLUE -> CellKind.CLUE
                    p in filled -> CellKind.FILLED
                    else -> CellKind.EMPTY
                }
            }
        }
        return ParsedBoard(base.rows, base.cols, kinds, base.cellRects, base.slots)
    }

    private fun populateKnownState(
        spec: GoldenSpec,
        filled: Set<CellPos>,
        untrustedWords: Set<String> = emptySet(),
        unsolvedWords: Set<String> = emptySet()
    ): GameState {
        val st = GameState(boardWithFilled(spec.board, filled))
        for (p in filled) st.known[p] = spec.truth[p]!!
        for ((slot, word) in spec.wordOfSlot) {
            if (word in unsolvedWords) continue
            val isUntrusted = word in untrustedWords
            st.cands[slot] = listOf(Candidate(word, 1.0, fromDb = !isUntrusted))
        }
        return st
    }

    private fun m3Spec(): GoldenSpec = buildGridSpec(
        rows = listOf("EFELİK", "Ş#MİDE", "ELİF#B", "LOŞ#NA", "ET#COP", "MUHİT#", "ESARET", "K#SORU"),
        rawSlots = listOf(
            Dir.DOWN to CellPos(0, 1), Dir.DOWN to CellPos(0, 2), Dir.DOWN to CellPos(0, 3),
            Dir.DOWN to CellPos(0, 4), Dir.DOWN to CellPos(0, 5), Dir.DOWN to CellPos(0, 6),
            Dir.ACROSS to CellPos(1, 0), Dir.ACROSS to CellPos(2, 0), Dir.ACROSS to CellPos(2, 2),
            Dir.DOWN to CellPos(2, 2), Dir.ACROSS to CellPos(3, 0), Dir.ACROSS to CellPos(3, 5),
            Dir.DOWN to CellPos(3, 5), Dir.ACROSS to CellPos(4, 0), Dir.ACROSS to CellPos(4, 4),
            Dir.DOWN to CellPos(4, 4), Dir.ACROSS to CellPos(5, 0), Dir.ACROSS to CellPos(5, 3),
            Dir.DOWN to CellPos(5, 3), Dir.ACROSS to CellPos(6, 0), Dir.DOWN to CellPos(6, 6),
            Dir.ACROSS to CellPos(7, 0), Dir.ACROSS to CellPos(8, 0), Dir.ACROSS to CellPos(8, 2)
        )
    )

    private fun m4Spec(): GoldenSpec = buildGridSpec(
        rows = listOf("DEMODE", "AV#NEY", "V#ESME", "ERK#İR", "TESİR#", "İSİM#Ç", "YUKARI", "EL#JÜT"),
        rawSlots = listOf(
            Dir.DOWN to CellPos(0, 1), Dir.DOWN to CellPos(0, 2), Dir.DOWN to CellPos(0, 3),
            Dir.DOWN to CellPos(0, 4), Dir.DOWN to CellPos(0, 5), Dir.DOWN to CellPos(0, 6),
            Dir.ACROSS to CellPos(1, 0), Dir.ACROSS to CellPos(2, 0), Dir.ACROSS to CellPos(2, 3),
            Dir.DOWN to CellPos(2, 2), Dir.ACROSS to CellPos(3, 0), Dir.ACROSS to CellPos(3, 2),
            Dir.DOWN to CellPos(3, 6), Dir.ACROSS to CellPos(4, 0), Dir.ACROSS to CellPos(4, 4),
            Dir.DOWN to CellPos(4, 4), Dir.ACROSS to CellPos(5, 0), Dir.ACROSS to CellPos(6, 0),
            Dir.ACROSS to CellPos(6, 5), Dir.DOWN to CellPos(6, 5), Dir.ACROSS to CellPos(7, 0),
            Dir.ACROSS to CellPos(8, 0), Dir.ACROSS to CellPos(8, 3)
        )
    )

    private fun m7Spec(): GoldenSpec = buildGridSpec(
        rows = listOf("ARDİYE", "KOR#UÇ", "ALARM#", "D#MARS", "EV#DUT", "MAYO#A", "İHANET", "KAT#NÜ"),
        rawSlots = listOf(
            Dir.DOWN to CellPos(0, 1), Dir.DOWN to CellPos(0, 2), Dir.DOWN to CellPos(0, 3),
            Dir.DOWN to CellPos(0, 4), Dir.DOWN to CellPos(0, 5), Dir.DOWN to CellPos(0, 6),
            Dir.ACROSS to CellPos(1, 0), Dir.ACROSS to CellPos(2, 0), Dir.ACROSS to CellPos(2, 4),
            Dir.DOWN to CellPos(3, 6), Dir.ACROSS to CellPos(3, 0), Dir.ACROSS to CellPos(4, 0),
            Dir.ACROSS to CellPos(4, 2), Dir.DOWN to CellPos(4, 2), Dir.ACROSS to CellPos(5, 0),
            Dir.ACROSS to CellPos(5, 3), Dir.DOWN to CellPos(5, 3), Dir.ACROSS to CellPos(6, 0),
            Dir.ACROSS to CellPos(6, 5), Dir.DOWN to CellPos(6, 5), Dir.ACROSS to CellPos(7, 0),
            Dir.ACROSS to CellPos(8, 0), Dir.ACROSS to CellPos(8, 4)
        )
    )

    private fun runAuditTurn(
        spec: GoldenSpec,
        runNo: Int,
        filled: Set<CellPos>,
        rack: List<Char>,
        poolSize: Int,
        untrusted: Set<String> = emptySet(),
        unsolved: Set<String> = emptySet()
    ): Pair<TurnStrategySnapshot, TurnAuditEntry> {
        val st = populateKnownState(spec, filled, untrusted, unsolved)
        val ctx = TurnContext(endgame = false, myMovesLeft = 99, opponentMovesAfterMe = 1, poolSize = poolSize)
        val plan = Planner(st).plan(rack, ctx)
        val snap = TurnStrategySnapshot(
            runNo = runNo,
            emptyBefore = 42 - filled.size,
            filledBefore = filled,
            rack = rack,
            plannedCells = plan.placements.map { it.cell },
            isPreEndgameOrEndgame = false
        )
        val audit = TurnAuditEntry(
            runNo = runNo,
            placements = plan.placements.map { TurnAuditPlacement(it.cell, it.letter, (it.p * 100).toInt()) }
        )
        return snap to audit
    }

    @Test
    fun goldenM3BoardCompletesAnchoredLosWithoutLeavingPointsOnTable() {
        val spec = m3Spec()
        val t1Filled = setOf(CellPos(1, 1), CellPos(2, 1), CellPos(4, 1), CellPos(5, 2), CellPos(7, 4), CellPos(8, 5))
        val (snap10, audit10) = runAuditTurn(
            spec, 10, t1Filled, "İİDŞOK".toList(), 30,
            untrusted = setOf("LOŞ", "CİAO"), unsolved = setOf("EŞELEMEK", "KEBAP", "LOTUS", "NOTER", "COP")
        )
        val t3Filled = t1Filled + snap10.plannedCells +
            setOf(CellPos(4, 5), CellPos(4, 6), CellPos(1, 6), CellPos(5, 1), CellPos(3, 1))
        val (snap11, audit11) = runAuditTurn(
            spec, 11, t3Filled, "AFEİSO".toList(), 18,
            untrusted = setOf("LOŞ", "CİAO"), unsolved = setOf("EŞELEMEK", "LOTUS", "NOTER", "COP")
        )
        assertTrue("A#10 LOŞ bitirmeli O@(4,2): ${snap10.plannedCells}", CellPos(4, 2) in snap10.plannedCells)
        assertTrue("A#11 LOŞ bitirmeli O@(4,2): ${snap11.plannedCells}", CellPos(4, 2) in snap11.plannedCells)

        val report = MatchStrategyAuditor.evaluate(spec.board, listOf(snap10, snap11), spec.truth)
        assertEquals("M#3 tam verimlilik bekleniyor: ${report.formatLogBlock(3)}", 100, report.efficiencyPct)
        assertEquals(0, report.totalMissedPts)
        val acc = MatchAuditEvaluator.evaluate(listOf(audit10, audit11), spec.truth)
        assertEquals(100, acc.accuracyPct)
    }

    @Test
    fun goldenBoardsMeetAggregateStrategyEfficiencyThreshold() {
        val m3 = m3Spec()
        val f3 = setOf(
            CellPos(1, 1), CellPos(2, 1), CellPos(4, 1), CellPos(5, 2), CellPos(7, 4), CellPos(8, 5),
            CellPos(1, 5), CellPos(2, 5), CellPos(4, 3), CellPos(5, 5), CellPos(6, 4), CellPos(8, 1),
            CellPos(4, 5), CellPos(4, 6), CellPos(1, 6), CellPos(5, 1), CellPos(3, 1)
        )
        val (s3, a3) = runAuditTurn(m3, 11, f3, "AFEİSO".toList(), 18, untrusted = setOf("LOŞ"))

        val m4 = m4Spec()
        val f4 = setOf(
            CellPos(1, 3), CellPos(2, 4), CellPos(3, 1), CellPos(4, 3), CellPos(4, 5), CellPos(4, 6),
            CellPos(5, 3), CellPos(6, 1), CellPos(6, 6), CellPos(7, 2), CellPos(8, 1), CellPos(8, 5)
        )
        val (s4, a4) = runAuditTurn(m4, 15, f4, "ETKYDL".toList(), 24, untrusted = setOf("NEY"))

        val m7 = m7Spec()
        val f7 = setOf(
            CellPos(1, 4), CellPos(1, 6), CellPos(2, 1), CellPos(2, 6), CellPos(3, 5),
            CellPos(4, 1), CellPos(4, 6), CellPos(6, 1), CellPos(6, 2), CellPos(6, 4),
            CellPos(7, 1), CellPos(7, 3), CellPos(8, 1), CellPos(8, 2), CellPos(8, 3)
        )
        val (s7, a7) = runAuditTurn(m7, 29, f7, "UYAARD".toList(), 21, untrusted = setOf("ARDİYE"))

        val r3 = MatchStrategyAuditor.evaluate(m3.board, listOf(s3), m3.truth)
        val r4 = MatchStrategyAuditor.evaluate(m4.board, listOf(s4), m4.truth)
        val r7 = MatchStrategyAuditor.evaluate(m7.board, listOf(s7), m7.truth)
        val totPlayed = r3.totalPlayedPts + r4.totalPlayedPts + r7.totalPlayedPts
        val totOptimal = r3.totalOptimalPts + r4.totalOptimalPts + r7.totalOptimalPts
        val aggPct = (totPlayed * 100) / totOptimal
        assertTrue(
            "Altın tahta birleşik strateji verimliliği >= %97 olmalı (got %$aggPct: " +
                "M3=${r3.efficiencyPct}%, M4=${r4.efficiencyPct}%, M7=${r7.efficiencyPct}%)",
            aggPct >= 97
        )
        val audit3 = MatchAuditEvaluator.evaluate(listOf(a3), m3.truth)
        val audit4 = MatchAuditEvaluator.evaluate(listOf(a4), m4.truth)
        val audit7 = MatchAuditEvaluator.evaluate(listOf(a7), m7.truth)
        assertEquals(0, audit3.wrongRecommendations.size + audit4.wrongRecommendations.size + audit7.wrongRecommendations.size)
    }
}
