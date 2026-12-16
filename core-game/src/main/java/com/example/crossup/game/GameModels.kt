package com.example.crossup.game

import com.example.crossup.logging.CoreLog
import com.example.crossup.parser.CellKind
import com.example.crossup.parser.CellPos
import com.example.crossup.parser.ParsedBoard
import java.util.concurrent.ConcurrentHashMap

/**
 * Kullanıcının kalemle yazdığı NOTLAR (tahmin harfleri). Oyunun kendisine yazılmaz, sadece
 * ekranda bizim katmanda görünür. Analiz bunları "kullanıcının tahmini" diye kullanır.
 */
class NoteBook {
    private val m = ConcurrentHashMap<CellPos, Char>()
    val size get() = m.size
    fun isEmpty() = m.isEmpty()
    fun get(p: CellPos): Char? = m[p]
    fun put(p: CellPos, ch: Char) { m[p] = ch }
    fun remove(p: CellPos) { m.remove(p) }
    fun clear() { m.clear() }
    fun snapshot(): Map<CellPos, Char> = HashMap(m)

    /** Artık boş olmayan (oyunda dolmuş) veya tahta dışında kalan hücrelerin notlarını siler. */
    fun prune(board: ParsedBoard): Int {
        var n = 0
        for (p in m.keys.toList()) {
            val ok = p.r in 0 until board.rows && p.c in 0 until board.cols &&
                board.kinds[p.r][p.c] == CellKind.EMPTY
            if (!ok) { m.remove(p); n++ }
        }
        return n
    }
}

/** Son 4 tur sırası. Kullanıcı butonla başlatır; her turdan sonra "ilerle" ile bir adım atlanır. */
class TurnTracker {
    var endgame = false; private set
    private var seq: List<Boolean> = emptyList()   // true = ben
    private var idx = 0

    fun start(meFirst: Boolean) {
        seq = if (meFirst) listOf(true, false, true, false) else listOf(false, true, false, true)
        idx = 0; endgame = true
        CoreLog.i("Turns", "Son4 başlatıldı: ilk sıra ${if (meFirst) "BENDE" else "RAKİPTE"} → sıra=${seq.joinToString("") { if (it) "B" else "R" }}")
    }

    /** Sırayı bir adım ilerletir. Son 4 başlamadıysa veya bittiyse false döner. */
    fun advance(): Boolean {
        if (!endgame || idx >= seq.size) return false
        idx++
        CoreLog.i("Turns", "sıra ilerletildi → $label")
        return true
    }

    fun reset() { endgame = false; seq = emptyList(); idx = 0; CoreLog.i("Turns", "tur takibi sıfırlandı") }

    val finished get() = endgame && idx >= seq.size
    val nextIsMine get() = seq.getOrNull(idx) == true
    val myTurnsLeft get() = seq.drop(idx).count { it }
    /** Benim bir sonraki hamlemden itibaren kalan sıra (true = ben). Çözücü bunu kullanır. */
    val seqFromMyNext: List<Boolean> get() {
        val rest = seq.drop(idx)
        val i = rest.indexOf(true)
        return if (i < 0) emptyList() else rest.drop(i)
    }
    /** Benim bir sonraki hamlemden sonra rakibin kalan hamle sayısı. */
    val oppAfterNextMine: Int get() {
        val rest = seq.drop(idx); val i = rest.indexOf(true)
        return if (i < 0) 0 else rest.drop(i + 1).count { !it }
    }
    val label get() = if (!endgame) "normal faz" else if (finished) "oyun bitti" else
        "son4: sıra ${if (nextIsMine) "BENDE" else "RAKİPTE"} (${idx + 1}/4)"

    companion object {
        /** Benim sıramla başlayan `remainingTurns` uzunluğunda alternatif sıra (B, R, B, ...). */
        fun seqOfLength(remainingTurns: Int): List<Boolean> {
            val n = remainingTurns.coerceIn(1, 5)
            return List(n) { it % 2 == 0 }
        }
    }
}

@Suppress("LongParameterList")
class Analysis(
    val board: ParsedBoard, val rack: List<Char>, val plan: Plan,
    val note: String,
    val solvedSlots: Int = 0,
    val totalSlots: Int = 0,
    val noteWarn: String = "",
    val hudBadge: HudBadge = HudBadge()
)

/** "Öğren" butonunun sonucu. */
class LearnResult(
    val fullSlots: Int,      // tamamen dolu yuva sayısı
    val added: Int,          // veritabanına yeni eklenen kelime sayısı
    val unreadCells: Int,    // harfi okunamayan dolu hücre sayısı
    val total: Int,          // veritabanındaki toplam kelime
    val confirmMode: Boolean = false,  // true: kelimeler kaydedilmedi, onay listesine gitti
    val queued: Int = 0,     // onay bekleyen (tahtadan okunan) yeni kelime sayısı
    val unsolved: Int = 0,   // cevabı bilinmeyen (çözülmemiş) yuva sayısı
    val sessionId: String? = null
)

/** Onay listesine yazılan kayıtların özeti. */
class PendResult(val words: Int, val unsolved: Int, val sessionId: String? = null)
