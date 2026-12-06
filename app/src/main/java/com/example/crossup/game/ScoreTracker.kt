package com.example.crossup.game

import com.example.crossup.GameLog
import com.example.crossup.parser.CellKind
import com.example.crossup.parser.CellPos
import com.example.crossup.parser.Dir
import com.example.crossup.parser.ParsedBoard
import com.example.crossup.parser.WordSlot

internal fun slotName(s: WordSlot) =
    "${if (s.dir == Dir.ACROSS) "→" else "↓"}(${s.clueCell.r + 1},${s.clueCell.c + 1})×${s.length}"

/**
 * İki analiz arasındaki tahta ve raf farkından puanları, hamle sahipliğini ve
 * rakibin elindeki/değiştirdiği taş sayısını takip eder (saf Kotlin).
 */
class ScoreTracker {
    var myScore = 0
        private set
    var oppScore = 0
        private set
    var prevFilled: Set<CellPos>? = null
        private set
    var prevRack = ""
        private set
    var prevPlan: Plan? = null
        private set
    var lastWasMidTurnDraft = false
        private set
    var prevScreenMyScore: Int? = null
        private set
    var prevScreenOppScore: Int? = null
        private set

    // ---------- Rakibin eli takibi ----------
    // KURAL: oynayan kişiye harfler hemen tamamlanmaz. Rakip oynadıktan sonra elinde (6 - oynadığı)
    // harf KALIR; sırası tekrar gelince eksikler torbadan rastgele verilir.
    /** Rakibin son turda tahtaya koyduğu harf sayısı. -1 = bilinmiyor (ilk analiz). */
    var oppLastPlayed = -1
        private set
    /** Kullanıcının "Rkp değiştirdi" tuşuyla bildirdiği, bir sonraki Analiz'de kullanılacak sayı. */
    var oppSwapPending = 0
        private set
    /** Son turda rakibin değiştirdiği harf sayısı (Analiz'de uygulanmış hali). */
    var oppSwapApplied = 0
        private set
    /** Bu analizde yeni bir tur algılandı mı (tahtaya harf eklendi veya raf değişti). */
    var turnChanged = false
        private set
    /** Bu analizde rakibin tahtaya koyduğu harf sayısı (rakip harf koyduysa değiştirmiş olamaz: ya koyar ya değiştirir). */
    var oppCellsNow = 0
        private set
    /** Bu analizde benim tahtaya yerleştirdiğim doğrulanan hücreler (plan dışına çıkılıp çıkılmadığını anlamak için). */
    var lastMineCells: Set<CellPos> = emptySet()
        private set
    /** Bu analizde benim gerçekten hamle yaptığım algılandı mı (rakip ilk oynadıysa false). */
    var lastIPlayed = false
        private set

    val histKnown: Boolean
        get() = oppLastPlayed >= 0 || oppSwapApplied > 0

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

    fun reset() {
        myScore = 0; oppScore = 0
        prevFilled = null; prevPlan = null; prevRack = ""; lastWasMidTurnDraft = false
        prevScreenMyScore = null; prevScreenOppScore = null
        oppLastPlayed = -1; oppSwapPending = 0; oppSwapApplied = 0
        turnChanged = false; oppCellsNow = 0; lastMineCells = emptySet(); lastIPlayed = false
    }

    fun applyPendingOppSwap() {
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
        } else if (turnChanged) {
            oppSwapApplied = 0
        }
        GameLog.d("Game", "rakip değiştirme: uygulanan=$oppSwapApplied bekleyen=$oppSwapPending turnChanged=$turnChanged")
    }

    fun estimateOppHeld(): Int =
        if (histKnown) (6 - maxOf(0, oppLastPlayed) - oppSwapApplied).coerceIn(0, 6) else 0

    fun recordPlan(plan: Plan) {
        if (!lastWasMidTurnDraft) prevPlan = plan
    }

    /**
     * İki analiz arasında tahtaya eklenen hücrelerden puanları günceller.
     * Raf değiştiyse ve önceki planımdaki hücreler dolduysa onlar benimdir; kalanlar rakibindir.
     * Rakibin yanlış koyduğu (geri giden) harfler görünmez, gerekirse elle düzelt.
     */
    fun track(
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
                if (canReconcileRedrawn(iPlayed, mine.size, rackUnread, prevRack, safeScrMy, psm, safeScrOpp, pso)) {
                    reconcileRedrawnMineCells(
                        board = board,
                        st = st,
                        filledNow = filledNow,
                        prevRack = prevRack,
                        mine = mine,
                        opp = opp,
                        actualMyDelta = safeScrMy!! - psm!!,
                        actualOppDelta = safeScrOpp!! - pso!!
                    )
                }
                lastMineCells = mine
                GameLog.i("Score", "hücre sahipliği: benim=[${mine.joinToString(" ") { "(${it.r + 1},${it.c + 1})=${st.known[it] ?: '?'}" }}] rakibin=[${opp.joinToString(" ") { "(${it.r + 1},${it.c + 1})=${st.known[it] ?: '?'}" }}]")
                // PUANLAMA: koyulan her harf +1; bir kelimeyi bitiren hamlede o kelimedeki
                // harfler +2'şer (birden fazla kelimeyi bitiren harf her kelime için ayrı puan alır);
                // tek turda 6 harf koyana +BONUS_6_LETTERS (=6).
                // Kelimeyi bitiren: o kelimeye rakip dokunduysa rakip, yoksa ben.
                val deltas = calcDeltas(board, st, filledNow, mine, opp, logCompleted = true)
                val dMine = deltas.dMine
                val dOpp = deltas.dOpp
                val finMineCount = deltas.finMineCount
                val finOppCount = deltas.finOppCount
                val prevMy = myScore
                val prevOpp = oppScore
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

    private data class DeltaBreakdown(
        val dMine: Int,
        val dOpp: Int,
        val finMineCount: Int,
        val finOppCount: Int
    )

    private fun calcDeltas(
        board: ParsedBoard,
        st: GameState,
        filledNow: Set<CellPos>,
        mine: Set<CellPos>,
        opp: Set<CellPos>,
        logCompleted: Boolean
    ): DeltaBreakdown {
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
                if (logCompleted) {
                    val w = slot.cells.map { st.known[it] ?: '?' }.joinToString("")
                    val who = if (oppInSlot > 0) "rakip" else "ben"
                    val cnt = if (oppInSlot > 0) oppInSlot else mineInSlot
                    GameLog.i("Score", "yuva TAMAMLANDI ${slotName(slot)} kelime=\"$w\" → $who bitirdi (yeni=$cnt harf x +$FINISH_LETTER_POINTS)")
                }
            }
        }
        var dMine = mine.size + finMineCount * (FINISH_LETTER_POINTS - 1)
        var dOpp = opp.size + finOppCount * (FINISH_LETTER_POINTS - 1)
        if (mine.size >= 6) dMine += BONUS_6_LETTERS else if (mine.size >= 5) dMine += BONUS_5_LETTERS
        if (opp.size >= 6) dOpp += BONUS_6_LETTERS else if (opp.size >= 5) dOpp += BONUS_5_LETTERS
        return DeltaBreakdown(dMine, dOpp, finMineCount, finOppCount)
    }

    private fun canReconcileRedrawn(
        iPlayed: Boolean,
        mineSize: Int,
        rackUnread: Int,
        prevRack: String,
        safeScrMy: Int?,
        psm: Int?,
        safeScrOpp: Int?,
        pso: Int?
    ): Boolean {
        if (!iPlayed || mineSize >= 6 || rackUnread != 0 || prevRack.isEmpty()) return false
        if (safeScrMy == null || psm == null || safeScrOpp == null || pso == null) return false
        return safeScrMy >= psm && safeScrOpp >= pso
    }

    private fun reconcileRedrawnMineCells(
        board: ParsedBoard,
        st: GameState,
        filledNow: Set<CellPos>,
        prevRack: String,
        mine: MutableSet<CellPos>,
        opp: MutableSet<CellPos>,
        actualMyDelta: Int,
        actualOppDelta: Int
    ) {
        val base = calcDeltas(board, st, filledNow, mine, opp, logCompleted = false)
        val curErr = kotlin.math.abs(base.dMine - actualMyDelta) + kotlin.math.abs(base.dOpp - actualOppDelta)
        if (curErr < 2) return

        val remPool = remainingRackPool(prevRack, mine, st)
        val candidates = opp.filter { c ->
            val ch = st.known[c]?.uppercaseChar()
            ch != null && (remPool[ch] ?: 0) > 0
        }
        if (candidates.isEmpty()) return

        val (bestPick, bestErr) = findBestRedrawnPick(
            board, st, filledNow, mine, opp, candidates, remPool, actualMyDelta, actualOppDelta, curErr
        )
        if (bestPick.isNotEmpty() && (bestErr <= 1 || curErr - bestErr >= 4)) {
            mine.addAll(bestPick)
            opp.removeAll(bestPick.toSet())
            val joined = bestPick.joinToString(" ") { "${st.known[it] ?: '?'}@(${it.r + 1},${it.c + 1})" }
            GameLog.i("Score", "ekran skoru farkıyla sahiplik düzeltildi (torbadan aynı harf): $joined (hata $curErr → $bestErr)")
            GameLog.event(
                "score_reconciled",
                mapOf("moved" to joined, "errBefore" to curErr, "errAfter" to bestErr, "myDelta" to actualMyDelta, "oppDelta" to actualOppDelta)
            )
        }
    }

    private fun remainingRackPool(prevRack: String, mine: Set<CellPos>, st: GameState): Map<Char, Int> {
        val remPool = HashMap<Char, Int>()
        for (ch in prevRack) remPool[ch] = (remPool[ch] ?: 0) + 1
        for (c in mine) {
            val ch = st.known[c]?.uppercaseChar() ?: continue
            val v = remPool[ch] ?: 0
            if (v > 1) remPool[ch] = v - 1 else remPool.remove(ch)
        }
        return remPool
    }

    private fun findBestRedrawnPick(
        board: ParsedBoard,
        st: GameState,
        filledNow: Set<CellPos>,
        mine: Set<CellPos>,
        opp: Set<CellPos>,
        candidates: List<CellPos>,
        remPool: Map<Char, Int>,
        actualMyDelta: Int,
        actualOppDelta: Int,
        curErr: Int
    ): Pair<List<CellPos>, Int> {
        val maxPick = minOf(2, 6 - mine.size, candidates.size)
        var bestPick: List<CellPos> = emptyList()
        var bestErr = curErr

        fun trySubset(pick: List<CellPos>) {
            val pickSet = pick.toSet()
            val d = calcDeltas(board, st, filledNow, mine + pickSet, opp - pickSet, logCompleted = false)
            val err = kotlin.math.abs(d.dMine - actualMyDelta) + kotlin.math.abs(d.dOpp - actualOppDelta)
            if (err < bestErr) {
                bestErr = err
                bestPick = pick
            }
        }

        for (i in candidates.indices) {
            trySubset(listOf(candidates[i]))
            if (maxPick < 2) continue
            val c1 = st.known[candidates[i]]?.uppercaseChar() ?: continue
            for (j in i + 1 until candidates.size) {
                val c2 = st.known[candidates[j]]?.uppercaseChar() ?: continue
                if (c1 != c2 || (remPool[c1] ?: 0) >= 2) {
                    trySubset(listOf(candidates[i], candidates[j]))
                }
            }
        }
        return bestPick to bestErr
    }
}
