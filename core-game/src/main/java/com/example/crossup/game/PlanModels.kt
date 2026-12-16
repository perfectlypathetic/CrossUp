package com.example.crossup.game

import com.example.crossup.parser.CellPos

/** Boş hücre sayısı bunun altına inince "son 4 tur" başlar. */
const val ENDGAME_EMPTY_LIMIT = 12

/** Ön-Son4 alt küme araması ve torba-parite değerlendirmesinin üst boş hücre sınırı. */
const val PRE_ENDGAME_EMPTY_LIMIT = 18

/**
 * Son 4 kesin hesap için hücre başına en düşük kabul edilebilir harf tahmini güveni.
 * [Inference] içindeki `UNTRUSTED_SINGLE_CAP` (0.72) ile uyumludur: tek yuvalı baskın
 * TDK adayları kabul edilir, iki veya daha fazla belirsiz aday (<= 0.58) reddedilir.
 */
const val ENDGAME_MIN_GUESS_P = 0.70

/**
 * PUANLAMA:
 *  - Koyduğun her harf +1 puan.
 *  - Bir kelimeyi BİTİREN hamlede, o kelimede bu tur koyduğun harflerin her biri FINISH_LETTER_POINTS (=2) puan
 *    (birden fazla kelimeyi aynı anda bitiren harf her kelime için ayrı puan alır).
 *  - Tek turda 6 harfin tamamını koyana +6 bonus (BONUS_6_LETTERS = 6).
 */
const val FINISH_LETTER_POINTS = 2
const val BONUS_5_LETTERS = 0
const val BONUS_6_LETTERS = 6

data class Placement(val letter: Char, val cell: CellPos, val p: Double)

/** Rafta olup bu tur oynanmayan bir harf ve NEDEN oynanmadığı. */
data class HeldLetter(val letter: Char, val reason: String)

/** Plan değerlendirme bileşenleri (telemetri ve tanı logları için). */
data class EvBreakdown(
    val letterPts: Double,
    val finishBonus: Double,
    val rackBonus: Double,
    val riskDelta: Double
)

/**
 * @param swap          doluysa bu tur oynamak yerine bu harfler değiştirilmeli
 * @param held          oynanmayan harflerin nedenleri (bilgi eksikliği mi, strateji mi?)
 * @param unknownCells  hiçbir yuvadan bilgi gelmeyen (kelimesi bilinmeyen) boş hücreler
 * @param lines         ekranda gösterilecek açıklama satırları
 */
@Suppress("LongParameterList")
data class Plan(
    val placements: List<Placement>,
    val expectedValue: Double,
    val pass: Boolean,
    val swap: List<Char> = emptyList(),
    val held: List<HeldLetter> = emptyList(),
    val unknownCells: List<CellPos> = emptyList(),
    val lines: List<String> = emptyList(),
    val guesses: Map<CellPos, Char> = emptyMap(),
    val riskBefore: Double = 0.0,
    val riskAfter: Double = 0.0,
    val riskMul: Double = 1.0,
    val winProbabilityPct: Int? = null,
    val endgameDiff: Double? = null,
    val phaseTag: String = "",
    val solverPath: String = "",
    val evBreakdown: EvBreakdown? = null
) {
    override fun toString(): String =
        if (swap.isNotEmpty()) "DEĞİŞTİR " + swap.joinToString("")
        else if (pass) "PAS (EV=%.2f)".format(expectedValue)
        else placements.joinToString { "${it.letter}→(${it.cell.r + 1},${it.cell.c + 1}) %${(it.p * 100).toInt()}" } +
            "  EV=%.2f".format(expectedValue)
}

/**
 * @param endgame            "Son4" butonlarıyla son 4 tur başlatıldı mı
 * @param opponentMovesAfterMe bu hamleden sonra rakibin oynayacağı hamle sayısı (0 ise son hamle)
 * @param myScore / oppScore  izlenen puanlar
 * @param poolSize           çekilebilecek (torbada kalan) harf sayısı tahmini; 0 ise harf değiştirilemez
 * @param oppRackSize        rakibin rafındaki harf sayısı tahmini
 * @param seq                son 4 turda BENİM bir sonraki hamlemden itibaren sıra (true = ben)
 * @param oppHeld            rakibin elinde şu an TUTTUĞU harf sayısı (kimliği bilinmez).
 *                           OYUN KURALI: oynayan kişiye harfler hemen tamamlanmaz; sırası tekrar
 *                           gelince eksik harfler torbadan RASTGELE verilir. Yani rakibin eli şu an
 *                           (6 - son turda oynadığı/değiştirdiği) kadardır; sırası gelince
 *                           min(6 - oppHeld, torba) yeni rastgele harf çeker. 0 = bilinmiyor.
 */
@Suppress("LongParameterList")
class TurnContext(
    val endgame: Boolean,
    val myMovesLeft: Int,
    val opponentMovesAfterMe: Int,
    val myScore: Int = 0,
    val oppScore: Int = 0,
    val poolSize: Int = 0,
    val oppRackSize: Int = 6,
    val seq: List<Boolean> = emptyList(),
    val oppHeld: Int = 0,
    val wentFirst: Boolean? = null,
    val myReserve: Int = 0,
    val oppReserve: Int = 0,
    val fairSplitActive: Boolean = false
)

class PlannerConfig(
    val oppKnows: Double = 0.85,        // rakibin kelimeyi bildiği varsayımı
    val unknownHold: Double = 0.25,     // kelimesi bilinmeyen hücre için rakibin harfe sahip olma çarpanı
    val bonus5: Int = BONUS_5_LETTERS,
    val bonus6: Int = BONUS_6_LETTERS,
    val maxUnknownForSwap: Int = 2,     // bundan fazla bilinmeyen hücre varsa harf değiştirme önerilmez
    val minUsefulP: Double = 0.55,      // bu ihtimalin altı "düşük ihtimal" sayılır
    val leadEntryBonus: Double = 1.0,   // son 4 ele önde girmenin değeri
    val heldMatch: Double = 0.35        // rakibin ELDE TUTTUĞU harflerin aradığımız harf olma payı (tutulan harfler çoğunlukla "işe yaramaz" harflerdir)
)

/**
 * Tur bağlamı yardımcısı (eski kodla uyum için tutuldu).
 */
object Phase {
    fun context(st: GameState, myMovesLeft: Int, oppMovesAfterMyMove: Int) =
        TurnContext(st.inEndgame(), myMovesLeft, oppMovesAfterMyMove)
}
