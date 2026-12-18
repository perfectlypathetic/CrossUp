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

class InferenceAndStateTest {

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
    fun turkishLetterFittingHandlesDiacritics() {
        assertEquals('O', trBase('Ö'))
        assertEquals('I', trBase('İ'))
        assertEquals('S', trBase('Ş'))
        assertTrue(boardLetterFits('O', 'Ö'))
        assertTrue(boardLetterFits('Ö', 'O'))
        assertTrue(boardLetterFits('I', 'İ'))
        assertFalse(boardLetterFits('A', 'E'))
    }

    @Test
    fun inferenceIntersectsCrossingSlots() {
        // 3x3 tahta:
        // Satır 0: (0,0) CLUE, (0,1) EMPTY, (0,2) EMPTY  -> ACROSS: "EV" veya "EL"
        // Sütun 2: (0,2) EMPTY, (1,2) EMPTY              -> DOWN:   "LA"
        // Kesişim (0,2) zorunlu olarak 'L', dolayısıyla ACROSS "EL" olur ve (0,1) = 'E'.
        val kinds = listOf(
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY),
            listOf(CellKind.CLUE, CellKind.CLUE, CellKind.EMPTY)
        )
        val across = WordSlot(Dir.ACROSS, CellPos(0, 0), Rect(0, 0, 10, 10), listOf(CellPos(0, 1), CellPos(0, 2)))
        val down = WordSlot(Dir.DOWN, CellPos(0, 1), Rect(10, 0, 20, 10), listOf(CellPos(0, 2), CellPos(1, 2)))
        val board = simpleBoard(2, 3, kinds, listOf(across, down))

        val st = GameState(board)
        st.cands[across] = listOf(Candidate("EV", 1.0, fromDb = true), Candidate("EL", 1.0, fromDb = true))
        st.cands[down] = listOf(Candidate("LA", 1.0, fromDb = true))

        val inf = Inference(st)
        val refined = inf.refine(st.known)
        assertEquals(listOf("EL"), refined[across]?.map { it.word })

        val dist02 = inf.cellDist(CellPos(0, 2), refined)
        assertEquals(1.0, dist02['L'] ?: 0.0, 1e-6)
        val dist12 = inf.cellDist(CellPos(1, 2), refined)
        assertEquals(1.0, dist12['A'] ?: 0.0, 1e-6)
    }

    @Test
    fun noteBookPrunesFilledAndOutOfBoundsCells() {
        val kinds = listOf(
            listOf(CellKind.EMPTY, CellKind.FILLED)
        )
        val board = simpleBoard(1, 2, kinds, emptyList())
        val nb = NoteBook()
        nb.put(CellPos(0, 0), 'A')
        nb.put(CellPos(0, 1), 'B')
        nb.put(CellPos(5, 5), 'C')

        val removed = nb.prune(board)
        assertEquals(2, removed)
        assertEquals(1, nb.size)
        assertEquals('A', nb.get(CellPos(0, 0)))
    }

    @Test
    fun turnTrackerTracksEndgameSequence() {
        val tt = TurnTracker()
        assertFalse(tt.endgame)

        tt.start(meFirst = false) // R, B, R, B
        assertTrue(tt.endgame)
        assertFalse(tt.nextIsMine)
        assertEquals(2, tt.myTurnsLeft)
        assertEquals(listOf(true, false, true), tt.seqFromMyNext)
        assertEquals(1, tt.oppAfterNextMine)

        assertTrue(tt.advance()) // şimdi sıra bende (idx=1)
        assertTrue(tt.nextIsMine)
        assertTrue(tt.advance()) // idx=2
        assertTrue(tt.advance()) // idx=3
        assertTrue(tt.advance()) // idx=4 -> bitti
        assertTrue(tt.finished)
        assertFalse(tt.advance())

        tt.reset()
        assertFalse(tt.endgame)
    }

    @Test
    fun forbiddenLettersEliminateCandidatesAndBlockPlacement() {
        val kinds = listOf(
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY)
        )
        val across = WordSlot(Dir.ACROSS, CellPos(0, 0), Rect(0, 0, 10, 10), listOf(CellPos(0, 1), CellPos(0, 2)))
        val board = simpleBoard(1, 3, kinds, listOf(across))

        val st = GameState(board)
        st.cands[across] = listOf(
            Candidate("EV", 1.0, fromDb = true),
            Candidate("EL", 1.0, fromDb = true)
        )
        st.forbidden[CellPos(0, 2)] = setOf('V')

        val inf = Inference(st)
        val refined = inf.refine(st.known)
        assertEquals(listOf("EL"), refined[across]?.map { it.word })

        val dist02 = inf.cellDist(CellPos(0, 2), refined)
        assertEquals(0.0, dist02['V'] ?: 0.0, 1e-6)
        assertEquals(1.0, dist02['L'] ?: 0.0, 1e-6)

        // Tüm adaylar yasaklıysa Planner yasaklı harfi (son el raf elemesiyle bile) koymamalı.
        val st2 = GameState(board)
        st2.cands[across] = listOf(Candidate("EV", 1.0, fromDb = true))
        st2.cellNotes[CellPos(0, 2)] = 'V'
        st2.forbidden[CellPos(0, 2)] = setOf('V')

        val plan = Planner(st2).plan(
            listOf('E', 'V'),
            TurnContext(endgame = false, myMovesLeft = 99, opponentMovesAfterMe = 0, poolSize = 0, oppHeld = 0)
        )
        assertTrue(plan.placements.none { it.cell == CellPos(0, 2) && it.letter == 'V' })
    }

    @Test
    fun softBeliefPropagationBoostsAgreeingUntrustedTdkSlotsWithoutZeroing() {
        // İki güvenilmez (TDK) yuva (0,2)'de kesişiyor:
        // ACROSS: "EL" (0.4), "EV" (0.6) -> pos1: L=%40, V=%60
        // DOWN:   "LA" (0.5), "LE" (0.5) -> pos0: L=%100
        // Hard pruning güvenilmez yuvaları budamaz, ancak Soft BP "EL"'yi "EV"'nin üzerine çıkarmalı.
        val kinds = listOf(
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY),
            listOf(CellKind.CLUE, CellKind.CLUE, CellKind.EMPTY)
        )
        val across = WordSlot(Dir.ACROSS, CellPos(0, 0), Rect(0, 0, 10, 10), listOf(CellPos(0, 1), CellPos(0, 2)))
        val down = WordSlot(Dir.DOWN, CellPos(0, 1), Rect(10, 0, 20, 10), listOf(CellPos(0, 2), CellPos(1, 2)))
        val board = simpleBoard(2, 3, kinds, listOf(across, down))

        val st = GameState(board)
        st.cands[across] = listOf(Candidate("EL", 0.4, fromDb = false), Candidate("EV", 0.6, fromDb = false))
        st.cands[down] = listOf(Candidate("LA", 0.5, fromDb = false), Candidate("LE", 0.5, fromDb = false))

        val inf = Inference(st)
        val refined = inf.refine(st.known)
        val acrossList = refined[across].orEmpty()
        assertEquals(2, acrossList.size) // sıfırlama yok
        val wEl = acrossList.first { it.word == "EL" }.weight
        val wEv = acrossList.first { it.word == "EV" }.weight
        assertTrue("Soft BP 'EL' ağırlığını 'EV' üzerine çıkarmalı: EL=$wEl EV=$wEv", wEl > wEv * 2.0)
    }

    @Test
    fun softBpRescalingDoesNotPromoteUntrustedSlotToTrusted() {
        // Güçlendirilmiş TDK adayları (weight > 1.0) fromDb=false / fromNote=false ise
        // hala güvenilmez kalmalı ve tek yuva tavanını (0.72) aşmamalı.
        val kinds = listOf(
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY),
            listOf(CellKind.CLUE, CellKind.CLUE, CellKind.EMPTY)
        )
        val across = WordSlot(Dir.ACROSS, CellPos(0, 0), Rect(0, 0, 10, 10), listOf(CellPos(0, 1), CellPos(0, 2)))
        val down = WordSlot(Dir.DOWN, CellPos(0, 1), Rect(10, 0, 20, 10), listOf(CellPos(0, 2), CellPos(1, 2)))
        val board = simpleBoard(2, 3, kinds, listOf(across, down))

        val st = GameState(board)
        st.cands[across] = listOf(Candidate("EL", 0.5, fromDb = false), Candidate("EV", 0.5, fromDb = false))
        st.cands[down] = listOf(Candidate("LA", 0.5, fromDb = false), Candidate("LE", 0.5, fromDb = false))

        val inf = Inference(st)
        val refined = inf.refine(st.known)
        // (0,1) sadece across'ta yer alıyor (tek yuva) -> 0.72 tavanı korunmalı
        val dist01 = inf.cellDist(CellPos(0, 1), refined)
        val maxP = dist01.values.maxOrNull() ?: 0.0
        assertTrue("Güvenilmez tek yuva tavanı aşmamalı (maxP=$maxP)", maxP <= 0.73)
    }

    @Test
    fun heavilyConflictingUntrustedSlotsDoNotProduceFullConfidenceOnIntersection() {
        // M#5 A#23 (8,6) senaryosu: iki TDK yuvası da başka hücrelerde güvenilir DB yuvalarla
        // çeliştiği için slotConf < 0.35'e düşer; kesişimlerinde tesadüfen aynı harfi ('M')
        // önerseler bile %100 kesinlik üretmemelidir.
        val kinds = listOf(
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY),
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.CLUE, CellKind.EMPTY),
            listOf(CellKind.CLUE, CellKind.CLUE, CellKind.CLUE, CellKind.EMPTY)
        )
        val dbTop = WordSlot(
            Dir.ACROSS, CellPos(0, 0), Rect(0, 0, 10, 10), listOf(CellPos(0, 1), CellPos(0, 2), CellPos(0, 3))
        )
        val dbLeft = WordSlot(Dir.DOWN, CellPos(0, 0), Rect(0, 0, 10, 10), listOf(CellPos(1, 1)))
        val tdkAcross = WordSlot(
            Dir.ACROSS, CellPos(1, 0), Rect(0, 10, 10, 20), listOf(CellPos(1, 1), CellPos(1, 3))
        )
        val tdkDown = WordSlot(
            Dir.DOWN, CellPos(0, 2), Rect(20, 0, 30, 10), listOf(CellPos(0, 3), CellPos(1, 3), CellPos(2, 3))
        )
        val board = simpleBoard(3, 4, kinds, listOf(dbTop, dbLeft, tdkAcross, tdkDown))

        val st = GameState(board)
        st.cands[dbTop] = listOf(Candidate("AAA", 1.0, fromDb = true))
        st.cands[dbLeft] = listOf(Candidate("Z", 1.0, fromDb = true))
        // tdkAcross (1,1)'de dbLeft(Z) ile çelişiyor, (1,3)'te 'M' öneriyor
        st.cands[tdkAcross] = listOf(Candidate("XM", 1.0, fromDb = false))
        // tdkDown (0,3)'te dbTop(A) ile çelişiyor, (1,3)'te 'M' öneriyor
        st.cands[tdkDown] = listOf(Candidate("KML", 1.0, fromDb = false))

        val inf = Inference(st)
        val refined = inf.refine(st.known)
        val dist13 = inf.cellDist(CellPos(1, 3), refined)
        val pM = dist13['M'] ?: 0.0
        assertTrue("Çelişkili güvenilmez yuvaların kesişimi düşük güven üretmeli: pM=$pM", pM < 0.35)
    }

    @Test
    fun candidateWithFromNoteIsTreatedAsTrusted() {
        val kinds = listOf(
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY)
        )
        val across = WordSlot(Dir.ACROSS, CellPos(0, 0), Rect(0, 0, 10, 10), listOf(CellPos(0, 1), CellPos(0, 2)))
        val board = simpleBoard(1, 3, kinds, listOf(across))

        val st = GameState(board)
        st.cands[across] = listOf(Candidate("EL", 3.0, fromDb = false, fromNote = true))

        val inf = Inference(st)
        val refined = inf.refine(st.known)
        val dist01 = inf.cellDist(CellPos(0, 1), refined)
        assertEquals(1.0, dist01['E'] ?: 0.0, 1e-6)
    }

    @Test
    fun untrustedConflictingWinnerIsCappedAt58Percent() {
        // M#10 A#19 (7,3) O:96% ve M#9 A#10 (2,4) K:72% regresyonları:
        // Kesişen iki TDK yuvası çeliştiğinde güvenilmez kazanan %58'i aşmamalı;
        // çelişen TDK yuvasının diğer hücredeki tek-yuva tahmini de %58 tavanına çekilmeli.
        val kinds = listOf(
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY),
            listOf(CellKind.CLUE, CellKind.CLUE, CellKind.EMPTY, CellKind.CLUE)
        )
        val across = WordSlot(
            Dir.ACROSS, CellPos(0, 0), Rect(0, 0, 10, 10),
            listOf(CellPos(0, 1), CellPos(0, 2), CellPos(0, 3))
        )
        val down = WordSlot(
            Dir.DOWN, CellPos(0, 2), Rect(20, 0, 30, 10),
            listOf(CellPos(0, 2), CellPos(1, 2))
        )
        val board = simpleBoard(2, 4, kinds, listOf(across, down))
        val st = GameState(board)
        st.cands[across] = listOf(Candidate("KÖL", 1.0, fromDb = false))
        st.cands[down] = listOf(Candidate("AL", 0.5, fromDb = false), Candidate("AT", 0.5, fromDb = false))

        val inf = Inference(st)
        val refined = inf.refine(st.known)
        val pConflictCell = inf.cellDist(CellPos(0, 2), refined)['Ö'] ?: 0.0
        val pOtherCell = inf.cellDist(CellPos(0, 1), refined)['K'] ?: 0.0
        assertTrue("Çelişkili güvenilmez kazanan <= 0.58 olmalı, got $pConflictCell", pConflictCell <= 0.581)
        assertTrue("Çelişkili yuvanın diğer hücresi <= 0.58 olmalı, got $pOtherCell", pOtherCell <= 0.581)
    }

    @Test
    fun findDbConflictSlotsIsolatesBadDbEntryConflictingWithTwoNeighbors() {
        // M#8 A#4 (MOZOLE vs MEZE + B) regresyonu: 2 komşu DB yuvasıyla çelişen hatalı DB kaydını izole etmeli.
        val kinds = listOf(
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY),
            listOf(CellKind.CLUE, CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY)
        )
        val badAcross = WordSlot(
            Dir.ACROSS, CellPos(0, 0), Rect(0, 0, 10, 10),
            listOf(CellPos(0, 1), CellPos(0, 2), CellPos(0, 3))
        )
        val goodDown1 = WordSlot(Dir.DOWN, CellPos(0, 2), Rect(20, 0, 30, 10), listOf(CellPos(0, 2), CellPos(1, 2)))
        val goodDown2 = WordSlot(Dir.DOWN, CellPos(0, 3), Rect(30, 0, 40, 10), listOf(CellPos(0, 3), CellPos(1, 3)))
        val board = simpleBoard(2, 4, kinds, listOf(badAcross, goodDown1, goodDown2))
        val st = GameState(board)
        st.cands[badAcross] = listOf(Candidate("MOZ", 1.0, fromDb = true))
        st.cands[goodDown1] = listOf(Candidate("ÜZ", 1.0, fromDb = true))
        st.cands[goodDown2] = listOf(Candidate("BE", 1.0, fromDb = true))

        val conflicts = Inference(st).findDbConflictSlots(st.cands)
        assertEquals(setOf(badAcross), conflicts)
    }

    @Test
    fun dbCorroboratedUntrustedSlotBeatsUncorroboratedRivalAboveSixtyFivePercent() {
        // Maç 6 A#1 (BUKET vs EVAZE + düşük güvenli ikon SOLO) regresyonu:
        // 2 DB yuvasıyla (PB ve STOPER) doğrulanan güvenilmez BUKET yuvası,
        // doğrulamasız EVAZE ve düşük güvenli ikon adayı SOLO karşısında >= %65 güven üretmelidir.
        val kinds = listOf(
            listOf(CellKind.CLUE, CellKind.CLUE, CellKind.EMPTY, CellKind.CLUE),
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY),
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY),
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY),
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY)
        )
        val downBuket = WordSlot(
            Dir.DOWN, CellPos(0, 2), Rect(20, 0, 30, 10),
            listOf(CellPos(1, 2), CellPos(2, 2), CellPos(3, 2), CellPos(4, 2))
        )
        val acrossPb = WordSlot(
            Dir.ACROSS, CellPos(1, 0), Rect(0, 10, 10, 20),
            listOf(CellPos(1, 1), CellPos(1, 2))
        )
        val acrossEvaze = WordSlot(
            Dir.ACROSS, CellPos(2, 0), Rect(0, 20, 10, 30),
            listOf(CellPos(2, 1), CellPos(2, 2), CellPos(2, 3))
        )
        val acrossSolo = WordSlot(
            Dir.ACROSS, CellPos(3, 0), Rect(0, 30, 10, 40),
            listOf(CellPos(3, 1), CellPos(3, 2), CellPos(3, 3))
        )
        val acrossStoper = WordSlot(
            Dir.ACROSS, CellPos(4, 0), Rect(0, 40, 10, 50),
            listOf(CellPos(4, 1), CellPos(4, 2))
        )

        val board = simpleBoard(5, 4, kinds, listOf(downBuket, acrossPb, acrossEvaze, acrossSolo, acrossStoper))
        val st = GameState(board)
        st.cands[downBuket] = listOf(Candidate("BKET", 1.0, fromDb = false))
        st.cands[acrossPb] = listOf(Candidate("PB", 1.0, fromDb = true))
        st.cands[acrossEvaze] = listOf(Candidate("EVA", 1.0, fromDb = false))
        st.cands[acrossSolo] = listOf(Candidate("OLO", 0.64, fromDb = false))
        st.cands[acrossStoper] = listOf(Candidate("ST", 1.0, fromDb = true))

        val inf = Inference(st)
        val refined = inf.refine(st.known)
        val distK = inf.cellDist(CellPos(2, 2), refined)['K'] ?: 0.0
        assertTrue("DB destekli BUKET kesişiminde K >= 0.65 olmalı, got $distK", distK >= 0.65)
    }

    @Test
    fun corroboratedSingleTdkSlotRisesFrom72ByAnchorCount() {
        val kinds = listOf(
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY),
            listOf(CellKind.CLUE, CellKind.CLUE, CellKind.CLUE, CellKind.EMPTY)
        )
        val across = WordSlot(
            Dir.ACROSS, CellPos(0, 0), Rect(0, 0, 10, 10),
            listOf(CellPos(0, 1), CellPos(0, 2), CellPos(0, 3))
        )
        val downCross = WordSlot(
            Dir.DOWN, CellPos(0, 3), Rect(30, 0, 40, 10),
            listOf(CellPos(0, 3), CellPos(1, 3))
        )
        val board0 = simpleBoard(2, 4, kinds, listOf(across))
        val st0 = GameState(board0)
        st0.cands[across] = listOf(Candidate("LOŞ", 1.0, fromDb = false))
        val inf0 = Inference(st0)
        val p0 = inf0.cellDist(CellPos(0, 2), inf0.refine(st0.known))['O'] ?: 0.0
        assertEquals(0.72, p0, 0.01)

        // 1 fiziksel dayanak (L dolu) -> 0.88
        val kinds1 = listOf(
            listOf(CellKind.CLUE, CellKind.FILLED, CellKind.EMPTY, CellKind.EMPTY),
            listOf(CellKind.CLUE, CellKind.CLUE, CellKind.CLUE, CellKind.EMPTY)
        )
        val st1 = GameState(simpleBoard(2, 4, kinds1, listOf(across)))
        st1.known[CellPos(0, 1)] = 'L'
        st1.cands[across] = listOf(Candidate("LOŞ", 1.0, fromDb = false))
        val inf1 = Inference(st1)
        val p1 = inf1.cellDist(CellPos(0, 2), inf1.refine(st1.known))['O'] ?: 0.0
        assertEquals(0.88, p1, 0.01)

        // 2 fiziksel dayanak (L ve Ş dolu -> LOŞ) -> 0.95
        val kinds2 = listOf(
            listOf(CellKind.CLUE, CellKind.FILLED, CellKind.EMPTY, CellKind.FILLED),
            listOf(CellKind.CLUE, CellKind.CLUE, CellKind.CLUE, CellKind.EMPTY)
        )
        val st2 = GameState(simpleBoard(2, 4, kinds2, listOf(across)))
        st2.known[CellPos(0, 1)] = 'L'
        st2.known[CellPos(0, 3)] = 'Ş'
        st2.cands[across] = listOf(Candidate("LOŞ", 1.0, fromDb = false))
        val inf2 = Inference(st2)
        val p2 = inf2.cellDist(CellPos(0, 2), inf2.refine(st2.known))['O'] ?: 0.0
        assertEquals(0.95, p2, 0.01)

        // 1 fiziksel + 1 çapraz onaylı dayanak (NEY: N dolu, Y dik DB yuvasıyla %100) -> 0.95
        val stCross = GameState(simpleBoard(2, 4, kinds1, listOf(across, downCross)))
        stCross.known[CellPos(0, 1)] = 'N'
        stCross.cands[across] = listOf(Candidate("NEY", 1.0, fromDb = false))
        stCross.cands[downCross] = listOf(Candidate("YÖ", 1.0, fromDb = true))
        val infCross = Inference(stCross)
        val pCross = infCross.cellDist(CellPos(0, 2), infCross.refine(stCross.known))['E'] ?: 0.0
        assertEquals(0.95, pCross, 0.01)
    }

    @Test
    fun clearLoserSlotInZeroOverlapConflictIsPenalizedOnOtherCells() {
        // S3 M#1 regresyonu: →(1,0)×4 (trusted veya yüksek güvenli) (1,3)'te ↓(0,3)×3 ile sıfır örtüşmeyle çelişiyor.
        // Kaybeden güvenilmez yuvanın diğer boş hücresi (2,3) %55'ten belirgin şekilde aşağı (%45 altı) düşmeli.
        val kinds = listOf(
            listOf(CellKind.CLUE, CellKind.CLUE, CellKind.CLUE, CellKind.CLUE),
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY),
            listOf(CellKind.CLUE, CellKind.CLUE, CellKind.CLUE, CellKind.EMPTY)
        )
        val acrossWin = WordSlot(
            Dir.ACROSS, CellPos(1, 0), Rect(0, 10, 10, 20),
            listOf(CellPos(1, 1), CellPos(1, 2), CellPos(1, 3))
        )
        val downLose = WordSlot(
            Dir.DOWN, CellPos(0, 3), Rect(30, 0, 40, 10),
            listOf(CellPos(1, 3), CellPos(2, 3))
        )
        val board = simpleBoard(3, 4, kinds, listOf(acrossWin, downLose))
        val st = GameState(board)
        st.cands[acrossWin] = listOf(Candidate("ANE", 1.0, fromDb = true))
        st.cands[downLose] = listOf(Candidate("UÜ", 1.0, fromDb = false))

        val inf = Inference(st)
        val refined = inf.refine(st.known)
        val pOtherCell = inf.cellDist(CellPos(2, 3), refined)['Ü'] ?: 0.0
        assertTrue("Kaybeden yuvanın diğer hücresi düşük güvene çekilmeli: got $pOtherCell", pOtherCell < 0.25)
    }

    @Test
    fun conflictedUntrustedIntersectionNeverProducesNearCertainty() {
        // M#10 A#50 (3,5) regresyonu: başka hücrede çelişkisi olan güvenilmez TDK yuvası (slotConf < 0.50),
        // başka bir güvenilmez yuvayla tesadüfen aynı harfte kesişse bile >= %90 kesinlik üretmemeli.
        val kinds = listOf(
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.EMPTY, CellKind.EMPTY),
            listOf(CellKind.CLUE, CellKind.EMPTY, CellKind.CLUE, CellKind.EMPTY),
            listOf(CellKind.CLUE, CellKind.CLUE, CellKind.CLUE, CellKind.EMPTY)
        )
        val dbRow0 =
            WordSlot(Dir.ACROSS, CellPos(0, 0), Rect(0, 0, 10, 10), listOf(CellPos(0, 1), CellPos(0, 2), CellPos(0, 3)))
        val brokenDown =
            WordSlot(Dir.DOWN, CellPos(0, 3), Rect(30, 0, 40, 10), listOf(CellPos(0, 3), CellPos(1, 3), CellPos(2, 3)))
        val iconAcross = WordSlot(Dir.ACROSS, CellPos(1, 0), Rect(0, 10, 10, 20), listOf(CellPos(1, 1), CellPos(1, 3)))
        val board = simpleBoard(3, 4, kinds, listOf(dbRow0, brokenDown, iconAcross))

        val st = GameState(board)
        st.cands[dbRow0] = listOf(Candidate("ZZZ", 1.0, fromDb = true))
        // brokenDown (0,3)'te 'Z' yerine 'X' diyor -> DB ile çelişkili (slotConf < 0.50), (1,3)'te 'A' diyor.
        st.cands[brokenDown] = listOf(Candidate("XAB", 1.0, fromDb = false))
        // iconAcross güvenilmez ve (1,3)'te 'A' öneriyor (diğer harfi 'T' de olabilir).
        st.cands[iconAcross] = listOf(Candidate("SA", 0.61, fromDb = false), Candidate("ST", 0.72, fromDb = false))

        val inf = Inference(st)
        val refined = inf.refine(st.known)
        val dist13 = inf.cellDist(CellPos(1, 3), refined)
        val pA = dist13['A'] ?: 0.0
        assertTrue("Çelişkili yuvayla kesişim >= %90 üretmemeli: got $pA", pA <= 0.75)
    }

    @Test
    fun softCorroboratedSixLetterUntrustedSlotSurvivesWeakTwoLetterConflictAboveSeventyPercent() {
        // M#5 A#22 (2,3) regresyonu: 3+ temiz çapraz yuvayla doğrulanan 6 harfli güvenilmez KANEPE,
        // doğrulamasız tek zayıf 2 harfli EZ (g<=0.60) ile çeliştiğinde >= %70 güvenle hayatta kalmalı.
        val kinds = List(3) { List(7) { CellKind.EMPTY } }
        val across6 = WordSlot(
            Dir.ACROSS, CellPos(1, 0), Rect(0, 10, 10, 20),
            listOf(CellPos(1, 1), CellPos(1, 2), CellPos(1, 3), CellPos(1, 4), CellPos(1, 5), CellPos(1, 6))
        )
        val weakDown = WordSlot(Dir.DOWN, CellPos(0, 2), Rect(20, 0, 30, 10), listOf(CellPos(1, 2), CellPos(2, 2)))
        val sup1 = WordSlot(Dir.DOWN, CellPos(0, 1), Rect(10, 0, 20, 10), listOf(CellPos(1, 1), CellPos(2, 1)))
        val sup2 = WordSlot(Dir.DOWN, CellPos(0, 4), Rect(40, 0, 50, 10), listOf(CellPos(1, 4), CellPos(2, 4)))
        val sup3 = WordSlot(Dir.DOWN, CellPos(0, 5), Rect(50, 0, 60, 10), listOf(CellPos(1, 5), CellPos(2, 5)))
        val board = simpleBoard(3, 7, kinds, listOf(across6, weakDown, sup1, sup2, sup3))

        val st = GameState(board)
        st.cands[across6] = listOf(Candidate("KANEPE", 1.0, fromDb = false))
        st.cands[weakDown] = listOf(Candidate("EZ", 0.80, fromDb = false))
        st.cands[sup1] = listOf(Candidate("KA", 1.0, fromDb = false))
        st.cands[sup2] = listOf(Candidate("EB", 1.0, fromDb = false))
        st.cands[sup3] = listOf(Candidate("PL", 1.0, fromDb = false))

        val inf = Inference(st)
        val refined = inf.refine(st.known)
        val pA = inf.cellDist(CellPos(1, 2), refined)['A'] ?: 0.0
        assertTrue("Çapraz destekli 6 harfli kelime >= %70 olmalı: got $pA", pA >= 0.70)
    }

    @Test
    fun findDbConflictSlotsBreaksOneToOneTieUsingBoardSupport() {
        // M#13 A#61 (OTLAMA vs PIT) regresyonu: 1'e 1 DB çelişkisinde desteklenen DB yuvası korunmalı.
        val kinds = List(3) { List(5) { CellKind.EMPTY } }
        val goodAcross = WordSlot(
            Dir.ACROSS, CellPos(1, 0), Rect(0, 10, 10, 20),
            listOf(CellPos(1, 1), CellPos(1, 2), CellPos(1, 3), CellPos(1, 4))
        )
        val badDown = WordSlot(Dir.DOWN, CellPos(0, 3), Rect(30, 0, 40, 10), listOf(CellPos(1, 3), CellPos(2, 3)))
        val helper1 = WordSlot(Dir.DOWN, CellPos(0, 1), Rect(10, 0, 20, 10), listOf(CellPos(1, 1), CellPos(2, 1)))
        val helper2 = WordSlot(Dir.DOWN, CellPos(0, 2), Rect(20, 0, 30, 10), listOf(CellPos(1, 2), CellPos(2, 2)))
        val board = simpleBoard(3, 5, kinds, listOf(goodAcross, badDown, helper1, helper2))

        val st = GameState(board)
        st.cands[goodAcross] = listOf(Candidate("OTLA", 1.0, fromDb = true))
        st.cands[badDown] = listOf(Candidate("IT", 1.0, fromDb = true))
        st.cands[helper1] = listOf(Candidate("OK", 1.0, fromDb = false))
        st.cands[helper2] = listOf(Candidate("TL", 1.0, fromDb = false))

        val conflicts = Inference(st).findDbConflictSlots(st.cands)
        assertEquals(setOf(badDown), conflicts)
    }

    @Test
    fun corroboratedSingleCapLiftsCrossAnchoredFallbackCandidate() {
        // M#3 A#13 (TERE, ham ağırlık=0.75) regresyonu: 3/4 hücresi çapraz doğrulanmış
        // tek adaylı yuvada ham ağırlık < 0.95 olsa bile güven 0.72 tavanında kalmamalı.
        val kinds = List(5) { List(5) { CellKind.EMPTY } }
        val targetDown = WordSlot(
            Dir.DOWN, CellPos(0, 2), Rect(20, 0, 30, 10),
            listOf(CellPos(1, 2), CellPos(2, 2), CellPos(3, 2), CellPos(4, 2))
        )
        val cross1 = WordSlot(Dir.ACROSS, CellPos(1, 0), Rect(0, 10, 10, 20), listOf(CellPos(1, 1), CellPos(1, 2)))
        val cross2 = WordSlot(Dir.ACROSS, CellPos(2, 0), Rect(0, 20, 10, 30), listOf(CellPos(2, 1), CellPos(2, 2)))
        val cross4 = WordSlot(Dir.ACROSS, CellPos(4, 0), Rect(0, 40, 10, 50), listOf(CellPos(4, 1), CellPos(4, 2)))
        val board = simpleBoard(5, 5, kinds, listOf(targetDown, cross1, cross2, cross4))

        val st = GameState(board)
        st.cands[targetDown] = listOf(Candidate("TERE", 0.75, fromDb = false))
        st.cands[cross1] = listOf(Candidate("AT", 1.0, fromDb = true))
        st.cands[cross2] = listOf(Candidate("BE", 1.0, fromDb = true))
        st.cands[cross4] = listOf(Candidate("KE", 1.0, fromDb = true))

        val inf = Inference(st)
        val refined = inf.refine(st.known)
        val pR = inf.cellDist(CellPos(3, 2), refined)['R'] ?: 0.0
        assertTrue("3/4 çapraz destekli TERE[2]=R >= %90 olmalı: got $pR", pR >= 0.90)
    }

    @Test
    fun unsupportedShortVisualDbSlotConflictingWithCorroboratedLongWordIsFlagged() {
        // M#4 A#17 regresyonu: 2 harflik görsel DB eşleşmesi (AV, destek=0) ile
        // 3+ bağımsız destekli uzun TDK/not kelimesi (KÖŞEBAŞI) çelişince kısa DB kaydı işaretlenmeli.
        val kinds = List(9) { List(5) { CellKind.EMPTY } }
        val longDown = WordSlot(
            Dir.DOWN, CellPos(0, 1), Rect(10, 0, 20, 10),
            (1..8).map { CellPos(it, 1) }
        )
        val shortBadDb = WordSlot(
            Dir.ACROSS, CellPos(5, 0), Rect(0, 50, 10, 60),
            listOf(CellPos(5, 1), CellPos(5, 2))
        )
        val cross1 = WordSlot(Dir.ACROSS, CellPos(2, 0), Rect(0, 20, 10, 30), listOf(CellPos(2, 1)))
        val cross2 = WordSlot(Dir.ACROSS, CellPos(3, 0), Rect(0, 30, 10, 40), listOf(CellPos(3, 1), CellPos(3, 2)))
        val cross3 = WordSlot(Dir.ACROSS, CellPos(6, 0), Rect(0, 60, 10, 70), listOf(CellPos(6, 1), CellPos(6, 2)))
        val board = simpleBoard(9, 5, kinds, listOf(longDown, shortBadDb, cross1, cross2, cross3))

        val st = GameState(board)
        st.cellNotes[CellPos(1, 1)] = 'K'
        st.cellNotes[CellPos(4, 1)] = 'E'
        st.cands[longDown] = listOf(Candidate("KÖŞEBAŞI", 1.0, fromDb = false))
        st.cands[shortBadDb] = listOf(Candidate("AV", 1.0, fromDb = true))
        st.cands[cross1] = listOf(Candidate("Ö", 1.0, fromDb = true))
        st.cands[cross2] = listOf(Candidate("Şİ", 1.0, fromDb = true))
        st.cands[cross3] = listOf(Candidate("AH", 1.0, fromDb = true))

        val conflicts = Inference(st).findDbConflictSlots(st.cands)
        assertEquals(setOf(shortBadDb), conflicts)
    }
}
