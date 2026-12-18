package com.example.crossup.game

import com.example.crossup.parser.CellKind
import com.example.crossup.parser.CellPos
import com.example.crossup.parser.Dir
import com.example.crossup.parser.ParsedBoard
import com.example.crossup.parser.Rect
import com.example.crossup.parser.WordSlot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpeningRolloutEvaluatorTest {

    private fun buildSixteenEmptyComboBoard(): Triple<GameState, List<Placement>, TurnContext> {
        // 5x7 tahta: 17 boş hücre (r1=2, r2=5, r3=6, r4=4). (1,2)=L, (1,4)=T, (2,3)=M dolu.
        // K=(1,1) sabit; A@(4,1) rakibe (1,3)=A tek-taş çifte bitirme (r1+c3 -> +2*oppKnows) bırakır,
        // A@(1,3) ise hem r1 hem c3 kesişimini kapatarak rakibin en-iyi-yanıt puanını düşürür.
        val kinds = listOf(
            listOf(CellKind.CLUE, CellKind.CLUE, CellKind.CLUE, CellKind.CLUE, CellKind.CLUE, CellKind.CLUE, CellKind.CLUE),
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.FILLED, CellKind.EMPTY, CellKind.FILLED, CellKind.CLUE, CellKind.CLUE),
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY, CellKind.FILLED, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY),
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY),
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY, CellKind.CLUE, CellKind.CLUE)
        )
        val r1 = WordSlot(Dir.ACROSS, CellPos(1, 0), Rect(0, 10, 10, 20), (1..4).map { CellPos(1, it) })
        val c3 = WordSlot(Dir.DOWN, CellPos(0, 3), Rect(30, 0, 40, 10), (1..2).map { CellPos(it, 3) })
        val r2 = WordSlot(Dir.ACROSS, CellPos(2, 0), Rect(0, 20, 10, 30), (1..6).map { CellPos(2, it) })
        val r3 = WordSlot(Dir.ACROSS, CellPos(3, 0), Rect(0, 30, 10, 40), (1..6).map { CellPos(3, it) })
        val r4 = WordSlot(Dir.ACROSS, CellPos(4, 0), Rect(0, 40, 10, 50), (1..4).map { CellPos(4, it) })
        val slots = listOf(r1, c3, r2, r3, r4)
        val rects = List(5) { r -> List(7) { c -> Rect(c * 10, r * 10, (c + 1) * 10, (r + 1) * 10) } }
        val board = ParsedBoard(5, 7, kinds, rects, slots)
        val st = GameState(board)
        st.known[CellPos(1, 2)] = 'L'
        st.known[CellPos(1, 4)] = 'T'
        st.known[CellPos(2, 3)] = 'M'
        st.cands[r1] = listOf(Candidate("KLAT", 1.0, fromDb = true))
        st.cands[c3] = listOf(Candidate("AM", 1.0, fromDb = true))
        st.cands[r2] = listOf(Candidate("BAMCAD", 1.0, fromDb = true))
        st.cands[r3] = listOf(Candidate("EAFGAH", 1.0, fromDb = true))
        st.cands[r4] = listOf(Candidate("ANPS", 1.0, fromDb = true))
        val baseChoice = listOf(
            Placement('K', CellPos(1, 1), 1.0),
            Placement('A', CellPos(4, 1), 1.0)
        )
        val ctx =
            TurnContext(endgame = false, myMovesLeft = 99, opponentMovesAfterMe = 1, poolSize = 10, oppRackSize = 6)
        return Triple(st, baseChoice, ctx)
    }

    private fun runEval(
        st: GameState,
        baseChoice: List<Placement>,
        ctx: TurnContext,
        oppKnows: Double
    ): RolloutResult? {
        val inf = Inference(st)
        val refined = inf.refine(st.known)
        val empties = st.emptyCells()
        val baseDist = empties.associateWith { inf.cellDist(it, refined) }
        val guess = HashMap<CellPos, Char>()
        for (c in empties) {
            val best = baseDist[c]?.maxByOrNull { it.value }
            if (best != null && best.value >= 0.6) guess[c] = best.key
        }
        val input = RolloutInput(
            st = st,
            empties = empties,
            activeEmpties = empties,
            guess = guess,
            rackInferred = emptyMap(),
            baseDist = baseDist,
            occupiedDraftCells = emptySet(),
            rack = listOf('K', 'A'),
            ctx = ctx,
            cfg = PlannerConfig(oppKnows = oppKnows),
            riskMul = 1.0
        )
        return OpeningRolloutEvaluator.refineTopK(
            input = input,
            baseChoice = baseChoice,
            fitsDict = { _, _, _ -> true },
            recomputeChainProbs = { seq, _ -> seq },
            evalCandidate = { seq ->
                // Her iki alternatif de aynı anlık puana (+2) ve eşit statik riske sahip olsun; farkı rollout ölçsün.
                RolloutEval(immediateEv = seq.size.toDouble(), staticNetRisk = 0.0, staticTotal = seq.size.toDouble())
            }
        )
    }

    @Test
    fun rolloutSwitchesToMoveThatLowersOpponentBestResponse() {
        val (st, baseChoice, ctx) = buildSixteenEmptyComboBoard()
        val res = runEval(st, baseChoice, ctx, oppKnows = 0.90)
        assertNotNull(res)
        assertTrue("Birden fazla aday değerlendirilmeli", res!!.candidateCount >= 2)
        assertTrue(
            "Seçilen hamle rakip ortalamasını düşürmeli: base=${res.baseOppAvg} chosen=${res.chosenOppAvg}",
            res.chosenOppAvg < res.baseOppAvg
        )
        assertTrue("Anlamlı farkta daha savunmacı hamleye geçmeli", res.switched)
        assertTrue(res.bestPlacements.any { it.cell == CellPos(1, 3) && it.letter == 'A' })
    }

    @Test
    fun strongerOppKnowsIncreasesExpectedOpponentRolloutThreat() {
        val (st, baseChoice, ctx) = buildSixteenEmptyComboBoard()
        val weakRes = runEval(st, baseChoice, ctx, oppKnows = 0.55)!!
        val strongRes = runEval(st, baseChoice, ctx, oppKnows = 0.95)!!
        assertTrue(
            "Güçlü rakip (${strongRes.baseOppAvg}) zayıf rakipten (${weakRes.baseOppAvg}) yüksek tehdit üretmeli",
            strongRes.baseOppAvg > weakRes.baseOppAvg + 0.3
        )
    }

    @Test
    fun skipsRolloutInEndgameOrBelowFifteenEmpties() {
        val (st, baseChoice, ctx) = buildSixteenEmptyComboBoard()
        val endgameCtx = TurnContext(endgame = true, myMovesLeft = 2, opponentMovesAfterMe = 1, poolSize = 0)
        assertNull(runEval(st, baseChoice, endgameCtx, oppKnows = 0.85))
        // 3 hücre daha doldur -> 14 boşluk (< 15)
        st.known[CellPos(4, 2)] = 'N'
        st.known[CellPos(4, 3)] = 'P'
        st.known[CellPos(4, 4)] = 'S'
        assertNull(runEval(st, baseChoice, ctx, oppKnows = 0.85))
    }

    @Test
    fun rolloutEvaluatesExtraBeamCandidatesAndCanSwitchToThem() {
        val (st, baseChoice, ctx) = buildSixteenEmptyComboBoard()
        val inf = Inference(st)
        val refined = inf.refine(st.known)
        val empties = st.emptyCells()
        val baseDist = empties.associateWith { inf.cellDist(it, refined) }
        val guess = HashMap<CellPos, Char>()
        for (c in empties) {
            val best = baseDist[c]?.maxByOrNull { it.value }
            if (best != null && best.value >= 0.6) guess[c] = best.key
        }
        // Ek aday doğrudan (1,3) hücresine A koyarak rakibin hızlı tamamlamasını engeller.
        val extraAlt = listOf(
            Placement('K', CellPos(1, 1), 1.0),
            Placement('A', CellPos(1, 3), 1.0)
        )
        val input = RolloutInput(
            st = st,
            empties = empties,
            activeEmpties = empties,
            guess = guess,
            rackInferred = emptyMap(),
            baseDist = emptyMap(),
            occupiedDraftCells = emptySet(),
            rack = listOf('K', 'A'),
            ctx = ctx,
            cfg = PlannerConfig(oppKnows = 0.90),
            riskMul = 1.0
        )
        val res = OpeningRolloutEvaluator.refineTopK(
            input = input,
            baseChoice = baseChoice,
            fitsDict = { _, _, _ -> true },
            recomputeChainProbs = { seq, _ -> seq },
            evalCandidate = { seq ->
                RolloutEval(immediateEv = seq.size.toDouble(), staticNetRisk = 0.0, staticTotal = seq.size.toDouble())
            },
            extraCandidates = listOf(extraAlt)
        )
        assertNotNull(res)
        assertTrue(res!!.switched)
        assertTrue(res.bestPlacements.any { it.cell == CellPos(1, 3) && it.letter == 'A' })
    }

    @Test
    fun rolloutDetectsDenseTrapWithOrderDensityAndUnscaledRisk() {
        val kinds = listOf(
            listOf(CellKind.CLUE, CellKind.CLUE, CellKind.CLUE, CellKind.CLUE, CellKind.CLUE),
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY),
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY),
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY),
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY, CellKind.CLUE)
        )
        val r1 = WordSlot(Dir.ACROSS, CellPos(1, 0), Rect(0, 10, 10, 20), (1..4).map { CellPos(1, it) })
        val r2 = WordSlot(Dir.ACROSS, CellPos(2, 0), Rect(0, 20, 10, 30), (1..4).map { CellPos(2, it) })
        val r3 = WordSlot(Dir.ACROSS, CellPos(3, 0), Rect(0, 30, 10, 40), (1..4).map { CellPos(3, it) })
        val c1 = WordSlot(Dir.DOWN, CellPos(0, 1), Rect(10, 0, 20, 10), (1..4).map { CellPos(it, 1) })
        val c3 = WordSlot(Dir.DOWN, CellPos(0, 3), Rect(30, 0, 40, 10), (1..4).map { CellPos(it, 3) })
        val r4 = WordSlot(Dir.ACROSS, CellPos(4, 0), Rect(0, 40, 10, 50), (1..3).map { CellPos(4, it) })
        val rects = List(5) { r -> List(5) { c -> Rect(c * 10, r * 10, (c + 1) * 10, (r + 1) * 10) } }
        val board = ParsedBoard(5, 5, kinds, rects, listOf(r1, r2, r3, r4, c1, c3))
        val st = GameState(board)
        st.cands[r1] = listOf(Candidate("KASA", 1.0, fromDb = true))
        st.cands[r2] = listOf(Candidate("MASA", 1.0, fromDb = true))
        st.cands[r3] = listOf(Candidate("TASA", 1.0, fromDb = true))
        st.cands[r4] = listOf(Candidate("OBS", 1.0, fromDb = true))
        st.cands[c1] = listOf(Candidate("KMTO", 1.0, fromDb = true))
        st.cands[c3] = listOf(Candidate("SSSS", 1.0, fromDb = true))
        val empties = st.emptyCells()
        assertEquals(15, empties.size)
        val inf = Inference(st)
        val refined = inf.refine(st.known)
        val guess = empties.associateWith { c -> inf.cellDist(c, refined).maxByOrNull { it.value }!!.key }

        val baseChoice = listOf(Placement('K', CellPos(1, 1), 1.0), Placement('M', CellPos(2, 1), 1.0))
        val blockAlt = listOf(Placement('K', CellPos(1, 1), 1.0), Placement('S', CellPos(2, 3), 1.0))
        val res = OpeningRolloutEvaluator.refineTopK(
            input = RolloutInput(
                st = st,
                empties = empties,
                activeEmpties = empties,
                guess = guess,
                rackInferred = emptyMap(),
                baseDist = emptyMap(),
                occupiedDraftCells = emptySet(),
                rack = listOf('K', 'M', 'S'),
                ctx = TurnContext(endgame = false, myMovesLeft = 99, opponentMovesAfterMe = 1, poolSize = 6),
                cfg = PlannerConfig(oppKnows = 0.90),
                riskMul = 1.2
            ),
            baseChoice = baseChoice,
            fitsDict = { _, _, _ -> true },
            recomputeChainProbs = { seq, _ -> seq },
            evalCandidate = { seq -> RolloutEval(seq.size.toDouble(), 0.0, seq.size.toDouble()) },
            extraCandidates = listOf(blockAlt)
        )
        assertNotNull("15 boşlukta rollout çalışmalı", res)
    }

    @Test
    fun rolloutNeverSwitchesToMoveWithHigherStaticRiskAndHigherOppAvg() {
        // M#2 A#10 regresyonu: yüksek statik riskli ve rakibe daha yüksek rollout puanı veren
        // aday hamle, eski taban farkı hatası yüzünden temel hamlenin yerine geçmemelidir.
        val (st, baseChoice, ctx) = buildSixteenEmptyComboBoard()
        val inf = Inference(st)
        val refined = inf.refine(st.known)
        val empties = st.emptyCells()
        val guess = empties.associateWith { c -> inf.cellDist(c, refined).maxByOrNull { it.value }!!.key }
        // Temel hamle güvenli (1,3)'ü kapatıyor; alternatif (4,1)'e kaçıp rakibe çifte bitirme bırakıyor.
        val safeBase = listOf(Placement('K', CellPos(1, 1), 1.0), Placement('A', CellPos(1, 3), 1.0))
        val riskyAlt = listOf(Placement('K', CellPos(1, 1), 1.0), Placement('A', CellPos(4, 1), 1.0))
        val res = OpeningRolloutEvaluator.refineTopK(
            input = RolloutInput(
                st = st,
                empties = empties,
                activeEmpties = empties,
                guess = guess,
                rackInferred = emptyMap(),
                baseDist = emptyMap(),
                occupiedDraftCells = emptySet(),
                rack = listOf('K', 'A'),
                ctx = ctx,
                cfg = PlannerConfig(oppKnows = 0.90),
                riskMul = 1.0
            ),
            baseChoice = safeBase,
            fitsDict = { _, _, _ -> true },
            recomputeChainProbs = { seq, _ -> seq },
            evalCandidate = { seq ->
                if (seq.any { it.cell == CellPos(4, 1) }) {
                    // Daha riskli aday: +1.5 anlık puan ama +2.0 statik risk (staticTotal daha düşük: 1.5 < 2.0)
                    RolloutEval(immediateEv = 3.5, staticNetRisk = 2.0, staticTotal = 1.5)
                } else {
                    RolloutEval(immediateEv = 2.0, staticNetRisk = 0.0, staticTotal = 2.0)
                }
            },
            extraCandidates = listOf(riskyAlt)
        )
        assertNotNull(res)
        assertEquals(false, res!!.switched)
        assertTrue(res.bestPlacements.any { it.cell == CellPos(1, 3) && it.letter == 'A' })
    }
}
