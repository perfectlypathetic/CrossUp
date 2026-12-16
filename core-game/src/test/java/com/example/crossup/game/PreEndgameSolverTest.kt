package com.example.crossup.game

import com.example.crossup.parser.CellKind
import com.example.crossup.parser.CellPos
import com.example.crossup.parser.Dir
import com.example.crossup.parser.ParsedBoard
import com.example.crossup.parser.Rect
import com.example.crossup.parser.WordSlot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PreEndgameSolverTest {

    private fun buildM2Board(): Pair<ParsedBoard, Map<CellPos, Char>> {
        val rowsStr = listOf(
            "#######",
            "#KASİDE",
            "#ATAŞE#",
            "#ÇAR#HA",
            "#IŞIK#Ş",
            "#R#KAZI",
            "#MO#ÇOK",
            "#ANCAK#",
            "#KALKAN"
        )
        val rows = rowsStr.size
        val cols = rowsStr[0].length
        val truth = HashMap<CellPos, Char>()
        val kinds = List(rows) { r ->
            List(cols) { c ->
                val ch = rowsStr[r][c]
                if (ch == '#') {
                    CellKind.CLUE
                } else {
                    truth[CellPos(r, c)] = ch
                    CellKind.FILLED
                }
            }
        }
        val rects = List(rows) { r ->
            List(cols) { c -> Rect(c * 10, r * 10, (c + 1) * 10, (r + 1) * 10) }
        }
        val slots = ArrayList<WordSlot>()
        for (r in 0 until rows) {
            for (c in 0 until cols) {
                if (kinds[r][c] != CellKind.CLUE) continue
                if (c + 1 < cols && kinds[r][c + 1] != CellKind.CLUE) {
                    val cells = ArrayList<CellPos>()
                    var cc = c + 1
                    while (cc < cols && kinds[r][cc] != CellKind.CLUE) {
                        cells.add(CellPos(r, cc))
                        cc++
                    }
                    slots.add(WordSlot(Dir.ACROSS, CellPos(r, c), rects[r][c], cells))
                }
                if (r + 1 < rows && kinds[r + 1][c] != CellKind.CLUE) {
                    val cells = ArrayList<CellPos>()
                    var rr = r + 1
                    while (rr < rows && kinds[rr][c] != CellKind.CLUE) {
                        cells.add(CellPos(rr, c))
                        rr++
                    }
                    slots.add(WordSlot(Dir.DOWN, CellPos(r, c), rects[r][c], cells))
                }
            }
        }
        return ParsedBoard(rows, cols, kinds, rects, slots) to truth
    }

    private fun boardWithEmpties(
        rawBoard: ParsedBoard,
        truth: Map<CellPos, Char>,
        empties: Set<CellPos>
    ): Pair<ParsedBoard, GameState> {
        val kinds = List(rawBoard.rows) { r ->
            List(rawBoard.cols) { c ->
                val p = CellPos(r, c)
                when {
                    rawBoard.kinds[r][c] == CellKind.CLUE -> CellKind.CLUE
                    p in empties -> CellKind.EMPTY
                    else -> CellKind.FILLED
                }
            }
        }
        val board = ParsedBoard(rawBoard.rows, rawBoard.cols, kinds, rawBoard.cellRects, rawBoard.slots)
        val st = GameState(board)
        for ((p, ch) in truth) {
            if (p !in empties) st.known[p] = ch
        }
        for (slot in board.slots) {
            val word = slot.cells.joinToString("") { truth.getValue(it).toString() }
            st.cands[slot] = listOf(Candidate(word, 1.0, fromDb = true))
        }
        return board to st
    }

    @Test
    fun m2Turn10PreEndgameExpectimaxTurnsLossIntoGuaranteedWin() {
        val (rawBoard, truth) = buildM2Board()
        // A#10'daki 13 boş hücre (0-indeksli koordinatlar):
        val emptiesA10 = setOf(
            CellPos(1, 4), CellPos(2, 2), CellPos(2, 3), CellPos(3, 2), CellPos(3, 3),
            CellPos(4, 1), CellPos(4, 3), CellPos(4, 4), CellPos(5, 5), CellPos(6, 4),
            CellPos(6, 5), CellPos(8, 4), CellPos(8, 5)
        )
        val (_, st) = boardWithEmpties(rawBoard, truth, emptiesA10)

        val plan = Planner(st).plan(
            rack = listOf('Z', 'T', 'R', 'K', 'İ', 'Ç'),
            ctx = TurnContext(
                endgame = false,
                myMovesLeft = 99,
                opponentMovesAfterMe = 1,
                myScore = 30,
                oppScore = 37,
                poolSize = 7,
                oppRackSize = 6,
                oppHeld = 0
            )
        )

        assertFalse(plan.pass)
        assertEquals("Expected 1 tile, got ${plan.placements} lines=${plan.lines}", 1, plan.placements.size)
        assertEquals(CellPos(1, 4), plan.placements[0].cell) // (2,5)=İ
        assertEquals('İ', plan.placements[0].letter)
        // Gerçek CrossUp kuralı (allowPass=false) ile beklenen son fark ≈ +0.43 > 0 (6 harf oynamak = -12.0)
        assertTrue("Expected positive final lead, got ${-7.0 + plan.expectedValue}", -7.0 + plan.expectedValue > 0.0)
        assertTrue(plan.lines.firstOrNull()?.contains("ÖN-SON4 KESİN HESAP") == true)
    }

    @Test
    fun preEndgameWithFourteenEmptiesAndTwoBagTilesSavesSixTileFinish() {
        val (rawBoard, truth) = buildM2Board()
        // 14 boş hücre = 6 benim rafım + 6 rakip + 2 torba:
        val empties14 = setOf(
            CellPos(1, 4), CellPos(2, 2), CellPos(2, 3), CellPos(3, 2), CellPos(3, 3),
            CellPos(4, 1), CellPos(4, 3), CellPos(4, 4), CellPos(5, 5), CellPos(6, 4),
            CellPos(6, 5), CellPos(8, 4), CellPos(8, 5), CellPos(8, 6)
        )
        val (_, st) = boardWithEmpties(rawBoard, truth, empties14)

        val plan = Planner(st).plan(
            rack = listOf('Z', 'T', 'R', 'K', 'İ', 'Ç'),
            ctx = TurnContext(
                endgame = false,
                myMovesLeft = 99,
                opponentMovesAfterMe = 1,
                myScore = 30,
                oppScore = 37,
                poolSize = 8,
                oppRackSize = 6,
                oppHeld = 0
            )
        )

        assertFalse(plan.pass)
        assertTrue(
            "Should play <= 3 tiles to keep strong final hand, got ${plan.placements.size}: ${plan.placements}",
            plan.placements.size <= 3
        )
        assertNotNull(plan.lines.firstOrNull { it.contains("ÖN-SON4") })
    }

    @Test
    fun m2Turn9AvoidsOpeningAncakSlotWithKAt86() {
        val (rawBoard, truth) = buildM2Board()
        // A#9'daki 25 boş hücre:
        val filledBeforeA9 = setOf(
            CellPos(1, 1), CellPos(1, 2), CellPos(2, 1), CellPos(3, 1), CellPos(4, 2),
            CellPos(3, 5), CellPos(3, 6), CellPos(4, 6), CellPos(1, 6), CellPos(5, 3), CellPos(6, 6),
            CellPos(5, 6), CellPos(7, 2), CellPos(8, 3), CellPos(6, 2), CellPos(7, 3), CellPos(5, 4)
        )
        val emptiesA9 = truth.keys - filledBeforeA9
        val (_, st) = boardWithEmpties(rawBoard, truth, emptiesA9)

        val plan = Planner(st).plan(
            rack = listOf('Ş', 'S', 'M', 'D', 'K', 'R'),
            ctx = TurnContext(
                endgame = false,
                myMovesLeft = 99,
                opponentMovesAfterMe = 1,
                myScore = 16,
                oppScore = 20,
                poolSize = 19,
                oppRackSize = 6,
                oppHeld = 0
            )
        )

        assertFalse(plan.pass)
        assertEquals(6, plan.placements.size)
        val kPlacement = plan.placements.firstOrNull { it.letter == 'K' }
        assertNotNull(kPlacement)
        // K@(8,6) [0-indeks (7,5)] ANCAK'ı %62 bitirme riskine açtığı için seçilmemeli; K@(9,2)/(5,5)/(9,5) tercih edilmeli.
        assertTrue(
            "Expected K at (8,1), (4,4) or (8,4) instead of (7,5) opening ANCAK, got ${kPlacement!!.cell}",
            kPlacement.cell == CellPos(8, 1) || kPlacement.cell == CellPos(4, 4) || kPlacement.cell == CellPos(8, 4)
        )
    }

    @Test
    fun preEndgameSortsWinProbabilityBeforeMarginalEvDifference() {
        // 13 boş hücre = 6 benim + 6 rakip + 1 torba; iki seçenekten biri her torba sonucunda
        // kazandırıyorsa (%100), düşük ortalama EV'ye göre bile önde sıralanmalı.
        val (rawBoard, truth) = buildM2Board()
        val emptiesA10 = setOf(
            CellPos(1, 4), CellPos(2, 2), CellPos(2, 3), CellPos(3, 2), CellPos(3, 3),
            CellPos(4, 1), CellPos(4, 3), CellPos(4, 4), CellPos(5, 5), CellPos(6, 4),
            CellPos(6, 5), CellPos(8, 4), CellPos(8, 5)
        )
        val eList = emptiesA10.sortedWith(compareBy({ it.r }, { it.c }))
        val letterOf = CharArray(eList.size) { truth.getValue(eList[it]) }
        val idxMap = eList.withIndex().associate { it.value to it.index }
        val masks = ArrayList<Int>()
        val lens = ArrayList<Int>()
        for (slot in rawBoard.slots) {
            var m = 0
            for (c in slot.cells) idxMap[c]?.let { m = m or (1 shl it) }
            if (m != 0) { masks.add(m); lens.add(slot.length) }
        }
        val res = PreEndgameSolver(
            letterOf = letterOf,
            slotMasks = masks.toIntArray(),
            slotLens = lens.toIntArray(),
            myTiles = listOf('Z', 'T', 'R', 'K', 'İ', 'Ç'),
            bagAfterOppDraw = 1,
            diffNow = -5,
            bonus5 = BONUS_5_LETTERS,
            bonus6 = BONUS_6_LETTERS
        ).solve()
        assertNotNull(res)
        assertTrue("Seçilen hamle en yüksek kazanma oranına sahip olmalı", res!!.best.winRate >= 0.999)
        assertEquals(1, res.best.n)
    }

    @Test
    fun m3Turn4ExactBoardFindsWinningTwoTileHold() {
        // Maç 3 A#4 (29-29, PAPMAÜ, 14 boş hücre, torba=2): eski çözücüde 600ms zaman aşımı ve hayalet taş hatası
        // yüzünden hatalı M@(4,7)+Ü@(9,6) (+5.94) oynanmıştı; düzeltme sonrası A@(4,6)+A@(6,6) (+7.89, %100) seçilmeli.
        val rowsStr = listOf(
            "#######",
            "#SARKAÇ",
            "#İYİ#RA",
            "#V#SPAM",
            "#RAKAM#",
            "#İM#SAP",
            "#LİFT#U",
            "#İGUANA",
            "#KOL#ÜN"
        )
        val rows = rowsStr.size
        val cols = rowsStr[0].length
        val truth = HashMap<CellPos, Char>()
        val kinds = List(rows) { r ->
            List(cols) { c ->
                val ch = rowsStr[r][c]
                if (ch == '#') CellKind.CLUE else {
                    truth[CellPos(r, c)] = ch
                    CellKind.FILLED
                }
            }
        }
        val rects = List(rows) { r -> List(cols) { c -> Rect(c * 10, r * 10, (c + 1) * 10, (r + 1) * 10) } }
        val slots = ArrayList<WordSlot>()
        for (r in 0 until rows) {
            for (c in 0 until cols) {
                if (kinds[r][c] != CellKind.CLUE) continue
                if (c + 1 < cols && kinds[r][c + 1] != CellKind.CLUE) {
                    val cells = ArrayList<CellPos>(); var cc = c + 1
                    while (cc < cols && kinds[r][cc] != CellKind.CLUE) { cells.add(CellPos(r, cc)); cc++ }
                    slots.add(WordSlot(Dir.ACROSS, CellPos(r, c), rects[r][c], cells))
                }
                if (r + 1 < rows && kinds[r + 1][c] != CellKind.CLUE) {
                    val cells = ArrayList<CellPos>(); var rr = r + 1
                    while (rr < rows && kinds[rr][c] != CellKind.CLUE) { cells.add(CellPos(rr, c)); rr++ }
                    slots.add(WordSlot(Dir.DOWN, CellPos(r, c), rects[r][c], cells))
                }
            }
        }
        val rawBoard = ParsedBoard(rows, cols, kinds, rects, slots)
        // 0-indeksli koordinatlar (logdaki 1-indeksli: (2,7),(4,5),(4,6),(4,7),(6,2),(6,6),(6,7),(7,5),(8,4),(8,7),(9,2),(9,4),(9,6),(9,7))
        val empties14 = setOf(
            CellPos(1, 6), CellPos(3, 4), CellPos(3, 5), CellPos(3, 6),
            CellPos(5, 1), CellPos(5, 5), CellPos(5, 6), CellPos(6, 4),
            CellPos(7, 3), CellPos(7, 6), CellPos(8, 1), CellPos(8, 3),
            CellPos(8, 5), CellPos(8, 6)
        )
        val eList = empties14.sortedWith(compareBy({ it.r }, { it.c }))
        val letterOf = CharArray(eList.size) { truth.getValue(eList[it]) }
        val idxMap = eList.withIndex().associate { it.value to it.index }
        val masks = ArrayList<Int>()
        val lens = ArrayList<Int>()
        for (slot in rawBoard.slots) {
            var m = 0
            for (c in slot.cells) idxMap[c]?.let { m = m or (1 shl it) }
            if (m != 0) { masks.add(m); lens.add(slot.length) }
        }
        val res = PreEndgameSolver(
            letterOf = letterOf,
            slotMasks = masks.toIntArray(),
            slotLens = lens.toIntArray(),
            myTiles = listOf('P', 'A', 'P', 'M', 'A', 'Ü'),
            bagAfterOppDraw = 2,
            diffNow = 0,
            bonus5 = BONUS_5_LETTERS,
            bonus6 = BONUS_6_LETTERS,
            timeBudgetMs = 5_000L
        ).solve()

        assertNotNull(res)
        val r = res!!
        assertFalse("Zaman aşımı olmamalı (${r.elapsedMs}ms)", r.timedOut)
        assertEquals(28, r.bagOutcomeCount)
        assertNotNull("6'lı tam raf kıyaslaması hesaplanmalı", r.bestFullRack)
        assertEquals(2, r.best.n)
        assertEquals(4, r.best.gain)
        assertTrue("Beklenen fark > 7.5 olmalı, got ${r.best.expectedValue}", r.best.expectedValue > 7.5)
        assertEquals(1.0, r.best.winRate, 1e-6)
        val chosenCells = (0 until eList.size).filter { ((r.best.taken shr it) and 1) == 1 }.map { eList[it] }.toSet()
        assertEquals(setOf(CellPos(3, 5), CellPos(5, 5)), chosenCells)
    }

    @Test
    fun preEndgameSupportsFifteenEmptiesAndThreeBagTiles() {
        val (rawBoard, truth) = buildM2Board()
        val empties15 = setOf(
            CellPos(1, 4), CellPos(2, 2), CellPos(2, 3), CellPos(3, 2), CellPos(3, 3),
            CellPos(4, 1), CellPos(4, 3), CellPos(4, 4), CellPos(5, 5), CellPos(6, 4),
            CellPos(6, 5), CellPos(8, 3), CellPos(8, 4), CellPos(8, 5), CellPos(8, 6)
        )
        val eList = empties15.sortedWith(compareBy({ it.r }, { it.c }))
        val letterOf = CharArray(eList.size) { truth.getValue(eList[it]) }
        val idxMap = eList.withIndex().associate { it.value to it.index }
        val masks = ArrayList<Int>()
        val lens = ArrayList<Int>()
        for (slot in rawBoard.slots) {
            var m = 0
            for (c in slot.cells) idxMap[c]?.let { m = m or (1 shl it) }
            if (m != 0) { masks.add(m); lens.add(slot.length) }
        }
        val res = PreEndgameSolver(
            letterOf = letterOf,
            slotMasks = masks.toIntArray(),
            slotLens = lens.toIntArray(),
            myTiles = listOf('Z', 'T', 'R', 'K', 'İ', 'Ç'),
            bagAfterOppDraw = 3,
            diffNow = -2,
            bonus5 = BONUS_5_LETTERS,
            bonus6 = BONUS_6_LETTERS
        ).solve()
        assertNotNull(res)
        assertFalse("15 boş / 3 torba zaman aşımına uğramamalı (${res!!.elapsedMs}ms)", res.timedOut)
        assertEquals(res.totalMoves, res.evaluatedMoves)
        assertTrue(res.best.n in 3..6)
        assertTrue(res.bagOutcomeCount in 1..36)
    }

    @Test
    fun preEndgameRespectsWentFirstPostSeqFiveTurns() {
        val (rawBoard, truth) = buildM2Board()
        val empties13 = setOf(
            CellPos(1, 4), CellPos(2, 2), CellPos(2, 3), CellPos(3, 2), CellPos(3, 3),
            CellPos(4, 1), CellPos(4, 3), CellPos(4, 4), CellPos(5, 5), CellPos(6, 4),
            CellPos(6, 5), CellPos(8, 4), CellPos(8, 5)
        )
        val eList = empties13.sortedWith(compareBy({ it.r }, { it.c }))
        val letterOf = CharArray(eList.size) { truth.getValue(eList[it]) }
        val idxMap = eList.withIndex().associate { it.value to it.index }
        val masks = ArrayList<Int>()
        val lens = ArrayList<Int>()
        for (slot in rawBoard.slots) {
            var m = 0
            for (c in slot.cells) idxMap[c]?.let { m = m or (1 shl it) }
            if (m != 0) { masks.add(m); lens.add(slot.length) }
        }
        val resFirst = PreEndgameSolver(
            letterOf = letterOf,
            slotMasks = masks.toIntArray(),
            slotLens = lens.toIntArray(),
            myTiles = listOf('Z', 'T', 'R', 'K', 'İ', 'Ç'),
            bagAfterOppDraw = 1,
            diffNow = -5,
            bonus5 = BONUS_5_LETTERS,
            bonus6 = BONUS_6_LETTERS,
            postSeq = booleanArrayOf(false, true, false, true, false)
        ).solve()
        assertNotNull(resFirst)
        assertFalse(resFirst!!.timedOut)
    }

    @Test
    fun fairSplitWorksWithReducedCellCountAndReserve() {
        val (rawBoard, truth) = buildM2Board()
        // M#1 A#5 benzeri: 11 boş hücre = 6 benim rafım + 3 rakip eli + 2 benim rezervim
        val empties11 = setOf(
            CellPos(1, 4), CellPos(2, 2), CellPos(2, 3), CellPos(3, 2), CellPos(3, 3),
            CellPos(4, 1), CellPos(4, 3), CellPos(4, 4), CellPos(5, 5), CellPos(6, 4),
            CellPos(6, 5)
        )
        val (_, st) = boardWithEmpties(rawBoard, truth, empties11)
        val rack = listOf('Z', 'T', 'R', 'K', 'İ', 'Ç')
        val plan = Planner(st).plan(
            rack = rack,
            ctx = TurnContext(
                endgame = false,
                myMovesLeft = 99,
                opponentMovesAfterMe = 1,
                myScore = 31,
                oppScore = 38,
                poolSize = 2,
                oppRackSize = 3,
                oppHeld = 3,
                wentFirst = false,
                myReserve = 2,
                oppReserve = 0,
                fairSplitActive = true
            )
        )
        assertTrue(plan.lines.first().startsWith("ÖN-SON4 KESİN HESAP"))
        assertTrue(plan.placements.size in 2..6)
    }

    @Test
    fun m4Turn20WithSingleLowConfidenceNonRackCellSolvesPreEndgameHold() {
        // Oturum-2 M#4 A#20 tahtası: 13 boş hücrenin 12'si kesin, yalnızca (9,7) [0-indeks (8,6)] %60 (<%70) güvenle U.
        val rowsStr = listOf(
            "#######",
            "#BAKKAL",
            "#ISI#Tİ",
            "#R#ŞİLT",
            "#AP#KIR",
            "#KLOR#E",
            "#MANAV#",
            "#ATAMAK",
            "#KOR#HU"
        )
        val rows = rowsStr.size
        val cols = rowsStr[0].length
        val truth = HashMap<CellPos, Char>()
        val kinds = List(rows) { r ->
            List(cols) { c ->
                val ch = rowsStr[r][c]
                if (ch == '#') CellKind.CLUE else {
                    truth[CellPos(r, c)] = ch
                    CellKind.FILLED
                }
            }
        }
        val rects = List(rows) { r -> List(cols) { c -> Rect(c * 10, r * 10, (c + 1) * 10, (r + 1) * 10) } }
        val slots = ArrayList<WordSlot>()
        for (r in 0 until rows) {
            for (c in 0 until cols) {
                if (kinds[r][c] != CellKind.CLUE) continue
                if (c + 1 < cols && kinds[r][c + 1] != CellKind.CLUE) {
                    val cells = ArrayList<CellPos>(); var cc = c + 1
                    while (cc < cols && kinds[r][cc] != CellKind.CLUE) { cells.add(CellPos(r, cc)); cc++ }
                    slots.add(WordSlot(Dir.ACROSS, CellPos(r, c), rects[r][c], cells))
                }
                if (r + 1 < rows && kinds[r + 1][c] != CellKind.CLUE) {
                    val cells = ArrayList<CellPos>(); var rr = r + 1
                    while (rr < rows && kinds[rr][c] != CellKind.CLUE) { cells.add(CellPos(rr, c)); rr++ }
                    slots.add(WordSlot(Dir.DOWN, CellPos(r, c), rects[r][c], cells))
                }
            }
        }
        // A#20'deki 13 boş hücre (0-indeksli)
        val empties13 = setOf(
            CellPos(1, 3), CellPos(2, 2), CellPos(2, 3), CellPos(3, 3), CellPos(4, 1),
            CellPos(4, 2), CellPos(5, 6), CellPos(7, 2), CellPos(7, 6), CellPos(8, 1),
            CellPos(8, 3), CellPos(8, 5), CellPos(8, 6)
        )
        val pKinds = List(rows) { r ->
            List(cols) { c ->
                when {
                    kinds[r][c] == CellKind.CLUE -> CellKind.CLUE
                    CellPos(r, c) in empties13 -> CellKind.EMPTY
                    else -> CellKind.FILLED
                }
            }
        }
        val board = ParsedBoard(rows, cols, pKinds, rects, slots)
        val st = GameState(board)
        for ((p, ch) in truth) if (p !in empties13) st.known[p] = ch
        for (slot in slots) {
            val word = slot.cells.joinToString("") { truth.getValue(it).toString() }
            if (slot.cells == listOf(CellPos(8, 5), CellPos(8, 6))) {
                // HU'da son harf belirsiz (%60 U, çoklu ikincil adaylar)
                st.cands[slot] = listOf(Candidate("HU", 0.60), Candidate("HA", 0.03), Candidate("HE", 0.03), Candidate("HÜ", 0.03))
            } else if (slot.cells == listOf(CellPos(7, 6), CellPos(8, 6))) {
                // KU'da son harf belirsiz (<%70)
                st.cands[slot] = listOf(Candidate("KU", 0.60), Candidate("DE", 0.15), Candidate("HA", 0.15), Candidate("CÜ", 0.10))
            } else if (slot.cells.any { it in empties13 }) {
                st.cands[slot] = listOf(Candidate(word, 1.0))
            }
        }

        val plan = Planner(st).plan(
            rack = listOf('Ş', 'T', 'K', 'I', 'E', 'A'),
            ctx = TurnContext(
                endgame = false,
                myMovesLeft = 99,
                opponentMovesAfterMe = 1,
                myScore = 32,
                oppScore = 34,
                poolSize = 7,
                oppRackSize = 6,
                oppHeld = 0,
                wentFirst = false
            )
        )
        assertEquals(HudBadgeFormatter.PHASE_PRE_ENDGAME, plan.phaseTag)
        assertTrue("Kazanma olasılığı >= %90 olmalı, got ${plan.winProbabilityPct}", (plan.winProbabilityPct ?: 0) >= 90)
        assertEquals("6 harfi boşaltmak yerine 1 harf tutup 5 harf saklamalı", 1, plan.placements.size)
    }
}
