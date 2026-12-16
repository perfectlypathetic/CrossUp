package com.example.crossup.game

import com.example.crossup.parser.CellKind
import com.example.crossup.parser.CellPos
import com.example.crossup.parser.Dir
import com.example.crossup.parser.ParsedBoard
import com.example.crossup.parser.Rect
import com.example.crossup.parser.WordSlot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlannerTest {

    private fun simpleBoard(
        rows: Int,
        cols: Int,
        kinds: List<List<CellKind>>,
        slots: List<WordSlot>
    ): ParsedBoard {
        val rects = List(rows) { r ->
            List(cols) { c -> Rect(c * 10, r * 10, (c + 1) * 10, (r + 1) * 10) }
        }
        return ParsedBoard(rows, cols, kinds, rects, slots)
    }

    @Test
    fun completesKnownWordAndEarnsFinishBonus() {
        val kinds = listOf(listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY))
        val slot = WordSlot(Dir.ACROSS, CellPos(0, 0), Rect(0, 0, 10, 10), listOf(CellPos(0, 1), CellPos(0, 2)))
        val board = simpleBoard(1, 3, kinds, listOf(slot))

        val st = GameState(board)
        st.cands[slot] = listOf(Candidate("EV", 1.0, fromDb = true))

        val plan = Planner(st).plan(
            rack = listOf('E', 'V'),
            ctx = TurnContext(endgame = false, myMovesLeft = 4, opponentMovesAfterMe = 4, poolSize = 10)
        )

        assertFalse(plan.pass)
        assertTrue(plan.swap.isEmpty())
        assertEquals(mapOf(CellPos(0, 1) to 'E', CellPos(0, 2) to 'V'), plan.placements.associate { it.cell to it.letter })
        // 2 harf (+2) + kelime bitirme bonusu (+2) >= 4
        assertTrue(plan.expectedValue >= 4.0)
    }

    @Test
    fun dictionaryFilterRejectsInvalidCrossingWord() {
        // Kesişim hücresi (0,1):
        //   ACROSS (0,1..0,2) adayları: "EL" (ağırlık 1.0) ve "AL" (0.9)
        //   DOWN   (0,1..2,1) 3 harfli yuva: (1,1)='A', (2,1)='N'.
        //   'E'→(0,1) konulursa DOWN="EAN" (sözlük dışı → reddedilmeli), 'A'→(0,1) konulursa DOWN="AAN" (geçerli).
        val kinds = listOf(
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY),
            listOf(CellKind.CLUE, CellKind.FILLED, CellKind.CLUE),
            listOf(CellKind.CLUE, CellKind.FILLED, CellKind.CLUE)
        )
        val across = WordSlot(Dir.ACROSS, CellPos(0, 0), Rect(0, 0, 10, 10), listOf(CellPos(0, 1), CellPos(0, 2)))
        val down = WordSlot(Dir.DOWN, CellPos(0, 0), Rect(0, 0, 10, 10), listOf(CellPos(0, 1), CellPos(1, 1), CellPos(2, 1)))
        val board = simpleBoard(3, 3, kinds, listOf(across, down))

        val st = GameState(board)
        st.known[CellPos(1, 1)] = 'A'
        st.known[CellPos(2, 1)] = 'N'
        st.cands[across] = listOf(Candidate("EL", 1.0, fromDb = true), Candidate("AL", 0.9, fromDb = true))
        st.cands[down] = emptyList()

        val valid = setOf("EL", "AL", "AAN")
        val planner = Planner(
            st = st,
            isDictWord = { it in valid },
            hasDictMatch = { pat -> valid.any { w -> w.length == pat.length && w.indices.all { i -> pat[i] == '?' || pat[i] == w[i] } } }
        )

        val plan = planner.plan(
            rack = listOf('E', 'A', 'L'),
            ctx = TurnContext(endgame = false, myMovesLeft = 4, opponentMovesAfterMe = 4, poolSize = 10)
        )

        assertFalse(plan.pass)
        assertEquals('A', plan.placements.firstOrNull { it.cell == CellPos(0, 1) }?.letter)
        assertEquals('L', plan.placements.firstOrNull { it.cell == CellPos(0, 2) }?.letter)
    }

    @Test
    fun swapsOrPassesWhenRackTilesCannotFitBoard() {
        val kinds = listOf(listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY))
        val slot = WordSlot(Dir.ACROSS, CellPos(0, 0), Rect(0, 0, 10, 10), listOf(CellPos(0, 1), CellPos(0, 2)))
        val board = simpleBoard(1, 3, kinds, listOf(slot))

        val st = GameState(board)
        st.cands[slot] = listOf(Candidate("EL", 1.0, fromDb = true))

        val withPool = Planner(st).plan(
            rack = listOf('Z', 'Z', 'Z'),
            ctx = TurnContext(endgame = false, myMovesLeft = 4, opponentMovesAfterMe = 4, poolSize = 8)
        )
        assertTrue(withPool.placements.isEmpty())
        assertEquals(listOf('Z', 'Z', 'Z'), withPool.swap)
        assertFalse(withPool.pass)

        val emptyPool = Planner(st).plan(
            rack = listOf('Z', 'Z', 'Z'),
            ctx = TurnContext(endgame = false, myMovesLeft = 4, opponentMovesAfterMe = 4, poolSize = 0)
        )
        assertTrue(emptyPool.placements.isEmpty())
        assertTrue(emptyPool.swap.isEmpty())
        assertTrue(emptyPool.pass)
        assertEquals(3, emptyPool.held.size)
    }

    @Test
    fun infersSingleUnknownCellFromRackAndDictionary() {
        // 3 harfli slot: K ? L; aday yok, bilinen K ve L var, rafta 'A' var ve sözlükte sadece "KAL" var.
        val kinds = listOf(listOf(CellKind.CLUE, CellKind.FILLED, CellKind.EMPTY, CellKind.FILLED))
        val slot = WordSlot(
            Dir.ACROSS,
            CellPos(0, 0),
            Rect(0, 0, 10, 10),
            listOf(CellPos(0, 1), CellPos(0, 2), CellPos(0, 3))
        )
        val board = simpleBoard(1, 4, kinds, listOf(slot))

        val st = GameState(board)
        st.known[CellPos(0, 1)] = 'K'
        st.known[CellPos(0, 3)] = 'L'
        st.cands[slot] = emptyList()

        val planner = Planner(
            st = st,
            isDictWord = { it == "KAL" },
            hasDictMatch = { pat -> pat.length == 3 && (pat[0] == '?' || pat[0] == 'K') && (pat[1] == '?' || pat[1] == 'A') && (pat[2] == '?' || pat[2] == 'L') }
        )

        val plan = planner.plan(
            rack = listOf('A', 'Z'),
            ctx = TurnContext(endgame = false, myMovesLeft = 4, opponentMovesAfterMe = 4, poolSize = 10)
        )

        assertFalse(plan.pass)
        assertEquals(1, plan.placements.size)
        assertEquals(CellPos(0, 2), plan.placements[0].cell)
        assertEquals('A', plan.placements[0].letter)
    }

    @Test
    fun endgameExactMinimaxHandsOffAndSelectsOptimalPlay() {
        // 2 boş hücreli kelime "EV", 3 harflik değil tam bilinen 2 harflik son oyun;
        // 'E' ve 'V' ikisi de elimde -> tek hamlede bitirip +4 net değer almalı.
        val kinds = listOf(listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY))
        val slot = WordSlot(Dir.ACROSS, CellPos(0, 0), Rect(0, 0, 10, 10), listOf(CellPos(0, 1), CellPos(0, 2)))
        val board = simpleBoard(1, 3, kinds, listOf(slot))

        val st = GameState(board)
        st.cands[slot] = listOf(Candidate("EV", 1.0, fromDb = true))

        val plan = Planner(st, isDictWord = { it == "EV" }, hasDictMatch = { true }).plan(
            rack = listOf('E', 'V'),
            ctx = TurnContext(
                endgame = true,
                myMovesLeft = 2,
                opponentMovesAfterMe = 1,
                myScore = 20,
                oppScore = 18,
                poolSize = 0,
                oppRackSize = 0,
                seq = listOf(true, false),
                oppHeld = 0
            )
        )

        assertFalse(plan.pass)
        assertTrue(plan.lines.any { it.contains("SON4 KESİN HESAP") })
        assertEquals(mapOf(CellPos(0, 1) to 'E', CellPos(0, 2) to 'V'), plan.placements.associate { it.cell to it.letter })
        assertEquals(4.0, plan.expectedValue, 1e-6)
    }

    @Test
    fun autoEndgameActivatesWithEmptyPoolAndRemainingOpponentTiles() {
        // 3 boş hücre: (0,1)=E, (0,2)=V ve ayrı (1,1)=A; elimde E, A var, rakipte V var (torba=0).
        val kinds = listOf(
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY),
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.CLUE)
        )
        val across = WordSlot(Dir.ACROSS, CellPos(0, 0), Rect(0, 0, 10, 10), listOf(CellPos(0, 1), CellPos(0, 2)))
        val single = WordSlot(Dir.ACROSS, CellPos(1, 0), Rect(0, 10, 10, 20), listOf(CellPos(1, 1)))
        val board = simpleBoard(2, 3, kinds, listOf(across, single))

        val st = GameState(board)
        st.cands[across] = listOf(Candidate("EV", 1.0, fromDb = true))
        st.cands[single] = listOf(Candidate("A", 1.0, fromDb = true))

        val plan = Planner(st, isDictWord = { it in setOf("EV", "A") }, hasDictMatch = { true }).plan(
            rack = listOf('E', 'A'),
            ctx = TurnContext(
                endgame = true,
                myMovesLeft = 2,
                opponentMovesAfterMe = 2,
                myScore = 30,
                oppScore = 30,
                poolSize = 0,
                oppRackSize = 6,
                seq = listOf(true, false, true, false),
                oppHeld = 1
            )
        )

        assertTrue(plan.lines.any { it.startsWith("SON4 KESİN HESAP") })
        assertFalse(plan.pass)
    }

    @Test
    fun endgameActivatesWhenPoolFitsInOpponentsNextDrawAndSeedsWholeWords() {
        // 12 boş hücre: 6 bende (A,B,C,D,E,F), torbada 6, rakipElinde 0 -> pool <= 6 - oppHeld -> KESİN HESAP!
        // Üstelik 4 harfli kelime tohumu (ABCD) + 2 harfli (EF) birlikte 6 harflik tam oyunu görür.
        val kinds = listOf(
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY),
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY),
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY)
        )
        val s1 =
            WordSlot(Dir.ACROSS, CellPos(0, 0), Rect(0, 0, 10, 10), listOf(CellPos(0, 1), CellPos(0, 2), CellPos(0, 3), CellPos(0, 4)))
        val s2 =
            WordSlot(Dir.ACROSS, CellPos(1, 0), Rect(0, 10, 10, 20), listOf(CellPos(1, 1), CellPos(1, 2), CellPos(1, 3), CellPos(1, 4)))
        val s3 =
            WordSlot(Dir.ACROSS, CellPos(2, 0), Rect(0, 20, 10, 30), listOf(CellPos(2, 1), CellPos(2, 2), CellPos(2, 3), CellPos(2, 4)))
        val board = simpleBoard(3, 5, kinds, listOf(s1, s2, s3))
        val st = GameState(board)
        st.cands[s1] = listOf(Candidate("ABCD", 1.0, fromDb = true))
        st.cands[s2] = listOf(Candidate("EFGH", 1.0, fromDb = true))
        st.cands[s3] = listOf(Candidate("KLMN", 1.0, fromDb = true))

        val valid = setOf("ABCD", "EFGH", "KLMN")
        val planner = Planner(st, isDictWord = { it in valid }, hasDictMatch = { true })

        val endPlan = planner.plan(
            rack = listOf('A', 'B', 'C', 'D', 'E', 'F'),
            ctx = TurnContext(
                endgame = true,
                myMovesLeft = 2,
                opponentMovesAfterMe = 2,
                myScore = 30,
                oppScore = 43,
                poolSize = 6,
                oppRackSize = 6,
                seq = listOf(true, false, true, false),
                oppHeld = 0
            )
        )
        assertTrue(endPlan.lines.any { it.startsWith("SON4 KESİN HESAP") })

        // Sezgisel modda da 4 harfli kelime tamamlama tohumu (ABCD) seçilmeli
        val heurPlan = planner.plan(
            rack = listOf('A', 'B', 'C', 'D', 'E', 'F'),
            ctx = TurnContext(endgame = false, myMovesLeft = 99, opponentMovesAfterMe = 1, poolSize = 10)
        )
        assertEquals(6, heurPlan.placements.size)
        assertTrue(listOf(CellPos(0, 1), CellPos(0, 2), CellPos(0, 3), CellPos(0, 4)).all { cell ->
            heurPlan.placements.any { it.cell == cell }
        })
    }

    @Test
    fun endgameExactMinimaxAcceptsSingleUntrustedTdkCellCappedAt72Pct() {
        // 3 boş hücreli son el: (0,1..0,2)="EV" (DB), (1,1)="A" (DB dışı TDK adayı -> Inference tavanı %72).
        // Eski <0.75 eşiği %72'yi reddediyordu; ENDGAME_MIN_GUESS_P (0.70) ile kesin hesap çalışmalı.
        val kinds = listOf(
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY),
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.CLUE)
        )
        val across = WordSlot(Dir.ACROSS, CellPos(0, 0), Rect(0, 0, 10, 10), listOf(CellPos(0, 1), CellPos(0, 2)))
        val single = WordSlot(Dir.ACROSS, CellPos(1, 0), Rect(0, 10, 10, 20), listOf(CellPos(1, 1)))
        val board = simpleBoard(2, 3, kinds, listOf(across, single))

        val st = GameState(board)
        st.cands[across] = listOf(Candidate("EV", 1.0, fromDb = true))
        st.cands[single] = listOf(Candidate("A", 1.0, fromDb = false))

        val plan = Planner(st, isDictWord = { it in setOf("EV", "A") }, hasDictMatch = { true }).plan(
            rack = listOf('E', 'A'),
            ctx = TurnContext(
                endgame = true,
                myMovesLeft = 2,
                opponentMovesAfterMe = 1,
                myScore = 30,
                oppScore = 30,
                poolSize = 0,
                oppRackSize = 6,
                seq = listOf(true, false, true),
                oppHeld = 1
            )
        )

        assertTrue(plan.lines.any { it.startsWith("SON4 KESİN HESAP") })
        assertTrue(plan.lines.first().contains("TDK tahmini"))
    }

    @Test
    fun rackBagConservationOverridesWrongUntrustedTdkAndFindsAllSixPlacements() {
        // M#5 A#26 senaryosu: 7 boş hücre, rafta 6 harf (N,R,R,L,U,D), dışarıda 1 harf (M).
        // Güvenilir DB/not hücreleri: (0,4)=R, (0,5)=N, (1,4)=L, (1,5)=M(dış).
        // Kalan 3 boş hücre: (0,2), (0,3), (1,2).
        // 3 harfli yuva aAura: (0,1='A' dolu), (0,2), (0,3) -> TDK hatalı "AĞD" tahmin etmiş olsun;
        // 3 harfli yuva dAut:  (0,2), (1,2), (2,2='T' dolu).
        // Sözlükte yalnızca "AUR" ve "UDT" varsa {R,U,D} korunumu (0,2)=U, (0,3)=R, (1,2)=D bulup
        // 6 harfin tamamını yerleştiren Son4 kesin planını üretmelidir.
        val kinds7 = listOf(
            listOf(CellKind.CLUE, CellKind.FILLED, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY),
            listOf(CellKind.CLUE, CellKind.CLUE, CellKind.EMPTY, CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY),
            listOf(CellKind.CLUE, CellKind.CLUE, CellKind.FILLED, CellKind.CLUE, CellKind.CLUE, CellKind.CLUE)
        )
        val aAura = WordSlot(
            Dir.ACROSS, CellPos(0, 0), Rect(0, 0, 10, 10), listOf(CellPos(0, 1), CellPos(0, 2), CellPos(0, 3))
        )
        val dAut = WordSlot(
            Dir.DOWN, CellPos(0, 2), Rect(20, 0, 30, 10), listOf(CellPos(0, 2), CellPos(1, 2), CellPos(2, 2))
        )
        val aGirdi = WordSlot(Dir.ACROSS, CellPos(0, 3), Rect(30, 0, 40, 10), listOf(CellPos(0, 4)))
        val aNal = WordSlot(Dir.ACROSS, CellPos(0, 4), Rect(40, 0, 50, 10), listOf(CellPos(0, 5)))
        val aMail = WordSlot(Dir.ACROSS, CellPos(1, 3), Rect(30, 10, 40, 20), listOf(CellPos(1, 4), CellPos(1, 5)))
        val board7 = simpleBoard(3, 6, kinds7, listOf(aAura, dAut, aGirdi, aNal, aMail))
        val st7 = GameState(board7).apply {
            known[CellPos(0, 1)] = 'A'
            known[CellPos(2, 2)] = 'T'
        }
        st7.cands[aGirdi] = listOf(Candidate("R", 3.0, fromDb = false, fromNote = true))
        st7.cands[aNal] = listOf(Candidate("N", 3.0, fromDb = false, fromNote = true))
        st7.cands[aMail] = listOf(Candidate("LM", 1.0, fromDb = true))
        st7.cands[aAura] = listOf(Candidate("AĞD", 1.0, fromDb = false))

        val dict = setOf("AUR", "UDT", "R", "N", "LM")
        val plan = Planner(st7, isDictWord = { it in dict }, hasDictMatch = { pat ->
            dict.any { w -> w.length == pat.length && pat.indices.all { i -> pat[i] == '?' || pat[i] == w[i] } }
        }).plan(
            rack = listOf('N', 'R', 'R', 'L', 'U', 'D'),
            ctx = TurnContext(
                endgame = true,
                myMovesLeft = 2,
                opponentMovesAfterMe = 2,
                myScore = 36,
                oppScore = 45,
                poolSize = 1,
                oppRackSize = 6,
                seq = listOf(true, false, true, false),
                oppHeld = 0
            )
        )

        assertTrue("Son4 kesin hesap çalışmalı: ${plan.lines}", plan.lines.any { it.startsWith("SON4 KESİN HESAP") })
        assertEquals("6 harfin tamamı yerleştirilmeli", 6, plan.placements.size)
        assertEquals('U', plan.guesses[CellPos(0, 2)])
        assertEquals('R', plan.guesses[CellPos(0, 3)])
        assertEquals('D', plan.guesses[CellPos(1, 2)])
    }

    @Test
    fun correlatedSingleCandidateSlotPrefersWordCompletionOverOneLetterCell() {
        // M#4 A#11 senaryosu: MİNÖR tek TDK adayı (fromDb=false -> 4 boş hücre M,N,Ö,R %72 tavanlı).
        // 1 harfli M@(0,5) (%100) yerine MİNÖR'ü tamamlamak için M@(1,1) seçilmeli (ortak yuva
        // olasılığı 0.72^4 yerine min=0.72 korunur ve 5 harfli kelime tamamlanır).
        val kinds = listOf(
            listOf(CellKind.CLUE, CellKind.CLUE, CellKind.CLUE, CellKind.CLUE, CellKind.CLUE, CellKind.EMPTY, CellKind.CLUE),
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.CLUE, CellKind.CLUE, CellKind.CLUE, CellKind.CLUE, CellKind.CLUE),
            listOf(CellKind.CLUE, CellKind.FILLED, CellKind.CLUE, CellKind.CLUE, CellKind.CLUE, CellKind.CLUE, CellKind.CLUE),
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.CLUE, CellKind.CLUE, CellKind.CLUE, CellKind.CLUE, CellKind.CLUE),
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.CLUE, CellKind.CLUE, CellKind.CLUE, CellKind.CLUE, CellKind.CLUE),
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.CLUE, CellKind.CLUE, CellKind.CLUE, CellKind.CLUE, CellKind.CLUE),
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY, CellKind.CLUE, CellKind.CLUE, CellKind.CLUE, CellKind.CLUE),
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY),
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY, CellKind.CLUE, CellKind.CLUE, CellKind.CLUE, CellKind.CLUE)
        )
        val oneM = WordSlot(Dir.ACROSS, CellPos(0, 4), Rect(40, 0, 50, 10), listOf(CellPos(0, 5)))
        val minor = WordSlot(
            Dir.DOWN, CellPos(0, 1), Rect(10, 0, 20, 10),
            listOf(CellPos(1, 1), CellPos(2, 1), CellPos(3, 1), CellPos(4, 1), CellPos(5, 1))
        )
        val filler = WordSlot(Dir.ACROSS, CellPos(6, 0), Rect(0, 60, 10, 70), listOf(CellPos(6, 1), CellPos(6, 2)))
        val pad1 = WordSlot(
            Dir.ACROSS, CellPos(7, 0), Rect(0, 70, 10, 80),
            listOf(CellPos(7, 1), CellPos(7, 2), CellPos(7, 3), CellPos(7, 4), CellPos(7, 5), CellPos(7, 6))
        )
        val pad2 = WordSlot(Dir.ACROSS, CellPos(8, 0), Rect(0, 80, 10, 90), listOf(CellPos(8, 1), CellPos(8, 2)))
        val board = simpleBoard(9, 7, kinds, listOf(oneM, minor, filler, pad1, pad2))
        val st = GameState(board).apply {
            known[CellPos(2, 1)] = 'İ'
        }
        st.cands[oneM] = listOf(Candidate("M", 1.0, fromDb = true))
        st.cands[minor] = listOf(Candidate("MİNÖR", 1.0, fromDb = false))
        st.cands[filler] = listOf(Candidate("AB", 1.0, fromDb = true))

        val dict = setOf("M", "MİNÖR", "AB")
        val plan = Planner(st, isDictWord = { it in dict }, hasDictMatch = { true }).plan(
            rack = listOf('M', 'N', 'Ö', 'R', 'A', 'B'),
            ctx = TurnContext(endgame = false, myMovesLeft = 99, opponentMovesAfterMe = 1, poolSize = 15)
        )
        assertTrue("MİNÖR için M@(1,1) seçilmeli: ${plan.placements}", plan.placements.any { it.cell == CellPos(1, 1) && it.letter == 'M' })
        assertFalse("1 harfli M@(0,5) tercih edilmemeli", plan.placements.any { it.cell == CellPos(0, 5) })
    }

    @Test
    fun endgamePigeonholeDeductionUnlocksExactSon4FromRack() {
        // M#1 A#4 senaryosu: 8 boş hücre, torba=0, rakipEl=2, rafta Ö var ve Ö yalnızca (1,5)'te %62 ile uyumlu.
        val kinds = listOf(
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY),
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY, CellKind.CLUE, CellKind.CLUE, CellKind.EMPTY)
        )
        val top5 = WordSlot(
            Dir.ACROSS, CellPos(0, 0), Rect(0, 0, 10, 10),
            listOf(CellPos(0, 1), CellPos(0, 2), CellPos(0, 3), CellPos(0, 4), CellPos(0, 5))
        )
        val crossA = WordSlot(Dir.DOWN, CellPos(0, 1), Rect(10, 0, 20, 10), listOf(CellPos(0, 1), CellPos(1, 1)))
        val crossB = WordSlot(Dir.DOWN, CellPos(0, 2), Rect(20, 0, 30, 10), listOf(CellPos(0, 2), CellPos(1, 2)))
        val singleEnd = WordSlot(Dir.ACROSS, CellPos(1, 4), Rect(40, 10, 50, 20), listOf(CellPos(1, 5)))
        val board = simpleBoard(2, 6, kinds, listOf(top5, crossA, crossB, singleEnd))
        val st = GameState(board)
        st.cands[top5] = listOf(Candidate("KALEM", 1.0, fromDb = true))
        st.cands[crossA] = listOf(Candidate("KT", 1.0, fromDb = false))
        st.cands[crossB] = listOf(Candidate("AZ", 1.0, fromDb = false))
        st.cands[singleEnd] = listOf(Candidate("Ö", 1.0, fromDb = false), Candidate("İ", 0.6, fromDb = false))

        val dict = setOf("KALEM", "KT", "AZ", "Ö", "İ")
        val plan = Planner(st, isDictWord = { it in dict }, hasDictMatch = { true }).plan(
            rack = listOf('K', 'A', 'L', 'T', 'Z', 'Ö'),
            ctx = TurnContext(
                endgame = true,
                myMovesLeft = 2,
                opponentMovesAfterMe = 2,
                myScore = 37,
                oppScore = 46,
                poolSize = 0,
                oppRackSize = 6,
                seq = listOf(true, false, true, false),
                oppHeld = 2
            )
        )
        assertTrue("Güvercin-deliği çıkarımıyla SON4 kesin hesap açılmalı: ${plan.lines}", plan.lines.any { it.startsWith("SON4 KESİN HESAP") })
        assertEquals('Ö', plan.guesses[CellPos(1, 5)])
    }

    @Test
    fun lastRackEliminationOverridesWrongFullConfidenceTdkGuess() {
        // M#5 A#28 (ARIY) regresyonu: boş=4, torba=0, rakipEl=0.
        // (1,3) hücresinde güvenilmez TDK adayı %100 yanlış 'H' tahmini üretse bile,
        // raftaki son harf 'Y' tek boş hücreye sözlük/aday fallback ile yerleşip Son4'ü açmalıdır.
        val kinds = listOf(
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY),
            listOf(CellKind.CLUE, CellKind.CLUE, CellKind.CLUE, CellKind.EMPTY, CellKind.CLUE)
        )
        val row0 = WordSlot(
            Dir.ACROSS, CellPos(0, 0), Rect(0, 0, 10, 10),
            listOf(CellPos(0, 1), CellPos(0, 2), CellPos(0, 3), CellPos(0, 4))
        )
        val col3 = WordSlot(
            Dir.DOWN, CellPos(0, 3), Rect(30, 0, 40, 10),
            listOf(CellPos(0, 3), CellPos(1, 3))
        )
        val board = simpleBoard(2, 5, kinds, listOf(row0, col3))
        val st = GameState(board)
        st.cands[row0] = listOf(Candidate("ARİA", 1.0, fromDb = true))
        st.cands[col3] = listOf(Candidate("İH", 1.0, fromDb = false))

        val dict = setOf("ARİA", "İY", "ARAY")
        val plan = Planner(st, isDictWord = { it in dict }, hasDictMatch = { true }).plan(
            rack = listOf('A', 'R', 'İ', 'Y'),
            ctx = TurnContext(
                endgame = true,
                myMovesLeft = 1,
                opponentMovesAfterMe = 0,
                myScore = 46,
                oppScore = 33,
                poolSize = 0,
                oppRackSize = 6,
                seq = listOf(true),
                oppHeld = 0
            )
        )
        assertEquals(4, plan.placements.size)
        assertTrue(plan.placements.any { it.cell == CellPos(1, 3) && it.letter == 'Y' })
        assertTrue("Son4 kesin hesap çalışmalı: ${plan.lines}", plan.lines.any { it.startsWith("SON4 KESİN HESAP") })
    }

    @Test
    fun partialDraftsOnBoardCountTowardSixTileBonus() {
        // M#4 A#21 (AJKEYU) regresyonu: kullanıcı 5 ahşap taslağı tahtaya koymuş (alreadyPlacedDrafts=5),
        // rafta sadece 1 harf 'A' kalmış -> son harf +6 bonusu tamamlayacağı için PAS yerine A oynamalı.
        val kinds = listOf(
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY)
        )
        val across = WordSlot(Dir.ACROSS, CellPos(0, 0), Rect(0, 0, 10, 10), listOf(CellPos(0, 1), CellPos(0, 2)))
        val board = simpleBoard(1, 3, kinds, listOf(across))
        val st = GameState(board)
        st.cands[across] = listOf(Candidate("AK", 1.0, fromDb = true))

        val plan = Planner(st).plan(
            rack = listOf('A'),
            ctx = TurnContext(
                endgame = false,
                myMovesLeft = 99,
                opponentMovesAfterMe = 1,
                myScore = 32,
                oppScore = 41,
                poolSize = 6,
                oppRackSize = 6
            ),
            alreadyPlacedDrafts = 5
        )
        assertFalse(plan.pass)
        assertEquals(1, plan.placements.size)
        assertEquals('A', plan.placements[0].letter)
        assertTrue("6'lı bonus dahil EV > 5 olmalı, got ${plan.expectedValue}", plan.expectedValue > 5.0)
    }

    @Test
    fun occupiedDraftCellsAreNeverRecommendedAgain() {
        // Maç 5 A#2 (K@(6,4) taslak üstüne K önerilmesi) regresyonu:
        // Kullanıcı 1 hücreyi taslak koymuşsa (occupiedDrafts) Planner başka bir uygun hücreyi seçmeli,
        // taslak hücreye tekrar taş önermemeli.
        val kinds = listOf(
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY)
        )
        val across = WordSlot(Dir.ACROSS, CellPos(0, 0), Rect(0, 0, 10, 10), listOf(CellPos(0, 1), CellPos(0, 2)))
        val board = simpleBoard(1, 3, kinds, listOf(across))
        val st = GameState(board)
        st.cands[across] = listOf(Candidate("KK", 1.0, fromDb = true))

        val draftCell = CellPos(0, 1)
        val plan = Planner(st).plan(
            rack = listOf('K'),
            ctx = TurnContext(
                endgame = false,
                myMovesLeft = 99,
                opponentMovesAfterMe = 1,
                myScore = 0,
                oppScore = 0,
                poolSize = 20,
                oppRackSize = 6
            ),
            alreadyPlacedDrafts = 1,
            draftCells = mapOf(draftCell to 'K'),
            occupiedDrafts = setOf(draftCell)
        )
        assertFalse(plan.pass)
        assertEquals(1, plan.placements.size)
        assertEquals(CellPos(0, 2), plan.placements[0].cell)
    }

    @Test
    fun anchoredSingleTdkWordFinishesInsteadOfSwappingToEmptyZeroFinishCell() {
        // M#3 A#10/A#11 (LOŞ) regresyonu: L ve Ş tahtada dolu, LOŞ TDK'den tek aday (fromDb=false).
        // Planner eskiden O@(0,2)'yi %72 sayıp 6'lı bonus cezası yüzünden bitirmeyen %100 hücreye kayıyordu;
        // iki fiziksel dayanakla (%95) LOŞ'u bitiren O@(0,2)'yi seçmelidir.
        val kinds = listOf(
            listOf(CellKind.CLUE, CellKind.FILLED, CellKind.EMPTY, CellKind.FILLED, CellKind.CLUE),
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY, CellKind.CLUE),
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY)
        )
        val losSlot = WordSlot(
            Dir.ACROSS, CellPos(0, 0), Rect(0, 0, 10, 10),
            listOf(CellPos(0, 1), CellPos(0, 2), CellPos(0, 3))
        )
        val filler1 = WordSlot(
            Dir.ACROSS, CellPos(1, 0), Rect(0, 10, 10, 20),
            listOf(CellPos(1, 1), CellPos(1, 2), CellPos(1, 3))
        )
        val filler2 = WordSlot(
            Dir.ACROSS, CellPos(2, 0), Rect(0, 20, 10, 30),
            listOf(CellPos(2, 1), CellPos(2, 2), CellPos(2, 3), CellPos(2, 4))
        )
        val board = simpleBoard(3, 5, kinds, listOf(losSlot, filler1, filler2))
        val st = GameState(board)
        st.known[CellPos(0, 1)] = 'L'
        st.known[CellPos(0, 3)] = 'Ş'
        st.cands[losSlot] = listOf(Candidate("LOŞ", 1.0, fromDb = false))
        st.cands[filler1] = listOf(Candidate("AKİ", 1.0, fromDb = true))
        st.cands[filler2] = listOf(Candidate("ZORU", 1.0, fromDb = true))

        val plan = Planner(st).plan(
            rack = listOf('O', 'A', 'K', 'İ', 'Z', 'R'),
            ctx = TurnContext(endgame = false, myMovesLeft = 99, opponentMovesAfterMe = 1, poolSize = 18)
        )
        assertTrue(
            "O harfi LOŞ'u bitiren (0,2)'ye konmalı: ${plan.placements}",
            plan.placements.any { it.cell == CellPos(0, 2) && it.letter == 'O' }
        )
    }

    @Test
    fun avoidsLeavingOneEmptyCrossIntersectionGiftForOpponent() {
        // Eşit anlık puanda rakibe 1-boşluklu aktif kesişim bırakan hücre yerine 2-boşluklu yuva bırakan hücre seçilmeli.
        val kinds = listOf(
            listOf(CellKind.CLUE, CellKind.FILLED, CellKind.EMPTY, CellKind.EMPTY, CellKind.CLUE, CellKind.CLUE, CellKind.CLUE),
            listOf(CellKind.CLUE, CellKind.CLUE, CellKind.CLUE, CellKind.EMPTY, CellKind.CLUE, CellKind.CLUE, CellKind.CLUE),
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY, CellKind.CLUE, CellKind.CLUE, CellKind.CLUE),
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY),
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY)
        )
        val top = WordSlot(
            Dir.ACROSS, CellPos(0, 0), Rect(0, 0, 10, 10),
            listOf(CellPos(0, 1), CellPos(0, 2), CellPos(0, 3))
        )
        val crossRight = WordSlot(
            Dir.DOWN, CellPos(0, 3), Rect(30, 0, 40, 10),
            listOf(CellPos(0, 3), CellPos(1, 3), CellPos(2, 3))
        )
        val bottom = WordSlot(
            Dir.ACROSS, CellPos(2, 0), Rect(0, 20, 10, 30),
            listOf(CellPos(2, 1), CellPos(2, 2), CellPos(2, 3))
        )
        val pad1 = WordSlot(
            Dir.ACROSS, CellPos(3, 0), Rect(0, 30, 10, 40),
            (1..6).map { CellPos(3, it) }
        )
        val pad2 = WordSlot(
            Dir.ACROSS, CellPos(4, 0), Rect(0, 40, 10, 50),
            (1..6).map { CellPos(4, it) }
        )
        val board = simpleBoard(5, 7, kinds, listOf(top, crossRight, bottom, pad1, pad2))
        val st = GameState(board)
        st.known[CellPos(0, 1)] = 'E'
        // top: (0,2)=M koyunca sadece (0,3)=R kalır (1 boşluk + aktif crossRight kesişimi!).
        // bottom: (2,1)=M koyunca (2,2)=A ve (2,3)=R kalır (2 boşluk -> çok daha az tehlike).
        st.cands[top] = listOf(Candidate("EMR", 1.0, fromDb = true))
        st.cands[crossRight] = listOf(Candidate("RİR", 1.0, fromDb = true))
        st.cands[bottom] = listOf(Candidate("MAR", 1.0, fromDb = true))
        st.cands[pad1] = listOf(Candidate("BCDFGH", 1.0, fromDb = true))
        st.cands[pad2] = listOf(Candidate("JKNPST", 1.0, fromDb = true))

        val plan = Planner(st).plan(
            rack = listOf('M'),
            ctx = TurnContext(endgame = false, myMovesLeft = 99, opponentMovesAfterMe = 1, poolSize = 20)
        )
        assertFalse(plan.pass)
        assertEquals(1, plan.placements.size)
        assertEquals(CellPos(2, 1), plan.placements[0].cell)
    }

    @Test
    fun endgameSolvesWithSingleUncertainCellViaOpponentWildcardOrTwoBranchExpectimax() {
        // S2 M#3 A#22 benzeri: 4 boş hücre; 3'ü kesin (DB), 1 hücrede (1,2) iki eşit güçlü aday ('Z' vs 'D').
        // Durum B (2-dal Expectimax): raf=['A','B'] ise (1,2)'ye dokunmayan hamleleri 2 dalda ortak çözer.
        val kinds = listOf(
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY),
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY)
        )
        val top = WordSlot(Dir.ACROSS, CellPos(0, 0), Rect(0, 0, 10, 10), listOf(CellPos(0, 1), CellPos(0, 2)))
        val bot = WordSlot(Dir.ACROSS, CellPos(1, 0), Rect(0, 10, 10, 20), listOf(CellPos(1, 1), CellPos(1, 2)))
        val board = simpleBoard(2, 3, kinds, listOf(top, bot))

        val st2Branch = GameState(board)
        st2Branch.cands[top] = listOf(Candidate("AB", 1.0, fromDb = true))
        st2Branch.cands[bot] = listOf(
            Candidate("CZ", 0.52, fromDb = true),
            Candidate("CD", 0.48, fromDb = true)
        )
        val valid = setOf("AB", "CZ", "CD")
        val plan2Branch = Planner(st2Branch, isDictWord = { it in valid }, hasDictMatch = { true }).plan(
            rack = listOf('A', 'B'),
            ctx = TurnContext(
                endgame = true, myMovesLeft = 1, opponentMovesAfterMe = 1,
                myScore = 20, oppScore = 20, poolSize = 0, oppRackSize = 6,
                seq = listOf(true, false), oppHeld = 2
            )
        )
        assertTrue(
            "2-dal Expectimax kesin hesap üretmeli: ${plan2Branch.lines}",
            plan2Branch.lines.any { it.startsWith("SON4 KESİN HESAP") }
        )

        // Durum A (rakip wildcard '*'): (1,1) dolu ('C'), sadece (1,2) belirsiz (aday yok), diğer hücreler rafı karşılıyor.
        val kindsWild = listOf(
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY),
            listOf(CellKind.CLUE, CellKind.FILLED, CellKind.EMPTY)
        )
        val boardWild = simpleBoard(2, 3, kindsWild, listOf(top, bot))
        val stWild = GameState(boardWild).apply { known[CellPos(1, 1)] = 'C' }
        stWild.cands[top] = listOf(Candidate("AB", 1.0, fromDb = true))
        stWild.cands[bot] = emptyList()
        val planWild = Planner(stWild, isDictWord = { it in valid }, hasDictMatch = { true }).plan(
            rack = listOf('A', 'B'),
            ctx = TurnContext(
                endgame = true, myMovesLeft = 1, opponentMovesAfterMe = 1,
                myScore = 20, oppScore = 20, poolSize = 0, oppRackSize = 6,
                seq = listOf(true, false), oppHeld = 1
            )
        )
        assertTrue(
            "Rakip wildcard kesin hesap üretmeli: ${planWild.lines}",
            planWild.lines.any { it.startsWith("SON4 KESİN HESAP") && it.contains("rakip joker") }
        )
    }

    @Test
    fun normalPhaseDropsLowConfidenceMarginalTileWhenEvGainIsTiny() {
        // S3 M#1 A#1 benzeri: yüksek güvenli kesin hamleler (A, B, C) yanında tek %56'lık
        // düşük güvenli ve çok küçük marjinal EV getiren taş (U, yuvayı bitirmiyor) bırakılmalı.
        val kinds = listOf(
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY),
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY, CellKind.CLUE),
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY),
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY),
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY),
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY),
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY)
        )
        val s1 =
            WordSlot(Dir.ACROSS, CellPos(0, 0), Rect(0, 0, 10, 10), listOf(CellPos(0, 1), CellPos(0, 2), CellPos(0, 3)))
        val s2 = WordSlot(Dir.ACROSS, CellPos(1, 0), Rect(0, 10, 10, 20), listOf(CellPos(1, 1), CellPos(1, 2)))
        val s3 =
            WordSlot(Dir.ACROSS, CellPos(2, 0), Rect(0, 20, 10, 30), listOf(CellPos(2, 1), CellPos(2, 2), CellPos(2, 3)))
        val s4 =
            WordSlot(Dir.ACROSS, CellPos(3, 0), Rect(0, 30, 10, 40), listOf(CellPos(3, 1), CellPos(3, 2), CellPos(3, 3)))
        val s5 =
            WordSlot(Dir.ACROSS, CellPos(4, 0), Rect(0, 40, 10, 50), listOf(CellPos(4, 1), CellPos(4, 2), CellPos(4, 3)))
        val s6 =
            WordSlot(Dir.ACROSS, CellPos(5, 0), Rect(0, 50, 10, 60), listOf(CellPos(5, 1), CellPos(5, 2), CellPos(5, 3)))
        val s7 =
            WordSlot(Dir.ACROSS, CellPos(6, 0), Rect(0, 60, 10, 70), listOf(CellPos(6, 1), CellPos(6, 2), CellPos(6, 3)))
        val board = simpleBoard(7, 4, kinds, listOf(s1, s2, s3, s4, s5, s6, s7))
        val st = GameState(board)
        st.cands[s1] = listOf(Candidate("ABC", 1.0, fromDb = true))
        st.cands[s2] = listOf(Candidate("UX", 0.56, fromDb = true), Candidate("KX", 0.44, fromDb = true))
        st.cands[s3] = listOf(Candidate("EFG", 1.0, fromDb = true))
        st.cands[s4] = listOf(Candidate("HİM", 1.0, fromDb = true))
        st.cands[s5] = listOf(Candidate("NOP", 1.0, fromDb = true))
        st.cands[s6] = listOf(Candidate("RST", 1.0, fromDb = true))
        st.cands[s7] = listOf(Candidate("VYZ", 1.0, fromDb = true))
        val valid = setOf("ABC", "UX", "KX", "EFG", "HİM", "NOP", "RST", "VYZ")
        val plan = Planner(st, isDictWord = { it in valid }, hasDictMatch = { true }).plan(
            rack = listOf('A', 'B', 'C', 'U', 'Q', 'Q'),
            ctx = TurnContext(endgame = false, myMovesLeft = 99, opponentMovesAfterMe = 1, poolSize = 20)
        )
        assertFalse("Düşük güvenli marjinal U bırakılmalı: ${plan.placements}", plan.placements.any { it.letter == 'U' })
        assertTrue(plan.placements.any { it.letter == 'A' })
    }

    @Test
    fun stratifiedBeamSearchDoesNotStarveTwoTilePlusSinglesAgainstThreeTileSeed() {
        // S2 M#4 A#17 senaryosu: 3 harfli NİŞ tohumu + 3 tekil harf (EV daha düşük / daha riskli)
        // karşısında, 2 harfli AŞ + 1 harfli İ + 1 harfli AİT tohumu + diğerleri ara katmanlarda
        // elenmeden son katmanda yarışabilmeli ve daha yüksek EV'li tam-raf planını seçebilmelidir.
        val kinds = listOf(
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY),
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY, CellKind.CLUE),
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY),
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY),
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY),
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY)
        )
        // s1 (3 boş): NİŞ -> bitirir (+3 bitir, +3 harf = 6p)
        val s1 =
            WordSlot(Dir.ACROSS, CellPos(0, 0), Rect(0, 0, 10, 10), listOf(CellPos(0, 1), CellPos(0, 2), CellPos(0, 3)))
        // s2 (2 boş): AŞ -> bitirir (+2 bitir, +2 harf = 4p)
        val s2 = WordSlot(Dir.ACROSS, CellPos(1, 0), Rect(0, 10, 10, 20), listOf(CellPos(1, 1), CellPos(1, 2)))
        // s3 (2 boş, (2,1) dolu 'X'): Xİ -> bitirir (+1 bitir, +1 harf = 2p)
        val s3 = WordSlot(Dir.ACROSS, CellPos(2, 0), Rect(0, 20, 10, 30), listOf(CellPos(2, 1), CellPos(2, 2)))
        // s4 (2 boş, (3,1) dolu 'Y'): YA -> bitirir (+1 bitir, +1 harf = 2p)
        val s4 = WordSlot(Dir.ACROSS, CellPos(3, 0), Rect(0, 30, 10, 40), listOf(CellPos(3, 1), CellPos(3, 2)))
        // s5 (2 boş, (4,1) dolu 'Z'): ZD -> bitirir (+1 bitir, +1 harf = 2p)
        val s5 = WordSlot(Dir.ACROSS, CellPos(4, 0), Rect(0, 40, 10, 50), listOf(CellPos(4, 1), CellPos(4, 2)))
        // s6 (3 boş): NKL -> sadece 1 harf (K) konursa bitmez (+1p), ama s2+s3+s4+s5 = 4+2+2+2 = 10p!
        // s1(3h)+s3(1h)+s4(1h)+s6(1h) = 6+2+2+1 = 11p vs s2(2h)+s3(1h)+s4(1h)+s5(1h)+...
        // Burada s2+s3+s4+s5 + bir tekil D/A = toplam 4 kelime bitirir (5 harf + 5 bitir = 10p) vs s1(3h) + tekiller (daha az bitirme)!
        val s6 =
            WordSlot(Dir.ACROSS, CellPos(5, 0), Rect(0, 50, 10, 60), listOf(CellPos(5, 1), CellPos(5, 2), CellPos(5, 3)))
        val board = simpleBoard(6, 4, kinds, listOf(s1, s2, s3, s4, s5, s6))
        val st = GameState(board).apply {
            known[CellPos(2, 1)] = 'X'
            known[CellPos(3, 1)] = 'Y'
            known[CellPos(4, 1)] = 'Z'
        }
        st.cands[s1] = listOf(Candidate("NİŞ", 1.0, fromDb = true))
        st.cands[s2] = listOf(Candidate("AŞ", 1.0, fromDb = true))
        st.cands[s3] = listOf(Candidate("Xİ", 1.0, fromDb = true))
        st.cands[s4] = listOf(Candidate("YA", 1.0, fromDb = true))
        st.cands[s5] = listOf(Candidate("ZD", 1.0, fromDb = true))
        st.cands[s6] = listOf(Candidate("NKL", 1.0, fromDb = true))
        val valid = setOf("NİŞ", "AŞ", "Xİ", "YA", "ZD", "NKL")
        // Raf: A, Ş, İ, A, D, N -> 6 harfle:
        // Yol A (s1 tohum): N,İ,Ş (s1 biter=6p) + A(s4 biter=2p) + D(s5 biter=2p) + A(boş=0, konamaz!)
        // Yol B (s2 tohum): A,Ş (s2 biter=4p) + İ(s3 biter=2p) + A(s4 biter=2p) + D(s5 biter=2p) + N(s6=1p) = 6h + 5 bitir + 6 bonus = 17p!
        val plan = Planner(st, isDictWord = { it in valid }, hasDictMatch = { true }).plan(
            rack = listOf('A', 'Ş', 'İ', 'A', 'D', 'N'),
            ctx = TurnContext(endgame = false, myMovesLeft = 99, opponentMovesAfterMe = 1, poolSize = 20)
        )
        assertEquals(6, plan.placements.size)
        assertTrue("Katmanlı beam AŞ+Xİ+YA+ZD+N sinerjisini seçmeli: EV=${plan.expectedValue}", plan.expectedValue >= 16.0)
    }

    @Test
    fun crossWordDictionaryValidationLiftsUnsolvedSlotAndDetectsDoubleTrap() {
        // M#3 A#13 FES regresyonu: kelimesiz yuvanın hücreleri (F dolu, E/S dikeyden güçlü)
        // sözlükteki "FES" kelimesini oluşturuyorsa planlayıcı bunu >= %94 güvenle oynamalı.
        val kinds = listOf(
            listOf(CellKind.CLUE, CellKind.CLUE, CellKind.CLUE, CellKind.CLUE),
            listOf(CellKind.CLUE, CellKind.FILLED, CellKind.EMPTY, CellKind.EMPTY),
            listOf(CellKind.CLUE, CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY)
        )
        val acrossUnsolved = WordSlot(
            Dir.ACROSS, CellPos(1, 0), Rect(0, 10, 10, 20),
            listOf(CellPos(1, 1), CellPos(1, 2), CellPos(1, 3))
        )
        val downE = WordSlot(Dir.DOWN, CellPos(0, 2), Rect(20, 0, 30, 10), listOf(CellPos(1, 2), CellPos(2, 2)))
        val downS = WordSlot(Dir.DOWN, CellPos(0, 3), Rect(30, 0, 40, 10), listOf(CellPos(1, 3), CellPos(2, 3)))
        val board = simpleBoard(3, 4, kinds, listOf(acrossUnsolved, downE, downS))
        val st = GameState(board).apply {
            known[CellPos(1, 1)] = 'F'
        }
        // Dikey adaylar tek-yön (db=false) olduğu için normalde 0.72 tavanında kalırdı; "FES" doğrulamalı.
        st.cands[downE] = listOf(Candidate("EL", 1.0, fromDb = false))
        st.cands[downS] = listOf(Candidate("SU", 1.0, fromDb = false))
        val dict = setOf("FES", "EL", "SU")

        val plan = Planner(st, isDictWord = { it in dict }, hasDictMatch = { true }).plan(
            rack = listOf('E', 'S'),
            ctx = TurnContext(endgame = false, myMovesLeft = 99, opponentMovesAfterMe = 1, poolSize = 10)
        )
        assertEquals(2, plan.placements.size)
        assertTrue(plan.placements.all { it.p >= 0.94 })

        val doubleTrapMul = PlannerLocalSearch.slotThreatMultiplier(
            st, acrossUnsolved, listOf(CellPos(1, 2)), setOf(CellPos(2, 2)), 0.50
        )
        assertEquals(1.95, doubleTrapMul, 1e-6)
    }

    @Test
    fun comboSeedsAndSingleUncertainPreEndgameWorkCleanly() {
        // 2-slot combo seed + Plan risk alanları
        val kinds = listOf(
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY),
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY)
        )
        val s1 = WordSlot(Dir.ACROSS, CellPos(0, 0), Rect(0, 0, 10, 10), listOf(CellPos(0, 1), CellPos(0, 2)))
        val s2 = WordSlot(Dir.ACROSS, CellPos(1, 0), Rect(0, 10, 10, 20), listOf(CellPos(1, 1), CellPos(1, 2)))
        val board = simpleBoard(2, 3, kinds, listOf(s1, s2))
        val st = GameState(board)
        st.cands[s1] = listOf(Candidate("EL", 1.0, fromDb = true))
        st.cands[s2] = listOf(Candidate("AL", 1.0, fromDb = true))

        val plan = Planner(st).plan(
            rack = listOf('E', 'L', 'A', 'L'),
            ctx = TurnContext(endgame = false, myMovesLeft = 99, opponentMovesAfterMe = 1, poolSize = 4)
        )
        assertEquals(4, plan.placements.size)
        assertTrue(plan.riskBefore >= 0.0)
        assertTrue(plan.riskMul > 0.0)

        // 13 boş hücre, torbada 1 harf (PreEndgame) ve 1 belirsiz hücre (2-dal %50/%50)
        val e13 = (0 until 13).map { CellPos(0, it) }
        val preGuess = e13.drop(1).associateWith { 'A' }
        val preGuessP = e13.drop(1).associateWith { 1.0 }
        val baseDist = mapOf(e13[0] to mapOf('E' to 0.55, 'İ' to 0.45)) +
            e13.drop(1).associateWith { mapOf('A' to 1.0) }
        val sm = intArrayOf((1 shl 13) - 1)
        val sl = intArrayOf(13)
        val prePlan = PlannerLocalSearch.solveSingleUncertainPreEndgame(
            PlannerLocalSearch.SingleUncertainInput(
                empties = e13,
                guess = preGuess,
                guessP = preGuessP,
                baseDist = baseDist,
                rack = listOf('A', 'A', 'A', 'A', 'A', 'A'),
                ctx = TurnContext(endgame = false, myMovesLeft = 99, opponentMovesAfterMe = 1, poolSize = 7, wentFirst = false),
                cfg = PlannerConfig()
            ) { arr, _, _, _ ->
                PlannerLocalSearch.ExactDataRef(arr, sm, sl, mapOf('A' to 6))
            },
            bagAfterOpp = 1
        )
        assertTrue("Tek belirsiz hücreli Ön-Son4 çözüm üretmeli", prePlan != null)
        assertTrue(prePlan!!.lines.first().contains("2-dal"))
    }

    @Test
    fun fairSplitCapsOpponentDrawRiskToOppReserveOnly() {
        val kinds = listOf(
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY),
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY),
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY)
        )
        val s1 = WordSlot(Dir.ACROSS, CellPos(0, 0), Rect(0, 0, 10, 10), (1..6).map { CellPos(0, it) })
        val s2 = WordSlot(Dir.ACROSS, CellPos(1, 0), Rect(0, 10, 10, 20), (1..6).map { CellPos(1, it) })
        val s3 = WordSlot(Dir.ACROSS, CellPos(2, 0), Rect(0, 20, 10, 30), (1..6).map { CellPos(2, it) })
        val board = simpleBoard(3, 7, kinds, listOf(s1, s2, s3))
        val st = GameState(board)
        st.cands[s1] = listOf(Candidate("KARATE", 1.0, fromDb = true))
        st.cands[s2] = listOf(Candidate("ARAKAT", 1.0, fromDb = true))
        st.cands[s3] = listOf(Candidate("TERAKA", 1.0, fromDb = true))

        val pSplit = Planner(st).plan(
            rack = listOf('K', 'A', 'R', 'A', 'T', 'E'),
            ctx = TurnContext(
                endgame = false, myMovesLeft = 99, opponentMovesAfterMe = 1,
                poolSize = 3, oppRackSize = 4, oppHeld = 4,
                myReserve = 3, oppReserve = 0, fairSplitActive = true
            )
        )
        // Rakip elinde 4 harf (rezervi 0) varken 6 harflik yuvayı bitiremez veya 6'lı bonus alamaz -> riskBefore çok düşük olmalı
        assertTrue("Adil bölüşümde rakip riski düşük olmalı, geldi=${pSplit.riskBefore}", pSplit.riskBefore < 1.0)
    }
}
