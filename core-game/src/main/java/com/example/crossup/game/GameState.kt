package com.example.crossup.game

import com.example.crossup.parser.*

val TR: java.util.Locale = java.util.Locale("tr", "TR")

/** Türkçe harfin noktasız/çengelsiz temeli (Ö→O, Ü→U, İ→I, Ç→C, Ş→S, Ğ→G). */
fun trBase(ch: Char): Char = when (ch) {
    'Ö' -> 'O'; 'Ü' -> 'U'; 'İ' -> 'I'; 'Ç' -> 'C'; 'Ş' -> 'S'; 'Ğ' -> 'G'
    else -> ch
}

/**
 * Tahtadan OKUNAN harf [board] ile kelimedeki harf [word] uyuşuyor mu?
 * Harf okuyucu nokta/çengeli (Ö'nün noktaları, İ'nin noktası…) kaçırabildiği için
 * O↔Ö, U↔Ü, I↔İ, C↔Ç, S↔Ş, G↔Ğ uyumlu sayılır.
 */
fun boardLetterFits(board: Char, word: Char): Boolean = board == word || trBase(board) == trBase(word)

/** Bir kelime yuvası için aday cevap, (göreli) olasılık ağırlığı ve güvenilir kaynak bilgisi. */
data class Candidate(
    val word: String,
    val weight: Double,
    val fromDb: Boolean = false,
    val fromNote: Boolean = false
)

/**
 * Tahtanın mantıksal durumu.
 *  - known: tahtada duran DOĞRU harfler (yanlışlar zaten geri gidiyor, tahtada kalmaz).
 *  - cands: her yuva için ipucu çözücünün verdiği adaylar.
 * Kullanıcı veya rakip doğru harf koyunca known güncellenir; rakibin hamlesi
 * iki ekran görüntüsünün farkından (yeni dolan hücreler) çıkarılır.
 */
class GameState(
    val board: ParsedBoard,
    var myScore: Int = 0,
    var oppScore: Int = 0
) {
    val known = HashMap<CellPos, Char>()
    val cands = HashMap<WordSlot, List<Candidate>>()
    /** Kullanıcının boş hücrelere yazdığı (çelişkisiz) not harfleri; adayı olmayan yuvalarda Inference yedeği. */
    val cellNotes = HashMap<CellPos, Char>()
    /** Önceki turlarda konulup yanlış çıkan harfler: bu hücrelere bu harfler bir daha konulmaz. */
    val forbidden = HashMap<CellPos, Set<Char>>()

    fun isForbidden(p: CellPos, ch: Char): Boolean =
        forbidden[p]?.contains(ch.toString().uppercase(TR)[0]) == true

    /** Dolu sayılan hücreler: harfi okunmuş olanlar + FILLED türündekiler. */
    fun isFilled(p: CellPos) = p in known || board.kinds[p.r][p.c] == CellKind.FILLED

    fun emptyCells(): List<CellPos> = board.cellsOf(CellKind.EMPTY).filter { it !in known }

    fun emptyIn(slot: WordSlot) = slot.cells.count { !isFilled(it) }

    fun slotsAt(p: CellPos) = board.slots.filter { p in it.cells }

    /** Oyun sonu fazı: boş hücre sayısı 12'nin altına inince son 4 tur başlar. */
    fun inEndgame() = emptyCells().size < 12
}
