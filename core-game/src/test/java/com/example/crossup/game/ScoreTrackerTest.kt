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

class ScoreTrackerTest {

    private fun makeBoard(
        rows: Int,
        cols: Int,
        filled: Set<CellPos>,
        slots: List<WordSlot> = emptyList(),
        orangeSkipped: Int = 0
    ): ParsedBoard {
        val kinds = List(rows) { r ->
            List(cols) { c ->
                when {
                    r == 0 || c == 0 -> CellKind.CLUE
                    CellPos(r, c) in filled -> CellKind.FILLED
                    else -> CellKind.EMPTY
                }
            }
        }
        val rects = List(rows) { r ->
            List(cols) { c -> Rect(c * 10, r * 10, (c + 1) * 10, (r + 1) * 10) }
        }
        return ParsedBoard(rows, cols, kinds, rects, slots, orangeSkipped = orangeSkipped)
    }

    @Test
    fun tracksOwnWordCompletionAndSixLetterBonus() {
        val tracker = ScoreTracker()
        val slot = WordSlot(
            Dir.ACROSS, CellPos(1, 0), Rect(0, 10, 10, 20),
            (1..6).map { CellPos(1, it) }
        )
        val b0 = makeBoard(2, 7, emptySet(), listOf(slot))
        val st0 = GameState(b0)
        tracker.track(b0, st0, listOf('K', 'A', 'L', 'E', 'M', 'S'))
        assertEquals(0, tracker.myScore)
        assertEquals(0, tracker.oppScore)

        val plan = Plan(
            placements = listOf(
                Placement('K', CellPos(1, 1), 1.0),
                Placement('A', CellPos(1, 2), 1.0),
                Placement('L', CellPos(1, 3), 1.0),
                Placement('E', CellPos(1, 4), 1.0),
                Placement('M', CellPos(1, 5), 1.0),
                Placement('S', CellPos(1, 6), 1.0)
            ),
            expectedValue = 18.0,
            pass = false
        )
        tracker.recordPlan(plan)

        val filled1 = slot.cells.toSet()
        val b1 = makeBoard(2, 7, filled1, listOf(slot))
        val st1 = GameState(b1).apply {
            known[CellPos(1, 1)] = 'K'; known[CellPos(1, 2)] = 'A'
            known[CellPos(1, 3)] = 'L'; known[CellPos(1, 4)] = 'E'
            known[CellPos(1, 5)] = 'M'; known[CellPos(1, 6)] = 'S'
        }
        tracker.track(b1, st1, listOf('B', 'C', 'D', 'F', 'G', 'H'))
        // 6 harf * 2 puan (kelime bitirme) + 6 (BONUS_6_LETTERS) = 18
        assertEquals(18, tracker.myScore)
        assertEquals(0, tracker.oppScore)
        assertTrue(tracker.turnChanged)
        assertTrue(tracker.lastIPlayed)
        assertEquals(6, tracker.lastMineCells.size)
    }

    @Test
    fun rejectsImpossibleScreenScoreJump() {
        val tracker = ScoreTracker()
        val b0 = makeBoard(2, 3, setOf(CellPos(1, 1)))
        val st0 = GameState(b0).apply { known[CellPos(1, 1)] = 'A' }
        tracker.track(b0, st0, listOf('B', 'C', 'D', 'E', 'F', 'G'), scrMy = 5, scrOpp = 4)
        assertEquals(5, tracker.myScore)
        assertEquals(4, tracker.oppScore)

        // Tahta değişmediğinde imkansız OCR sıçraması (örn. 5 -> 555) yoksayılmalı
        tracker.track(b0, st0, listOf('B', 'C', 'D', 'E', 'F', 'G'), scrMy = 555, scrOpp = 4)
        assertEquals(5, tracker.myScore)
        assertEquals(4, tracker.oppScore)
    }

    @Test
    fun midTurnOrangeDraftPreservesRackAndDoesNotAdvanceTurn() {
        val tracker = ScoreTracker()
        val b0 = makeBoard(2, 4, emptySet())
        tracker.track(b0, GameState(b0), listOf('A', 'B', 'C', 'D', 'E', 'F'))
        assertEquals("ABCDEF", tracker.prevRack)

        // Kullanıcı 2 harfi tahtaya taslak (turuncu) olarak koymuş, rafta 4 harf kalmış
        val bDraft = makeBoard(2, 4, emptySet(), orangeSkipped = 2)
        tracker.track(bDraft, GameState(bDraft), listOf('A', 'B', 'C', 'D'))
        assertFalse(tracker.turnChanged)
        assertTrue(tracker.lastWasMidTurnDraft)
        assertEquals("ABCDEF", tracker.prevRack)
    }

    @Test
    fun oppSwapCyclesAndAppliesOnlyWhenOppPlacedNoTiles() {
        val tracker = ScoreTracker()
        for (i in 1..6) {
            tracker.addOppSwap()
            assertEquals(i, tracker.oppSwapPending)
        }
        tracker.addOppSwap()
        assertEquals(0, tracker.oppSwapPending)

        tracker.addOppSwap()
        tracker.addOppSwap() // 2 harf değiştirdi
        tracker.applyPendingOppSwap()
        assertEquals(2, tracker.oppSwapApplied)
        assertEquals(0, tracker.oppSwapPending)
        assertEquals(0, tracker.oppLastPlayed)
        assertTrue(tracker.turnChanged)
        assertEquals(4, tracker.estimateOppHeld())
    }

    @Test
    fun adjustScoreAndResetWorkCleanly() {
        val tracker = ScoreTracker()
        tracker.adjustScore(me = true, delta = 7)
        tracker.adjustScore(me = false, delta = -2)
        assertEquals("Skor: ben 7 – rakip -2", tracker.scoreLabel())

        tracker.reset()
        assertEquals("Skor: ben 0 – rakip 0", tracker.scoreLabel())
        assertEquals(-1, tracker.oppLastPlayed)
        assertFalse(tracker.histKnown)
    }

    @Test
    fun reconcilesRedrawnRackLetterUsingScreenScores() {
        val tracker = ScoreTracker()
        // A#1: boş tahta, raf = AAKNOR
        val slotRow1 = WordSlot(Dir.ACROSS, CellPos(1, 0), Rect(0, 10, 10, 20), listOf(CellPos(1, 1), CellPos(1, 2)))
        val slotCol3 =
            WordSlot(Dir.DOWN, CellPos(0, 3), Rect(30, 0, 40, 10), listOf(CellPos(1, 3), CellPos(2, 3), CellPos(3, 3)))
        val b0 = makeBoard(5, 5, emptySet(), listOf(slotRow1, slotCol3))
        tracker.track(b0, GameState(b0), listOf('A', 'A', 'K', 'N', 'O', 'R'), scrMy = 0, scrOpp = 0)

        // Önceki planda 5 harf planlandı, 6. harf (A@(1,2)) plan dışı kondu ve torbadan tekrar A çekildi!
        tracker.recordPlan(
            Plan(
                placements = listOf(
                    Placement('K', CellPos(1, 1), 1.0),
                    Placement('N', CellPos(2, 1), 1.0),
                    Placement('O', CellPos(2, 2), 1.0),
                    Placement('R', CellPos(3, 1), 1.0),
                    Placement('A', CellPos(3, 2), 1.0)
                ),
                expectedValue = 10.0,
                pass = false
            )
        )
        // Rakip: (1,3)=E, (2,3)=L, (3,3)=A + (4,1)=T, (4,2)=İ, (4,3)=M -> 6 harf + 6 bonus + 3(slotCol3) = 15 (veya 14)
        // Benim: 5 planlı + (1,2)=A -> 6 harf + 6 bonus + 2(slotRow1) = 14!
        val mineAndOpp = setOf(
            CellPos(1, 1), CellPos(1, 2), CellPos(2, 1), CellPos(2, 2), CellPos(3, 1), CellPos(3, 2),
            CellPos(1, 3), CellPos(2, 3), CellPos(3, 3), CellPos(4, 1), CellPos(4, 2), CellPos(4, 3)
        )
        val b1 = makeBoard(5, 5, mineAndOpp, listOf(slotRow1, slotCol3))
        val st1 = GameState(b1).apply {
            known[CellPos(1, 1)] = 'K'; known[CellPos(1, 2)] = 'A'
            known[CellPos(2, 1)] = 'N'; known[CellPos(2, 2)] = 'O'
            known[CellPos(3, 1)] = 'R'; known[CellPos(3, 2)] = 'A'
            known[CellPos(1, 3)] = 'E'; known[CellPos(2, 3)] = 'L'
            known[CellPos(3, 3)] = 'A'; known[CellPos(4, 1)] = 'T'
            known[CellPos(4, 2)] = 'İ'; known[CellPos(4, 3)] = 'M'
        }
        // Yeni rafta yeniden çekilen A var: AAEEGM
        tracker.track(b1, st1, listOf('A', 'A', 'E', 'E', 'G', 'M'), scrMy = 14, scrOpp = 15)
        assertEquals(6, tracker.lastMineCells.size)
        assertTrue(CellPos(1, 2) in tracker.lastMineCells)
        assertEquals(6, tracker.oppLastPlayed)
    }

    @Test
    fun guardsSixTileOpponentScoreAgainstMidAnimationLowerScreenReading() {
        val tracker = ScoreTracker()
        val slotOpp = WordSlot(Dir.ACROSS, CellPos(1, 0), Rect(0, 10, 10, 20), (1..6).map { CellPos(1, it) })
        val b0 = makeBoard(2, 7, emptySet(), listOf(slotOpp))
        tracker.track(b0, GameState(b0), listOf('A', 'B', 'C', 'D', 'E', 'F'), scrMy = 0, scrOpp = 0)

        // Rakip 6/6 harf koyup kelimeyi bitirdi -> kesin hesap = 6 + 6 + 6 = 18.
        // Ekran +2/+3 rozetleri sayılmadan ara karede 12 okuyorsa skor düşürülmemeli.
        val b1 = makeBoard(2, 7, slotOpp.cells.toSet(), listOf(slotOpp))
        val st1 = GameState(b1).apply {
            for (c in slotOpp.cells) known[c] = 'K'
        }
        tracker.track(b1, st1, listOf('A', 'B', 'C', 'D', 'E', 'F'), scrMy = 0, scrOpp = 12)
        assertEquals(18, tracker.oppScore)
        assertTrue(tracker.lastOppAnimGuarded)
    }

    @Test
    fun capturesWrongTilePenaltyFromLowerMyScreenScore() {
        val tracker = ScoreTracker()
        val slotRow1 = WordSlot(Dir.ACROSS, CellPos(1, 0), Rect(0, 10, 10, 20), (1..6).map { CellPos(1, it) })
        val b0 = makeBoard(3, 7, emptySet(), listOf(slotRow1))
        tracker.track(b0, GameState(b0), listOf('D', 'M', 'E', 'M', 'O', 'A'), scrMy = 0, scrOpp = 0)
        tracker.recordPlan(
            Plan(
                placements = listOf(
                    Placement('D', CellPos(1, 1), 1.0),
                    Placement('M', CellPos(1, 2), 1.0),
                    Placement('E', CellPos(1, 3), 1.0),
                    Placement('M', CellPos(1, 4), 1.0),
                    Placement('O', CellPos(1, 5), 1.0),
                    Placement('A', CellPos(1, 6), 1.0)
                ),
                expectedValue = 11.0,
                pass = false
            )
        )
        // M#5 A#24 senaryosu: 5 harf yerleşti, 1 harf yanlış çıktı -> hesap=5, ekran=4 -> ceza=1.
        val filled = (1..5).map { CellPos(1, it) }.toSet()
        val b1 = makeBoard(3, 7, filled, listOf(slotRow1))
        val st1 = GameState(b1).apply {
            known[CellPos(1, 1)] = 'D'
            known[CellPos(1, 2)] = 'M'
            known[CellPos(1, 3)] = 'E'
            known[CellPos(1, 4)] = 'M'
            known[CellPos(1, 5)] = 'O'
        }
        tracker.track(b1, st1, listOf('P', 'M', 'H', 'A', 'U', 'İ'), scrMy = 4, scrOpp = 0)
        assertEquals(4, tracker.myScore)
        assertEquals(1, tracker.lastWrongFromScore)
    }

    @Test
    fun reconcilesSameLetterSwapWhenUserDeviatesFromPlanWithSixTiles() {
        // M#4 A#12 senaryosu: plan M@(1,5) önermiş, kullanıcı plan dışı M@(1,3) koyarak MİNÖR'ü tamamlamış,
        // rakip ise (1,5)'e kendi M'sini koymuş olsun (toplam 6 harf -> mine.size==6).
        val minor = WordSlot(
            Dir.DOWN, CellPos(1, 3), Rect(30, 10, 40, 20),
            listOf(CellPos(2, 3), CellPos(3, 3), CellPos(4, 3), CellPos(5, 3), CellPos(6, 3))
        )
        val oneLetter = WordSlot(
            Dir.ACROSS, CellPos(1, 4), Rect(40, 10, 50, 20),
            listOf(CellPos(1, 5), CellPos(1, 6))
        )
        val preFilled = setOf(CellPos(3, 3), CellPos(4, 3), CellPos(5, 3), CellPos(6, 3))
        val b0 = makeBoard(7, 7, preFilled, listOf(minor, oneLetter))
        val st0 = GameState(b0).apply {
            known[CellPos(3, 3)] = 'İ'
            known[CellPos(4, 3)] = 'N'
            known[CellPos(5, 3)] = 'Ö'
            known[CellPos(6, 3)] = 'R'
        }
        val tracker = ScoreTracker()
        tracker.track(b0, st0, listOf('M', 'A', 'B', 'C', 'D', 'E'), scrMy = 10, scrOpp = 10)
        tracker.recordPlan(
            Plan(
                placements = listOf(
                    Placement('M', CellPos(1, 5), 1.0),
                    Placement('A', CellPos(2, 1), 1.0),
                    Placement('B', CellPos(3, 1), 1.0),
                    Placement('C', CellPos(4, 1), 1.0),
                    Placement('D', CellPos(5, 1), 1.0),
                    Placement('E', CellPos(6, 1), 1.0)
                ),
                expectedValue = 12.0,
                pass = false,
                swap = emptyList(),
                held = emptyList(),
                unknownCells = emptyList(),
                lines = emptyList()
            )
        )

        val nowFilled = preFilled + setOf(
            CellPos(2, 3), CellPos(1, 5),
            CellPos(2, 1), CellPos(3, 1), CellPos(4, 1), CellPos(5, 1), CellPos(6, 1)
        )
        val b1 = makeBoard(7, 7, nowFilled, listOf(minor, oneLetter))
        val st1 = GameState(b1).apply {
            known.putAll(st0.known)
            known[CellPos(2, 3)] = 'M'
            known[CellPos(1, 5)] = 'M'
            known[CellPos(2, 1)] = 'A'
            known[CellPos(3, 1)] = 'B'
            known[CellPos(4, 1)] = 'C'
            known[CellPos(5, 1)] = 'D'
            known[CellPos(6, 1)] = 'E'
        }
        // Kullanıcı 6 harf + MİNÖR tamamlama (1 harf x +1) + 6-harf bonusu (6) = +13 puan (10 -> 23)
        // Rakip 1 harf + tamamlama yok ((1,6) boş) = +1 puan (10 -> 11)
        tracker.track(b1, st1, listOf('K', 'L', 'N', 'O', 'P', 'R'), scrMy = 23, scrOpp = 11)
        assertTrue(CellPos(2, 3) in tracker.lastMineCells)
        assertFalse(CellPos(1, 5) in tracker.lastMineCells)
        assertEquals(23, tracker.myScore)
        assertEquals(11, tracker.oppScore)
        assertTrue(tracker.lastPlanDeviations.isNotEmpty())
    }

    @Test
    fun multiTurnOpponentDiffSyncsToStableScreenScoreInsteadOfAnimGuard() {
        // M#1 A#5 / M#3 A#16 regresyonu: rakip > 6 harf (ör. 12 harf, 2 tur birikmiş) geldiğinde
        // kararlı ekran skoru animGuard ile bastırılmamalı ve ekrana eşitlenmelidir.
        val tracker = ScoreTracker()
        val row1 = WordSlot(Dir.ACROSS, CellPos(1, 0), Rect(0, 10, 10, 20), (1..6).map { CellPos(1, it) })
        val row2 = WordSlot(Dir.ACROSS, CellPos(2, 0), Rect(0, 20, 10, 30), (1..6).map { CellPos(2, it) })
        val b0 = makeBoard(3, 7, emptySet(), listOf(row1, row2))
        tracker.track(b0, GameState(b0), listOf('A', 'B', 'C', 'D', 'E', 'F'), scrMy = 0, scrOpp = 0)

        val filled = (row1.cells + row2.cells).toSet()
        val b1 = makeBoard(3, 7, filled, listOf(row1, row2))
        val st1 = GameState(b1).apply {
            for (c in filled) known[c] = 'K'
        }
        // Hesap = 12 + 12 = 24, fakat gerçek ekran skoru = 20 (stabil) -> animGuard devreye girmemeli.
        tracker.track(b1, st1, listOf('A', 'B', 'C', 'D', 'E', 'F'), scrMy = 0, scrOpp = 20, oppScoreStable = true)
        assertEquals(20, tracker.oppScore)
        assertFalse(tracker.lastOppAnimGuarded)
    }

    @Test
    fun midAnimationOppScoreMissingOnlyWordBonusesIsGuardedEvenForFiveTiles() {
        // Maç 2 A#7 / Maç 5 A#3 regresyonu: rakip 5 harf + 3 bitirme puanı (+8) aldı,
        // fakat ekran henüz 5 (sadece harf puanı) gösteriyorken animGuard devreye girmeli.
        val tracker = ScoreTracker()
        val word = WordSlot(
            Dir.ACROSS, CellPos(1, 0), Rect(0, 10, 10, 20),
            listOf(CellPos(1, 1), CellPos(1, 2), CellPos(1, 3))
        )
        val extra1 = WordSlot(
            Dir.DOWN, CellPos(0, 4), Rect(40, 0, 50, 10),
            listOf(CellPos(1, 4), CellPos(2, 4))
        )
        val b0 = makeBoard(3, 5, emptySet(), listOf(word, extra1))
        tracker.track(b0, GameState(b0), listOf('A', 'B', 'C', 'D', 'E', 'F'), scrMy = 0, scrOpp = 0)

        val filled = setOf(CellPos(1, 1), CellPos(1, 2), CellPos(1, 3), CellPos(1, 4), CellPos(2, 4))
        val b1 = makeBoard(3, 5, filled, listOf(word, extra1))
        val st1 = GameState(b1).apply { for (c in filled) known[c] = 'K' }
        // Rakip 5 harf koydu; word (3 harf) ve extra1 (2 harf) bitti => +5 + 5 = +10 puan. Ekran 5 (+5) gösteriyor:
        tracker.track(b1, st1, listOf('A', 'B', 'C', 'D', 'E', 'F'), scrMy = 0, scrOpp = 5, oppScoreStable = true)
        assertEquals(10, tracker.oppScore)
        assertTrue(tracker.lastOppAnimGuarded)
    }

    @Test
    fun visibleAnimBadgeGuardsOpponentScoreDrift() {
        val tracker = ScoreTracker()
        val s1 = WordSlot(
            Dir.ACROSS, CellPos(1, 0), Rect(0, 10, 10, 20),
            listOf(CellPos(1, 1), CellPos(1, 2), CellPos(1, 3))
        )
        val b0 = makeBoard(2, 4, emptySet(), listOf(s1))
        tracker.track(b0, GameState(b0), listOf('A', 'B', 'C', 'D', 'E', 'F'), scrMy = 0, scrOpp = 0)

        val filled = setOf(CellPos(1, 1), CellPos(1, 2), CellPos(1, 3))
        val b1 = ParsedBoard(
            2, 4,
            List(2) { r -> List(4) { c -> if (CellPos(r, c) in filled) CellKind.FILLED else CellKind.CLUE } },
            List(2) { r -> List(4) { c -> Rect(c * 10, r * 10, (c + 1) * 10, (r + 1) * 10) } },
            listOf(s1),
            hasAnimBadge = true
        )
        val st1 = GameState(b1).apply { for (c in filled) known[c] = 'A' }
        // Hesap = 3 + 3 = 6; ekran = 2 (rozet animasyonu havada)
        tracker.track(b1, st1, listOf('A', 'B', 'C', 'D', 'E', 'F'), scrMy = 0, scrOpp = 2, oppScoreStable = true)
        assertEquals(6, tracker.oppScore)
        assertTrue(tracker.lastOppAnimGuarded)
    }

    @Test
    fun opponentProfileAdaptsUpForStrongAndDownForWeakOpponents() {
        val strong = OpponentProfile()
        assertEquals(0.85, strong.effectiveOppKnows(), 1e-6)
        repeat(3) { strong.observeTurn(tilesPlayed = 6, finishLetters = 3, turnPoints = 15) }
        val kStrong = strong.effectiveOppKnows()
        assertTrue("Güçlü rakip oppKnows >= 0.90 olmalı, got $kStrong", kStrong >= 0.90)
        assertTrue("Üst sınır <= 0.98 olmalı, got $kStrong", kStrong <= 0.98)
        assertEquals("güçlü", strong.labelTr())

        val weak = OpponentProfile()
        repeat(3) { weak.observeTurn(tilesPlayed = 2, finishLetters = 1, turnPoints = 3) }
        val kWeak = weak.effectiveOppKnows()
        assertTrue("Zayıf rakip oppKnows <= 0.73 olmalı, got $kWeak", kWeak <= 0.73)
        assertTrue("Alt sınır >= 0.55 olmalı, got $kWeak", kWeak >= 0.55)
        assertEquals("zayıf", weak.labelTr())

        strong.reset()
        assertEquals(0.85, strong.effectiveOppKnows(), 1e-6)
        assertEquals(0, strong.turnsObserved)
    }

    @Test
    fun opponentWrongGuessPenaltyDoesNotIncrementDriftAndLowersProfile() {
        val tracker = ScoreTracker()
        val s1 = WordSlot(
            Dir.ACROSS, CellPos(1, 0), Rect(0, 10, 10, 20),
            listOf(CellPos(1, 1), CellPos(1, 2), CellPos(1, 3), CellPos(1, 4))
        )
        val b0 = makeBoard(2, 5, emptySet(), listOf(s1))
        tracker.track(b0, GameState(b0), listOf('A', 'B', 'C', 'D', 'E', 'F'), scrMy = 0, scrOpp = 0)

        // Rakip 3 harf koydu (biten kelime yok -> +3p), ancak 2 yanlış deneme yaptığı için ekran skoru 1 gösteriyor.
        val filled = setOf(CellPos(1, 1), CellPos(1, 2), CellPos(1, 3))
        val b1 = makeBoard(2, 5, filled, listOf(s1))
        val st1 = GameState(b1).apply { for (c in filled) known[c] = 'K' }
        tracker.track(b1, st1, listOf('A', 'B', 'C', 'D', 'E', 'F'), scrMy = 0, scrOpp = 1, oppScoreStable = true)

        assertEquals(1, tracker.oppScore)
        assertEquals(2, tracker.lastOppWrongFromScore)
        assertEquals(0, tracker.lastScoreDriftCount)
        assertEquals(2, tracker.opponentProfile.totalWrongGuesses)
        assertTrue(tracker.opponentProfile.effectiveOppKnows() < 0.85)
    }

    @Test
    fun animBadgeAndStaleOppBaselinePreventFalseSameLetterSwap() {
        val tracker = ScoreTracker()
        // M#4 A#19 benzeri senaryo: iki ayrı S hücresinde benim planlı S@(1,1) ve rakibin S@(2,1).
        val s1 = WordSlot(Dir.ACROSS, CellPos(1, 0), Rect(0, 10, 10, 20), listOf(CellPos(1, 1), CellPos(1, 2)))
        val s2 = WordSlot(Dir.ACROSS, CellPos(2, 0), Rect(0, 20, 10, 30), listOf(CellPos(2, 1), CellPos(2, 2)))
        val b0 = makeBoard(3, 4, emptySet(), listOf(s1, s2))
        tracker.track(b0, GameState(b0), listOf('S', 'A', 'B', 'C', 'D', 'E'), scrMy = 0, scrOpp = 0)
        tracker.recordPlan(Plan(listOf(Placement('S', CellPos(1, 1), 1.0)), 1.0, false))

        // Ekran rakip skoru animasyonda/eksik okunmuş ve hasAnimBadge=true; benim skorum kesin 1.
        // Eski kod rakip skoru uyuşmadığı için planlı S@(1,1) ile rakibin S@(2,1)'ini takas ediyordu.
        val filled1 = setOf(CellPos(1, 1), CellPos(2, 1), CellPos(2, 2))
        val b1 = ParsedBoard(
            3, 4,
            List(3) { r -> List(4) { c -> if (CellPos(r, c) in filled1) CellKind.FILLED else CellKind.EMPTY } },
            List(3) { r -> List(4) { c -> Rect(c * 10, r * 10, (c + 1) * 10, (r + 1) * 10) } },
            listOf(s1, s2),
            hasAnimBadge = true
        )
        val st1 = GameState(b1).apply {
            known[CellPos(1, 1)] = 'S'
            known[CellPos(2, 1)] = 'S'
            known[CellPos(2, 2)] = 'U'
        }
        tracker.track(b1, st1, listOf('K', 'A', 'B', 'C', 'D', 'E'), scrMy = 1, scrOpp = 2, oppScoreStable = true)
        assertTrue(CellPos(1, 1) in tracker.lastMineCells)
        assertFalse(CellPos(2, 1) in tracker.lastMineCells)
        assertEquals(4, tracker.oppScore)
        assertTrue(tracker.lastOppAnimGuarded)

        // Sonraki turda animasyon bittiğinde rakip baz puanı 4 olarak kullanılmalı (ekran 4 -> 5, +1 yeni harf).
        tracker.recordPlan(Plan(listOf(Placement('A', CellPos(1, 2), 1.0)), 3.0, false))
        val filled2 = filled1 + CellPos(1, 2) + CellPos(2, 3)
        val b2 = makeBoard(3, 4, filled2, listOf(s1, s2))
        val st2 = GameState(b2).apply {
            known.putAll(st1.known)
            known[CellPos(1, 2)] = 'A'
            known[CellPos(2, 3)] = 'Z'
        }
        tracker.track(b2, st2, listOf('M', 'A', 'B', 'C', 'D', 'E'), scrMy = 3, scrOpp = 5, oppScoreStable = true)
        assertEquals(0, tracker.lastScoreDriftCount)
        assertEquals(3, tracker.myScore)
        assertEquals(5, tracker.oppScore)
    }

    @Test
    fun turnStartTimerGuardsMidAnimationFiveTileOppMoveAndRevertsFalseWrongPenalty() {
        val tracker = ScoreTracker()
        val s1 = WordSlot(Dir.ACROSS, CellPos(1, 0), Rect(0, 10, 10, 20), (1..6).map { CellPos(1, it) })
        val b0 = makeBoard(3, 7, emptySet(), listOf(s1))
        tracker.track(b0, GameState(b0), listOf('A', 'B', 'C', 'D', 'E', 'F'), scrMy = 0, scrOpp = 0, turnTimerSec = 40)

        // M#1 A#2 regresyonu: rakip 5 harf koydu (biten kelime yok -> +5), saat=40 iken ekran 4 okunuyor
        val filled1 = (1..5).map { CellPos(1, it) }.toSet()
        val b1 = makeBoard(3, 7, filled1, listOf(s1))
        val st1 = GameState(b1).apply { for (c in filled1) known[c] = 'K' }
        tracker.track(b1, st1, listOf('A', 'B', 'C', 'D', 'E', 'F'), scrMy = 0, scrOpp = 4, oppScoreStable = true, turnTimerSec = 40)
        assertEquals(5, tracker.oppScore)
        assertTrue(tracker.lastOppAnimGuarded)
        assertEquals(0, tracker.opponentProfile.totalWrongGuesses)

        // Eğer saat bilinmeden sahte yanlış harf yazıldıysa, sonraki tur ekran yakaladığında geri alınabilmeli
        val tracker2 = ScoreTracker()
        tracker2.track(b0, GameState(b0), listOf('A', 'B', 'C', 'D', 'E', 'F'), scrMy = 0, scrOpp = 0)
        tracker2.track(b1, st1, listOf('A', 'B', 'C', 'D', 'E', 'F'), scrMy = 0, scrOpp = 4, oppScoreStable = true, turnTimerSec = 25)
        assertEquals(4, tracker2.oppScore)
        assertEquals(1, tracker2.opponentProfile.totalWrongGuesses)

        val filled2 = filled1 + CellPos(1, 6)
        val b2 = makeBoard(3, 7, filled2, listOf(s1))
        val st2 = GameState(b2).apply { for (c in filled2) known[c] = 'K' }
        // Rakip 6. harfi koyup 6 harflik kelimeyi bitirdi (+2), ekran gerçek skor 5+2=7 gösteriyor
        tracker2.track(b2, st2, listOf('A', 'B', 'C', 'D', 'E', 'F'), scrMy = 0, scrOpp = 7, oppScoreStable = true, turnTimerSec = 25)
        assertEquals(7, tracker2.oppScore)
        assertEquals(0, tracker2.lastScoreDriftCount)
        assertEquals(0, tracker2.opponentProfile.totalWrongGuesses)
    }

    @Test
    fun staleScreenBaselineDoesNotRejectValidHighOppScoreAndDetectsWrongOnFinishTurn() {
        // M#8 A#6/7 regresyonu: Son4 banner yüzünden ekran skoru null geçtikten sonra rakip skoru ilerlemiş olsa bile
        // eski prevScreenOpp (pso) yüzünden gerçek yüksek ekran skoru "imkansız sıçrama" olarak reddedilmemeli.
        val tracker = ScoreTracker()
        val s1 = WordSlot(Dir.ACROSS, CellPos(1, 0), Rect(0, 10, 10, 20), (1..4).map { CellPos(1, it) })
        val s2 = WordSlot(Dir.ACROSS, CellPos(2, 0), Rect(0, 20, 10, 30), (1..4).map { CellPos(2, it) })
        val b0 = makeBoard(3, 6, emptySet(), listOf(s1, s2))
        tracker.track(b0, GameState(b0), listOf('A', 'B', 'C', 'D', 'E', 'F'), scrMy = 0, scrOpp = 0)

        // Rakip ilk turda 4 harf koydu (+8, bitirdi), ekran 8.
        val f1 = (1..4).map { CellPos(1, it) }.toSet()
        val b1 = makeBoard(3, 6, f1, listOf(s1, s2))
        val st1 = GameState(b1).apply { for (c in f1) known[c] = 'K' }
        tracker.track(b1, st1, listOf('A', 'B', 'C', 'D', 'E', 'F'), scrMy = 0, scrOpp = 8, oppScoreStable = true)
        assertEquals(8, tracker.oppScore)

        // Rakibin sonraki 4 harfli turunda banner vardı -> scrOpp=null, iç hesap oppScore=16 (8+8) oldu, pso=8 kaldı.
        val f2 = f1 + (1..4).map { CellPos(2, it) }.toSet()
        val b2 = makeBoard(3, 6, f2, listOf(s1, s2))
        val st2 = GameState(b2).apply { for (c in f2) known[c] = 'K' }
        tracker.track(b2, st2, listOf('A', 'B', 'C', 'D', 'E', 'F'), scrMy = 0, scrOpp = null)
        assertEquals(16, tracker.oppScore)

        // Sonraki analizde tahta değişmedi ama ekran artık görünüyor: scrOpp=16. Eski pso=8 ile karşılaştırılıp yoksayılmamalı!
        tracker.track(b2, st2, listOf('A', 'B', 'C', 'D', 'E', 'F'), scrMy = 0, scrOpp = 16, oppScoreStable = true)
        assertEquals(16, tracker.oppScore)

        // M#5 A#4 regresyonu: rakip 3 harf koyup 1 kelime bitirdi (hesap=+6, bitiren=3), 1 yanlış tahminden -1 yedi (gerçek +5).
        // oppCount in 1..5 iken animGuard=false ise oppFinLetters > 0 olsa bile yanlış tahmini yakalamalı.
        val s3 = WordSlot(Dir.ACROSS, CellPos(1, 0), Rect(0, 10, 10, 20), (1..3).map { CellPos(1, it) })
        val trWrong = ScoreTracker()
        val bw0 = makeBoard(3, 5, emptySet(), listOf(s3))
        trWrong.track(bw0, GameState(bw0), listOf('A', 'B', 'C', 'D', 'E', 'F'), scrMy = 0, scrOpp = 0, turnTimerSec = 25)
        val fw1 = (1..3).map { CellPos(1, it) }.toSet()
        val bw1 = makeBoard(3, 5, fw1, listOf(s3))
        val stw1 = GameState(bw1).apply { for (c in fw1) known[c] = 'A' }
        trWrong.track(bw1, stw1, listOf('A', 'B', 'C', 'D', 'E', 'F'), scrMy = 0, scrOpp = 5, oppScoreStable = true, turnTimerSec = 25)
        assertEquals(5, trWrong.oppScore)
        assertEquals(1, trWrong.opponentProfile.totalWrongGuesses)
    }
}
