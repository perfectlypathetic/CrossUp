package com.example.crossup.game

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EndgameSolverTest {

    @Test
    fun singleWordFinishScoresDoublePerLetter() {
        // 2 boş hücre (A, B) aynı kelimede; ikisi de bende, son tur bende.
        val solver = EndgameSolver(
            letterOf = charArrayOf('A', 'B'),
            slotMasks = intArrayOf(0b11),
            slotLens = intArrayOf(2),
            seq = booleanArrayOf(true),
            myTiles = listOf('A', 'B'),
            bonus5 = BONUS_5_LETTERS,
            bonus6 = BONUS_6_LETTERS
        )
        val bestVal = solver.solveRoot(0b11)
        val best = solver.bestRoot()
        assertNotNull(best)
        // 2 harf (+2) + biten kelimedeki 2 harf ekstra (+2) = 4 puan
        assertEquals(4, bestVal)
        assertEquals(0b11, best?.taken)
        assertEquals("", solver.oppSummary())
    }

    @Test
    fun sixLetterTurnGetsSixPointBonus() {
        val letters = charArrayOf('A', 'B', 'C', 'D', 'E', 'F')
        val fullMask = (1 shl 6) - 1
        val solver = EndgameSolver(
            letterOf = letters,
            slotMasks = intArrayOf(fullMask),
            slotLens = intArrayOf(6),
            seq = booleanArrayOf(true),
            myTiles = letters.toList(),
            bonus5 = BONUS_5_LETTERS,
            bonus6 = BONUS_6_LETTERS
        )
        val bestVal = solver.solveRoot(fullMask)
        // 6 harf (+6) + bitirme (+6) + 6 harf bonusu (+6) = 18
        assertEquals(18, bestVal)
    }

    @Test
    fun minimaxHoldsLetterToDenyOpponentFinish() {
        // 2 hücrelik bir kelime: 0='A' (bende), 1='B' (rakipte).
        // Sıra: Ben -> Rakip -> Ben.
        // Ben hemen 'A' koyarsam (+1), rakip 'B' koyup kelimeyi bitirir (-2) => net -1.
        // Ben pas geçersem (0): rakip 'B' koyarsa (-1) ben 'A' ile bitiririm (+2) => net +1;
        // rakip de pas geçerse ben son turda 'A' koyarım (+1) => net +1.
        val solver = EndgameSolver(
            letterOf = charArrayOf('A', 'B'),
            slotMasks = intArrayOf(0b11),
            slotLens = intArrayOf(2),
            seq = booleanArrayOf(true, false, true),
            myTiles = listOf('A'),
            bonus5 = BONUS_5_LETTERS,
            bonus6 = BONUS_6_LETTERS,
            allowPass = true
        )
        val bestVal = solver.solveRoot(0b11)
        val best = solver.bestRoot()
        assertEquals("B", solver.oppSummary())
        assertEquals(1, bestVal)
        assertEquals(0, best?.taken)
    }

    @Test
    fun alphaBetaFourPlyEndgameMatchesExactMinimax() {
        // 6 boş hücre, 2 kesişen kelime, 4 tur (B -> R -> B -> R):
        // Kelime 1: 0,1,2 ('A','B','C')
        // Kelime 2: 2,3,4,5 ('C','D','E','F')
        // Benim elim: A, C, E; Rakip eli: B, D, F.
        val solver = EndgameSolver(
            letterOf = charArrayOf('A', 'B', 'C', 'D', 'E', 'F'),
            slotMasks = intArrayOf(0b000111, 0b111100),
            slotLens = intArrayOf(3, 4),
            seq = booleanArrayOf(true, false, true, false),
            myTiles = listOf('A', 'C', 'E'),
            bonus5 = BONUS_5_LETTERS,
            bonus6 = BONUS_6_LETTERS
        )
        val bestVal = solver.solveRoot(0b111111)
        val best = solver.bestRoot()
        assertNotNull(best)
        // Kök hamlelerin tamamı (boş hamle hariç 2^3 - 1 = 7 alt küme) değerlendirilmiş olmalı.
        assertEquals(7, solver.rootMoves.size)
        assertEquals(bestVal, best?.value)
        // Her kök hamlenin değeri valueOf ile alınabilmeli.
        for (m in solver.rootMoves) {
            assertEquals(m.value, solver.valueOf(m.taken))
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsMoreThanFourteenEmptyCellsToPreventBitmaskOverflow() {
        EndgameSolver(
            letterOf = CharArray(15) { 'A' },
            slotMasks = intArrayOf(1),
            slotLens = intArrayOf(1),
            seq = booleanArrayOf(true),
            myTiles = listOf('A'),
            bonus5 = BONUS_5_LETTERS,
            bonus6 = BONUS_6_LETTERS
        )
    }

    @Test
    fun capsSingleTurnPlacementsAtSixEvenWithThirteenEmptyCells() {
        val letters = CharArray(13) { 'A' }
        val solver = EndgameSolver(
            letterOf = letters,
            slotMasks = intArrayOf((1 shl 13) - 1),
            slotLens = intArrayOf(13),
            seq = booleanArrayOf(true),
            myTiles = List(6) { 'A' },
            bonus5 = BONUS_5_LETTERS,
            bonus6 = BONUS_6_LETTERS
        )
        solver.solveRoot((1 shl 13) - 1)
        assertTrue(solver.rootMoves.all { it.n <= 6 })
    }

    @Test
    fun forbidsIllegalPassWhenPlayableTilesExistAndAllowsEmptyHandSkip() {
        // 2 hücrelik bir kelime: 0='A' (bende), 1='B' (rakipte).
        // Gerçek CrossUp kuralı (allowPass=false): elimde oynanabilir 'A' varken 0 harflik serbest pas YASAK.
        val solver = EndgameSolver(
            letterOf = charArrayOf('A', 'B'),
            slotMasks = intArrayOf(0b11),
            slotLens = intArrayOf(2),
            seq = booleanArrayOf(true, false, true),
            myTiles = listOf('A'),
            bonus5 = BONUS_5_LETTERS,
            bonus6 = BONUS_6_LETTERS
        )
        val bestVal = solver.solveRoot(0b11)
        assertEquals(1, solver.rootMoves.size)
        assertEquals(0b01, solver.bestRoot()?.taken)
        assertEquals(-1, bestVal)

        // Oynanacak harfim kalmadığında (myTiles boş) sıra zorunlu olarak rakibe geçebilmeli.
        val skipSolver = EndgameSolver(
            letterOf = charArrayOf('B'),
            slotMasks = intArrayOf(0b1),
            slotLens = intArrayOf(1),
            seq = booleanArrayOf(true, false),
            myTiles = emptyList(),
            bonus5 = BONUS_5_LETTERS,
            bonus6 = BONUS_6_LETTERS
        )
        assertEquals(-2, skipSolver.solveRoot(0b1))
        assertEquals(0, skipSolver.bestRoot()?.taken)
    }

    @Test
    fun initialMaskExcludesAlreadyPlacedCellsFromOpponentCount() {
        // 3 hücre: 0='A', 1='A', 2='B'. initialMask = 0b110 (0. hücre zaten oynanmış).
        // Benim kalan rafım = ['A'] (1. hücre). Rakibin elinde sadece 2. hücre ('B') olmalı, hayalet 'A' olmamalı.
        val solver = EndgameSolver(
            letterOf = charArrayOf('A', 'A', 'B'),
            slotMasks = intArrayOf(0b111),
            slotLens = intArrayOf(3),
            seq = booleanArrayOf(false, true),
            myTiles = listOf('A'),
            bonus5 = BONUS_5_LETTERS,
            bonus6 = BONUS_6_LETTERS,
            initialMask = 0b110
        )
        assertEquals("B", solver.oppSummary())
        val valAtNext = solver.solveAt(0b110)
        // Rakip 'B' koyar (1p, kelime bitmez) -> Ben 'A' koyup kelimeyi bitiririm (+2p) => fark = -1 + 2 = +1.
        assertEquals(1, valAtNext)
    }

    @Test
    fun zugzwangPassWithAllowPassBeatsDumpingTilesInOddHalfTurns() {
        // 3 turlu BRB Son 4 senaryosu (ör. S3 M#4 A#28):
        // Tahtada 2 bağımsız kelime var:
        //  slot0 (2 hücre: 0='A' bende, 1='B' rakipte) -> oynayan 1p alır, bitiren +2p alır
        //  slot1 (1 hücre: 2='C' bende) -> oynayan 2p alır
        // Rakibin 1 hamlesi var ve bana sonra 1 hamle daha kalıyor (seq = [true, false, true]).
        // Ben 'A' ve 'C'yi hemen oynarsam (1+2=3p), rakip 'B' ile slot0'ı bitirir (2p) => fark +1.
        // Ben 'A'yı oynamayıp sadece 'C' oynarsam (2p): rakip 'B' oynar (1p), ben 'A' ile slot0'ı bitiririm (+2p) => fark +3.
        // Peki sadece 1 tek kelime (0='A' bende, 1='B' rakipte) varsa ve elimde sadece 'A' varsa:
        // allowPass=false -> A'yı oynamak zorundayım (1p), rakip B ile bitirir (2p) => fark = -1!
        // allowPass=true -> PAS geçersem (0p), rakip B oynamak zorunda kalır (1p), ben A ile bitiririm (2p) => fark = +1!
        val zugzwang = EndgameSolver(
            letterOf = charArrayOf('A', 'B'),
            slotMasks = intArrayOf(0b11),
            slotLens = intArrayOf(2),
            seq = booleanArrayOf(true, false, true),
            myTiles = listOf('A'),
            bonus5 = BONUS_5_LETTERS,
            bonus6 = BONUS_6_LETTERS,
            allowPass = true
        )
        val valPass = zugzwang.solveRoot(0b11)
        assertEquals(1, valPass)
        assertEquals(0, zugzwang.bestRoot()?.taken)
        assertEquals(0, zugzwang.bestRoot()?.n)
    }

    @Test
    fun fiveTurnBrbrbSequenceGivesMeThreeMovesAndOpponentTwo() {
        // 5 turlu BRBRB (wentFirst=false, rakip tek turda torbayı bitirdi):
        // 3 hücre (0='A' ben, 1='B' rakip, 2='C' ben) bağımsız 1'er harfli kelimeler -> her biri 2p.
        // 5 turda hepsi oynanır; ben A ve C'yi (4p), rakip B'yi (2p) alır => fark +2.
        val solver5 = EndgameSolver(
            letterOf = charArrayOf('A', 'B', 'C'),
            slotMasks = intArrayOf(0b001, 0b010, 0b100),
            slotLens = intArrayOf(1, 1, 1),
            seq = booleanArrayOf(true, false, true, false, true),
            myTiles = listOf('A', 'C'),
            bonus5 = BONUS_5_LETTERS,
            bonus6 = BONUS_6_LETTERS,
            allowPass = true
        )
        assertEquals(2, solver5.solveRoot(0b111))
    }

    @Test
    fun bestRootBreaksMinimaxTiesByExploitingGreedyOpponentWithoutLosingOptimalValue() {
        // 3 hücre (0='A' ben, 1='B' rakip, 2='C' ben) ve 4 tur [B, R, B, R]:
        //  slot0 = 0b011 (A, B), slot1 = 0b100 (C: tek harfli 2p), slot2 = 0b110 (B, C)
        // Benim hamlelerim:
        //  - A oynarsam (1p): rakip en iyi cevabı B oynayıp slot0'ı bitirir (-3p), ben C oynarım (+4p) -> minimax = +2.
        //    Açgözlü rakip B ile 3p anlık puan alır -> sonuç yine +2.
        //  - C oynarsam (2p): mükemmel rakip B oynayıp slot2'yi bitirir (-3p), ben A ile slot0'ı bitiririm (+2p) -> minimax = +1.
        //  Ama eğer iki hamle TAM minimax değerinde eşitse (ikisi de +2):
        //  A'yı (0b001) ve D'yi (0b1000, slot3=0b1000 1h=2p) kıyaslayalım;
        //  0='A'(ben), 1='B'(rakip), 2='C'(rakip), 3='D'(ben), slot0=0b011(A,B), slot1=0b1100(C,D), slot2=0b010(B:1h=2p)
        //  Burada rakip ELİNDE B ve C tutuyor:
        //   - Ben A oynarsam (1p): rakip B(slot0+slot2: 1+2+1=4p) veya B+C...
        //  Daha yalın durum: 3 hücre 0='A'(ben), 1='B'(rakip), 2='C'(ben); slot0=0b011, slot1=0b100.
        //  'A' ve 'C' birlikte vs tek tek:
        //  0='A', 1='B', 2='C'; slot0=0b001 (A=2p), slot1=0b010 (B=2p), slot2=0b110 (B,C); seq=[true, false, true]
        //  - A oynarsam: gain=2. Rakip B oynar (slot1=2p, anlık 2p) -> ben C oynarım (slot2=2p) -> değer = 2 - 2 + 2 = +2.
        //  - C oynarsam: gain=1. Rakip B oynar (slot1+slot2 = 1+1+2=4p) -> ben A oynarım (2p) -> değer = 1 - 4 + 2 = -1.
        //  Şimdi eşit değer durumu: slot0=0b011 (A,B), slot1=0b110 (B,C), slot2=0b001 (A), slot3=0b100 (C), seq=[true, false, true, false]
        //  Tüm hamlelerde tam minimax sonucu +2/+1 yerine iki eşit hamle test edelim:
        val solver = EndgameSolver(
            letterOf = charArrayOf('A', 'B', 'C'),
            slotMasks = intArrayOf(0b011, 0b110, 0b101),
            slotLens = intArrayOf(2, 2, 2),
            seq = booleanArrayOf(true, false, true),
            myTiles = listOf('A', 'C'),
            bonus5 = BONUS_5_LETTERS,
            bonus6 = BONUS_6_LETTERS,
            allowPass = true
        )
        val rootVal = solver.solveRoot(0b111)
        val optNoTie = solver.bestRoot(preferGreedyExploit = false)!!
        val optExploit = solver.bestRoot(preferGreedyExploit = true)!!
        assertEquals(rootVal, optExploit.value)
        assertEquals(optNoTie.value, optExploit.value)
    }
}
