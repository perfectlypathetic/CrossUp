package com.example.crossup.game

import android.content.Context
import android.graphics.Bitmap
import com.example.crossup.GameLog
import com.example.crossup.ai.AskLetter
import com.example.crossup.ai.ClueDb
import com.example.crossup.ai.LetterReader
import com.example.crossup.ai.LetterDb
import com.example.crossup.ai.PendingEntry
import com.example.crossup.ai.PendingStore
import com.example.crossup.ai.TdkMatcher
import com.example.crossup.parser.*
import java.util.concurrent.ConcurrentHashMap

class GameController(ctx: Context) {
    companion object {
        /**
         * TDK teşhisi. true = analiz notunda her ipucu için OCR'ın okuduğu yazı ve
         * sözlüğün neden çözdüğü / çözemediği görünür. Sorun çözülünce false yap.
         */
        const val DEBUG_TDK = false

        /** Notla uyuşan adayların ağırlığı bununla çarpılır (kullanıcının tahmini = güçlü ipucu, kesin değil). */
        const val NOTE_BOOST = 3.0
    }

    private val parser = GridParser()
    private val letters = LetterReader(ctx)
    private val db = ClueDb.get(ctx)
    private val tdk = TdkMatcher(ctx)
    private val appCtx: Context = ctx.applicationContext
    private val pendingStore = PendingStore.get(ctx)
    val turns = TurnTracker()

    /** Kullanıcının kalem notları (tahmin harfleri). */
    val notes = NoteBook()
    /** Analizin kendi çözdüğü/tahmin ettiği harfler (ekranda yeşil görünür, kullanıcı silebilir). */
    val solvedNotes = NoteBook()
    /** Kullanıcının yanlış diye sildiği otomatik çözümler; aynı harf bir sonraki analizde geri gelmez. */
    private val dismissedSolved = ConcurrentHashMap<CellPos, Char>()
    /** Kullanıcının tek tek sildiği yanlış tahmin harfleri; DB dışı TDK adaylarını elemek için de kullanılır. */
    private val rejectedSolved = ConcurrentHashMap<CellPos, MutableSet<Char>>()
    /** Oyuna konulup yanlış çıktığı için geri dönen harfler; o hücreye bir daha önerilmez (DB dahil). */
    private val wrongPlacements = ConcurrentHashMap<CellPos, MutableSet<Char>>()
    /** false ise notlar ekranda kalır ama analizde KULLANILMAZ. */
    @Volatile var useNotes = true

    fun putUserNote(p: CellPos, ch: Char) {
        notes.put(p, ch)
        solvedNotes.remove(p)
        dismissedSolved.remove(p)
        rejectedSolved.remove(p)
        val u = ch.toString().uppercase(TR)[0]
        wrongPlacements[p]?.let { set ->
            set.remove(u)
            if (set.isEmpty()) wrongPlacements.remove(p)
        }
        GameLog.d("Notes", "not yazıldı: $ch→(${p.r + 1},${p.c + 1}) toplamNot=${notes.size}")
    }

    fun removeNoteOrSolved(p: CellPos) {
        val oldNote = notes.get(p)
        notes.remove(p)
        val ch = solvedNotes.get(p)
        if (ch != null) {
            dismissedSolved[p] = ch
            rejectedSolved.computeIfAbsent(p) { ConcurrentHashMap.newKeySet() }.add(ch)
            solvedNotes.remove(p)
        }
        GameLog.d("Notes", "not/çözüm silindi @(${p.r + 1},${p.c + 1}): not=${oldNote ?: "-"} çözüm=${ch ?: "-"} (reddedilen=${dismissedSolved.size})")
    }

    fun clearAllNotes() {
        val n = notes.size
        val s = solvedNotes.size
        notes.clear()
        for ((p, ch) in solvedNotes.snapshot()) dismissedSolved[p] = ch
        rejectedSolved.clear()
        solvedNotes.clear()
        GameLog.i("Notes", "tüm notlar temizlendi: silinenNot=$n reddedilenÇözüm=$s")
    }

    private fun pruneDismissed(board: ParsedBoard) {
        for (p in dismissedSolved.keys.toList()) {
            val ok = p.r in 0 until board.rows && p.c in 0 until board.cols &&
                board.kinds[p.r][p.c] == CellKind.EMPTY
            if (!ok) dismissedSolved.remove(p)
        }
        for (p in rejectedSolved.keys.toList()) {
            val ok = p.r in 0 until board.rows && p.c in 0 until board.cols &&
                board.kinds[p.r][p.c] == CellKind.EMPTY
            if (!ok) rejectedSolved.remove(p)
        }
        for (p in wrongPlacements.keys.toList()) {
            val ok = p.r in 0 until board.rows && p.c in 0 until board.cols &&
                board.kinds[p.r][p.c] == CellKind.EMPTY
            if (!ok) wrongPlacements.remove(p)
        }
    }

    /** Okunmuş (tahtada duran) harf; bilinmiyorsa null. Not klavyesi kelime desenini göstermek için kullanır. */
    fun letterAt(p: CellPos): Char? = letterCache[p]

    init {
        GameLog.i("Game", "GameController oluşturuldu: DEBUG_TDK=$DEBUG_TDK | kayıtlı kelime=${db.size()} | harf şablonu=${LetterDb.get(ctx).size()} | TDK yüklü=${tdk.ready}")
    }

    private var signature = ""
    private val letterCache = HashMap<CellPos, Char>()
    /** Harfi GEVŞEK eşleşmeyle okunmuş (emin olunmayan) hücreler: bunlardan kelime öğrenilmez. */
    private val relaxedCells = HashSet<CellPos>()
    /** Oyun başında (ipuçları henüz silikleşmeden) yakalanan orijinal ipucu (ckey, bitmap) önbelleği: slotKey -> (ckey, clue). */
    private val gameClues = HashMap<String, Pair<String, Bitmap>>()
    /** Elle sıfırlama ("Yeni oyun") sonrasında Maç Özeti'nden Öğren basılırsa normal tahtadaki ipucu kırpmalarını korumak için yedek. */
    private var prevGameClues: Map<String, Pair<String, Bitmap>> = emptyMap()
    private var prevGameSlotKeys: Set<String> = emptySet()
    // NOT: Aşağıdaki üç önbellek yuva konumuna değil, İPUCU GÖRÜNTÜSÜNÜN parmak izine göre tutulur.
    // Izgara okuması bir an şaşsa / yeni oyun başlasa bile aynı ipucu bir daha sorulmaz / okunmaz.
    private val candCache = ConcurrentHashMap<String, List<Candidate>>()
    @Volatile private var candCacheDbSize = -1
    /** İpucu görüntüsünden okunan yazı (OCR). Sadece DOLU sonuçlar kalıcı tutulur. */
    private val ocrCache = ConcurrentHashMap<String, String>()
    /** OCR'ın yazı bulamadığı (resimli) ipuçları; sadece bu oyun için, yeni oyunda sıfırlanır. */
    private val ocrEmpty: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** Bu analizde TDK ile çözülen ipucu sayısı. */
    private var tdkHits = 0
    /** Teşhis satırları (DEBUG_TDK açıkken). */
    private val tdkDebug = ArrayList<String>()

    // ---------- Skor takibi (iki analiz arasındaki tahta farkından) ----------
    private var myScore = 0
    private var oppScore = 0
    private var prevFilled: Set<CellPos>? = null
    private var prevRack = ""
    private var prevPlan: Plan? = null
    private var lastWasMidTurnDraft = false
    private var prevScreenMyScore: Int? = null
    private var prevScreenOppScore: Int? = null
    private var lastSlotKeys: Set<String> = emptySet()
    private var canonicalBoard: ParsedBoard? = null

    // ---------- Rakibin eli takibi ----------
    // KURAL: oynayan kişiye harfler hemen tamamlanmaz. Rakip oynadıktan sonra elinde (6 - oynadığı)
    // harf KALIR; sırası tekrar gelince eksikler torbadan rastgele verilir.
    /** Rakibin son turda tahtaya koyduğu harf sayısı. -1 = bilinmiyor (ilk analiz). */
    private var oppLastPlayed = -1
    /** Kullanıcının "Rkp değiştirdi" tuşuyla bildirdiği, bir sonraki Analiz'de kullanılacak sayı. */
    private var oppSwapPending = 0
    /** Son turda rakibin değiştirdiği harf sayısı (Analiz'de uygulanmış hali). */
    private var oppSwapApplied = 0
    /** Bu analizde yeni bir tur algılandı mı (tahtaya harf eklendi veya raf değişti). */
    private var turnChanged = false
    /** Bu analizde rakibin tahtaya koyduğu harf sayısı (rakip harf koyduysa değiştirmiş olamaz: ya koyar ya değiştirir). */
    private var oppCellsNow = 0
    /** Bu analizde benim tahtaya yerleştirdiğim doğrulanan hücreler (plan dışına çıkılıp çıkılmadığını anlamak için). */
    private var lastMineCells: Set<CellPos> = emptySet()
    /** Bu analizde benim gerçekten hamle yaptığım algılandı mı (rakip ilk oynadıysa false). */
    private var lastIPlayed = false
    private var runNo = 0

    /**
     * Rakip son turunda harf değiştirdiyse (tahtada görünmez) her basışta +1; 6'dan sonra sıfırlanır.
     * KURAL: harf değiştirmek o turun hamlesidir; rakip değiştirdiyse harf koymamıştır, sıra bana geçmiştir.
     */
    fun addOppSwap(): String {
        oppSwapPending = if (oppSwapPending >= 6) 0 else oppSwapPending + 1
        GameLog.i("Game", "BUTON etkisi: rakip harf değiştirdi → bekleyen değişim=$oppSwapPending (bir sonraki Analiz'de uygulanır)")
        return if (oppSwapPending == 0) "Rakip harf değiştirmedi olarak işaretlendi."
        else "Rakip son turda $oppSwapPending harf değiştirdi (hamlesi buydu, harf koymadı). (Şimdi Analiz'e bas.)"
    }

    fun scoreLabel(): String = "Skor: ben $myScore – rakip $oppScore"

    /** Elle skor düzeltme (rakibin yanlış harfleri gibi görünmeyen şeyler için). */
    fun adjustScore(me: Boolean, delta: Int): String {
        if (me) myScore += delta else oppScore += delta
        GameLog.i("Score", "elle skor düzeltme: ${if (me) "ben" else "rakip"} ${if (delta > 0) "+" else ""}$delta → ${scoreLabel()}")
        return scoreLabel()
    }

    /** Yeni oyun: skorları ve tur sırasını sıfırlar. */
    fun resetGame(): String {
        GameLog.section("YENİ OYUN (elle sıfırlama)")
        GameLog.i("Game", "sıfırlanmadan önce: ${scoreLabel()} | ${turns.label}")
        myScore = 0; oppScore = 0
        prevFilled = null; prevPlan = null; prevRack = ""; lastWasMidTurnDraft = false
        prevScreenMyScore = null; prevScreenOppScore = null
        oppLastPlayed = -1; oppSwapPending = 0; oppSwapApplied = 0
        turns.reset()
        notes.clear()
        solvedNotes.clear()
        dismissedSolved.clear()
        rejectedSolved.clear()
        wrongPlacements.clear()
        if (gameClues.isNotEmpty()) {
            prevGameClues = HashMap(gameClues)
            prevGameSlotKeys = HashSet(lastSlotKeys)
        }
        gameClues.clear()
        signature = ""
        lastSlotKeys = emptySet()
        canonicalBoard = null
        letterCache.clear(); relaxedCells.clear(); ocrEmpty.clear()
        return "Sıfırlandı. " + scoreLabel()
    }

    /**
     * İki analiz arasında tahtaya eklenen hücrelerden puanları günceller.
     * Raf değiştiyse ve önceki planımdaki hücreler dolduysa onlar benimdir; kalanlar rakibindir.
     * Rakibin yanlış koyduğu (geri giden) harfler görünmez, gerekirse elle düzelt.
     */
    private fun trackScores(
        board: ParsedBoard,
        st: GameState,
        rack: List<Char>,
        rackUnread: Int = 0,
        scrMy: Int? = null,
        scrOpp: Int? = null
    ): String {
        val filledNow: Set<CellPos> = board.cellsOf(CellKind.FILLED).toSet()
        val pf = prevFilled
        val oldPlan = prevPlan
        val rackNow = rack.map { it.uppercaseChar() }.sorted().joinToString("")
        var msg = ""
        turnChanged = false
        oppCellsNow = 0
        lastMineCells = emptySet()
        lastIPlayed = false
        val psm = prevScreenMyScore
        val pso = prevScreenOppScore
        // Ekran skoru OCR'ının imkansız bir sıçrama (ör. "34" -> "344") üretmesini engelle:
        // her yeni harf en fazla +3 (harf + 2 kelime bitirme) ve her 6 harf +BONUS_6_LETTERS getirebilir.
        val newCountEst = if (pf == null) filledNow.size else filledNow.count { it !in pf }
        val maxPossibleGain = if (newCountEst > 0) {
            newCountEst * 3 + ((newCountEst + 5) / 6) * BONUS_6_LETTERS + 6
        } else {
            30
        }
        val baseMy = if (pf == null) 0 else minOf(myScore, psm ?: myScore)
        val baseOpp = if (pf == null) 0 else minOf(oppScore, pso ?: oppScore)
        val scrMyJumpBad = scrMy != null && scrMy > baseMy + maxPossibleGain
        val scrOppJumpBad = scrOpp != null && scrOpp > baseOpp + maxPossibleGain
        if (scrMyJumpBad) {
            GameLog.w("Score", "benim ekran skoru imkansız sıçrama (OCR hatası?): ekran=$scrMy > taban=$baseMy + üstSınır=$maxPossibleGain → yoksayıldı")
        }
        if (scrOppJumpBad) {
            GameLog.w("Score", "rakip ekran skoru imkansız sıçrama (OCR hatası?): ekran=$scrOpp > taban=$baseOpp + üstSınır=$maxPossibleGain → yoksayıldı")
        }
        val safeScrMy = if (scrMyJumpBad) null else scrMy
        val safeScrOpp = if (scrOppJumpBad) null else scrOpp
        val oppScoredZero = safeScrOpp != null && pso != null && safeScrOpp == pso
        GameLog.i("Score", "skor takibi: önceki doluluk=${pf?.size ?: "yok (ilk analiz)"} şimdi=${filledNow.size} raf=$rackNow önceki raf=${prevRack.ifEmpty { "yok" }} önceki plan=${oldPlan ?: "yok"} | ekranSkor=${safeScrMy ?: "?"}-${safeScrOpp ?: "?"} (önceki=${psm ?: "?"}-${pso ?: "?"})")
        if (pf == null) {
            if (filledNow.isEmpty()) {
                myScore = 0
                oppScore = 0
            } else {
                if (safeScrMy != null) myScore = safeScrMy
                if (safeScrOpp != null) oppScore = safeScrOpp
            }
        }
        var keepPrevRack = false
        if (pf != null) {
            val missingCells = pf.filter { it !in filledNow }
            if (missingCells.isNotEmpty()) {
                GameLog.w("Score", "önceki analizde dolu olup şimdi BOŞ görünen hücreler (${missingCells.size}): ${missingCells.joinToString(" ") { "(${it.r + 1},${it.c + 1})" }}")
            }
            val newCells = filledNow.filter { it !in pf }
            GameLog.i("Score", "yeni dolan hücreler (${newCells.size}): ${newCells.joinToString(" ") { "(${it.r + 1},${it.c + 1})=${st.known[it] ?: '?'}" }}")
            if (newCells.isNotEmpty()) {
                val myScoredOnScreen = safeScrMy != null && psm != null && safeScrMy > psm
                val myScoredZero = safeScrMy != null && psm != null && safeScrMy == psm
                val iPlayed = !myScoredZero && (
                    (oldPlan != null && oldPlan.placements.isNotEmpty() && rackNow != prevRack) ||
                    ((oppScoredZero || myScoredOnScreen) && rackNow != prevRack && (newCells.size <= 6 || myScoredOnScreen))
                )
                lastIPlayed = iPlayed
                GameLog.i("Score", "ben oynadım mı=$iPlayed (önceki plan yerleştirme=${oldPlan?.placements?.size ?: 0}, raf değişti=${rackNow != prevRack}, ekranRakipSıfırFark=$oppScoredZero, ekranBenSıfırFark=$myScoredZero, ekranBenArtış=$myScoredOnScreen)")
                val mine = HashSet<CellPos>()
                val mineLetters = ArrayList<Char>()
                if (iPlayed) {
                    if (oldPlan != null) {
                        for (pl in oldPlan.placements) {
                            if (pl.cell in newCells) {
                                val k = st.known[pl.cell]
                                if (k == null || k.uppercaseChar() == pl.letter.uppercaseChar()) {
                                    mine.add(pl.cell)
                                    mineLetters.add(k?.uppercaseChar() ?: pl.letter.uppercaseChar())
                                }
                            }
                        }
                    }
                    // Planın öngörmediği ama kullanıcının kendi rafından koyduğu ek harfleri yakala:
                    // 1) Önce raftan eksilen (yeni rafta olmayan) harfleri eşle.
                    // 2) Rakip puan almadıysa (oppScoredZero) ya da 6 yeni hücrenin tamamı önceki raftan çıkıyorsa,
                    //    oyuncu oynayıp torbadan aynı harfi yeniden çekmiş olabilir: rackNow çıkarmadan da eşle.
                    if ((mine.isNotEmpty() || oppScoredZero || myScoredOnScreen) && rackUnread == 0 && prevRack.isNotEmpty() && mine.size < 6) {
                        val need = HashMap<Char, Int>()
                        for (ch in prevRack) need[ch] = (need[ch] ?: 0) + 1
                        for (ch in rackNow) {
                            val v = need[ch] ?: 0
                            if (v > 1) need[ch] = v - 1 else need.remove(ch)
                        }
                        for (ch in mineLetters) {
                            val v = need[ch] ?: 0
                            if (v > 1) need[ch] = v - 1 else need.remove(ch)
                        }
                        for ((ch, count) in need) {
                            var rem = count
                            for (c in newCells) {
                                if (rem <= 0 || mine.size >= 6) break
                                if (c in mine) continue
                                if (st.known[c]?.uppercaseChar() == ch) {
                                    mine.add(c)
                                    mineLetters.add(ch)
                                    rem--
                                    GameLog.i("Score", "plan dışı kendi harfim raf farkından eşlendi: $ch→(${c.r + 1},${c.c + 1})")
                                }
                            }
                        }
                        if (mine.size < 6) {
                            val remCells = newCells.filter { it !in mine }
                            if (remCells.isNotEmpty() && remCells.size <= 6 - mine.size) {
                                val remPool = HashMap<Char, Int>()
                                for (ch in prevRack) remPool[ch] = (remPool[ch] ?: 0) + 1
                                for (ch in mineLetters) {
                                    val v = remPool[ch] ?: 0
                                    if (v > 1) remPool[ch] = v - 1 else remPool.remove(ch)
                                }
                                val temp = HashMap(remPool)
                                val allFit = remCells.all { c ->
                                    val ch = st.known[c]?.uppercaseChar() ?: return@all false
                                    val v = temp[ch] ?: 0
                                    if (v > 0) { temp[ch] = v - 1; true } else false
                                }
                                val allowRedrawn = oppScoredZero || (safeScrOpp == null && newCells.size == 6 && prevRack.length == 6 && allFit)
                                if (allowRedrawn) {
                                    for (c in remCells) {
                                        if (mine.size >= 6) break
                                        val ch = st.known[c]?.uppercaseChar() ?: continue
                                        val v = remPool[ch] ?: 0
                                        if (v > 0) {
                                            remPool[ch] = v - 1
                                            mine.add(c)
                                            mineLetters.add(ch)
                                            GameLog.i("Score", "plan dışı kendi harfim (aynı harf torbadan yeniden çekilmiş) eşlendi: $ch→(${c.r + 1},${c.c + 1})")
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                val opp = HashSet<CellPos>()
                for (c in newCells) if (c !in mine) opp.add(c)
                lastMineCells = mine
                GameLog.i("Score", "hücre sahipliği: benim=[${mine.joinToString(" ") { "(${it.r + 1},${it.c + 1})=${st.known[it] ?: '?'}" }}] rakibin=[${opp.joinToString(" ") { "(${it.r + 1},${it.c + 1})=${st.known[it] ?: '?'}" }}]")
                // PUANLAMA: koyulan her harf +1; bir kelimeyi bitiren hamlede o kelimedeki
                // harfler +2'şer (birden fazla kelimeyi bitiren harf her kelime için ayrı puan alır);
                // tek turda 6 harf koyana +BONUS_6_LETTERS (=6).
                // Kelimeyi bitiren: o kelimeye rakip dokunduysa rakip, yoksa ben.
                var finMineCount = 0
                var finOppCount = 0
                for (slot in board.slots) {
                    var mineInSlot = 0
                    var oppInSlot = 0
                    var complete = true
                    for (c in slot.cells) {
                        if (c !in filledNow) complete = false
                        if (c in mine) mineInSlot++
                        if (c in opp) oppInSlot++
                    }
                    if (complete && (mineInSlot > 0 || oppInSlot > 0)) {
                        if (oppInSlot > 0) finOppCount += oppInSlot else finMineCount += mineInSlot
                        val w = slot.cells.map { st.known[it] ?: '?' }.joinToString("")
                        GameLog.i("Score", "yuva TAMAMLANDI ${slotName(slot)} kelime=\"$w\" → ${if (oppInSlot > 0) "rakip" else "ben"} bitirdi (yeni=${if (oppInSlot > 0) oppInSlot else mineInSlot} harf x +$FINISH_LETTER_POINTS)")
                    }
                }
                val prevMy = myScore
                val prevOpp = oppScore
                var dMine = mine.size + finMineCount * (FINISH_LETTER_POINTS - 1)
                var dOpp = opp.size + finOppCount * (FINISH_LETTER_POINTS - 1)
                if (mine.size >= 6) dMine += BONUS_6_LETTERS else if (mine.size >= 5) dMine += BONUS_5_LETTERS
                if (opp.size >= 6) dOpp += BONUS_6_LETTERS else if (opp.size >= 5) dOpp += BONUS_5_LETTERS
                myScore += dMine
                oppScore += dOpp
                val scrRegressed = (safeScrMy != null && psm != null && safeScrMy < psm) ||
                    (safeScrOpp != null && pso != null && safeScrOpp < pso)
                if (scrRegressed) {
                    GameLog.w("Score", "ekran skoru geriledi (bildirim örtmesi?): ekran=${safeScrMy ?: "?"}-${safeScrOpp ?: "?"} < önceki=${psm ?: "?"}-${pso ?: "?"} → eşitleme atlandı")
                } else {
                    if (safeScrMy != null && ((psm != null && safeScrMy > psm) || (mine.isNotEmpty() && safeScrMy >= (psm ?: 0) && safeScrMy < myScore)) && safeScrMy != myScore) {
                        GameLog.i("Score", "benim skor ekran skoruyla eşitlendi: tahmin=$myScore → ekran=$safeScrMy")
                        myScore = safeScrMy
                    }
                    if (safeScrOpp != null && ((pso != null && safeScrOpp > pso) || (opp.isNotEmpty() && safeScrOpp >= (pso ?: 0) && safeScrOpp < oppScore)) && safeScrOpp != oppScore) {
                        GameLog.i("Score", "rakip skoru ekran skoruyla eşitlendi: tahmin=$oppScore → ekran=$safeScrOpp")
                        oppScore = safeScrOpp
                    }
                    if ((safeScrMy != null && safeScrMy != myScore) || (safeScrOpp != null && safeScrOpp != oppScore)) {
                        GameLog.d("Score", "ekran skoru eşitlenmedi: benim(tahmin=$myScore,ekran=${safeScrMy ?: "?"}) rakip(tahmin=$oppScore,ekran=${safeScrOpp ?: "?"})")
                    }
                }
                val shownMine = myScore - prevMy
                val shownOpp = oppScore - prevOpp
                fun fmtDelta(d: Int) = if (d >= 0) "+$d" else "$d"
                msg = "son hamleler: ben ${fmtDelta(shownMine)}, rakip ${fmtDelta(shownOpp)}"
                GameLog.i("Score", "SKOR GÜNCELLENDİ: ben ${fmtDelta(shownMine)} (hesap=+$dMine, harf=${mine.size}, bitiren harf=$finMineCount), rakip ${fmtDelta(shownOpp)} (hesap=+$dOpp, harf=${opp.size}, bitiren harf=$finOppCount) → ben=$myScore rakip=$oppScore | rakibin son turda koyduğu harf=${opp.size}")
                oppLastPlayed = opp.size       // rakibin elinde kalan harf = 6 - bu sayı
                oppCellsNow = opp.size
                turnChanged = true
            } else if (prevRack.isNotEmpty() && rackNow != prevRack) {
                val isSubRack = board.orangeSkipped > 0 && rackNow.length + board.orangeSkipped <= prevRack.length && run {
                    val counts = HashMap<Char, Int>()
                    for (ch in prevRack) counts[ch] = (counts[ch] ?: 0) + 1
                    rackNow.all { ch ->
                        val v = counts[ch] ?: 0
                        if (v > 0) { counts[ch] = v - 1; true } else false
                    }
                }
                if (isSubRack) {
                    // Kullanıcı raftan bazı harfleri tahtaya koymuş ama henüz onaylamamış (turuncu taş).
                    // Aynı tur içindeyiz: tur değişmedi, önceki tam rafı koru.
                    keepPrevRack = true
                    GameLog.i("Score", "tahtada ${board.orangeSkipped} onaylanmamış turuncu taş var → raf farkı aynı tur içi yerleştirme, tur değişmedi")
                } else if (oldPlan != null && oldPlan.swap.isNotEmpty()) {
                    // Ben harf değiştirdim: bu benim hamlemdi, sıra rakibe geçti. Rakibin ne yaptığı henüz bilinmiyor
                    // (yeni harf yok); rakibin elini etkileyen bir şey değişmedi.
                    GameLog.i("Score", "tahtaya yeni harf yok, rafım değişti ve planım HARF DEĞİŞTİRMEKTİ → kendi değiştirmem (hamlem bitti, sıra rakipte)")
                } else {
                    // Tahtaya yeni harf gelmedi ama rafım değişti: yeni tur, rakip harf koymadı (pas/değiştirme).
                    GameLog.i("Score", "tahtaya yeni harf yok ama rafım değişti → rakip harf koymadı (pas/değiştirme)")
                    oppLastPlayed = 0
                    turnChanged = true
                }
            } else {
                val scrRegressed = (safeScrMy != null && psm != null && safeScrMy < psm) ||
                    (safeScrOpp != null && pso != null && safeScrOpp < pso)
                if (!scrRegressed) {
                    if (safeScrMy != null && safeScrMy > myScore) {
                        GameLog.i("Score", "benim skor ekran skoruyla eşitlendi (tahta değişmedi): tahmin=$myScore → ekran=$safeScrMy")
                        myScore = safeScrMy
                    }
                    if (safeScrOpp != null && safeScrOpp > oppScore) {
                        GameLog.i("Score", "rakip skoru ekran skoruyla eşitlendi (tahta değişmedi): tahmin=$oppScore → ekran=$safeScrOpp")
                        oppScore = safeScrOpp
                    }
                }
            }
        }
        val scrValid = !((safeScrMy != null && psm != null && safeScrMy < psm) ||
            (safeScrOpp != null && pso != null && safeScrOpp < pso))
        if (filledNow.isEmpty()) {
            prevScreenMyScore = 0
            prevScreenOppScore = 0
        } else if (scrValid) {
            if (safeScrMy != null && safeScrMy >= (prevScreenMyScore ?: 0)) prevScreenMyScore = safeScrMy
            if (safeScrOpp != null && safeScrOpp >= (prevScreenOppScore ?: 0)) prevScreenOppScore = safeScrOpp
        }
        GameLog.i("Score", "takip sonucu: turnChanged=$turnChanged skor ben=$myScore rakip=$oppScore rakipSonOynadığı=$oppLastPlayed")
        prevFilled = filledNow
        lastWasMidTurnDraft = keepPrevRack
        if (!keepPrevRack) {
            prevRack = rackNow
            prevPlan = null
        }
        return msg
    }

    private fun slotKey(s: WordSlot) = "${s.dir}${s.clueCell.r},${s.clueCell.c}:${s.length}"

    /** Önbellek anahtarı: ipucu görüntüsünün parmak izi + cevap uzunluğu. */
    private fun clueId(ckey: String, length: Int) = "$ckey#$length"

    /** Tahtayı okumadan önce hafif renk sapmalarını normalize eder. Filtre kontrolü başlatma sırasında yapılır. */
    private fun prep(bmp: Bitmap): Bitmap = bmp.normalizeTint()

    private fun slotName(s: WordSlot) = "${if (s.dir == Dir.ACROSS) "→" else "↓"}(${s.clueCell.r + 1},${s.clueCell.c + 1})×${s.length}"

    private fun parseBoard(bmp: Bitmap): ParsedBoard {
        val t0 = System.currentTimeMillis()
        val board = parser.parse(BitmapPixelSource(bmp))
        if (board == null) {
            GameLog.e("Game", "IZGARA BULUNAMADI (ekran ${bmp.width}x${bmp.height}) - oyun ekranı açık mı?")
            error("Izgara bulunamadı (oyun ekranı açık mı?)")
        }
        if (board.rows < 6 || board.cols < 5 || board.slots.size < 6) {
            GameLog.w("Game", "ızgara eksik/bozuk okundu (${board.rows}x${board.cols}, ${board.slots.size} yuva) — ekranda pencere/animasyon olabilir")
            error("Izgara tam okunamadı (${board.rows}x${board.cols}, ${board.slots.size} yuva). Ekrandaki pencere kapanınca tekrar dene.")
        }
        GameLog.i("Game", "ızgara ${System.currentTimeMillis() - t0}ms'de okundu: ${board.rows}x${board.cols}, ${board.slots.size} yuva")
        return board
    }

    private fun candsText(c: List<Candidate>?): String =
        if (c.isNullOrEmpty()) "ADAY YOK" else c.take(6).joinToString(",") { it.word + "(" + GameLog.f(it.weight) + ")" } + (if (c.size > 6) " …+${c.size - 6}" else "")

    private fun mergeWithCanonical(can: ParsedBoard, cur: ParsedBoard): ParsedBoard {
        val mergedKinds = List(can.rows) { r ->
            List(can.cols) { c ->
                when {
                    can.kinds[r][c] == CellKind.CLUE -> CellKind.CLUE
                    cur.kinds[r][c] == CellKind.CLUE -> CellKind.FILLED
                    else -> cur.kinds[r][c]
                }
            }
        }
        return ParsedBoard(can.rows, can.cols, mergedKinds, cur.cellRects, can.slots, cur.orangeSkipped, cur.orangeCells)
    }

    /** Yeni oyun mu? İpucu hücrelerinin düzeni veya ipucu içerikleri değiştiyse her şeyi sıfırla. */
    private fun syncSignature(bmp: Bitmap, board: ParsedBoard): ParsedBoard {
        val keys: Set<String> = board.slots.map { slotKey(it) }.toSet()
        val sig = board.slots.joinToString("|") { slotKey(it) }
        var clueSame = 0
        var clueDiff = 0
        if (gameClues.isNotEmpty()) {
            for (s in board.slots) {
                val prev = gameClues[slotKey(s)] ?: continue
                val ck = db.key(bmp.crop(s.clueRect))
                if (ck == "BLANK" || ck.length < 258 || ck[256] != '@') continue
                if (ClueDb.sameKey(prev.first, ck)) clueSame++ else clueDiff++
            }
        }
        val pf = prevFilled
        val sameBoardGrowing = sig == signature && pf != null &&
            board.cellsOf(CellKind.FILLED).size >= pf.size
        val cluesChanged = !sameBoardGrowing && clueSame < 2 && clueDiff >= 2
        if (sig != signature || cluesChanged) {
            val denom = maxOf(1, maxOf(keys.size, lastSlotKeys.size))
            val overlap = keys.intersect(lastSlotKeys).size.toDouble() / denom
            val newGame = cluesChanged || (!(clueSame >= 2 && clueDiff == 0) && signature.isNotEmpty() && overlap < 0.5)
            val can = canonicalBoard
            if (newGame && can != null && signature.isNotEmpty() && board.cols == can.cols && board.rows < can.rows && board.slots.isNotEmpty()) {
                // Üstten/alttan gelen bildirim ("+12 Tüm harfleri koydu" vb.) ilk/son satırı kapatıp
                // ızgarayı 1..2 satır eksik ve kaymış okutabilir; aynı oyunsa durumu sıfırlama!
                var bestShift = 0
                var bestShiftOverlap = 0.0
                for (dr in 1..(can.rows - board.rows)) {
                    val shifted = board.slots.map { "${it.dir}${it.clueCell.r + dr},${it.clueCell.c}:${it.length}" }.toSet()
                    val ov = shifted.intersect(lastSlotKeys).size.toDouble() / shifted.size
                    if (ov > bestShiftOverlap) { bestShiftOverlap = ov; bestShift = dr }
                }
                if (bestShiftOverlap >= 0.6) {
                    GameLog.w("Game", "ızgara eksik/kaymış okundu (${board.rows}x${board.cols} vs ${can.rows}x${can.cols}, kayma=+$bestShift örtüşme=${GameLog.f(bestShiftOverlap)}) — bildirim/pencere üst satırı kapatmış olabilir, oyun durumu korundu")
                    error("Izgara eksik okundu (${board.rows}x${board.cols}). Ekrandaki bildirim kapanınca tekrar dene.")
                }
            }
            if (!newGame && can != null && board.rows == can.rows && board.cols == can.cols && !keys.containsAll(lastSlotKeys)) {
                val missing = lastSlotKeys - keys
                GameLog.i("Game", "ızgara geçici okuma farkı (yuva=${keys.size}→${can.slots.size} korundu, eksik=${missing.joinToString(" ")}) → harf önbelleği korundu")
                return mergeWithCanonical(can, board)
            }
            val addedSlots = if (lastSlotKeys.isEmpty()) emptySet() else keys - lastSlotKeys
            val removedSlots = if (lastSlotKeys.isEmpty()) emptySet() else lastSlotKeys - keys
            GameLog.i("Game", "ızgara imzası değişti: yuva=${keys.size} önceki yuva=${lastSlotKeys.size} örtüşme=${GameLog.f(overlap)} ipucu(aynı=$clueSame,farklı=$clueDiff) → ${if (signature.isEmpty()) "ilk okuma" else if (newGame) "YENİ OYUN algılandı: skor/tur/rakip eli sıfırlandı" else "aynı oyun (okuma farkı), harf önbelleği temizlendi"}" +
                (if (addedSlots.isNotEmpty()) "\n  eklenen yuvalar: ${addedSlots.joinToString(" ")}" else "") +
                (if (removedSlots.isNotEmpty()) "\n  çıkan yuvalar: ${removedSlots.joinToString(" ")}" else ""))
            // Harfler konuma bağlı olduğu için yeni düzende sıfırlanır. İpucu önbellekleri
            // (görüntüye bağlı) silinmez; sadece "yazı yok" listesi temizlenir.
            signature = sig; lastSlotKeys = keys; canonicalBoard = board
            letterCache.clear(); relaxedCells.clear(); ocrEmpty.clear()
            if (newGame) {
                turns.reset()
                myScore = 0; oppScore = 0
                prevFilled = null; prevPlan = null; prevRack = ""; lastWasMidTurnDraft = false
                prevScreenMyScore = null; prevScreenOppScore = null
                oppLastPlayed = -1; oppSwapPending = 0; oppSwapApplied = 0
                notes.clear()
                solvedNotes.clear()
                dismissedSolved.clear()
                rejectedSolved.clear()
                wrongPlacements.clear()
                gameClues.clear()
            }
        }
        return board
    }

    /** Oyun başındaki (silikleşmemiş) ipucu görüntülerini ve parmak izlerini yuva bazında bir kez saklar. */
    private fun captureClues(bmp: Bitmap, board: ParsedBoard) {
        if (gameClues.isEmpty() && prevGameClues.isNotEmpty()) {
            val keys = board.slots.map { slotKey(it) }.toSet()
            if (keys == prevGameSlotKeys) {
                var same = 0
                for (s in board.slots) {
                    val prev = prevGameClues[slotKey(s)] ?: continue
                    val ck = db.key(bmp.crop(s.clueRect))
                    if (ck == "BLANK" || ck.length < 258 || ck[256] != '@') continue
                    if (ClueDb.sameKey(prev.first, ck)) same++
                }
                if (same >= 2) {
                    gameClues.putAll(prevGameClues)
                    GameLog.i("Clue", "önceki oyunun orijinal ipuçları geri yüklendi (${gameClues.size} yuva, eşleşen=$same)")
                    return
                }
            }
        }
        var added = 0
        for (s in board.slots) {
            val sk = slotKey(s)
            if (sk in gameClues) continue
            val clue = bmp.crop(s.clueRect)
            val ck = db.key(clue)
            if (ck != "BLANK" && ck.length >= 258 && ck[256] == '@') {
                gameClues[sk] = ck to clue
                added++
            }
        }
        if (added > 0) GameLog.d("Clue", "ipucu görüntüsü yakalandı: +$added (toplam=${gameClues.size}/${board.slots.size})")
    }

    /** Yuva için oyun başında yakalanan orijinal ipucunu döndürür; yoksa güncel görüntüden okur. */
    private fun clueFor(bmp: Bitmap, s: WordSlot): Pair<String, Bitmap> {
        gameClues[slotKey(s)]?.let { return it }
        val clue = bmp.crop(s.clueRect)
        return db.key(clue) to clue
    }

    /** İpucu görüntüsündeki yazıyı bir kez OCR ile okur ve önbellekler. */
    private suspend fun readClueText(imgKey: String, crop: Bitmap): String {
        ocrCache[imgKey]?.let { return it }
        if (imgKey in ocrEmpty) return ""
        val text = tdk.readClue(crop)
        if (text.isEmpty()) ocrEmpty.add(imgKey) else ocrCache[imgKey] = text
        return text
    }

    /** Yazılı ipuçları için normalize edilmiş metin anahtarı, resimli ipuçları için görsel parmak izi döner. */
    private suspend fun resolveClueKey(imgKey: String, crop: Bitmap): String {
        val text = readClueText(imgKey, crop)
        return ClueDb.textKey(text) ?: imgKey
    }

    /**
     * NOT MODU için: sadece ızgarayı okur (harf okumaz, analiz yapmaz).
     * Oyunda dolmuş hücrelerin eski notlarını siler.
     */
    fun readGrid(rawBmp: Bitmap): ParsedBoard {
        GameLog.section("IZGARA OKU (not modu)")
        val bmp = prep(rawBmp)
        val board = syncSignature(bmp, parseBoard(bmp))
        captureClues(bmp, board)
        val removed = notes.prune(board)
        solvedNotes.prune(board)
        pruneDismissed(board)
        GameLog.i("Notes", "ızgara okundu: ${board.rows}x${board.cols}, not=${notes.size} (oyunda dolduğu için silinen=$removed)")
        return board
    }

    /**
     * Kullanıcı notlarını adaylara katar:
     *  - Veritabanından (ClueDb) gelen adaylar varsa ve notla çelişiyorsa:
     *    - Kullanıcı yuvayı tam doldurduysa ve (1-2 harfliyse veya TDK sözlüğünde geçerliyse)
     *      aynı ipucunun farklı bir bulmacadaki başka bir cevabı olabilir ya da DB hatalı
     *      eşleşmiş olabilir: not korunur ve kullanıcının kelimesi tek aday yapılır.
     *    - Aksi halde (kısmi tahmin veya sözlükte olmayan 3+ harfli kelime) kullanıcının o
     *      yuvadaki notları (başka tam geçerli kelimenin koruduğu hücreler hariç) silinir,
     *      DB korunur ve uyarı üretilir. Notla uyan DB adayları NOTE_BOOST ile güçlendirilir.
     *  - Veritabanında olmayan 3+ harfli yuvalarda tam yazılmış bir kelime TDK sözlüğünde yoksa
     *    kullanıcının o yuvadaki notları silinir ve uyarı üretilir.
     *  - Diğer durumlarda (TDK) uyanlar süzülüp güçlendirilir, hiç uyan yoksa ve kelime tam
     *    yazılmışsa (ve sözlükte varsa) kullanıcının kelimesi tek aday yapılır, kısmi notta ise
     *    çelişen sözlük adayları silinir.
     * Dönen çift: (analiz notu, uyarı metni).
     */
    private fun applyNotes(st: GameState, board: ParsedBoard): Pair<String, String> {
        notes.prune(board)
        pruneDismissed(board)
        if (st.forbidden.isNotEmpty()) {
            for (s in board.slots) {
                if (st.emptyIn(s) == 0) continue
                val cur = st.cands[s].orEmpty()
                if (cur.isEmpty()) continue
                val filtered = cur.filter { cand ->
                    val u = cand.word.uppercase(TR)
                    s.cells.indices.none { i ->
                        val p = s.cells[i]
                        !st.isFilled(p) && i < u.length && st.isForbidden(p, u[i])
                    }
                }
                if (filtered.size != cur.size) {
                    st.cands[s] = filtered
                    GameLog.i("Notes", "${slotName(s)} yanlış çıkan harflerle çelişen ${cur.size - filtered.size}/${cur.size} aday elendi → ${candsText(filtered)}")
                }
            }
        }
        if (rejectedSolved.isNotEmpty()) {
            for (s in board.slots) {
                if (st.emptyIn(s) == 0) continue
                val cur = st.cands[s].orEmpty()
                if (cur.isEmpty()) continue
                val filtered = cur.filter { cand ->
                    if (cand.fromDb) return@filter true
                    val u = cand.word.uppercase(TR)
                    s.cells.indices.none { i ->
                        val p = s.cells[i]
                        !st.isFilled(p) && i < u.length && rejectedSolved[p]?.contains(u[i]) == true
                    }
                }
                if (filtered.size != cur.size) {
                    st.cands[s] = filtered
                    GameLog.i("Notes", "${slotName(s)} reddedilen harflerle çelişen ${cur.size - filtered.size}/${cur.size} aday elendi → ${candsText(filtered)}")
                }
            }
        }
        val snap = notes.snapshot()
        if (snap.isEmpty()) return "" to ""
        if (!useNotes) {
            GameLog.i("Notes", "notlar var (${snap.size}) ama analizde KAPALI")
            return "Notların (${snap.size} harf) bu analizde kullanılmadı (kapalı)." to ""
        }
        fun fits(basePat: List<Char>, userPat: List<Char>, w: String): Boolean {
            val u = w.uppercase(TR)
            return u.length == userPat.size && userPat.indices.all {
                userPat[it] == '?' || (if (basePat[it] != '?') boardLetterFits(userPat[it], u[it]) else userPat[it] == u[it])
            }
        }
        // Başka bir yuvada geçerli ve tam yazılmış kelimenin hücreleri, kesişen kısmi/hatalı bir
        // yuva temizlenirken silinmez.
        val protectedCells = HashSet<CellPos>()
        for (s in board.slots) {
            if (st.emptyIn(s) == 0) continue
            val basePat = s.cells.map { st.known[it] ?: '?' }
            val userPat = s.cells.mapIndexed { i, p -> if (basePat[i] != '?') basePat[i] else (snap[p] ?: '?') }
            if (userPat == basePat || userPat.any { it == '?' }) continue
            val w = userPat.joinToString("")
            val valid = s.length < 3 || !tdk.ready || tdk.isWord(w)
            if (valid) for (p in s.cells) if (p in snap) protectedCells.add(p)
        }
        val liveSnap = HashMap(snap)
        fun clearSlotNotes(s: WordSlot): Boolean {
            var removed = false
            for (p in s.cells) {
                if (p in protectedCells) continue
                if (liveSnap.remove(p) != null) {
                    notes.remove(p)
                    removed = true
                }
            }
            return removed
        }
        var touched = 0; var boosted = 0; var added = 0; var cleared = 0
        var conflict = 0; var notInDict = 0
        val conflictNames = ArrayList<String>()
        val notInDictNames = ArrayList<String>()
        for (s in board.slots) {
            if (st.emptyIn(s) == 0) continue
            val basePat = s.cells.map { st.known[it] ?: '?' }
            val userPat = s.cells.mapIndexed { i, p -> if (basePat[i] != '?') basePat[i] else (liveSnap[p] ?: '?') }
            if (userPat == basePat) continue            // bu yuvada not yok
            touched++
            val cur = st.cands[s].orEmpty()
            val hasDb = cur.any { it.fromDb }
            val match = cur.filter { fits(basePat, userPat, it.word) }
            val complete = userPat.none { it == '?' }
            val w = if (complete) userPat.joinToString("") else ""
            val dictBad = complete && s.length >= 3 && tdk.ready && !tdk.isWord(w)
            if (hasDb && match.isNotEmpty()) {
                st.cands[s] = cur.map { if (fits(basePat, userPat, it.word)) Candidate(it.word, it.weight * NOTE_BOOST, it.fromDb) else it }
                boosted++
                GameLog.i("Notes", "${slotName(s)} notla uyan ${match.size} DB adayı güçlendirildi (desen=${userPat.joinToString("")})")
            } else if (dictBad) {
                val clearedAny = clearSlotNotes(s)
                if (clearedAny) {
                    notInDict++; notInDictNames.add("${slotName(s)} ($w)")
                    GameLog.i("Notes", "${slotName(s)} yazılan kelime sözlükte yok: $w → notları silindi")
                } else {
                    GameLog.i("Notes", "${slotName(s)} yazılan kelime sözlükte yok: $w (notlar başka tam kelimeyle korunduğu için silinmedi)")
                }
            } else if (hasDb && !complete) {
                val clearedAny = clearSlotNotes(s)
                if (clearedAny) {
                    conflict++; conflictNames.add(slotName(s))
                    GameLog.i("Notes", "${slotName(s)} not (${userPat.joinToString("")}) veritabanıyla çelişiyor → kullanıcının notları silindi, DB korunuyor")
                } else {
                    GameLog.i("Notes", "${slotName(s)} not (${userPat.joinToString("")}) veritabanıyla çelişiyor (notlar başka tam kelimeyle korunduğu için silinmedi, DB korunuyor)")
                }
            } else if (match.isNotEmpty()) {
                // Kısmi notla DB-dışı TDK adayları süzülürken ilk-10 sınırında kesilen kelimeleri
                // (ör. SARIK yerine yalnızca BARET kalması) kurtarmak için TDK'yi yeni desenle yeniden sorgula.
                val ckey = if (!complete) gameClues[slotKey(s)]?.first else null
                val clueText = ckey?.let { ocrCache[it] }
                val refined = if (!complete && tdk.ready && !clueText.isNullOrEmpty()) {
                    val exactAt = BooleanArray(s.length) { basePat[it] == '?' && userPat[it] != '?' }
                    tdk.candidates(clueText, s.length, userPat.joinToString(""), exactAt)
                        ?.filter { fits(basePat, userPat, it.word) }
                        ?.takeIf { it.isNotEmpty() }
                } else null
                if (!refined.isNullOrEmpty()) {
                    st.cands[s] = refined
                    boosted++
                    GameLog.i("Notes", "${slotName(s)} kısmi not (${userPat.joinToString("")}) ile TDK yeniden çözdü: ${refined.take(5).joinToString(",") { it.word }}")
                } else {
                    // Kısmi notla süzülen DB-dışı TDK adayını NOTE_BOOST (3.0) ile büyütme; yoksa
                    // Inference bunu kesin/DB kaynak (weight > 1.0) sanıp kesişen yuvadaki harfi ezer.
                    val mult = if (complete) NOTE_BOOST else 1.0
                    st.cands[s] = match.map { Candidate(it.word, it.weight * mult, it.fromDb) }
                    boosted++
                    GameLog.i("Notes", "${slotName(s)} notla uyan ${match.size}/${cur.size} aday süzüldü" +
                        (if (complete) " ve güçlendirildi" else "") + " (desen=${userPat.joinToString("")})")
                }
            } else if (complete) {
                st.cands[s] = listOf(Candidate(w, NOTE_BOOST))
                added++
                val why = if (hasDb) "sözlükte var → DB adaylarının (${cur.joinToString(",") { it.word }}) yerine tek aday yapıldı"
                else "tek aday yapıldı (ağırlık=${GameLog.f(NOTE_BOOST)})"
                GameLog.i("Notes", "${slotName(s)} senin kelimen ($w) $why")
            } else {
                val ckey = gameClues[slotKey(s)]?.first
                val clueText = ckey?.let { ocrCache[it] }
                val exactAt = BooleanArray(s.length) { basePat[it] == '?' && userPat[it] != '?' }
                val refined = if (tdk.ready && !clueText.isNullOrEmpty())
                    tdk.candidates(clueText, s.length, userPat.joinToString(""), exactAt)
                        ?.filter { fits(basePat, userPat, it.word) }
                        ?.takeIf { it.isNotEmpty() }
                else null
                if (!refined.isNullOrEmpty()) {
                    // Kısmi nottan TDK yeniden çözümü hâlâ DB-dışı TDK adayıdır; NOTE_BOOST (3.0) ile
                    // büyütme, yoksa Inference bunu DB/kesin kaynak (weight > 1.0) sanıp kesişen yuvayı ezer.
                    st.cands[s] = refined
                    boosted++
                    GameLog.i("Notes", "${slotName(s)} kısmi not (${userPat.joinToString("")}) ile TDK yeniden çözdü: ${refined.take(5).joinToString(",") { it.word }}")
                } else if (cur.isNotEmpty()) {
                    // Kesişen başka bir yuvadaki tek hatalı not, mevcut TDK adaylarının çoğunlukla uyuştuğu
                    // güçlü bir çözümü (ör. 4/5 notu tutan KAYMAKAM'ı) tamamen yok etmemeli.
                    val scored = cur.mapNotNull { cand ->
                        if (cand.weight < 0.5) return@mapNotNull null
                        val u = cand.word.uppercase(TR)
                        if (u.length != userPat.size) return@mapNotNull null
                        var agree = 0
                        var disagree = 0
                        for (i in userPat.indices) {
                            if (basePat[i] != '?' || userPat[i] == '?') continue
                            if (userPat[i] == u[i]) agree++ else disagree++
                        }
                        if (agree >= 3 && agree >= disagree * 3) Triple(cand, agree - disagree, agree) else null
                    }
                    if (scored.isNotEmpty()) {
                        val bestMargin = scored.maxOf { it.second }
                        val kept = scored.filter { it.second == bestMargin }.map {
                            Candidate(it.first.word, it.first.weight * 0.5, it.first.fromDb)
                        }
                        st.cands[s] = kept
                        boosted++
                        GameLog.i("Notes", "${slotName(s)} kısmi not (${userPat.joinToString("")}) çoğunlukla uyuşan ${kept.size} aday korundu (${kept.take(3).joinToString(",") { it.word }})")
                    } else {
                        st.cands[s] = emptyList()
                        cleared++
                        GameLog.i("Notes", "${slotName(s)} kısmi not (${userPat.joinToString("")}) DB dışı ${cur.size} adayla çelişti → adaylar silindi")
                    }
                }
            }
        }
        st.cellNotes.clear()
        for ((pos, ch) in notes.snapshot()) {
            if (!st.isFilled(pos)) st.cellNotes[pos] = ch.toString().uppercase(TR)[0]
        }
        val warn = buildString {
            if (conflict > 0) append("⚠ $conflict yuvada veritabanıyla çelişen notun silindi: ${conflictNames.take(4).joinToString(" ")}")
            if (notInDict > 0) {
                if (isNotEmpty()) append("\n")
                append("⚠ $notInDict yuvada sözlükte olmayan kelimen silindi: ${notInDictNames.take(4).joinToString(" ")}")
            }
        }
        GameLog.i("Notes", "not özeti: ${snap.size} harf, $touched yuva | güçlendirilen=$boosted eklenen=$added elenen=$cleared çelişen=$conflict sözlükDışı=$notInDict")
        return warn to warn
    }

    // ---------- ONAY SİSTEMİ ----------
    // Ayar açıkken yeni kelimeler doğrudan veritabanına yazılmaz; telefonda kalıcı bir bekleme listesine
    // (PendingStore) yazılır ve kullanıcı onay ekranında onaylar. Çözülmemiş yuvalar ve bulmacanın
    // ekran görüntüsü de orada saklanır (telefon kapansa bile kaybolmaz).

    private val knownCache = HashMap<String, List<String>>()
    private var knownCacheSize = -1

    /** Veritabanındaki kayıtlı cevaplar (aynı ipucu + uzunluk için; veritabanı değişmedikçe önbellekten). */
    private fun dbWords(ck: String, len: Int): List<String> {
        val n = db.size()
        if (n != knownCacheSize) { knownCache.clear(); knownCacheSize = n }
        return knownCache.getOrPut("$ck#$len") { db.get(ck, len) }
    }

    /**
     * Tahtadaki yuvaları tarar:
     *  - tamamen dolu ve veritabanında OLMAYAN kelime  -> onay bekleyen kelime
     *  - dolu olmayan ve veritabanında cevabı OLMAYAN yuva -> çözülmemiş yuva (kullanıcı bilirse yazar)
     * Sonucu kalıcı bekleme listesine yazar, ekran görüntüsünü de saklar.
     */
    private suspend fun recordPending(
        bmp: Bitmap,
        board: ParsedBoard,
        known: Map<CellPos, Char>,
        includeRelaxed: Boolean = false
    ): PendResult {
        val entries = ArrayList<PendingEntry>()
        val boardClues = HashMap<String, String>()
        var words = 0
        var unsolved = 0
        for (s in board.slots) {
            val (ck, clue) = clueFor(bmp, s)
            if (ck == "BLANK" || ck.length < 258 || ck[256] != '@') continue   // ipucu görüntüsü okunamadı: kaydedilemez
            val resolvedKey = resolveClueKey(ck, clue)
            val sid = slotKey(s)
            boardClues[sid] = resolvedKey
            val chars: List<Char?> = s.cells.map { c -> if (c in known && (includeRelaxed || c !in relaxedCells)) known[c] else null }
            val complete = chars.all { it != null }
            val word = if (complete) chars.joinToString("") else ""
            val pattern = chars.joinToString("") { (it ?: '_').toString() }
            val saved = if (resolvedKey != ck) (dbWords(resolvedKey, s.length) + dbWords(ck, s.length)).distinct() else dbWords(ck, s.length)
            if (complete) {
                if (saved.any { it.equals(word, ignoreCase = true) }) continue   // zaten kayıtlı
                words++
            } else {
                if (saved.isNotEmpty()) continue                                  // cevabı zaten kayıtlı: sorma
                unsolved++
            }
            entries.add(PendingEntry(
                sid, resolvedKey, s.length, pattern, word, clue,
                if (s.dir == Dir.ACROSS) "→" else "↓", s.clueCell.r + 1, s.clueCell.c + 1
            ))
        }
        pendingStore.record(board.slots.map { slotKey(it) }, entries, bmp, boardClues)
        GameLog.i("Pending", "onay listesi: yeni kelime=$words çözülmemiş yuva=$unsolved (kayıt sayısı=${entries.size})")
        return PendResult(words, unsolved)
    }

    /**
     * ÖĞREN: Analiz yapmaz, plan çıkarmaz, ipucu çözdürmez, rafı okumaz.
     * Sadece tahtadaki harfleri okur ve tamamen dolu yuvaları veritabanına kaydeder.
     */
    suspend fun learn(rawBmp: Bitmap, ask: AskLetter?, progress: (String) -> Unit = {}): LearnResult {
        GameLog.section("ÖĞREN (GameController)")
        val bmp = prep(rawBmp)
        progress("Izgara aranıyor…")
        val board = syncSignature(bmp, parseBoard(bmp))
        captureClues(bmp, board)

        val confirmMode = PendingStore.confirmEnabled(appCtx)
        val filled = board.cellsOf(CellKind.FILLED)
        // Daha önce gevşek eşleşmeyle okunmuş harfler güvenilmez: öğrenmeden önce yeniden okunur.
        for (p in filled) if (p in relaxedCells) { letterCache.remove(p); relaxedCells.remove(p) }
        val need = filled.filter { it !in letterCache }
        progress("Harfler okunuyor…")
        // Otomatik kayıtta sıkı eşleşme; onay modunda (kullanıcı tek tek doğrulayacağı için)
        // Maç Özeti gibi daha küçük karelerdeki harfler için gevşek eşleşmeye izin verilir.
        // 29 harfin tamamı kayıtlıysa harf tanıma (sorma/ML Kit) asla yapılmaz.
        val effectiveAsk = if (LetterDb.get(appCtx).isComplete()) null else ask
        val reading = letters.read(bmp, board, need, effectiveAsk, includeRack = false, relaxBoard = confirmMode)
        for (p in need) reading.letters[p]?.let { letterCache[p] = it }

        val known = HashMap<CellPos, Char>()
        for (p in filled) letterCache[p]?.let { known[p] = it }
        GameLog.i("Learn", "tahta (okunan harflerle):\n" + board.dump(known))

        if (confirmMode) {
            progress("Onay listesi hazırlanıyor…")
            val pr = recordPending(bmp, board, known, includeRelaxed = true)
            val fullSlots = board.slots.count { s -> s.cells.all { it in known } }
            val unreadCells = filled.count { it !in known }
            GameLog.i("Learn", "ÖĞREN (onay modu): dolu yuva=$fullSlots onay bekleyen=${pr.words} çözülmemiş=${pr.unsolved} okunamayan hücre=$unreadCells")
            return LearnResult(fullSlots, 0, unreadCells, db.size(), true, pr.words, pr.unsolved)
        }

        progress("Veritabanına kaydediliyor…")
        val before = db.size()
        var full = 0
        val batch = ArrayList<Pair<String, String>>()
        for (s in board.slots) {
            if (s.cells.all { it in known }) {
                full++
                val word = s.cells.mapNotNull { known[it] }.joinToString("")
                if (word.length != s.cells.size) continue
                val (ck, clue) = clueFor(bmp, s)
                val resolved = resolveClueKey(ck, clue)
                GameLog.d("Learn", "yuva ${slotName(s)} dolu → öğren: \"$word\" ipucu=${ClueDb.shortId(resolved)}")
                batch.add(resolved to word)
            }
        }
        if (batch.isNotEmpty()) db.putAll(batch)
        val after = db.size()
        val unread = filled.count { it !in known }
        GameLog.i("Learn", "ÖĞREN sonucu: dolu yuva=$full yeni kelime=${after - before} okunamayan hücre=$unread toplam kayıt=$after")
        return LearnResult(full, after - before, unread, after)
    }

    /**
     * ANALİZ: Önce harfleri okur. 29 harfin tamamı henüz tanınmamışsa ve tanınmayan
     * harf varsa kullanıcıya sorarak harfleri tanır; 29 harf de tanındıktan sonra
     * harf tanıma (sorma/ML Kit) asla yapılmaz. Ardından analiz/plan yapılır.
     * Sadece RAFTAKİ harfler okunamazsa durur. Tahtadaki tanınmayan hücreler yok sayılır.
     * İpuçları: bellek, telefondaki veritabanı ve TDK sözlüğü.
     */
    suspend fun analyze(rawBmp: Bitmap, ask: AskLetter? = null, progress: (String) -> Unit = {}): Analysis {
        runNo++
        val tAll = System.currentTimeMillis()
        GameLog.section("ANALİZ #$runNo (GameController)")
        GameLog.i("Game", "analiz başlıyor | ${scoreLabel()} | tur: ${turns.label} | rakipSonOynadığı=$oppLastPlayed rakipDeğiştirdi(uygulanan)=$oppSwapApplied bekleyen=$oppSwapPending | önbellek: harf=${letterCache.size} aday=${candCache.size} ocr=${ocrCache.size} | ${GameLog.mem()}")
        val bmp = prep(rawBmp)
        progress("Izgara aranıyor…")
        val board = syncSignature(bmp, parseBoard(bmp))
        progress("Harfler okunuyor…")

        captureClues(bmp, board)
        tdkHits = 0
        tdkDebug.clear()

        val st = GameState(board)
        val filled = board.cellsOf(CellKind.FILLED)
        val cachedHit = filled.filter { it in letterCache }
        val need = filled.filter { it !in letterCache }
        val effectiveAsk = if (LetterDb.get(appCtx).isComplete()) null else ask
        val reading = letters.read(bmp, board, need, effectiveAsk, includeRack = true, relaxBoard = true)
        for (p in need) reading.letters[p]?.let { letterCache[p] = it }
        relaxedCells.addAll(letters.lastRelaxed)
        for (p in filled) letterCache[p]?.let { st.known[p] = it }
        val newlyReadTxt = if (need.isEmpty()) "yok" else need.joinToString(" ") { "(${it.r + 1},${it.c + 1})=${reading.letters[it] ?: '?'}" }
        val relaxedTxt = if (relaxedCells.isEmpty()) "yok" else relaxedCells.sortedWith(compareBy({ it.r }, { it.c })).joinToString(" ") { "(${it.r + 1},${it.c + 1})=${st.known[it] ?: '?'}" }
        GameLog.i("Game", "harf kaynağı: önbellekten=${cachedHit.size} yeniOkunan=${need.size} [$newlyReadTxt] | gevşek=$relaxedTxt")
        GameLog.i("Game", "tahta (okunan harflerle):\n" + board.dump(st.known))

        // Raf tamamen okunamadıysa plan yapılamaz. Bir kısmı okunduysa kalan harflerle devam edilir.
        if (reading.rack.isEmpty()) {
            GameLog.e("Game", "RAF OKUNAMADI: ${letters.lastRackInfo}")
            error("Rafta harf bulunamadı (sıra rakipte olabilir — sıran gelince tekrar dene).")
        }
        val rackUnread = letters.lastUnresolvedRack
        GameLog.i("Game", "raf: ${reading.rack.joinToString("")} (okunamayan raf karosu=$rackUnread) | tahtada dolu=${filled.size} harfi bilinen=${filled.count { it in st.known }} gevşek okunan=${relaxedCells.size}")

        // Skor takibi: önceki analizden bu yana tahtaya eklenenler (üst bardaki gerçek skorlarla da desteklenir).
        val prevPlanBeforeTrack = prevPlan
        val (scrMy, scrOpp) = tdk.readScreenScores(bmp, board)
        val scoreMsg = trackScores(board, st, reading.rack, rackUnread, scrMy, scrOpp)
        if (oppSwapPending > 0) {
            if (oppCellsNow > 0) {
                // Rakip tahtaya harf koyduysa aynı turda harf değiştirmiş olamaz (hamle ya biri ya diğeri).
                GameLog.w("Game", "rakip $oppCellsNow harf koymuş; 'harf değiştirdi' işareti ($oppSwapPending) yok sayıldı")
                oppSwapApplied = 0
            } else {
                // Rakibin hamlesi harf değiştirmekti: tahtaya harf koymadı, sıra bana geçti.
                oppSwapApplied = oppSwapPending
                oppLastPlayed = 0
                turnChanged = true
            }
            oppSwapPending = 0
        }
        else if (turnChanged) oppSwapApplied = 0
        GameLog.d("Game", "rakip değiştirme: uygulanan=$oppSwapApplied bekleyen=$oppSwapPending turnChanged=$turnChanged")

        // Önceki planda önerilen harflerden tahtaya yerleşmeyip hâlâ boş kalanlar yanlış çıkmıştır;
        // aynı harflerin aynı hücrelere bir daha önerilmesini engelle.
        val newlyWrong = ArrayList<Pair<CellPos, Char>>()
        val emptyCellsNow = board.cellsOf(CellKind.EMPTY)
        val soleRemainingCell = if (emptyCellsNow.size == 1 && reading.rack.size == 1 && board.orangeSkipped == 0) emptyCellsNow[0] else null
        if (turnChanged && lastIPlayed && !lastWasMidTurnDraft && prevPlanBeforeTrack != null && prevPlanBeforeTrack.placements.isNotEmpty()) {
            val filledSet = filled.toSet()
            val oldPlanCells = prevPlanBeforeTrack.placements.map { it.cell }.toSet()
            val ignoredPlan = lastMineCells.isNotEmpty() && lastMineCells.none { it in oldPlanCells }
            val waitForOppInEndgame = turns.endgame && !turns.nextIsMine && lastMineCells.isEmpty()
            if (!ignoredPlan && !waitForOppInEndgame) {
                for (pl in prevPlanBeforeTrack.placements) {
                    // %100 kesin (pl.p >= 0.99) bir hamle tahtaya konmadıysa kullanıcı o harfi
                    // bilerek bırakmış/süre yetmemiş olabilir; kesin harfleri yanlış diye yasaklama.
                    if (pl.p >= 0.99) continue
                    if (pl.cell !in filledSet && pl.cell !in board.orangeCells) {
                        val ch = pl.letter.toString().uppercase(TR)[0]
                        if (soleRemainingCell != null && pl.cell == soleRemainingCell && ch == reading.rack[0]) continue
                        val added = wrongPlacements.computeIfAbsent(pl.cell) { ConcurrentHashMap.newKeySet() }.add(ch)
                        if (added) newlyWrong.add(pl.cell to ch)
                        if (notes.get(pl.cell)?.toString()?.uppercase(TR)?.get(0) == ch) notes.remove(pl.cell)
                        if (solvedNotes.get(pl.cell)?.toString()?.uppercase(TR)?.get(0) == ch) solvedNotes.remove(pl.cell)
                    }
                }
            }
        }
        if (soleRemainingCell != null) {
            wrongPlacements.remove(soleRemainingCell)
        }
        pruneDismissed(board)
        st.forbidden.clear()
        for ((p, set) in wrongPlacements) {
            if (set.isNotEmpty() && !st.isFilled(p)) st.forbidden[p] = set.toSet()
        }
        if (newlyWrong.isNotEmpty()) {
            GameLog.i("Game", "önceki hamlede yanlış çıkan harfler kaydedildi: ${newlyWrong.joinToString(" ") { "${it.second}@(${it.first.r + 1},${it.first.c + 1})" }}")
        }
        if (st.forbidden.isNotEmpty()) {
            val forbTxt = st.forbidden.entries.sortedWith(compareBy({ it.key.r }, { it.key.c }))
                .joinToString(" ") { "(${it.key.r + 1},${it.key.c + 1})!=${it.value.sorted().joinToString("")}" }
            GameLog.i("Game", "yasaklı (yanlış çıkmış) hücre-harf çiftleri: $forbTxt")
        }
        st.myScore = myScore
        st.oppScore = oppScore

        // TDK sözlüğünü yükle (ilk seferde kısa sürer, sonra anında).
        if (!tdk.ready) {
            progress("TDK sözlüğü yükleniyor…")
            tdk.prepare()
            GameLog.i("Game", "TDK sözlüğü hazırlandı: ${tdk.ready} ${tdk.loadError}")
        }

        // ÖĞRENME: tamamen dolmuş yuvaların ipucu görüntüsünü ve cevabını kaydet.
        if (PendingStore.confirmEnabled(appCtx)) {
            // Onay açık: doğrudan veritabanına yazma; kalıcı onay listesine yaz (kullanıcı onaylayınca kaydedilir).
            runCatching { recordPending(bmp, board, st.known) }
                .onFailure { GameLog.e("Pending", "onay listesi yazılamadı (analiz sürüyor)", it) }
        } else {
            val beforeLearn = db.size()
            var autoSkippedDict = 0
            val autoBatch = ArrayList<Pair<String, String>>()
            for (s in board.slots) {
                // Gevşek eşleşmeyle okunmuş (emin olunmayan) harf içeren yuvalardan öğrenme.
                if (s.cells.all { it in st.known && it !in relaxedCells }) {
                    val word = s.cells.mapNotNull { st.known[it] }.joinToString("")
                    if (word.length != s.cells.size) continue
                    if (s.length >= 3 && tdk.ready && !tdk.isWord(word)) {
                        autoSkippedDict++
                        GameLog.w("AutoLearn", "yuva ${slotName(s)} sözlükte yok, kaydedilmedi: \"$word\"")
                        continue
                    }
                    val (ck, clue) = clueFor(bmp, s)
                    val resolved = resolveClueKey(ck, clue)
                    GameLog.d("AutoLearn", "yuva ${slotName(s)} tamamen dolu → kontrol/kayıt: \"$word\" ipucu=${ClueDb.shortId(resolved)}")
                    autoBatch.add(resolved to word)
                }
            }
            if (autoBatch.isNotEmpty()) db.putAll(autoBatch)
            val addedLearn = db.size() - beforeLearn
            if (addedLearn > 0 || autoSkippedDict > 0) {
                GameLog.i("AutoLearn", "otomatik öğrenme özeti: +$addedLearn yeni kelime, sözlük dışı atlanan=$autoSkippedDict (toplam=${db.size()})")
            }
        }

        // İpucu çözümü: sadece henüz bitmemiş yuvalar.
        val todo = board.slots.filter { st.emptyIn(it) > 0 }.sortedBy { st.emptyIn(it) }
        progress("Raf: ${reading.rack.joinToString("")} — ${todo.size} ipucu kontrol ediliyor")
        GameLog.i("Game", "çözülecek yuva: ${todo.size}/${board.slots.size} (tamamen dolu: ${board.slots.size - todo.size})")

        // Bellek + telefondaki veritabanı + TDK.
        val dbSizeNow = db.size()
        if (dbSizeNow != candCacheDbSize) {
            candCache.clear()
            candCacheDbSize = dbSizeNow
        }
        val results = HashMap<WordSlot, List<Candidate>>()
        val unsolved = ArrayList<WordSlot>()
        for (s in todo) {
            val pattern = s.cells.map { st.known[it] ?: '?' }.joinToString("")
            val (ckey, crop) = clueFor(bmp, s)      // oyun başında yakalanan orijinal ipucu (silikleşmeden)
            val key = clueId(ckey, s.length)
            val local = localCands(s, key, ckey, pattern, crop)
            if (local != null) {
                results[s] = local
            } else {
                unsolved.add(s)
                results[s] = emptyList()
            }
        }
        GameLog.i("Game", "ipucu çözümü (bellek/veritabanı/TDK): çözülen=${results.size - unsolved.size} çözülemeyen=${unsolved.size} TDK ile çözülen=$tdkHits")
        if (unsolved.isNotEmpty()) {
            GameLog.w("Game", "çözülemeyen ${unsolved.size} ipucu: " + unsolved.joinToString(" ") { slotName(it) })
        }
        if (tdkHits > 0) progress("TDK ile $tdkHits ipucu çözüldü, ${unsolved.size} ipucu çözülemedi")
        for ((s, c) in results) st.cands[s] = c
        val (noteInfo, noteWarn) = applyNotes(st, board)
        GameLog.i("Game", "yuva adayları (nihai):\n" + board.slots.joinToString("\n") { s ->
            "  ${slotName(s)} desen=${s.cells.map { st.known[it] ?: '?' }.joinToString("")} boş=${st.emptyIn(s)} → " + (if (st.emptyIn(s) == 0) "(dolu)" else candsText(st.cands[s]))
        })

        progress("Hamle planlanıyor…")
        // Torba / rakip eli tahmini. Oyunda toplam harf sayısı = boş hücre sayısı.
        // Rakibin eli: son turda oynamadığı harfler (6 - oynadığı - değiştirdiği); sırası gelince
        // eksikleri torbadan rastgele çeker. Torba = benim dışımdaki harfler - rakibin eli.
        val emptyCount = st.emptyCells().size
        val myTiles = reading.rack.size + rackUnread + board.orangeSkipped
        val rest = maxOf(0, emptyCount - myTiles)                  // rakip eli + torba
        val histKnown = oppLastPlayed >= 0 || oppSwapApplied > 0
        val heldEst = if (histKnown) (6 - maxOf(0, oppLastPlayed) - oppSwapApplied).coerceIn(0, 6) else 0
        val oppHeld: Int       // rakibin şu an elinde tuttuğu harf sayısı
        val pool: Int          // torbada kalan harf sayısı
        if (myTiles < 6 && rest <= 6) {
            // Rafım dolmadıysa ve kalan harf <= 6 ise torba bitmiştir; kalan her harf rakipte.
            oppHeld = rest; pool = 0
        } else if (histKnown) {
            oppHeld = minOf(heldEst, rest); pool = rest - oppHeld
        } else {
            // Geçmiş bilinmiyor (ilk analiz): eski varsayım, rakip eli dolu sayılır.
            oppHeld = 0; pool = maxOf(0, rest - 6)
        }
        val oppFresh = minOf(6 - oppHeld, pool)                    // rakibin sırası gelince çekeceği yeni harf
        GameLog.i("Game", "torba/rakip eli tahmini: boşHücre=$emptyCount benimTaş=$myTiles (okunamayan=$rackUnread) kalan(rakipEli+torba)=$rest geçmişBilinir=$histKnown tahminiElde=$heldEst → rakipElinde=$oppHeld torba=$pool rakipYeniÇeker=$oppFresh")
        if (emptyCount < ENDGAME_EMPTY_LIMIT && !turns.endgame) {
            GameLog.i("Game", "not: boş hücre ($emptyCount) < $ENDGAME_EMPTY_LIMIT (son4 takibi kapalı → sezgisel mod)")
        }

        val oppMovesAfter = if ((histKnown || myTiles < 6) && oppHeld == 0 && pool == 0) 0 else 1
        val ctx = if (turns.endgame)
            TurnContext(true, turns.myTurnsLeft.coerceAtLeast(1), turns.oppAfterNextMine,
                myScore, oppScore, pool, 6, turns.seqFromMyNext, oppHeld)
        else
            TurnContext(false, 99, oppMovesAfter, myScore, oppScore, pool, 6, emptyList(), oppHeld)
            GameLog.i("Game", "TurnContext: endgame=${ctx.endgame} benimKalanHamle=${ctx.myMovesLeft} sonrasıRakipHamle=${ctx.opponentMovesAfterMe} skor=${ctx.myScore}-${ctx.oppScore} torba=${ctx.poolSize} rakipElinde=${ctx.oppHeld} sıra=${ctx.seq.joinToString("") { if (it) "B" else "R" }}")

        val tPlan = System.currentTimeMillis()
        val plan = Planner(
            st,
            isDictWord = if (tdk.ready) tdk::isWord else null,
            hasDictMatch = if (tdk.ready) tdk::hasMatch else null
        ).plan(reading.rack, ctx)
        GameLog.i("Game", "PLAN (${System.currentTimeMillis() - tPlan}ms): $plan\nsatırlar:\n" + plan.lines.joinToString("\n"))
        if (!lastWasMidTurnDraft) prevPlan = plan

        pruneDismissed(board)
        solvedNotes.clear()
        for ((p, ch) in plan.guesses) {
            if (notes.get(p) != null) continue
            if (dismissedSolved[p] == ch) continue
            solvedNotes.put(p, ch)
        }
        if (solvedNotes.size > 0 || dismissedSolved.isNotEmpty()) {
            val snTxt = solvedNotes.snapshot().entries.sortedWith(compareBy({ it.key.r }, { it.key.c }))
                .joinToString(" ") { "${it.value}→(${it.key.r + 1},${it.key.c + 1})" }
            val disTxt = dismissedSolved.entries.sortedWith(compareBy({ it.key.r }, { it.key.c }))
                .joinToString(" ") { "${it.value}@(${it.key.r + 1},${it.key.c + 1})" }
            GameLog.i("Game", "tahmin notları: yeşil=[${snTxt.ifEmpty { "yok" }}] reddedilen=[${disTxt.ifEmpty { "yok" }}]")
        }
        GameLog.i("Game", "planlı tahta görünümü (*=hamle, n=kullanıcı notu, ~=yeşil tahmin, !=bilgisiz):\n" +
            dumpPlanBoard(board, st.known, plan, notes.snapshot(), solvedNotes.snapshot()))

        val solved = board.slots.count { st.emptyIn(it) == 0 || !st.cands[it].isNullOrEmpty() }

        // Ekranda gösterilecek kısa not: sadece işe yarar şeyler.
        val note = buildString {
            append(scoreLabel())
            if (scoreMsg.isNotEmpty()) append(" ($scoreMsg)")
            append("\nBoş hücre: $emptyCount · torba ≈ $pool")
            if (histKnown || myTiles < 6) {
                append(" · rakip elinde ≈ $oppHeld harf tutuyor, sırası gelince ≈ $oppFresh yeni harf çeker")
                if (oppSwapApplied > 0) append(" (rakip $oppSwapApplied harf değiştirmiş)")
            } else {
                append(" · rakip eli bilinmiyor (ilk analiz; bir sonraki turdan itibaren takip edilir)")
            }
            if (turns.endgame) append("\n").append(turns.label)
            if (newlyWrong.isNotEmpty()) {
                append("\nYanlış çıkan harf elendi: ")
                append(newlyWrong.joinToString(" ") { "${it.second}@(${it.first.r + 1},${it.first.c + 1})" })
            }
            if (noteInfo.isNotEmpty()) append("\n").append(noteInfo)
            if (rackUnread > 0) {
                if (isNotEmpty()) append("\n")
                append("Rafta $rackUnread karo okunamadı, kalan ${reading.rack.size} harfle planlandı.")
            }
            if (turns.endgame && !turns.nextIsMine && !turns.finished) append(" (rakibin hamlesini bekle)")
            if (DEBUG_TDK) {
                if (isNotEmpty()) append("\n")
                append("[TDK teşhis] sözlük: ")
                if (tdk.ready) append("yüklü")
                else append("YÜKLÜ DEĞİL (${tdk.loadError.ifEmpty { "sebep bilinmiyor" }})")
                for (line in tdkDebug.take(8)) append("\n").append(line)
                if (tdkDebug.size > 8) append("\n… +${tdkDebug.size - 8} ipucu daha")
            }
        }
        GameLog.i("Game", "ANALİZ tamam: ${System.currentTimeMillis() - tAll}ms | çözülen yuva=$solved/${board.slots.size} | ${GameLog.mem()}\nekranda gösterilecek not:\n$note")
        return Analysis(board, reading.rack, plan, note, solved, board.slots.size, noteWarn)
    }

    private fun dumpPlanBoard(
        board: ParsedBoard,
        known: Map<CellPos, Char>,
        plan: Plan,
        userNotes: Map<CellPos, Char>,
        solved: Map<CellPos, Char>
    ): String {
        val planned = plan.placements.associate { it.cell to it.letter }
        val unk = plan.unknownCells.toSet()
        val sb = StringBuilder()
        sb.append("    ")
        for (c in 0 until board.cols) sb.append(" ").append(c + 1).append(" ")
        for (r in 0 until board.rows) {
            sb.append("\n").append("r${r + 1}".padEnd(4))
            for (c in 0 until board.cols) {
                val p = CellPos(r, c)
                when (board.kinds[r][c]) {
                    CellKind.CLUE -> sb.append("[#]")
                    CellKind.FILLED -> sb.append(" ").append(known[p] ?: '?').append(" ")
                    CellKind.EMPTY -> when {
                        p in planned -> sb.append("*").append(planned[p]).append(" ")
                        p in userNotes -> sb.append("n").append(userNotes[p]).append(" ")
                        p in solved -> sb.append("~").append(solved[p]).append(" ")
                        p in unk -> sb.append(" ! ")
                        else -> sb.append(" . ")
                    }
                }
            }
        }
        return sb.toString()
    }

    /**
     * Yerel çözüm: 1) bellek  2) telefondaki veritabanı  3) TDK sözlüğü.
     * Liste dönerse yuva çözülmüştür. null dönerse çözülemedi demektir.
     */
    private suspend fun localCands(s: WordSlot, key: String, ckey: String, pattern: String, crop: Bitmap): List<Candidate>? {
        // Tahtadan okunan harf nokta/çengel kaçırmış olabilir (Ö→O, İ→I…): onları uyumlu say.
        fun fits(w: String) = w.length == pattern.length &&
            w.indices.all { pattern[it] == '?' || boardLetterFits(pattern[it], w[it]) }

        // 1) Bellek: kayıtlı adaylar, tahtadaki yeni harflere göre elenir.
        candCache[key]?.let { c ->
            val f = c.filter { fits(it.word) }
            val ocrTxt = ocrCache[ckey]?.take(50) ?: if (ckey in ocrEmpty) "<resim/boş>" else "<okunmadı>"
            GameLog.d("Clue", "${slotName(s)} desen=$pattern ipucu=${ClueDb.shortId(ckey)} OCR=\"$ocrTxt\": bellekte ${c.size} aday, desene uyan ${f.size} [${f.take(5).joinToString(",") { it.word }}]")
            if (f.isNotEmpty()) return f
        }

        // 2) Telefondaki veritabanı (yazılı ipuçlarında metin anahtarı öncelikli, eski kayıtlar için görsel anahtar yedek)
        fun filterDb(list: List<String>) = list.distinct()
            .filter { fits(it) && (s.length < 3 || !tdk.ready || tdk.isWord(it)) }
        val text = readClueText(ckey, crop)
        val txtKey = ClueDb.textKey(text)
        val txtHit = if (txtKey != null) filterDb(db.get(txtKey, s.length)) else emptyList()
        val hit = txtHit.ifEmpty { filterDb(db.get(ckey, s.length)) }
        val logKey = txtKey ?: ckey
        val hitSrc = if (txtHit.isNotEmpty()) "metin" else if (hit.isNotEmpty()) "görsel" else "yok"
        GameLog.d("Clue", "${slotName(s)} desen=$pattern ipucu=${ClueDb.shortId(logKey)} OCR=\"${text.take(50)}\": veritabanı($hitSrc) → ${if (hit.isEmpty()) "bulunamadı" else hit.joinToString(",")}")
        if (hit.isNotEmpty()) {
            if (DEBUG_TDK) tdkDebug.add("${s.length}h → kayıtlı veritabanından: ${hit.take(3).joinToString(",")}")
            val dbCands = hit.map { Candidate(it, 1.0, fromDb = true) }
            val merged = if ('_' in text && tdk.ready) {
                val extra = tdk.candidates(text, s.length, pattern).orEmpty()
                    .filter { e -> hit.none { it.equals(e.word, ignoreCase = true) } }
                    .map { Candidate(it.word, it.weight * 0.6) }
                dbCands + extra
            } else dbCands
            return merged.also { candCache[key] = it }
        }

        // 3) TDK sözlüğü: ipucu yazısı bir kez okunur (OCR), her seferinde güncel desenle aranır.
        //    Güven düşükse / resimli ipucuysa null döner.
        if (tdk.ready) {
            val t = tdk.candidates(text, s.length, pattern)
            GameLog.i("Clue", "${slotName(s)} desen=$pattern ipucu=${ClueDb.shortId(ckey)} OCR=\"${text.take(60)}\" → ${if (t == null) "TDK ÇÖZEMEDİ (${tdk.lastReason})" else "TDK çözdü: " + t.take(5).joinToString(",") { it.word }}")
            if (DEBUG_TDK) tdkDebug.add("${s.length}h \"${text.take(40)}\" → ${tdk.lastReason}")
            if (t != null) {
                tdkHits++
                return t
            }
        } else if (DEBUG_TDK) {
            tdkDebug.add("${s.length}h → sözlük yüklü değil")
        }

        return null
    }
}
